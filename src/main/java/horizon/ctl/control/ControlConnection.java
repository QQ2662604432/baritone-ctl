package horizon.ctl.control;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One client on the unix socket: reads NDJSON lines, dispatches ops, writes
 * replies. The protocol matches the existing Rust bot control channel
 * (puppet.rs) so the agent's scripts work unchanged:
 *   in:  {"op":..., "id":..., "bot":0, ...fields}
 *   out: hello / state / block / blocks / path data lines, ack / error lines.
 */
public final class ControlConnection {

    private final SocketChannel channel;
    private final StringBuilder pending = new StringBuilder();
    private final Object writeLock = new Object();
    private volatile boolean open = true;
    private volatile ScheduledExecutorService watcher;

    ControlConnection(SocketChannel channel) {
        this.channel = channel;
    }

    void run() {
        try {
            send(Ops.helloLine());
            ByteBuffer buf = ByteBuffer.allocate(8192);
            while (open) {
                buf.clear();
                int n = channel.read(buf);
                if (n == -1) {
                    break;
                }
                buf.flip();
                byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                append(new String(bytes, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // client disconnected or socket gone; expected on close
        } finally {
            close();
        }
    }

    private void append(String text) {
        pending.append(text);
        while (true) {
            int at = pending.indexOf("\n");
            if (at < 0) {
                return;
            }
            String line = pending.substring(0, at);
            pending.delete(0, at + 1);
            if (!line.isBlank()) {
                Ops.handle(this, line.trim());
            }
        }
    }

    public void send(String line) {
        if (!open) {
            return;
        }
        synchronized (writeLock) {
            try {
                channel.write(ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.UTF_8)));
            } catch (IOException e) {
                close();
            }
        }
    }

    void setWatchInterval(long intervalMs) {
        ScheduledExecutorService old = watcher;
        if (old != null) {
            old.shutdownNow();
        }
        if (intervalMs <= 0) {
            watcher = null;
            return;
        }
        ScheduledExecutorService s = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "baritone-ctl-watch");
            t.setDaemon(true);
            return t;
        });
        s.scheduleWithFixedDelay(() -> {
            if (open) {
                Ops.watchTick(this);
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        watcher = s;
    }

    private void close() {
        if (!open) {
            return;
        }
        open = false;
        if (watcher != null) {
            watcher.shutdownNow();
            watcher = null;
        }
        try {
            channel.close();
        } catch (IOException ignored) {
        }
    }
}
