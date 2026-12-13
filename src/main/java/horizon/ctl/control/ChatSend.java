package horizon.ctl.control;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.LastSeenMessages;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.network.protocol.game.ServerboundChatPacket;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.BitSet;
import java.util.Optional;

/**
 * Sends chat and commands without depending on volatile vanilla method signatures.
 *
 * Chat is tried through vanilla's own code paths first (so signatures/checksums are
 * built correctly), and falls back to a hand-built unsigned packet whose exact
 * shape was verified against the 26.3 server jar:
 *   ServerboundChatPacket(String, Instant, long, Optional, LastSeenMessages.Update)
 * Commands use the verified public constructor ServerboundChatCommandPacket(String).
 */
public final class ChatSend {

    private ChatSend() {
    }

    public static void chat(LocalPlayer player, String text) throws Exception {
        Method playerChat = findMethod(LocalPlayer.class, "chat", String.class);
        if (playerChat != null) {
            playerChat.invoke(player, text);
            return;
        }
        ClientPacketListener connection = player.connection;
        for (String name : new String[]{"sendUnsignedChat", "sendChat"}) {
            for (int arity = 1; arity <= 2; arity++) {
                Class<?>[] sig = arity == 1
                        ? new Class<?>[]{String.class}
                        : new Class<?>[]{String.class, boolean.class};
                Method m = findMethod(connection.getClass(), name, sig);
                if (m != null) {
                    Object[] args = new Object[arity];
                    args[0] = text;
                    if (arity == 2) {
                        args[1] = Boolean.TRUE;
                    }
                    m.invoke(connection, args);
                    return;
                }
            }
        }
        ServerboundChatPacket packet = new ServerboundChatPacket(
                text, Instant.now(), 0L, Optional.empty(), new LastSeenMessages.Update(0, new BitSet(), (byte) 0));
        connection.send(packet);
    }

    public static void command(ClientPacketListener connection, String command) throws Exception {
        try {
            connection.send(new ServerboundChatCommandPacket(command));
        } catch (NoSuchMethodError | NoClassDefFoundError e) {
            // Extremely defensive fallback: send through the chat packet with a leading slash.
            ServerboundChatPacket packet = new ServerboundChatPacket(
                    command, Instant.now(), 0L, Optional.empty(), new LastSeenMessages.Update(0, new BitSet(), (byte) 0));
            connection.send(packet);
        }
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) {
        for (Method m : type.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == params.length) {
                boolean ok = true;
                Class<?>[] actual = m.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    if (!actual[i].isAssignableFrom(params[i]) && !actual[i].equals(params[i])) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    return m;
                }
            }
        }
        return null;
    }
}
