package horizon.ctl.control;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Unix domain socket server for the control channel.
 *
 * Uses the BLOCKING ServerSocketChannel/SocketChannel API — UNIX domain sockets
 * are supported there since Java 16, and read()/write() return plain ints.
 * The asynchronous API was tried first and does not work here:
 * AsynchronousServerSocketChannel has no open(ProtocolFamily) overload in this
 * JDK, CompletionHandler is not a functional interface (two abstract methods, so
 * no lambda), and AsynchronousSocketChannel.read() returns Future&lt;Integer&gt;.
 *
 * Path is configurable: system property {@code baritone.ctl.socket} or
 * environment variable {@code BARITONE_CTL_SOCKET}; default {@value #DEFAULT_SOCKET_PATH}.
 * When no client is connected the server does nothing but listen — it never
 * touches game behaviour.
 */
public final class ControlServer implements AutoCloseable {

    public static final String DEFAULT_SOCKET_PATH = "/tmp/baritone-ctl.sock";

    private final ExecutorService io = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "baritone-ctl-io");
        t.setDaemon(true);
        return t;
    });
    private ServerSocketChannel server;
    private volatile boolean running;

    public static String socketPath() {
        return System.getProperty("baritone.ctl.socket",
                System.getenv().getOrDefault("BARITONE_CTL_SOCKET", DEFAULT_SOCKET_PATH));
    }

    public void start() throws IOException {
        Path path = Path.of(socketPath());
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(path));
        running = true;
        Thread accept = new Thread(this::acceptLoop, "baritone-ctl-accept");
        accept.setDaemon(true);
        accept.start();
        System.out.println("[baritone-ctl] listening on " + path);
    }

    private void acceptLoop() {
        try {
            while (running) {
                SocketChannel channel = server.accept();
                if (channel != null && running) {
                    io.submit(() -> new ControlConnection(channel).run());
                }
            }
        } catch (IOException e) {
            if (running) {
                System.out.println("[baritone-ctl] accept loop ended: " + e);
            }
        }
    }

    @Override
    public void close() {
        running = false;
        try {
            if (server != null) {
                server.close();
            }
        } catch (IOException ignored) {
        }
        try {
            Files.deleteIfExists(Path.of(socketPath()));
        } catch (IOException ignored) {
        }
        io.shutdownNow();
    }
}
