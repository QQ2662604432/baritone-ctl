package horizon.ctl;

import horizon.ctl.control.ControlServer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.api.ClientModInitializer;

/**
 * Client entrypoint: opens the unix socket control channel.
 * No-op for gameplay when no client is connected to the socket.
 */
@Environment(EnvType.CLIENT)
public final class CtlMod implements ClientModInitializer {

    private static ControlServer server;

    @Override
    public void onInitializeClient() {
        try {
            server = new ControlServer();
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    server.close();
                } catch (Exception ignored) {
                }
            }, "baritone-ctl-shutdown"));
        } catch (Exception e) {
            // Never break the game because of the control channel.
            System.out.println("[baritone-ctl] failed to start control server: " + e);
        }
    }
}
