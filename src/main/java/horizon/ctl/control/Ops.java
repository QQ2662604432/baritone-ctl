package horizon.ctl.control;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.behavior.IPathingBehavior;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.event.events.PacketEvent;
import baritone.api.event.events.TickEvent;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.calc.IPathFinder;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.behavior.PathingBehavior;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * NDJSON op handlers. Every game-affecting call runs on the Minecraft client
 * thread via {@code Minecraft.execute}; socket threads never touch the game
 * directly. Field names and reply shapes mirror the existing Rust bot control
 * channel (crates/horizon-bots/src/puppet.rs), protocol 777.
 */
public final class Ops {

    private static final AtomicReference<String> PATH_MODE = new AtomicReference<>("none");
    private static final AtomicInteger REPLANS = new AtomicInteger();
    private static final AtomicReference<Boolean> LAST_PARTIAL = new AtomicReference<>(false);
    private static final AtomicReference<Boolean> LAST_UNREACHABLE = new AtomicReference<>(false);
    private static final AtomicReference<String> LAST_REASON = new AtomicReference<>("");
    private static final AtomicReference<String> PREV_SRC = new AtomicReference<>("");
    private static final AtomicReference<String> PREV_GOAL = new AtomicReference<>("");
    private static final AtomicBoolean LISTENER_REGISTERED = new AtomicBoolean();

    // Ring buffer of received chat lines, filled from Baritone's onReceivePacket event
    // (fires on the network thread, hence the lock). Read back with the `chatlog` op.
    private static final int CHATLOG_MAX = 300;
    private static final java.util.ArrayDeque<String[]> CHATLOG = new java.util.ArrayDeque<>();
    private static final Object CHATLOG_LOCK = new Object();
    // Diagnostics: are Baritone's packet/tick events firing at all?
    private static final java.util.concurrent.atomic.AtomicLong PKT_EVENTS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong CHAT_CAPTURED = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong TICK_EVENTS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong CHAT_NAMED = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong FIELD_SEEN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicReference<String> LAST_ERR =
            new java.util.concurrent.atomic.AtomicReference<>("");
    // Auto-respawn: the vanilla client sits on the death screen until someone clicks
    // "Respawn"; Baritone has no death/respawn handling at all.
    private static final java.util.concurrent.atomic.AtomicLong RESPAWNS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicInteger DEAD_TICKS = new java.util.concurrent.atomic.AtomicInteger();
    private static final int RESPAWN_DELAY_TICKS = 20;
    // Server-visible arm swing. 26.3 has no ServerboundSwingPacket and the destroy-block
    // path never swings server side, so mod chops and Baritone breaks are invisible to
    // other players; we forward the local swing as a punch packet (see forwardSwing).
    private static final java.util.concurrent.atomic.AtomicLong SWINGS_SENT = new java.util.concurrent.atomic.AtomicLong();

    // Debug broadcast ("调试开" / "调试关" in chat, or !debug on/off). Off by default.
    // When on, every action op posts one human-readable line to chat; query ops stay
    // silent. Nothing here touches the chat path while the switch is off.
    private static final int DEBUG_CHAT_SCAN = 8;
    private static final long DEBUG_DEDUPE_MS = 1000L;      // same line is not repeated within 1 s
    private static final long DEBUG_USE_CONFIRM_MS = 700L;  // let the server answer a right-click
    private static final long DEBUG_GOTO_ARRIVE_MS = 500L;  // show "出发" before any "到达"
    private static final long DEBUG_GOTO_SETTLE_MS = 6000L; // ignore the first path-planning seconds
    private static final int DEBUG_GOTO_IDLE_TICKS = 40;    // 2 s of no pathing -> report "stuck short"
    private static final AtomicBoolean DEBUG = new AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicLong DEBUG_LAST_MS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final AtomicReference<String> DEBUG_LAST_TEXT = new AtomicReference<>("");
    private static final java.util.ArrayDeque<String> DEBUG_SEEN = new java.util.ArrayDeque<>();
    private static boolean DEBUG_PRIMED;
    private static java.lang.reflect.Field CHAT_ALL_MESSAGES;
    // Pending goto, so departure and arrival are announced instead of every block.
    private static final AtomicReference<int[]> DBG_GOTO = new AtomicReference<>();
    private static final AtomicBoolean DBG_GOTO_EXACT = new AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicLong DBG_GOTO_AT =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicInteger DBG_GOTO_IDLE =
            new java.util.concurrent.atomic.AtomicInteger();
    // Pending right-click: {int[] pos, Long dueAtMs}. The sleeping flag is only readable
    // once the server has answered, so the tick hook reports it a moment later.
    private static final AtomicReference<Object[]> DBG_USE = new AtomicReference<>();

    private static final int ENTITY_RADIUS = 32;
    private static final int MAX_BLOCK_RADIUS = 8;
    private static final int MAX_LISTED_BLOCKS = 512;
    private static final int MAX_PATH_STEPS = 1024;

    // Entity awareness geometry (bot-brain design doc). Both flags also need a clear
    // line of sight, measured eye-to-eye.
    private static final double WATCH_ANGLE_DEG = 60.0;
    private static final double VIEW_ANGLE_DEG = 51.0;
    // Day-time window that counts as night, in ticks of a 24000-tick day.
    private static final long NIGHT_START_TICK = 12500L;
    private static final long NIGHT_END_TICK = 23500L;
    private static final long TICKS_PER_DAY = 24000L;

    private Ops() {
    }

    static String helloLine() {
        return Json.write(Json.obj("type", "hello", "protocol", 777L, "bots", 1L));
    }

    // ------------------------------------------------------------------ dispatch

    static void handle(ControlConnection conn, String line) {
        Map<String, Object> msg;
        try {
            Object parsed = Json.parse(line);
            if (!(parsed instanceof Map<?, ?> raw)) {
                throw new IllegalArgumentException("line is not a JSON object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) raw;
            msg = cast;
        } catch (Exception e) {
            conn.send(errorLine(null, "not JSON: " + e.getMessage()));
            return;
        }
        Object id = msg.get("id");
        String op = msg.get("op") == null ? "" : msg.get("op").toString();
        long bot = msg.get("bot") instanceof Number n ? n.longValue() : 0L;
        if (bot != 0) {
            conn.send(errorLine(id, "there is no bot " + bot));
            return;
        }
        try {
            switch (op) {
                case "state" -> conn.send(Json.write(state()));
                case "block" -> conn.send(Json.write(withId(block(parsePos(msg, "pos")), id)));
                case "blocks" -> conn.send(Json.write(withId(blocks(msg), id)));
                case "use" -> {
                    onGame(() -> {
                        useBlock(msg);
                        announceUse(msg);
                    });
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "inventory" -> conn.send(Json.write(withId(inventory(), id)));
                case "look" -> {
                    onGame(() -> look(msg));
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "click" -> {
                    onGame(() -> {
                        click(msg);
                        announceClick(msg);
                    });
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "craft" -> {
                    Map<String, Object> crafted = craftOp(msg);
                    announceCraft(crafted);
                    conn.send(Json.write(withId(crafted, id)));
                }
                case "chop_tree" -> {
                    Map<String, Object> chopping = chopTreeOp(msg);
                    announceChopStart(chopping);
                    conn.send(Json.write(withId(chopping, id)));
                }
                case "goto" -> {
                    doGoto(msg);
                    announceGoto(msg);
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "follow" -> {
                    follow(msg);
                    announceFollow(msg);
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "path" -> conn.send(Json.write(withId(computePath(msg), id)));
                case "stop_path" -> {
                    onGame(() -> {
                        IBaritone b = primary();
                        b.getPathingBehavior().cancelEverything();
                        b.getFollowProcess().cancel();
                        PATH_MODE.set("none");
                    });
                    DBG_GOTO.set(null);
                    debugSay("停止寻路");
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "chat" -> {
                    onGame(() -> {
                        try {
                            chat(requireText(msg, "chat needs \"text\""));
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    conn.send(Json.write(ackLine(id, op)));
                    // The switch also reacts to what the bot itself says, so an external
                    // "chat text=调试开" works even before the server echo comes back.
                    try {
                        debugFromChat(requireText(msg, "chat needs \"text\""));
                    } catch (Throwable ignored) {
                        // never fail a chat because of the debug switch
                    }
                }
                case "command" -> {
                    onGame(() -> {
                        try {
                            command(requireText(msg, "command needs \"text\""));
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "switch_slot" -> {
                    onGame(() -> {
                        LocalPlayer player = player();
                        int slot = (int) num(msg.get("slot"));
                        if (slot < 0 || slot > 8) {
                            throw new IllegalArgumentException("slot must be 0..8");
                        }
                        player.getInventory().setSelectedSlot(slot);
                        debugSay("切换到快捷栏 " + slot);
                    });
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "watch" -> {
                    long ms = msg.get("interval_ms") instanceof Number n
                            ? Math.max(50, Math.min(5000, n.longValue())) : 250L;
                    conn.setWatchInterval(ms);
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "unwatch" -> {
                    conn.setWatchInterval(0);
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "quit" -> {
                    debugSay("退出游戏");
                    onGame(() -> {
                        try {
                            Method m = findNoArg(Minecraft.getInstance().getClass(),
                                    "scheduleStop", "stop", "close");
                            if (m != null) {
                                m.invoke(Minecraft.getInstance());
                            } else {
                                System.exit(0);
                            }
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "connect" -> {
                    // Programmatic join: --quickPlayMultiplayer does not fire under an
                    // offline session, and xdotool is not installed on the host.
                    Object addrVal = msg.containsKey("address") ? msg.get("address") : msg.get("text");
                    String addr = addrVal != null ? addrVal.toString() : "127.0.0.1:25565";
                    debugSay("连接 " + addr);
                    onGame(() -> {
                        try {
                            Minecraft mc = Minecraft.getInstance();
                            ServerData data = new ServerData("ctl", addr, ServerData.Type.OTHER);
                            // transferState MUST be null for a normal join: a non-null
                            // TransferState makes the client send handshake intent 3
                            // (TRANSFER) instead of 2 (LOGIN), and this server has
                            // transfer.enabled=false, so it answers "transfers_disabled".
                            ConnectScreen.startConnecting(null, mc, ServerAddress.parseString(addr), data,
                                    false, null);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "screen" -> {
                    // Diagnostic: find the current Screen instance by field type (26.3 exposes
                    // no public screen field) and dump its fields — ConnectScreen.status holds
                    // the connection error text.
                    onGame(() -> {
                        try {
                            Minecraft mc = Minecraft.getInstance();
                            Map<String, Object> out = new java.util.LinkedHashMap<>();
                            out.put("type", "screen");
                            out.put("connection", mc.getConnection() == null ? null : "present");
                            Object scr = null;
                            String where = null;
                            for (Class<?> c = mc.getClass(); c != null && c != Object.class && scr == null; c = c.getSuperclass()) {
                                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                                        continue;
                                    }
                                    if (!net.minecraft.client.gui.screens.Screen.class.isAssignableFrom(f.getType())) {
                                        continue;
                                    }
                                    try {
                                        f.setAccessible(true);
                                        Object v = f.get(mc);
                                        if (v != null) {
                                            scr = v;
                                            where = c.getSimpleName() + "." + f.getName();
                                            break;
                                        }
                                    } catch (Throwable ignored) {
                                        // inaccessible field; keep looking
                                    }
                                }
                            }
                            out.put("screen_field", where);
                            out.put("screen", scr == null ? null : scr.getClass().getName());
                            Map<String, Object> fields = new java.util.LinkedHashMap<>();
                            if (scr != null) {
                                for (Class<?> c = scr.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                                            continue;
                                        }
                                        try {
                                            f.setAccessible(true);
                                            Object v = f.get(scr);
                                            if (v == null || v instanceof Thread) {
                                                continue;
                                            }
                                            String sv = String.valueOf(v);
                                            fields.put(c.getSimpleName() + "." + f.getName(),
                                                    sv.length() > 300 ? sv.substring(0, 300) : sv);
                                        } catch (Throwable ignored) {
                                            // unreadable field; skip
                                        }
                                    }
                                }
                            }
                            out.put("fields", fields);
                            conn.send(Json.write(withId(out, id)));
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                }
                case "respawn" -> {
                    // Explicit respawn; auto-respawn already handles the common case.
                    debugSay("重生");
                    onGame(() -> {
                        try {
                            LocalPlayer pl = player();
                            pl.respawn();
                            // Close the death screen too, exactly like the vanilla button does.
                            Minecraft.getInstance().gui.setScreen(null);
                            RESPAWNS.incrementAndGet();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
                    conn.send(Json.write(ackLine(id, op)));
                }
                case "chatlog" -> {
                    // Every line the client displayed, read from the chat component.
                    // `since` filters by the message's addedTime (game ticks), so a caller
                    // can poll for only the new lines.
                    int limit = msg.get("limit") instanceof Number n
                            ? Math.max(1, Math.min(500, n.intValue())) : 50;
                    long since = msg.get("since") instanceof Number n ? n.longValue() : -1L;
                    java.util.concurrent.atomic.AtomicReference<Map<String, Object>> holder =
                            new java.util.concurrent.atomic.AtomicReference<>();
                    onGame(() -> holder.set(chatLog(limit, since)));
                    Map<String, Object> res = holder.get();
                    if (res == null) {
                        conn.send(errorLine(id, "chatlog failed"));
                    } else {
                        conn.send(Json.write(withId(res, id)));
                    }
                }
                default -> conn.send(errorLine(id, "unknown op " + op));
            }
        } catch (Exception e) {
            conn.send(errorLine(id, String.valueOf(e.getMessage() != null ? e.getMessage() : e)));
        }
    }

    static void watchTick(ControlConnection conn) {
        try {
            conn.send(Json.write(state()));
        } catch (Exception ignored) {
            // transient; next tick retries
        }
    }

    // ------------------------------------------------------------------ game-thread plumbing

    private static void onGame(Runnable r) throws Exception {
        // Minecraft.execute(Runnable) returns void (Minecraft implements Executor),
        // so bridge it with a future to be able to wait for completion.
        CompletableFuture<Void> done = new CompletableFuture<>();
        Minecraft.getInstance().execute(() -> {
            try {
                r.run();
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        done.get(30, TimeUnit.SECONDS);
    }

    private static IBaritone primary() {
        IBaritone b = BaritoneAPI.getProvider().getPrimaryBaritone();
        if (b == null) {
            throw new IllegalStateException("Baritone is not available (is the baritone mod loaded?)");
        }
        ensureListener(b);
        return b;
    }

    private static void ensureListener(IBaritone b) {
        if (LISTENER_REGISTERED.getAndSet(true)) {
            return;
        }
        b.getGameEventHandler().registerEventListener(new AbstractGameEventListener() {
            @Override
            public void onPostTick(TickEvent event) {
                TICK_EVENTS.incrementAndGet();
                try {
                    LocalPlayer pl = Minecraft.getInstance().player;
                    if (pl != null && pl.getHealth() <= 0.0f) {
                        if (DEAD_TICKS.incrementAndGet() >= RESPAWN_DELAY_TICKS) {
                            DEAD_TICKS.set(0);
                            pl.respawn();
                            // The vanilla "Respawn" button does BOTH halves — respawn() and
                            // closing the screen through Gui.setScreen(null) (see DeathScreen's
                            // bytecode). Without the second half the death screen stays up and
                            // the game ignores every movement input, so the bot plans forever
                            // and never walks.
                            Minecraft.getInstance().gui.setScreen(null);
                            RESPAWNS.incrementAndGet();
                        }
                    } else {
                        DEAD_TICKS.set(0);
                    }
                } catch (Throwable ignored) {
                    // never break the tick
                }
                try {
                    forwardSwing();
                } catch (Throwable ignored) {
                    // cosmetic only — never break the tick
                }
                try {
                    pollDebugChat();
                    pollDebugGoto();
                    pollDebugUse();
                } catch (Throwable ignored) {
                    // debug narration is cosmetic — never break the tick
                }
                ChopJob chop = CHOP.get();
                if (chop != null) {
                    try {
                        chop.tick(b);
                    } catch (Throwable t) {
                        LAST_ERR.set("chop: " + t);
                        // Best-effort teardown: never leave the body mining / pathing.
                        try {
                            if (Minecraft.getInstance().gameMode != null) {
                                Minecraft.getInstance().gameMode.stopDestroyBlock();
                            }
                        } catch (Throwable ignored) {
                            // ignore
                        }
                        try {
                            b.getPathingBehavior().cancelEverything();
                        } catch (Throwable ignored) {
                            // ignore
                        }
                        chop.failNow("internal error: " + t);
                    }
                }
                IPathingBehavior pb = b.getPathingBehavior();
                IPath path = pb.getPath().orElse(null);
                String src = path != null ? path.getSrc().toString() : "";
                String goal = path != null ? path.getGoal().toString() : "";
                String prevSrc = PREV_SRC.get();
                if (!src.isEmpty() && !src.equals(prevSrc)
                        && !goal.isEmpty() && goal.equals(PREV_GOAL.get())
                        && pb.isPathing()) {
                    REPLANS.updateAndGet(v -> v + 1);
                }
                PREV_SRC.set(src);
                PREV_GOAL.set(goal);
            }
        });
    }

    /**
     * Make the bot's arm swing visible to other players.
     *
     * 26.3 dropped ServerboundSwingPacket: ServerGamePacketListenerImpl only swings (and
     * therefore broadcasts ClientboundSwingAnimationPacket) a player from handleUseItemOn /
     * handleUseItem / handlePunch, and the destroy-block path (ServerPlayerGameMode) never
     * swings at all. The client-local {@code LivingEntity.swing(...)} only animates our own
     * screen because its broadcast branch is gated on {@code level instanceof ServerLevel}.
     *
     * Vanilla works around this by sending ServerboundPunchPacket alongside the swing; we do
     * the same once per tick while the arm is mid-swing. That covers both this mod's chop code
     * and Baritone's BlockBreakHelper, which only call the local swing(). ServerPlayer.swing()
     * throttles via startIfAble, so one packet per tick does not spam other clients.
     */
    private static void forwardSwing() {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null || p.connection == null || !p.isSwinging()) {
            return;
        }
        p.connection.send(ServerboundPunchPacket.INSTANCE);
        SWINGS_SENT.incrementAndGet();
    }

    private static LocalPlayer player() {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) {
            throw new IllegalStateException("client not in game");
        }
        return player;
    }

    // ------------------------------------------------------------------ state

    static Map<String, Object> state() {
        LocalPlayer player = player();
        Level world = player.level();
        IBaritone b = primary();
        Inventory inventory = player.getInventory();
        int carried = inventory.getSelectedSlot();
        ItemStack held = inventory.getItem(carried);

        List<Object> entities = new ArrayList<>();
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        Vec3 myEyes = player.getEyePosition();
        Vec3 myLook = player.getLookAngle();
        for (Entity e : ((ClientLevel) world).entitiesForRendering()) {
            if (e == player) {
                continue;
            }
            double dx = e.getX() - px;
            double dy = e.getY() - py;
            double dz = e.getZ() - pz;
            if (dx * dx + dy * dy + dz * dz > ENTITY_RADIUS * ENTITY_RADIUS) {
                continue;
            }
            String type = e.getType().getDescription().getString();
            Vec3 itsEyes = e.getEyePosition();
            boolean los = hasLineOfSight(world, player, myEyes, itsEyes);
            boolean watching = los
                    && angleBetween(e.getLookAngle(), myEyes.subtract(itsEyes)) < WATCH_ANGLE_DEG;
            boolean inView = los
                    && angleBetween(myLook, itsEyes.subtract(myEyes)) < VIEW_ANGLE_DEG;
            entities.add(Json.obj(
                    "id", (long) e.getId(),
                    "type", type,
                    "name", e instanceof Player ? e.getName().getString() : type,
                    "uuid", e.getUUID().toString(),
                    "pos", Json.arr((double) e.getX(), (double) e.getY(), (double) e.getZ()),
                    "health", healthOf(e),
                    "yaw", e.getYRot(),
                    "pitch", e.getXRot(),
                    "los", los,
                    "watching", watching,
                    "in_view", inView));
        }

        long dayTicks = dayTime(world);

        return Json.obj(
                "type", "state",
                "bot", 0L,
                "online", true,
                "pos", Json.arr((double) px, (double) py, (double) pz),
                "velocity", Json.arr(player.getDeltaMovement().x, player.getDeltaMovement().y, player.getDeltaMovement().z),
                "yaw", player.getYRot(),
                "pitch", player.getXRot(),
                "on_ground", player.onGround(),
                "sleeping", player.isSleeping(),
                "flying", boolField(player, "abilities", "flying"),
                "may_fly", boolField(player, "abilities", "mayfly"),
                "sprinting", player.isSprinting(),
                "carried", carried,
                "held", held.isEmpty() ? null : Json.obj("item", itemName(held), "count", held.getCount()),
                "health", healthOf(player),
                "max_health", (double) player.getMaxHealth(),
                "food", player.getFoodData().getFoodLevel(),
                "saturation", player.getFoodData().getSaturationLevel(),
                "armor", player.getArmorValue(),
                "dead", player.getHealth() <= 0.0f,
                "respawns", RESPAWNS.get(),
                "swing_packets", SWINGS_SENT.get(),
                "debug", DEBUG.get(),
                "entity_id", (long) player.getId(),
                "dimension", world.dimension().toString(),
                "day_time", dayTicks,
                "is_night", isNight(dayTicks),
                "sky_light", skyLight(world, player),
                "chunks", chunksInView(world),
                "food_items", foodItems(inventory),
                "entities", entities,
                "chop", chopSnapshot(),
                "path", pathStatus(b));
    }

    /** True when nothing solid sits on the eye-to-eye segment (tall grass does not count). */
    private static boolean hasLineOfSight(Level world, LocalPlayer player, Vec3 from, Vec3 to) {
        try {
            BlockHitResult hit = world.clip(new ClipContext(from, to,
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
            return hit == null || hit.getType() == HitResult.Type.MISS;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Degrees between two vectors; 180 for a zero-length one (nothing to aim at). */
    private static double angleBetween(Vec3 a, Vec3 b) {
        double la = a.length();
        double lb = b.length();
        if (la < 1.0e-6 || lb < 1.0e-6) {
            return 180.0;
        }
        double dot = a.dot(b) / (la * lb);
        return Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, dot))));
    }

    /** World day time in ticks. 26.3 replaced Level.getDayTime() with the world-clock API. */
    private static long dayTime(Level world) {
        try {
            return world.getDefaultClockTime();
        } catch (Throwable t) {
            try {
                Method m = world.getClass().getMethod("getOverworldClockTime");
                return ((Number) m.invoke(world)).longValue();
            } catch (Throwable t2) {
                return 0L;
            }
        }
    }

    private static boolean isNight(long dayTime) {
        long t = Math.floorMod(dayTime, TICKS_PER_DAY);
        return t >= NIGHT_START_TICK && t <= NIGHT_END_TICK;
    }

    /** Raw sky light (0-15) of the block the bot stands in. */
    private static int skyLight(Level world, LocalPlayer player) {
        try {
            return world.getBrightness(LightLayer.SKY, player.blockPosition());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Food stacks in the bot's own inventory, one entry per item, counts summed. */
    private static List<Object> foodItems(Inventory inventory) {
        Map<String, Map<String, Object>> byItem = new java.util.LinkedHashMap<>();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            if (!stack.getComponents().has(DataComponents.FOOD)) {
                continue;
            }
            FoodProperties food = stack.get(DataComponents.FOOD);
            if (food == null) {
                continue;
            }
            String id;
            try {
                id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            } catch (Throwable t) {
                continue;
            }
            Map<String, Object> entry = byItem.get(id);
            if (entry == null) {
                byItem.put(id, Json.obj(
                        "item", id,
                        "name", itemName(stack),
                        "count", stack.getCount(),
                        "nutrition", food.nutrition(),
                        "saturation", (double) food.saturation()));
            } else {
                entry.put("count", ((Number) entry.get("count")).intValue() + stack.getCount());
            }
        }
        return new ArrayList<>(byItem.values());
    }

    private static Map<String, Object> pathStatus(IBaritone b) {
        IPathingBehavior pb = b.getPathingBehavior();
        IPath path = pb.getPath().orElse(null);
        Goal goal = b.getCustomGoalProcess().getGoal();
        return Json.obj(
                "active", pb.isPathing(),
                "mode", PATH_MODE.get(),
                "goal", goal != null ? goal.toString() : null,
                "length", path != null ? path.positions().size() : 0,
                "done", path == null && goal != null,
                "cost", path != null ? path.ticksRemainingFrom(0) : 0.0,
                "partial", LAST_PARTIAL.get(),
                "unreachable", LAST_UNREACHABLE.get(),
                "replans", (long) REPLANS.get(),
                "reason", LAST_REASON.get());
    }

    // ------------------------------------------------------------------ block / blocks

    private static Map<String, Object> block(int[] pos) {
        Level world = player().level();
        BlockState state = world.getBlockState(new BlockPos(pos[0], pos[1], pos[2]));
        Block block = state.getBlock();
        return Json.obj(
                "type", "block",
                "pos", Json.arr((double) pos[0], (double) pos[1], (double) pos[2]),
                "state", BuiltInRegistries.BLOCK.getId(block),
                "name", blockName(block),
                "loaded", true);
    }

    private static Map<String, Object> blocks(Map<String, Object> msg) {
        LocalPlayer player = player();
        Level world = player.level();
        int[] center = parsePosOrPlayerFeet(msg);
        int radius = msg.get("radius") instanceof Number n
                ? (int) Math.max(0, Math.min(MAX_BLOCK_RADIUS, n.doubleValue())) : 4;
        int limit = msg.get("limit") instanceof Number n
                ? (int) Math.max(1, Math.min(MAX_LISTED_BLOCKS, n.longValue())) : MAX_LISTED_BLOCKS;
        // Optional case-insensitive substring filter on the block name, so a big
        // radius can be scanned without the listing limit eating the answer.
        String contains = msg.get("contains") == null
                ? null : msg.get("contains").toString().toLowerCase(java.util.Locale.ROOT);

        List<Object> found = new ArrayList<>();
        int scanned = 0;
        boolean truncated = false;
        for (int y = center[1] - radius; y <= center[1] + radius && !truncated; y++) {
            for (int z = center[2] - radius; z <= center[2] + radius && !truncated; z++) {
                for (int x = center[0] - radius; x <= center[0] + radius && !truncated; x++) {
                    scanned++;
                    BlockState state = world.getBlockState(new BlockPos(x, y, z));
                    if (state.isAir()) {
                        continue;
                    }
                    Block block = state.getBlock();
                    String name = blockName(block);
                    if (contains != null && !name.toLowerCase(java.util.Locale.ROOT).contains(contains)) {
                        continue;
                    }
                    if (found.size() >= limit) {
                        truncated = true;
                        break;
                    }
                    found.add(Json.obj(
                            "pos", Json.arr((double) x, (double) y, (double) z),
                            "state", BuiltInRegistries.BLOCK.getId(block),
                            "name", name));
                }
            }
        }
        return Json.obj(
                "type", "blocks",
                "center", Json.arr((double) center[0], (double) center[1], (double) center[2]),
                "radius", radius,
                "limit", limit,
                "contains", contains,
                "scanned", (long) scanned,
                "unloaded", 0L,
                "count", (long) found.size(),
                "truncated", truncated,
                "blocks", found);
    }

    // ------------------------------------------------------------------ use (right-click a block)

    /**
     * Right-click a block, the way a player would: turn to face it, then send the
     * interaction. Used for beds, doors, chests — anything that needs a click.
     * The server checks reach, so the bot still has to walk next to the block.
     */
    private static void useBlock(Map<String, Object> msg) {
        int[] pos = parsePos(msg, "pos");
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = player();
        BlockPos bp = new BlockPos(pos[0], pos[1], pos[2]);
        Direction face = Direction.UP;
        Object f = msg.get("face");
        if (f != null) {
            try {
                face = Direction.valueOf(f.toString().toUpperCase(java.util.Locale.ROOT));
            } catch (Exception ignored) {
                // keep UP
            }
        }
        Vec3 hit = Vec3.atCenterOf(bp).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
        // aim=false keeps whatever rotation the bot already has — used together with the
        // `look` op when the facing matters (a bed's head goes where the player faces).
        boolean aim = !(msg.get("aim") instanceof Boolean b && !b);
        if (aim) {
            Vec3 eye = player.getEyePosition();
            double dx = hit.x - eye.x;
            double dy = hit.y - eye.y;
            double dz = hit.z - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            player.setYRot((float) (Mth.atan2(-dx, dz) * (180.0 / Math.PI)));
            player.setXRot((float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI))));
        }
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(hit, face, bp, false));
    }

    /**
     * Turn without interacting. Either an explicit {@code yaw}/{@code pitch}, or a
     * block position to look at (optionally a {@code face}). Nothing is sent to the
     * server except the rotation that follows on the next movement packet.
     */
    private static void look(Map<String, Object> msg) {
        LocalPlayer player = player();
        if (msg.get("pos") != null) {
            int[] p = parsePos(msg, "pos");
            Direction face = Direction.UP;
            Object f = msg.get("face");
            if (f != null) {
                try {
                    face = Direction.valueOf(f.toString().toUpperCase(java.util.Locale.ROOT));
                } catch (Exception ignored) {
                    // keep UP
                }
            }
            Vec3 hit = Vec3.atCenterOf(new BlockPos(p[0], p[1], p[2]))
                    .add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
            Vec3 eye = player.getEyePosition();
            double dx = hit.x - eye.x;
            double dy = hit.y - eye.y;
            double dz = hit.z - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            player.setYRot((float) (Mth.atan2(-dx, dz) * (180.0 / Math.PI)));
            player.setXRot((float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI))));
            return;
        }
        if (!(msg.get("yaw") instanceof Number)) {
            throw new IllegalArgumentException("look needs \"pos\" or \"yaw\"/\"pitch\"");
        }
        player.setYRot((float) num(msg.get("yaw")));
        player.setXRot(msg.get("pitch") instanceof Number ? (float) num(msg.get("pitch")) : 0.0f);
    }

    // ------------------------------------------------------------------ inventory / click

    /**
     * Every slot of the container the player currently has open — the player's own
     * inventory when no screen is up, a crafting table / chest when one is. Reports the
     * index {@code click} expects. {@code container_slot} is the underlying inventory
     * index: 0-8 hotbar, 9-35 main, 36-39 armor (head/chest/legs/feet), 40 offhand.
     */
    private static Map<String, Object> inventory() {
        LocalPlayer player = player();
        List<Object> slots = new ArrayList<>();
        var menu = player.containerMenu;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            ItemStack st = slot.getItem();
            slots.add(Json.obj(
                    "slot", i,
                    "container_slot", slot.getContainerSlot(),
                    "item", st.isEmpty() ? null : itemName(st),
                    "count", st.isEmpty() ? 0 : st.getCount()));
        }
        return Json.obj(
                "type", "inventory",
                "container_id", (long) menu.containerId,
                "container", menu.getClass().getSimpleName(),
                "own_inventory", menu == player.inventoryMenu,
                "carried", player.getInventory().getSelectedSlot(),
                "slots", slots);
    }

    /**
     * One container click — exactly what a mouse click does in the open container.
     * Equip armor by shift-clicking the piece: {@code click=quick_move} on its slot.
     * With a crafting table open the same call fills the grid and takes the result.
     */
    private static void click(Map<String, Object> msg) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = player();
        if (!(msg.get("slot") instanceof Number n)) {
            throw new IllegalArgumentException("click needs \"slot\"");
        }
        int slot = n.intValue();
        int button = msg.get("button") instanceof Number b ? b.intValue() : 0;
        ContainerInput type = ContainerInput.PICKUP;
        Object t = msg.get("click");
        if (t != null) {
            type = ContainerInput.valueOf(t.toString().toUpperCase(java.util.Locale.ROOT));
        }
        mc.gameMode.handleContainerInput(player.containerMenu.containerId, slot, button, type, player);
    }

    // ------------------------------------------------------------------ craft (manual grid-fill)

    /**
     * Manual crafting: no recipe book, no unlock checks. We read the recipe's shape and
     * ingredients from the client's synced recipe data, then place materials into the
     * crafting grid one item per cell with plain container clicks (PICKUP the source
     * stack with button=0, right-click the cell with button=1 to drop exactly one, then
     * PICKUP the source again to return the remainder), and pull the result out with
     * QUICK_MOVE (shift-click).
     *
     * 2x2 uses the player's own grid (container 0, always open server-side). A 3x3 plan
     * needs a CraftingMenu: pass {@code "table":[x,y,z]} and the op right-clicks it via
     * the existing useBlock path, or the caller opens one beforehand with {@code use}.
     *
     * Every batch is decided from the SYNCED slot contents of the previous round, never
     * from optimistic assumptions: the server is the only authority, so a click against a
     * slot that changed underneath us is a harmless no-op and the next round re-plans.
     */
    private static Map<String, Object> craftOp(Map<String, Object> msg) throws Exception {
        Object itemVal = msg.get("item");
        if (itemVal == null || itemVal.toString().isEmpty()) {
            throw new IllegalArgumentException("craft needs \"item\"");
        }
        String wantKey = itemVal.toString().trim().toLowerCase(java.util.Locale.ROOT);
        int want = msg.get("count") instanceof Number n
                ? Math.max(1, Math.min(256, n.intValue())) : 1;
        int[] tablePos = null;
        if (msg.get("table") instanceof List<?> a && a.size() == 3) {
            tablePos = new int[]{(int) num(a.get(0)), (int) num(a.get(1)), (int) num(a.get(2))};
        }

        List<Plan> plans = new ArrayList<>();
        List<Object> notes = new ArrayList<>();
        onGame(() -> collectPlans(wantKey, plans, notes));
        if (plans.isEmpty()) {
            return Json.obj("type", "craft", "ok", false, "item", wantKey,
                    "want", (long) want, "done", 0L,
                    "error", "no crafting recipe found for " + wantKey,
                    "notes", notes);
        }

        Map<String, Object> startCounts = new java.util.LinkedHashMap<>();
        onGame(() -> startCounts.putAll(countInventoryKeys()));
        int startWant = countKey(startCounts, wantKey);

        int done = 0;
        long clicks = 0;
        int rounds = 0;
        int zeroTakes = 0;
        int fullNoResult = 0;
        boolean tableOpened = false;
        String error = null;
        String usedRecipe = null;
        String gridUsed = null;
        long deadline = System.currentTimeMillis() + 60_000;

        while (done < want && System.currentTimeMillis() < deadline && rounds < 240) {
            Plan plan = firstUsable(plans);
            if (plan == null) {
                error = "all recipe candidates failed";
                break;
            }
            usedRecipe = plan.recipeId;

            // Does the plan fit the grid the player currently has open?
            int[] gsz = new int[2];
            boolean[] isCraftingTable = new boolean[1];
            onGame(() -> {
                var menu = player().containerMenu;
                if (menu instanceof AbstractCraftingMenu acm) {
                    gsz[0] = acm.getGridWidth();
                    gsz[1] = acm.getGridHeight();
                    isCraftingTable[0] = acm instanceof net.minecraft.world.inventory.CraftingMenu;
                } else {
                    gsz[0] = 0;
                    gsz[1] = 0;
                }
            });
            if (gsz[0] == 0) {
                error = "open container is not a crafting menu";
                break;
            }
            gridUsed = gsz[0] + "x" + gsz[1];
            if (!plan.fits(gsz[0], gsz[1])) {
                if (tablePos != null && !tableOpened && !isCraftingTable[0]) {
                    Map<String, Object> open = new java.util.HashMap<>();
                    open.put("pos", List.of(tablePos[0], tablePos[1], tablePos[2]));
                    onGame(() -> useBlock(open));
                    tableOpened = true;
                    Thread.sleep(900);
                    continue;
                }
                error = "recipe " + plan.recipeId + " needs " + plan.gridLabel()
                        + " but only " + gridUsed + " is open — place a crafting table and pass "
                        + "\"table\":[x,y,z] or open it with use first";
                break;
            }

            Batch b = new Batch();
            Plan fp = plan;
            onGame(() -> runBatch(fp, b));
            rounds++;
            clicks += b.clicks;
            Thread.sleep(b.clicks > 0 ? 320 : 80);

            if (b.error != null) {
                if ("shortage".equals(b.kind)) {
                    error = "missing material: " + b.error;
                } else {
                    error = b.error;
                }
                break;
            }
            int[] now = new int[1];
            onGame(() -> now[0] = countKey(countInventoryKeys(), wantKey));
            int delta = now[0] - startWant - done;
            if (b.tookResult) {
                if (delta > 0) {
                    done = now[0] - startWant;
                    zeroTakes = 0;
                } else if (++zeroTakes >= 2) {
                    plan.blocked = true;
                    zeroTakes = 0;
                    notes.add("blocked recipe " + plan.recipeId + " (take produced nothing)");
                }
            } else if (delta != 0) {
                done = now[0] - startWant; // external change (rare): re-base, keep going
            }
            if (b.allFilled && b.gridResultEmpty) {
                if (++fullNoResult >= 3) {
                    plan.blocked = true;
                    fullNoResult = 0;
                    notes.add("blocked recipe " + plan.recipeId + " (grid full, result empty)");
                }
            } else {
                fullNoResult = 0;
            }
        }

        // Best-effort cleanup: cursor back into the inventory, grid slots emptied,
        // close only a table we opened ourselves.
        for (int i = 0; i < 5; i++) {
            int[] issued = new int[1];
            onGame(() -> issued[0] = returnCursorAndGrid());
            if (issued[0] == 0) {
                break;
            }
            Thread.sleep(200);
        }
        if (tableOpened) {
            onGame(() -> Minecraft.getInstance().gui.setScreen(null));
        }

        Map<String, Object> endCounts = new java.util.LinkedHashMap<>();
        onGame(() -> endCounts.putAll(countInventoryKeys()));
        done = countKey(endCounts, wantKey) - startWant;

        Map<String, Object> diff = new java.util.LinkedHashMap<>();
        java.util.TreeSet<String> keys = new java.util.TreeSet<>();
        keys.addAll(startCounts.keySet());
        keys.addAll(endCounts.keySet());
        for (String k : keys) {
            int d = countKey(endCounts, k) - countKey(startCounts, k);
            if (d != 0) {
                diff.put(k, Json.obj("before", (long) countKey(startCounts, k),
                        "after", (long) countKey(endCounts, k), "delta", (long) d));
            }
        }

        return Json.obj(
                "type", "craft",
                "ok", done >= want,
                "item", wantKey,
                "want", (long) want,
                "done", (long) Math.max(0, done),
                "recipe", usedRecipe,
                "grid", gridUsed,
                "rounds", (long) rounds,
                "clicks", clicks,
                "delta", diff,
                "error", error,
                "notes", notes);
    }

    /** One cell requirement: matches inventory stacks, describes itself by item id. */
    private interface Need {
        boolean test(ItemStack stack);

        String describe();
    }

    private static Need needOf(Ingredient ing) {
        return new Need() {
            @Override
            public boolean test(ItemStack stack) {
                try {
                    return ing.test(stack);
                } catch (Throwable t) {
                    return false;
                }
            }

            @Override
            public String describe() {
                try {
                    return ing.items().findFirst()
                            .map(h -> BuiltInRegistries.ITEM.getKey(h.value()).toString())
                            .orElse("ingredient");
                } catch (Throwable t) {
                    return "ingredient";
                }
            }
        };
    }

    /** Cell requirement derived from a SlotDisplay candidate list (fallback route). */
    private static Need needOfKeys(java.util.Set<String> keys) {
        return new Need() {
            @Override
            public boolean test(ItemStack stack) {
                if (stack.isEmpty()) {
                    return false;
                }
                try {
                    return keys.contains(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                } catch (Throwable t) {
                    return false;
                }
            }

            @Override
            public String describe() {
                return keys.isEmpty() ? "ingredient" : keys.iterator().next();
            }
        };
    }

    /** One crafting recipe reduced to what the grid-fill needs to know. */
    private static final class Plan {
        final String recipeId;
        final boolean shaped;
        final int width;              // shaped pattern size; shapeless: cells count
        final int height;
        final List<Need> cells;       // shaped: row-major w*h, null = empty cell
        final String outKey;          // full registry key of the result item
        final int perBatch;           // result count per craft (0 when unknown)
        int satisfiableCells;         // set at sort time: cells with an inventory source
        boolean blocked;

        Plan(String recipeId, boolean shaped, int width, int height,
             List<Need> cells, String outKey, int perBatch) {
            this.recipeId = recipeId;
            this.shaped = shaped;
            this.width = width;
            this.height = height;
            this.cells = cells;
            this.outKey = outKey;
            this.perBatch = perBatch;
        }

        int itemsNeeded() {
            int n = 0;
            for (Need c : cells) {
                if (c != null) {
                    n++;
                }
            }
            return n;
        }

        boolean fits(int gw, int gh) {
            return shaped ? (width <= gw && height <= gh) : (itemsNeeded() <= gw * gh);
        }

        String gridLabel() {
            return shaped ? (width + "x" + height) : ("shapeless-" + itemsNeeded());
        }
    }

    /** One batch step's outcome, filled in by {@link #runBatch} on the game thread. */
    private static final class Batch {
        int clicks;
        boolean tookResult;
        boolean allFilled;
        boolean gridResultEmpty;
        String kind = "fill";   // fill | shortage | error
        String error;
    }

    /**
     * Enumerate crafting recipes whose result matches {@code wantKey}. The 26.3 client has no
     * RecipeManager: {@code ClientLevel.recipeAccess()} is a ClientRecipeContainer holding
     * only property sets, and the synced crafting knowledge lives in the player's
     * ClientRecipeBook as {@link RecipeDisplayEntry} objects (pushed by
     * ClientboundRecipeBookAddPacket). Each entry carries a {@link RecipeDisplay} —
     * Shaped/ShapelessCraftingRecipeDisplay — with width/height and one {@link SlotDisplay}
     * per grid cell. SlotDisplays resolve to concrete stacks through
     * {@link SlotDisplayContext#fromLevel} (needed for tag ingredients such as oak_logs).
     * Runs on the game thread.
     */
    private static void collectPlans(String wantKey, List<Plan> out, List<Object> notes) {
        LocalPlayer player = player();
        ContextMap ctx;
        try {
            ctx = SlotDisplayContext.fromLevel(player.level());
        } catch (Throwable t) {
            ctx = ContextMap.EMPTY;
        }
        List<RecipeDisplayEntry> entries = new ArrayList<>();
        try {
            for (RecipeCollection coll : player.getRecipeBook().getCollections()) {
                entries.addAll(coll.getRecipes());
            }
        } catch (Throwable t) {
            notes.add("recipe book unavailable: " + t);
            return;
        }
        notes.add(entries.size() + " recipe display(s) known");
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (RecipeDisplayEntry entry : entries) {
            if (!seen.add(entry.id().index())) {
                continue;
            }
            RecipeDisplay d = entry.display();
            boolean shaped = d instanceof ShapedCraftingRecipeDisplay;
            if (!shaped && !(d instanceof ShapelessCraftingRecipeDisplay)) {
                continue;
            }
            String id = "display#" + entry.id().index();
            String outKey;
            int per;
            try {
                ItemStack res = d.result().resolveForFirstStack(ctx);
                if (res == null || res.isEmpty()) {
                    continue;
                }
                per = res.getCount();
                outKey = BuiltInRegistries.ITEM.getKey(res.getItem()).toString();
            } catch (Throwable t) {
                notes.add("skipped " + id + " (result display unresolved)");
                continue;
            }
            if (!keyMatches(outKey, wantKey)) {
                continue;
            }
            List<Need> cells = new ArrayList<>();
            int w;
            int h;
            if (shaped) {
                ShapedCraftingRecipeDisplay sd = (ShapedCraftingRecipeDisplay) d;
                w = sd.width();
                h = sd.height();
                for (SlotDisplay sl : sd.ingredients()) {
                    cells.add(needOfSlot(sl, ctx));
                }
            } else {
                ShapelessCraftingRecipeDisplay sd = (ShapelessCraftingRecipeDisplay) d;
                for (SlotDisplay sl : sd.ingredients()) {
                    cells.add(needOfSlot(sl, ctx));
                }
                w = cells.size();
                h = 1;
            }
            if (w <= 0 || h <= 0 || cells.isEmpty()) {
                notes.add("skipped " + id + " (no grid cells)");
                continue;
            }
            while (cells.size() < w * h) {
                cells.add(null);
            }
            out.add(new Plan(id, shaped, w, h, cells, outKey, per));
        }
        // Prefer plans whose every cell has a source in the inventory, then cheap ones.
        for (Plan p : out) {
            int avail = 0;
            for (Need cell : p.cells) {
                if (cell == null) {
                    continue;
                }
                if (findSourceIndex(p, cell) >= 0) {
                    avail++;
                }
            }
            p.satisfiableCells = avail;
        }
        out.sort((a, b) -> {
            int sa = a.satisfiableCells == a.itemsNeeded() ? 1 : 0;
            int sb = b.satisfiableCells == b.itemsNeeded() ? 1 : 0;
            if (sa != sb) {
                return sb - sa;
            }
            if (a.satisfiableCells != b.satisfiableCells) {
                return b.satisfiableCells - a.satisfiableCells;
            }
            if (a.perBatch != b.perBatch) {
                return b.perBatch - a.perBatch;
            }
            return Integer.compare(a.itemsNeeded(), b.itemsNeeded());
        });
    }

    /**
     * One grid-cell requirement from a SlotDisplay. {@code null} means "leave this cell
     * empty" (SlotDisplay.Empty). A display that resolves to nothing is NOT treated as
     * empty: it becomes a never-satisfiable need so the caller reports a shortage instead
     * of silently crafting the wrong shape.
     */
    private static Need needOfSlot(SlotDisplay d, ContextMap ctx) {
        if (d == null || d instanceof SlotDisplay.Empty) {
            return null;
        }
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        try {
            for (ItemStack st : d.resolveForStacks(ctx)) {
                if (st != null && !st.isEmpty()) {
                    keys.add(BuiltInRegistries.ITEM.getKey(st.getItem()).toString());
                }
            }
        } catch (Throwable t) {
            keys.clear();
        }
        if (!keys.isEmpty()) {
            return needOfKeys(keys);
        }
        final String desc = "unresolved:" + d.getClass().getSimpleName();
        return new Need() {
            @Override
            public boolean test(ItemStack stack) {
                return false;
            }

            @Override
            public String describe() {
                return desc;
            }
        };
    }


    /**
     * One sync-driven batch step on the game thread: return any dangling cursor item,
     * fill every missing grid cell with exactly one item (pick up whole stack, right-click
     * the cell, put the remainder back), and when the synced grid is complete, pull the
     * result out with QUICK_MOVE. Reads only synced slot contents — never assumes our last
     * clicks took effect.
     */
    private static void runBatch(Plan plan, Batch b) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = player();
        var menu = player.containerMenu;
        if (!(menu instanceof AbstractCraftingMenu acm)) {
            b.kind = "error";
            b.error = "open container is not a crafting menu";
            return;
        }
        List<Slot> slots = menu.slots;
        List<Slot> grid = acm.getInputGridSlots();
        Slot resultSlot = acm.getResultSlot();
        int resultIdx = slots.indexOf(resultSlot);
        if (resultIdx < 0 || grid.isEmpty()) {
            b.kind = "error";
            b.error = "crafting grid/result slots not found in " + menu.getClass().getSimpleName();
            return;
        }
        java.util.Set<Integer> gridIdx = new java.util.HashSet<>();
        for (Slot s : grid) {
            int i = slots.indexOf(s);
            if (i >= 0) {
                gridIdx.add(i);
            }
        }

        ItemStack cursor = menu.getCarried();
        if (!cursor.isEmpty()) {
            int into = findCursorHome(slots, gridIdx, cursor);
            if (into >= 0) {
                mc.gameMode.handleContainerInput(menu.containerId, into, 0, ContainerInput.PICKUP, player);
                b.clicks++;
            }
            b.error = null; // not fatal — next round retries
            return;
        }

        // Map plan cells onto grid slot menu indices.
        int gw = acm.getGridWidth();
        List<Integer> cellSlots = new ArrayList<>();
        List<Need> cellNeeds = new ArrayList<>();
        if (plan.shaped) {
            for (int r = 0; r < plan.height; r++) {
                for (int c = 0; c < plan.width; c++) {
                    Need need = plan.cells.get(r * plan.width + c);
                    int gi = r * gw + c;
                    if (need == null || gi >= grid.size()) {
                        continue;
                    }
                    Integer idx = slots.indexOf(grid.get(gi));
                    if (idx == null || idx < 0) {
                        continue;
                    }
                    cellSlots.add(idx);
                    cellNeeds.add(need);
                }
            }
        } else {
            int gi = 0;
            for (Need need : plan.cells) {
                if (gi >= grid.size()) {
                    break;
                }
                Integer idx = slots.indexOf(grid.get(gi++));
                if (idx == null || idx < 0) {
                    continue;
                }
                cellSlots.add(idx);
                cellNeeds.add(need);
            }
        }

        boolean shortNeed = false;
        String shortDesc = null;
        for (int i = 0; i < cellSlots.size(); i++) {
            int gs = cellSlots.get(i);
            Need need = cellNeeds.get(i);
            ItemStack cur = slots.get(gs).getItem();
            if (!cur.isEmpty() && need.test(cur)) {
                continue;
            }
            if (!cur.isEmpty()) {
                // wrong item in the cell — send it back to the inventory
                mc.gameMode.handleContainerInput(menu.containerId, gs, 0, ContainerInput.QUICK_MOVE, player);
                b.clicks++;
                continue;
            }
            int src = findSourceIndex(plan, need, slots, gridIdx, resultIdx);
            if (src < 0) {
                shortNeed = true;
                shortDesc = need.describe();
                break;
            }
            // one item into this cell, exactly: pick the stack, drop one, return the rest
            mc.gameMode.handleContainerInput(menu.containerId, src, 0, ContainerInput.PICKUP, player);
            mc.gameMode.handleContainerInput(menu.containerId, gs, 1, ContainerInput.PICKUP, player);
            mc.gameMode.handleContainerInput(menu.containerId, src, 0, ContainerInput.PICKUP, player);
            b.clicks += 3;
        }

        // Grid completeness is judged from synced contents only (the clicks just issued are
        // not visible yet — that is fine, the next round sees them).
        boolean allFilled = true;
        for (int i = 0; i < cellSlots.size(); i++) {
            ItemStack cur = slots.get(cellSlots.get(i)).getItem();
            if (cur.isEmpty() || !cellNeeds.get(i).test(cur)) {
                allFilled = false;
                break;
            }
        }
        b.allFilled = allFilled;
        ItemStack res = resultSlot.getItem();
        b.gridResultEmpty = res.isEmpty();

        if (shortNeed) {
            b.kind = "shortage";
            b.error = shortDesc + " not available for recipe " + plan.recipeId;
            return;
        }
        if (allFilled && b.gridResultEmpty && b.clicks == 0) {
            // synced grid is complete but the server sends no result: wrong recipe or
            // blocked by the server. The outer loop counts this and blocks the plan.
            b.kind = "fill";
            return;
        }
        if (allFilled && !b.gridResultEmpty) {
            mc.gameMode.handleContainerInput(menu.containerId, resultIdx, 0, ContainerInput.QUICK_MOVE, player);
            b.clicks++;
            b.tookResult = true;
        }
    }

    /** Source slot for a cell requirement: player-inventory slots outside grid/result. */
    private static int findSourceIndex(Plan plan, Need need, List<Slot> slots,
                                       java.util.Set<Integer> gridIdx, int resultIdx) {
        LocalPlayer player = Minecraft.getInstance().player;
        for (int i = 0; i < slots.size(); i++) {
            if (gridIdx.contains(i) || i == resultIdx) {
                continue;
            }
            Slot s = slots.get(i);
            if (!(s.container instanceof Inventory) || !s.hasItem()) {
                continue;
            }
            try {
                if (!s.mayPickup(player)) {
                    continue;
                }
            } catch (Throwable ignored) {
                // keep going with the match check
            }
            if (need.test(s.getItem())) {
                return i;
            }
        }
        return -1;
    }

    /** Sort-time helper: is there any inventory source for this cell right now? */
    private static int findSourceIndex(Plan plan, Need need) {
        LocalPlayer player = player();
        var menu = player.containerMenu;
        if (!(menu instanceof AbstractCraftingMenu acm)) {
            return -1;
        }
        List<Slot> slots = menu.slots;
        java.util.Set<Integer> gridIdx = new java.util.HashSet<>();
        for (Slot s : acm.getInputGridSlots()) {
            int i = slots.indexOf(s);
            if (i >= 0) {
                gridIdx.add(i);
            }
        }
        return findSourceIndex(plan, need, slots, gridIdx, slots.indexOf(acm.getResultSlot()));
    }

    /** Where a dangling cursor stack goes: same-kind slot first, then any empty slot. */
    private static int findCursorHome(List<Slot> slots, java.util.Set<Integer> gridIdx, ItemStack cursor) {
        for (int i = 0; i < slots.size(); i++) {
            if (gridIdx.contains(i)) {
                continue;
            }
            Slot s = slots.get(i);
            if (!(s.container instanceof Inventory) || !s.hasItem()) {
                continue;
            }
            ItemStack st = s.getItem();
            try {
                if (BuiltInRegistries.ITEM.getKey(st.getItem()).equals(
                        BuiltInRegistries.ITEM.getKey(cursor.getItem()))
                        && st.getCount() < s.getMaxStackSize()) {
                    return i;
                }
            } catch (Throwable ignored) {
                // fall through to the empty-slot scan
            }
        }
        for (int i = 0; i < slots.size(); i++) {
            if (gridIdx.contains(i)) {
                continue;
            }
            Slot s = slots.get(i);
            if (s.container instanceof Inventory && !s.hasItem()) {
                return i;
            }
        }
        return -1;
    }

    /** Return cursor + leftover grid items to the inventory. Runs on the game thread. */
    private static int returnCursorAndGrid() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = player();
        var menu = player.containerMenu;
        int issued = 0;
        java.util.Set<Integer> gridIdx = new java.util.HashSet<>();
        int resultIdx = -1;
        List<Slot> slots = menu.slots;
        if (menu instanceof AbstractCraftingMenu acm) {
            for (Slot s : acm.getInputGridSlots()) {
                int i = slots.indexOf(s);
                if (i >= 0) {
                    gridIdx.add(i);
                }
            }
            resultIdx = slots.indexOf(acm.getResultSlot());
        }
        if (!menu.getCarried().isEmpty()) {
            int into = findCursorHome(slots, gridIdx, menu.getCarried());
            if (into >= 0) {
                mc.gameMode.handleContainerInput(menu.containerId, into, 0, ContainerInput.PICKUP, player);
                issued++;
            }
        }
        for (Integer i : gridIdx) {
            if (slots.get(i).hasItem()) {
                mc.gameMode.handleContainerInput(menu.containerId, i, 0, ContainerInput.QUICK_MOVE, player);
                issued++;
            }
        }
        if (resultIdx >= 0 && slots.get(resultIdx).hasItem()) {
            mc.gameMode.handleContainerInput(menu.containerId, resultIdx, 0, ContainerInput.QUICK_MOVE, player);
            issued++;
        }
        return issued;
    }

    /** Registry-key -> count for every stack sitting in the player's own inventory. */
    private static Map<String, Object> countInventoryKeys() {
        LocalPlayer player = player();
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (Slot s : player.containerMenu.slots) {
            if (!(s.container instanceof Inventory)) {
                continue;
            }
            ItemStack st = s.getItem();
            if (st.isEmpty()) {
                continue;
            }
            try {
                String k = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
                Object prev = out.get(k);
                out.put(k, (prev instanceof Number n ? n.intValue() : 0) + st.getCount());
            } catch (Throwable ignored) {
                // unresolvable item; skip
            }
        }
        return out;
    }

    private static int countKey(Map<String, Object> counts, String key) {
        for (Map.Entry<String, Object> e : counts.entrySet()) {
            if (keyMatches(e.getKey(), key) && e.getValue() instanceof Number n) {
                return n.intValue();
            }
        }
        return 0;
    }

    private static boolean keyMatches(String fullKey, String want) {
        return fullKey.equals(want) || fullKey.endsWith(":" + want);
    }

    private static Plan firstUsable(List<Plan> plans) {
        for (Plan p : plans) {
            if (!p.blocked) {
                return p;
            }
        }
        return null;
    }


    // ------------------------------------------------------------------ chop_tree

    // Multi-tick tree felling. The op only registers a job and returns its id; the
    // Baritone onPostTick hook drives it, and state().chop reports progress.
    private static final int CHOP_SEARCH_RADIUS = 32;    // cube radius used to find a tree
    private static final int CHOP_MAX_LOGS = 256;        // one tree's log cap for the BFS
    private static final int CHOP_TARGET_TICKS = 400;    // 20 s on one block before setting it aside
    private static final long CHOP_SKIP_MS = 8_000L;     // how long a set-aside log stays skipped
    private static final long CHOP_TREE_STUCK_MS = 45_000L; // no log broken this long -> fallback / give up
    private static final long CHOP_TASK_MS = 900_000L;   // whole job hard cap
    private static final double CHOP_ADJACENT_SQ = 1.5 * 1.5; // "nose against the trunk", horizontal

    private static final java.util.concurrent.atomic.AtomicLong CHOP_IDS =
            new java.util.concurrent.atomic.AtomicLong(1);
    private static final java.util.concurrent.atomic.AtomicReference<ChopJob> CHOP =
            new java.util.concurrent.atomic.AtomicReference<>();

    private static Map<String, Object> chopSnapshot() {
        ChopJob job = CHOP.get();
        return job == null ? null : job.snapshot();
    }

    /**
     * Register a chop job and return at once: {"ok":true,"task_id":N}. Poll with
     * {@code state} (its {@code chop} object) until {@code active} is false.
     * {@code cancel:true} asks the running job to stop.
     */
    private static Map<String, Object> chopTreeOp(Map<String, Object> msg) {
        boolean cancel = msg.get("cancel") instanceof Boolean c && c;
        ChopJob running = CHOP.get();
        if (cancel) {
            if (running != null && running.isActive()) {
                running.cancelled = true;
                return Json.obj("type", "chop_tree", "ok", true, "task_id", running.id,
                        "cancelling", true);
            }
            return Json.obj("type", "chop_tree", "ok", true, "cancelling", false,
                    "note", "no chop task running");
        }
        if (running != null && running.isActive()) {
            return Json.obj("type", "chop_tree", "ok", false, "task_id", running.id,
                    "error", "a chop task is already running", "state", running.snapshot());
        }
        int count = msg.get("count") instanceof Number n
                ? Math.max(1, Math.min(16, n.intValue())) : 1;
        boolean replant = msg.get("replant") instanceof Boolean r && r;
        int[] seed = null;
        if (msg.get("pos") instanceof List<?> a && a.size() == 3) {
            seed = new int[]{(int) num(a.get(0)), (int) num(a.get(1)), (int) num(a.get(2))};
        }
        ChopJob job = new ChopJob(CHOP_IDS.getAndIncrement(), count, replant, seed);
        ChopJob prev = CHOP.getAndSet(job);
        if (prev != null && prev.isActive()) {
            CHOP.compareAndSet(job, prev);
            return Json.obj("type", "chop_tree", "ok", false, "task_id", prev.id,
                    "error", "a chop task is already running", "state", prev.snapshot());
        }
        return Json.obj("type", "chop_tree", "ok", true, "task_id", job.id,
                "trees", (long) count, "replant", replant,
                "note", "poll state -> .chop for progress", "state", job.snapshot());
    }

    /** True for blocks in the vanilla {@code minecraft:logs} tag (logs, wood, stems, hyphae). */
    private static boolean isLogState(BlockState state) {
        if (state == null || state.isAir()) {
            return false;
        }
        try {
            return state.getBlock().builtInRegistryHolder().is(BlockTags.LOGS);
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when two blocks touch (26-neighbourhood). */
    private static boolean touches(BlockPos a, BlockPos b) {
        int dx = Math.abs(a.getX() - b.getX());
        int dy = Math.abs(a.getY() - b.getY());
        int dz = Math.abs(a.getZ() - b.getZ());
        return Math.max(dx, Math.max(dy, dz)) == 1;
    }

    /** True for blocks in the vanilla {@code minecraft:leaves} tag. */
    private static boolean isLeafState(BlockState state) {
        if (state == null || state.isAir()) {
            return false;
        }
        try {
            return state.getBlock().builtInRegistryHolder().is(BlockTags.LEAVES);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * First block on the segment from the eye to a block's centre, or {@code null} when
     * the line is clear. The server never checks sight before accepting a break packet,
     * so this is what stops the bot from mining through walls / leaves.
     */
    private static BlockPos firstHit(Level world, Vec3 eye, BlockPos target, LocalPlayer player) {
        Vec3 to = Vec3.atCenterOf(target);
        BlockHitResult hit = world.clip(new ClipContext(eye, to,
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
        if (hit == null || hit.getType() != HitResult.Type.BLOCK) {
            return null;
        }
        return hit.getBlockPos();
    }

    /** What the bot is about to break: a tree log, or a leaf that hides a log / blocks the path. */
    private static final class BreakTarget {
        final BlockPos pos;
        final boolean leaf;

        BreakTarget(BlockPos pos, boolean leaf) {
            this.pos = pos;
            this.leaf = leaf;
        }
    }

    private static List<BlockPos> floodLogs(Level world, BlockPos seed, Set<Long> avoid) {
        List<BlockPos> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
        queue.add(seed);
        seen.add(seed.asLong());
        while (!queue.isEmpty() && out.size() < CHOP_MAX_LOGS) {
            BlockPos pos = queue.poll();
            if (avoid.contains(pos.asLong()) || !isLogState(world.getBlockState(pos))) {
                continue;
            }
            out.add(pos);
            for (Direction dir : Direction.values()) {
                BlockPos next = pos.relative(dir);
                if (seen.add(next.asLong())) {
                    queue.add(next);
                }
            }
        }
        return out;
    }

    /** Distance from the eye to a block's box; this is what the server's reach check measures. */
    private static double distToBlockSq(Vec3 eye, BlockPos pos) {
        double dx = Math.max(0.0, Math.max(pos.getX() - eye.x, eye.x - (pos.getX() + 1.0)));
        double dy = Math.max(0.0, Math.max(pos.getY() - eye.y, eye.y - (pos.getY() + 1.0)));
        double dz = Math.max(0.0, Math.max(pos.getZ() - eye.z, eye.z - (pos.getZ() + 1.0)));
        return dx * dx + dy * dy + dz * dz;
    }

    /** Horizontal distance from the player's feet to a block's centre column, squared. */
    private static double horizDistSq(LocalPlayer p, BlockPos pos) {
        double dx = p.getX() - (pos.getX() + 0.5);
        double dz = p.getZ() - (pos.getZ() + 0.5);
        return dx * dx + dz * dz;
    }

    private static int axeScore(ItemStack stack) {
        if (stack.isEmpty()) {
            return -1;
        }
        try {
            String path = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
            if (!path.endsWith("_axe")) {
                return -1;
            }
            if (path.startsWith("netherite")) {
                return 6;
            }
            if (path.startsWith("diamond")) {
                return 5;
            }
            if (path.startsWith("iron")) {
                return 4;
            }
            if (path.startsWith("stone")) {
                return 3;
            }
            if (path.startsWith("golden")) {
                return 2;
            }
            return 1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void chooseAxe(LocalPlayer player) {
        int slot = -1;
        int best = 0;
        for (int i = 0; i < 9; i++) {
            int score = axeScore(player.getInventory().getItem(i));
            if (score > best) {
                best = score;
                slot = i;
            }
        }
        if (slot >= 0) {
            player.getInventory().setSelectedSlot(slot);
        }
    }

    /**
     * One multi-tick chop job, driven from the client thread.
     *
     * <p>Collection: nearest log within {@link #CHOP_SEARCH_RADIUS}, then a 6-neighbour
     * BFS over the {@code minecraft:logs} tag (cap 256). Break order is nearest-to-eye
     * first: on the ground that eats the trunk bottom-up; standing on the tree it eats
     * the block underfoot first, dropping the bot one block at a time (no fall damage).
     *
     * <p>Breaking: one target at a time, and only with a clear line of sight from the eye
     * to the block (a {@link ClipContext} ray) from a cell that is actually next to the
     * trunk (horizontal distance {@code <= 1.5}); otherwise the job walks to an adjacent
     * cell first. Lowest log first, the way a player chops a trunk bottom-up. If the first
     * block the ray hits is a leaf of the log's own sheath, that leaf is cleared first;
     * any other blocker is left alone. Aim, pick the best axe in the hotbar, call
     * startDestroyBlock once, then continueDestroyBlock + swing each tick. 26.3's server
     * accumulates break progress in its own tick after a single accepted START
     * (ServerPlayerGameMode.incrementDestroyProgress), so START is what matters; ABORT is
     * sent only once the target is really gone or the job ends.
     *
     * <p>Movement: while walking, Baritone (GoalNear) owns position and facing. The tick
     * a log comes into interaction range, pathing is cancelled, then rotation and mining
     * are ours — the two never fight over the body.
     */
    static final class ChopJob {
        final long id;
        final int treesTarget;
        final boolean replant;
        final int[] seed;
        final long startedMs = System.currentTimeMillis();

        volatile boolean active = true;
        volatile boolean cancelled;
        volatile String phase = "starting";
        volatile String error;
        volatile String note;
        volatile int treesDone;
        volatile int logsTotal;
        volatile int treeChopped;
        volatile int logsChopped;
        volatile int remaining;
        volatile int[] target;
        volatile int[] treeOrigin;
        volatile boolean walking;
        volatile long endedMs;

        // Client-thread-only state.
        private final List<BlockPos> logs = new ArrayList<>();
        private final Set<Long> avoid = new HashSet<>();
        private final Map<Long, Long> blockedUntil = new HashMap<>();
        private BlockPos breaking;
        private boolean started;
        private int breakTicks;
        private boolean looseMode;
        private long lastSearchMs;
        private long lastWalkMs;
        private long lastProgressMs = startedMs;
        private long lastMoveMs = startedMs;
        private double lastX = Double.NaN;
        private double lastY;
        private double lastZ;
        private BlockPos walkObstacle;
        private int leavesCleared;
        private double firstLogHoriz = -1.0;
        private int[] firstLogPos;
        private int[] firstBreakFrom;

        ChopJob(long id, int treesTarget, boolean replant, int[] seed) {
            this.id = id;
            this.treesTarget = treesTarget;
            this.replant = replant;
            this.seed = seed;
        }

        boolean isActive() {
            return active;
        }

        Map<String, Object> snapshot() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("task_id", id);
            m.put("active", active);
            m.put("phase", phase);
            m.put("trees_target", (long) treesTarget);
            m.put("trees_done", (long) treesDone);
            m.put("tree_logs", (long) logsTotal);
            m.put("tree_chopped", (long) treeChopped);
            m.put("logs_chopped", (long) logsChopped);
            m.put("remaining", (long) remaining);
            m.put("leaves_cleared", (long) leavesCleared);
            m.put("adjacent_only", !looseMode);
            m.put("first_log_horiz", firstLogHoriz < 0.0 ? null : firstLogHoriz);
            m.put("first_log_pos", posJson(firstLogPos));
            m.put("first_break_from", posJson(firstBreakFrom));
            m.put("walking", walking);
            m.put("replant", replant);
            m.put("target", posJson(target));
            m.put("tree_origin", posJson(treeOrigin));
            long end = endedMs > 0 ? endedMs : System.currentTimeMillis();
            m.put("elapsed_ms", end - startedMs);
            m.put("error", error);
            m.put("note", note);
            return m;
        }

        /** Called from the onPostTick hook; exceptions are handled by the hook. */
        void tick(IBaritone bt) {
            if (!active) {
                return;
            }
            long now = System.currentTimeMillis();
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer p = mc.player;
            if (p == null || mc.gameMode == null || p.level() == null) {
                return;
            }
            if (p.getHealth() <= 0.0f) {
                return; // dead: the respawn handler owns the body until hp is back
            }
            if (cancelled) {
                finish(mc, bt, now, "cancelled", null);
                return;
            }
            if (now - startedMs > CHOP_TASK_MS) {
                finish(mc, bt, now, "failed", "task timeout");
                return;
            }
            Level world = p.level();

            // No tree in hand: find one.
            if (logs.isEmpty()) {
                if (treesDone >= treesTarget) {
                    finish(mc, bt, now, "done", null);
                    return;
                }
                if (now - lastSearchMs < 400) {
                    return; // let the last block updates settle before searching again
                }
                lastSearchMs = now;
                if (!findTree(world, p, now)) {
                    if (treesDone > 0) {
                        note = "no further tree within " + CHOP_SEARCH_RADIUS + " blocks";
                        finish(mc, bt, now, "done", null);
                    } else {
                        finish(mc, bt, now, "failed",
                                "no log within " + CHOP_SEARCH_RADIUS + " blocks");
                    }
                }
                return;
            }

            // Drop logs that are already gone (server finished the break, etc.).
            int gone = 0;
            for (int i = logs.size() - 1; i >= 0; i--) {
                if (!isLogState(world.getBlockState(logs.get(i)))) {
                    logs.remove(i);
                    gone++;
                }
            }
            if (gone > 0) {
                logsChopped += gone;
                treeChopped += gone;
                remaining = logs.size();
                lastProgressMs = now;
                debugSay("砍树 " + treeChopped + "/" + (treeChopped + remaining));
                if (breaking != null) {
                    BlockState bs = world.getBlockState(breaking);
                    if (bs.isAir() || (!isLogState(bs) && !isLeafState(bs))) {
                        breaking = null;
                        started = false;
                        breakTicks = 0;
                    }
                }
            }
            if (logs.isEmpty()) {
                walkObstacle = null;
                treeDone(mc, p, bt, now);
                return;
            }

            // A leaf already picked to unblock the walk is broken first, then walking
            // resumes on the next tick.
            if (walkObstacle != null) {
                if (!isLeafState(world.getBlockState(walkObstacle))) {
                    walkObstacle = null;
                } else {
                    if (walking) {
                        bt.getPathingBehavior().cancelEverything();
                        walking = false;
                    }
                    BlockPos bp = walkObstacle;
                    if (breaking == null || !breaking.equals(bp)) {
                        resetBreak(mc);
                        breaking = bp;
                    }
                    target = posOf(bp);
                    Direction face = faceFor(p, bp);
                    aimAt(p, bp);
                    if (!started) {
                        mc.gameMode.startDestroyBlock(bp, face);
                        started = true;
                    }
                    boolean leafGone = mc.gameMode.continueDestroyBlock(bp, face);
                    swing(p);
                    breakTicks++;
                    if (leafGone || breakTicks > 100) {
                        walkObstacle = null;
                        resetBreak(mc);
                        lastMoveMs = now;
                    }
                    return;
                }
            }

            // Only logs with a clear shot are broken; when a leaf hides an in-reach log,
            // the leaf is cleared first. Jumping lifts the eye about 1.1 and can close a
            // height-only gap, which is how the top log of a tall trunk gets taken.
            BreakTarget picked = chooseTarget(p, now, 0.0);
            if (picked == null) {
                BreakTarget lifted = chooseTarget(p, now, 1.1);
                if (lifted != null && !lifted.leaf && p.onGround()) {
                    p.jumpFromGround();
                    return;
                }
            }
            if (picked != null) {
                if (walking || bt.getPathingBehavior().isPathing()) {
                    bt.getPathingBehavior().cancelEverything();
                    walking = false;
                }
                BlockPos best = picked.pos;
                if (breaking == null || !breaking.equals(best)) {
                    resetBreak(mc);
                    breaking = best;
                }
                target = posOf(best);
                Direction face = faceFor(p, best);
                aimAt(p, best);
                if (!started) {
                    if (!picked.leaf && firstLogHoriz < 0.0) {
                        firstLogHoriz = Math.sqrt(horizDistSq(p, best));
                        firstLogPos = posOf(best);
                        firstBreakFrom = posOf(new BlockPos(Mth.floor(p.getX()),
                                Mth.floor(p.getY()), Mth.floor(p.getZ())));
                    }
                    mc.gameMode.startDestroyBlock(best, face);
                    started = true;
                }
                boolean destroyed = mc.gameMode.continueDestroyBlock(best, face);
                swing(p);
                breakTicks++;
                if (destroyed) {
                    lastProgressMs = now;
                    if (picked.leaf) {
                        leavesCleared++;
                        note = "cleared a leaf at " + fmt(best);
                    }
                } else if (breakTicks > CHOP_TARGET_TICKS) {
                    if (!picked.leaf) {
                        blockedUntil.put(best.asLong(), now + CHOP_SKIP_MS);
                    }
                    note = (picked.leaf ? "leaf " : "log ") + fmt(best) + " would not break in "
                            + (CHOP_TARGET_TICKS / 20) + " s; setting it aside for now";
                    resetBreak(mc);
                }
                return;
            }

            // Nothing visible in reach: walk to the cell next to the lowest remaining log.
            resetBreak(mc);
            BlockPos lowest = lowestLog(p);
            if (lowest == null) {
                treeDone(mc, p, bt, now);
                return;
            }
            double dx = p.getX() - lastX;
            double dy = p.getY() - lastY;
            double dz = p.getZ() - lastZ;
            if (Double.isNaN(lastX) || dx * dx + dy * dy + dz * dz > 0.09) {
                lastX = p.getX();
                lastY = p.getY();
                lastZ = p.getZ();
                lastMoveMs = now;
            } else if (walking && now - lastMoveMs > 4000 && now - lastWalkMs > 3000) {
                // Stuck while walking: foliage may be in the way. Pick one leaf that is
                // both visible and roughly between us and the tree, and clear it first.
                BlockPos leaf = leafInFront(p, lowest);
                if (leaf != null) {
                    walkObstacle = leaf;
                    lastMoveMs = now;
                    note = "clearing a leaf in the way at " + fmt(leaf);
                    return;
                }
            }
            if (!walking || !bt.getPathingBehavior().isPathing()) {
                if (now - lastWalkMs > 1200) {
                    // GoalGetToBlock = "stand in a cell touching this block", i.e. the
                    // ground cell beside the trunk, not merely somewhere in range.
                    bt.getCustomGoalProcess().setGoalAndPath(new GoalGetToBlock(lowest));
                    PATH_MODE.set("chop");
                    walking = true;
                    lastWalkMs = now;
                }
            }
            if (now - lastProgressMs > CHOP_TREE_STUCK_MS) {
                treeStuck(mc, bt, now);
            }
        }

        void failNow(String reason) {
            phase = "failed";
            error = reason;
            endedMs = System.currentTimeMillis();
            active = false;
        }

        /**
         * Lowest visible log the bot is allowed to hit. Normally that means standing in a
         * cell next to the trunk (horizontal distance {@code <= 1.5}); the loose fallback
         * (set when an adjacent cell cannot be reached) relaxes that to interaction range
         * but still demands line of sight. If the chosen log is hidden, the touching leaf
         * that hides it is returned instead, so it can be cleared first.
         */
        private BreakTarget chooseTarget(LocalPlayer p, long now, double eyeLift) {
            Level world = p.level();
            Vec3 eye = p.getEyePosition();
            if (eyeLift != 0.0) {
                eye = eye.add(0.0, eyeLift, 0.0);
            }
            double range = p.blockInteractionRange() + 0.9; // server pads by 1.0; keep a margin
            double r2 = range * range;
            List<BlockPos> candidates = new ArrayList<>();
            for (BlockPos bp : logs) {
                Long until = blockedUntil.get(bp.asLong());
                if (until != null && until > now) {
                    continue;
                }
                if (!looseMode && horizDistSq(p, bp) > CHOP_ADJACENT_SQ) {
                    continue;   // not standing beside the trunk yet: walk first
                }
                if (distToBlockSq(eye, bp) > r2) {
                    continue;
                }
                candidates.add(bp);
            }
            if (candidates.isEmpty()) {
                return null;
            }
            // Lowest first (a player chops the trunk bottom-up), then the closest one.
            candidates.sort(Comparator
                    .comparingInt((BlockPos bp) -> bp.getY())
                    .thenComparingDouble(bp -> horizDistSq(p, bp)));
            BlockPos leaf = null;
            double leafD = Double.MAX_VALUE;
            for (BlockPos bp : candidates) {
                BlockPos hit = firstHit(world, eye, bp, p);
                if (hit == null || hit.equals(bp)) {
                    return new BreakTarget(bp, false);
                }
                if (isLeafState(world.getBlockState(hit))) {
                    // Only the leaf sheath touching the log itself. Stripping the whole
                    // canopy (or a neighbour's canopy) would be a different job; walking
                    // closer is the answer for anything further out.
                    if (!touches(hit, bp)) {
                        continue;
                    }
                    double d = distToBlockSq(eye, hit);
                    if (d <= r2 && d < leafD) {
                        leafD = d;
                        leaf = hit;
                    }
                }
                // Any other blocker (wall, a log out of reach, ...) is left untouched —
                // mining through it would be the "digging through walls" cheat.
            }
            return leaf == null ? null : new BreakTarget(leaf, true);
        }

        /**
         * A visible leaf inside reach, roughly between the eye and the given block.
         * Used only when Baritone cannot make progress walking (foliage in the way).
         */
        private BlockPos leafInFront(LocalPlayer p, BlockPos toward) {
            Level world = p.level();
            Vec3 eye = p.getEyePosition();
            Vec3 dir = Vec3.atCenterOf(toward).subtract(eye);
            double len = dir.length();
            if (len < 0.1) {
                return null;
            }
            Vec3 unit = dir.scale(1.0 / len);
            double range = p.blockInteractionRange() + 0.9;
            double r2 = range * range;
            BlockPos best = null;
            double bestD = Double.MAX_VALUE;
            int bx = Mth.floor(eye.x);
            int by = Mth.floor(eye.y);
            int bz = Mth.floor(eye.z);
            for (int yy = -2; yy <= 2; yy++) {
                for (int zz = -3; zz <= 3; zz++) {
                    for (int xx = -3; xx <= 3; xx++) {
                        BlockPos bp = new BlockPos(bx + xx, by + yy, bz + zz);
                        if (!isLeafState(world.getBlockState(bp))) {
                            continue;
                        }
                        double d = distToBlockSq(eye, bp);
                        if (d > r2) {
                            continue;
                        }
                        Vec3 v = Vec3.atCenterOf(bp).subtract(eye);
                        double l = v.length();
                        if (l < 0.1 || v.scale(1.0 / l).dot(unit) < 0.4) {
                            continue;
                        }
                        if (firstHit(world, eye, bp, p) == null && d < bestD) {
                            bestD = d;
                            best = bp;
                        }
                    }
                }
            }
            return best;
        }

        /** Lowest remaining log; ties go to the one nearest the eye (bottom-up approach). */
        private BlockPos lowestLog(LocalPlayer p) {
            Vec3 eye = p.getEyePosition();
            BlockPos best = null;
            double bestD = Double.MAX_VALUE;
            for (BlockPos bp : logs) {
                double d = eye.distanceToSqr(Vec3.atCenterOf(bp));
                if (best == null || bp.getY() < best.getY()
                        || (bp.getY() == best.getY() && d < bestD)) {
                    best = bp;
                    bestD = d;
                }
            }
            return best;
        }

        /** Nearest log in the search cube, then flood its tree. */
        private boolean findTree(Level world, LocalPlayer p, long now) {
            BlockPos seedPos = null;
            if (seed != null) {
                BlockPos sp = new BlockPos(seed[0], seed[1], seed[2]);
                if (isLogState(world.getBlockState(sp)) && !avoid.contains(sp.asLong())) {
                    seedPos = sp;
                }
            }
            if (seedPos == null) {
                Vec3 eye = p.getEyePosition();
                double bestD = Double.MAX_VALUE;
                int px = Mth.floor(p.getX());
                int py = Mth.floor(p.getY());
                int pz = Mth.floor(p.getZ());
                int r = CHOP_SEARCH_RADIUS;
                for (int y = py - 16; y <= py + 24; y++) {
                    for (int z = pz - r; z <= pz + r; z++) {
                        for (int x = px - r; x <= px + r; x++) {
                            if (!isLogState(world.getBlockState(new BlockPos(x, y, z)))) {
                                continue;
                            }
                            if (avoid.contains(BlockPos.asLong(x, y, z))) {
                                continue;
                            }
                            double d = eye.distanceToSqr(x + 0.5, y + 0.5, z + 0.5);
                            if (d < bestD) {
                                bestD = d;
                                seedPos = new BlockPos(x, y, z);
                            }
                        }
                    }
                }
            }
            if (seedPos == null) {
                return false;
            }
            List<BlockPos> found = floodLogs(world, seedPos, avoid);
            if (found.isEmpty()) {
                return false;
            }
            logs.clear();
            logs.addAll(found);
            BlockPos lowest = logs.get(0);
            for (BlockPos bp : logs) {
                if (bp.getY() < lowest.getY()) {
                    lowest = bp;
                }
            }
            treeOrigin = posOf(lowest);
            logsTotal = logs.size();
            treeChopped = 0;
            remaining = logs.size();
            phase = "chopping";
            walking = false;
            breaking = null;
            started = false;
            breakTicks = 0;
            looseMode = false;
            walkObstacle = null;
            lastX = Double.NaN;
            lastMoveMs = now;
            lastProgressMs = now;
            target = null;
            note = "tree at " + fmt(lowest) + ": " + logsTotal + " logs";
            debugSay("开始砍树 → 树 " + fmt(lowest) + " " + logsTotal + " 个原木");
            chooseAxe(p);
            return true;
        }

        private void treeDone(Minecraft mc, LocalPlayer p, IBaritone bt, long now) {
            treesDone++;
            note = "tree " + treesDone + "/" + treesTarget + " down";
            debugSay("砍树完成 " + treesDone + "/" + treesTarget + " 棵");
            logs.clear();
            remaining = 0;
            logsTotal = 0;
            treeChopped = 0;
            walkObstacle = null;
            resetBreak(mc);
            if (walking) {
                bt.getPathingBehavior().cancelEverything();
                walking = false;
            }
            if (replant) {
                replant(mc, p);
            }
            if (treesDone >= treesTarget) {
                finish(mc, bt, now, "done", null);
            } else {
                phase = "searching";
                lastProgressMs = now;
                lastSearchMs = now - 1000;
            }
        }

        private void treeStuck(Minecraft mc, IBaritone bt, long now) {
            if (!looseMode) {
                // Could not reach a cell beside the trunk (water, lava, a build, terrain...).
                // The user allows the fallback in that case: chop from interaction range,
                // still only with a clear line of sight.
                looseMode = true;
                lastProgressMs = now;
                note = "cannot get next to the tree at " + fmt(treeOrigin)
                        + "; chopping from reach instead (line of sight still required)";
                return;
            }
            note = "gave up on the tree at " + fmt(treeOrigin) + " (" + logs.size() + " logs left)";
            for (BlockPos bp : logs) {
                avoid.add(bp.asLong());
            }
            logs.clear();
            remaining = 0;
            logsTotal = 0;
            treeChopped = 0;
            walkObstacle = null;
            resetBreak(mc);
            if (walking) {
                bt.getPathingBehavior().cancelEverything();
                walking = false;
            }
            phase = "searching";
            lastProgressMs = now;
            lastSearchMs = now - 1000;
        }

        private void finish(Minecraft mc, IBaritone bt, long now, String status, String err) {
            resetBreak(mc);
            walkObstacle = null;
            if (walking) {
                try {
                    bt.getPathingBehavior().cancelEverything();
                } catch (Throwable ignored) {
                    // ignore
                }
                walking = false;
            }
            PATH_MODE.set("none");
            target = null;
            phase = status;
            error = err;
            endedMs = now;
            active = false;
            if (err != null) {
                debugSay("砍树失败: " + err);
            } else if ("cancelled".equals(status)) {
                debugSay("砍树已取消");
            }
        }

        private void resetBreak(Minecraft mc) {
            try {
                if (mc.gameMode != null) {
                    mc.gameMode.stopDestroyBlock();
                }
            } catch (Throwable ignored) {
                // ignore
            }
            breaking = null;
            started = false;
            breakTicks = 0;
            target = null;
        }

        /** Plant a sapling on the stump if one is in the hotbar and the stump is in reach. */
        private void replant(Minecraft mc, LocalPlayer p) {
            if (treeOrigin == null) {
                return;
            }
            BlockPos stump = new BlockPos(treeOrigin[0], treeOrigin[1], treeOrigin[2]);
            if (!p.level().getBlockState(stump).isAir()) {
                return;
            }
            int slot = -1;
            for (int i = 0; i < 9; i++) {
                ItemStack stack = p.getInventory().getItem(i);
                if (!stack.isEmpty() && isSapling(stack)) {
                    slot = i;
                    break;
                }
            }
            if (slot < 0) {
                note = "no sapling in the hotbar; replant skipped";
                return;
            }
            BlockPos ground = stump.below();
            if (!p.isWithinBlockInteractionRange(ground, 1.0)) {
                note = "stump out of reach; replant skipped";
                return;
            }
            p.getInventory().setSelectedSlot(slot);
            aimAt(p, ground);
            Vec3 hit = Vec3.atCenterOf(ground).add(0.0, 0.5, 0.0);
            mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND,
                    new BlockHitResult(hit, Direction.UP, ground, false));
            note = "replanted a sapling at " + fmt(stump);
        }

        private static boolean isSapling(ItemStack stack) {
            try {
                return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_sapling");
            } catch (Throwable t) {
                return false;
            }
        }

        private static void aimAt(LocalPlayer p, BlockPos pos) {
            Vec3 eye = p.getEyePosition();
            double dx = pos.getX() + 0.5 - eye.x;
            double dy = pos.getY() + 0.5 - eye.y;
            double dz = pos.getZ() + 0.5 - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            p.setYRot((float) (Mth.atan2(-dx, dz) * (180.0 / Math.PI)));
            p.setXRot((float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI))));
        }

        private static Direction faceFor(LocalPlayer p, BlockPos pos) {
            Vec3 eye = p.getEyePosition();
            double dx = eye.x - (pos.getX() + 0.5);
            double dy = eye.y - (pos.getY() + 0.5);
            double dz = eye.z - (pos.getZ() + 0.5);
            double ax = Math.abs(dx);
            double ay = Math.abs(dy);
            double az = Math.abs(dz);
            if (ay >= ax && ay >= az) {
                return dy > 0.0 ? Direction.UP : Direction.DOWN;
            }
            if (ax >= az) {
                return dx > 0.0 ? Direction.EAST : Direction.WEST;
            }
            return dz > 0.0 ? Direction.SOUTH : Direction.NORTH;
        }

        private static void swing(LocalPlayer p) {
            try {
                p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
            } catch (Throwable ignored) {
                // cosmetic only
            }
        }

        private static int[] posOf(BlockPos pos) {
            return new int[]{pos.getX(), pos.getY(), pos.getZ()};
        }

        private static List<Object> posJson(int[] a) {
            return a == null ? null : Json.arr((double) a[0], (double) a[1], (double) a[2]);
        }

        private String fmt(BlockPos pos) {
            return pos == null ? "?" : "(" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")";
        }

        private String fmt(int[] a) {
            return a == null ? "?" : "(" + a[0] + "," + a[1] + "," + a[2] + ")";
        }
    }

    // ------------------------------------------------------------------ pathing ops

    private static void doGoto(Map<String, Object> msg) throws Exception {
        Goal goal = parseGoal(msg);
        onGame(() -> {
            IBaritone b = primary();
            b.getCustomGoalProcess().setGoalAndPath(goal);
            PATH_MODE.set("goto");
        });
    }

    private static void follow(Map<String, Object> msg) throws Exception {
        String uuid = msg.get("uuid") == null ? null : msg.get("uuid").toString();
        String name = msg.get("name") == null ? null : msg.get("name").toString();
        if (uuid == null && name == null) {
            throw new IllegalArgumentException("follow needs \"uuid\" or \"name\"");
        }
        if (msg.get("range") instanceof Number n && n.doubleValue() > 0) {
            BaritoneAPI.getSettings().followRadius.value =
                    (int) Math.max(1, Math.min(16, n.doubleValue()));
        }
        Predicate<Entity> pred = e -> {
            if (uuid != null) {
                return e.getUUID().toString().equalsIgnoreCase(uuid);
            }
            return e instanceof Player && e.getName().getString().equalsIgnoreCase(name);
        };
        onGame(() -> {
            IBaritone b = primary();
            b.getFollowProcess().follow(pred);
            PATH_MODE.set("follow");
        });
    }

    private static Map<String, Object> computePath(Map<String, Object> msg) throws Exception {
        Goal goal = parseGoal(msg);
        long timeoutMs = msg.get("timeout_ms") instanceof Number n
                ? Math.max(50, Math.min(10000, n.longValue())) : 1000L;
        onGame(() -> {
            IBaritone b = primary();
            ((PathingBehavior) b.getPathingBehavior())
                    .secretInternalSetGoalAndPath(new PathingCommand(goal,
                            PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH));
        });

        IPathingBehavior pb = primary().getPathingBehavior();
        Optional<IPath> best = Optional.empty();
        boolean done = false;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Object[] snap = new Object[2];
            onGame(() -> {
                Optional<? extends IPathFinder> inProgress = pb.getInProgress();
                snap[0] = inProgress.isPresent();
                if (inProgress.isPresent()) {
                    inProgress.flatMap(f -> f.bestPathSoFar()).ifPresent(p -> snap[1] = p);
                } else {
                    pb.getPath().ifPresent(p -> snap[1] = p);
                }
            });
            if (snap[1] != null) {
                best = Optional.of((IPath) snap[1]);
                done = !Boolean.TRUE.equals(snap[0]);
            }
            if (done && best.isPresent()) {
                break;
            }
            Thread.sleep(100);
        }
        onGame(() -> pb.cancelEverything());

        List<Object> steps = new ArrayList<>();
        double cost = 0;
        int nodes = 0;
        int length = 0;
        boolean partial;
        boolean unreachable;
        String reason;
        if (best.isPresent()) {
            IPath path = best.get();
            for (int i = 0; i < Math.min(MAX_PATH_STEPS, path.movements().size()); i++) {
                var m = path.movements().get(i);
                steps.add(Json.obj(
                        "from", Json.arr((double) m.getSrc().getX(), (double) m.getSrc().getY(), (double) m.getSrc().getZ()),
                        "to", Json.arr((double) m.getDest().getX(), (double) m.getDest().getY(), (double) m.getDest().getZ()),
                        "action", actionName(m.getSrc(), m.getDest()),
                        "cost", m.getCost()));
            }
            length = path.movements().size();
            cost = path.ticksRemainingFrom(0);
            nodes = path.getNumNodesConsidered();
            partial = !done;
            unreachable = false;
            reason = done ? "calculated" : "timed out with a partial path";
        } else {
            length = 0;
            cost = 0.0;
            nodes = 0;
            partial = true;
            unreachable = true;
            reason = "no path found (timed out)";
        }
        LAST_PARTIAL.set(partial);
        LAST_UNREACHABLE.set(unreachable);
        LAST_REASON.set(reason);

        LocalPlayer p = player();
        return Json.obj(
                "type", "path",
                "start", Json.arr((double) Math.floor(p.getX()), (double) Math.floor(p.getY()), (double) Math.floor(p.getZ())),
                "goal", goal.toString(),
                "length", length,
                "truncated", length > steps.size(),
                "cost", cost,
                "partial", partial,
                "unreachable", unreachable,
                "reason", reason,
                "nodes", nodes,
                "replans", (long) REPLANS.get(),
                "steps", steps);
    }

    private static String actionName(BlockPos from, BlockPos to) {
        int dy = to.getY() - from.getY();
        if (dy > 0) {
            return "jump";
        }
        if (dy < 0) {
            return "fall";
        }
        return "walk";
    }

    private static Goal parseGoal(Map<String, Object> msg) {
        int[] p = parsePos(msg, "pos");
        boolean exact = msg.get("exact") instanceof Boolean b && b;
        return exact ? new GoalBlock(p[0], p[1], p[2]) : new GoalXZ(p[0], p[2]);
    }

    // ------------------------------------------------------------------ chat / command

    private static void chat(String text) throws Exception {
        ChatSend.chat(player(), text);
    }

    private static void command(String text) throws Exception {
        String cmd = text.startsWith("/") ? text : "/" + text;
        ClientPacketListener connection = player().connection;
        ChatSend.command(connection, cmd);
    }

    // ------------------------------------------------------------------ debug broadcast

    /**
     * Which switch a chat line carries, or {@code null} for ordinary chatter.
     * Accepts 调试开 / 调试关 and !debug on / !debug off.
     */
    private static String debugSwitch(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        int gt = text.lastIndexOf("> ");
        if (text.startsWith("<") && gt > 0) {
            text = text.substring(gt + 2).trim(); // "<name> text" -> "text"
        }
        String low = text.toLowerCase(java.util.Locale.ROOT);
        if (text.equals("调试开") || low.equals("!debug on")) {
            return "on";
        }
        if (text.equals("调试关") || low.equals("!debug off")) {
            return "off";
        }
        return null;
    }

    /**
     * Apply one chat line. Setting a state (not toggling) makes this idempotent, so the
     * server echo of our own message cannot flip the switch back.
     */
    private static void debugFromChat(String text) {
        String want = debugSwitch(text);
        if (want == null) {
            return;
        }
        boolean on = "on".equals(want);
        boolean was = DEBUG.getAndSet(on);
        if (on && !was) {
            DBG_GOTO.set(null);
            DBG_USE.set(null);
            forceSay("[bot] 调试播报已开启");
        } else if (!on && was) {
            DBG_GOTO.set(null);
            DBG_USE.set(null);
            forceSay("[bot] 调试播报已关闭");
        }
    }

    /** One line that bypasses the switch (only the on/off confirmation uses this). */
    private static void forceSay(String text) {
        try {
            Minecraft.getInstance().execute(() -> sayNow(text, true));
        } catch (Throwable ignored) {
            // never break the caller
        }
    }

    /**
     * Queue one narration line. No-op (and no chat calls at all) while the switch is off;
     * always asynchronous, so no op ever waits for chat, and never throws.
     */
    private static void debugSay(String text) {
        if (!DEBUG.get()) {
            return;
        }
        try {
            String line = "[bot] " + text;
            Minecraft.getInstance().execute(() -> sayNow(line, false));
        } catch (Throwable ignored) {
            // a failed announcement must never affect the op
        }
    }

    /** Runs on the client thread: de-duplicate identical lines inside 1 s, then send. */
    private static void sayNow(String text, boolean force) {
        try {
            if (!force && !DEBUG.get()) {
                return;
            }
            long now = System.currentTimeMillis();
            // Server chat caps at 256 chars; keep a line short enough to stay one message.
            String line = text.length() > 200 ? text.substring(0, 199) + "…" : text;
            if (line.equals(DEBUG_LAST_TEXT.get()) && now - DEBUG_LAST_MS.get() < DEBUG_DEDUPE_MS) {
                return;
            }
            DEBUG_LAST_TEXT.set(line);
            DEBUG_LAST_MS.set(now);
            ChatSend.chat(player(), line);
        } catch (Throwable ignored) {
            // chat trouble must never break the op that caused the line
        }
    }

    /** The client's chat component list (newest first), or null when there is none yet. */
    private static List<?> chatMessages() throws Exception {
        Object chat = Minecraft.getInstance().gui.hud.getChat();
        if (chat == null) {
            return null;
        }
        java.lang.reflect.Field f = CHAT_ALL_MESSAGES;
        if (f == null || !f.getDeclaringClass().isInstance(chat)) {
            f = chat.getClass().getDeclaredField("allMessages");
            f.setAccessible(true);
            CHAT_ALL_MESSAGES = f;
        }
        Object v = f.get(chat);
        return v instanceof List<?> list ? list : null;
    }

    /**
     * Watch the client chat for the switch words. Same component the {@code chatlog} op
     * reads: it holds every line the client displayed, our own echoed chat included, so a
     * player typing in their chat box is seen without any packet-level work.
     */
    private static void pollDebugChat() {
        List<?> list;
        try {
            list = chatMessages();
        } catch (Throwable ignored) {
            return;
        }
        if (list == null || list.isEmpty()) {
            return;
        }
        int n = Math.min(DEBUG_CHAT_SCAN, list.size());
        List<String> batch = new ArrayList<>();
        for (int i = n - 1; i >= 0; i--) { // allMessages is newest-first
            long t;
            String text;
            try {
                Object m = list.get(i);
                Object time = m.getClass().getMethod("addedTime").invoke(m);
                Object content = m.getClass().getMethod("content").invoke(m);
                t = time instanceof Number nn ? nn.longValue() : 0L;
                text = content instanceof Component c ? c.getString() : String.valueOf(content);
            } catch (Throwable ignored) {
                continue;
            }
            if (debugChatSeen(t, text)) {
                continue;
            }
            if (DEBUG_PRIMED) {
                batch.add(text);
            }
        }
        // The first pass only records what is already on screen: a "调试开" from before
        // the restart must not switch the broadcast on by itself.
        DEBUG_PRIMED = true;
        for (String text : batch) {
            debugFromChat(text);
        }
    }

    /** True when this (tick, text) pair was already handled; records it otherwise. */
    private static boolean debugChatSeen(long t, String text) {
        String key = t + "|" + text;
        for (String seen : DEBUG_SEEN) {
            if (seen.equals(key)) {
                return true;
            }
        }
        DEBUG_SEEN.addLast(key);
        while (DEBUG_SEEN.size() > 24) {
            DEBUG_SEEN.removeFirst();
        }
        return false;
    }

    /** Remember the goto goal so the tick hook reports arrival once, never per block. */
    private static void announceGoto(Map<String, Object> msg) {
        if (!DEBUG.get()) {
            return;
        }
        try {
            int[] pos = parsePos(msg, "pos");
            boolean exact = msg.get("exact") instanceof Boolean b && b;
            DBG_GOTO.set(pos);
            DBG_GOTO_EXACT.set(exact);
            DBG_GOTO_AT.set(System.currentTimeMillis());
            DBG_GOTO_IDLE.set(0);
            debugSay("goto → " + fmtPos(pos) + " 出发" + (exact ? " 精确" : " xz"));
        } catch (Throwable ignored) {
            // narration only
        }
    }

    private static void pollDebugGoto() {
        int[] goal = DBG_GOTO.get();
        LocalPlayer p = Minecraft.getInstance().player;
        if (goal == null || p == null) {
            return;
        }
        boolean exact = DBG_GOTO_EXACT.get();
        long now = System.currentTimeMillis();
        // Give the "出发" line a moment to land first: a goal two blocks away is reached
        // on the next tick, and narration must not arrive backwards.
        if (now - DBG_GOTO_AT.get() < DEBUG_GOTO_ARRIVE_MS) {
            return;
        }
        double dx = p.getX() - (goal[0] + 0.5);
        double dz = p.getZ() - (goal[2] + 0.5);
        double dy = p.getY() - (double) goal[1];
        if (dx * dx + dz * dz <= 4.0 && (!exact || Math.abs(dy) <= 2.5)) {
            DBG_GOTO.set(null);
            debugSay("goto → " + fmtPos(goal) + " 到达");
            return;
        }
        if (now - DBG_GOTO_AT.get() < DEBUG_GOTO_SETTLE_MS) {
            return;
        }
        boolean pathing;
        try {
            pathing = primary().getPathingBehavior().isPathing();
        } catch (Throwable t) {
            return;
        }
        if (pathing) {
            DBG_GOTO_IDLE.set(0);
            return;
        }
        if (DBG_GOTO_IDLE.incrementAndGet() >= DEBUG_GOTO_IDLE_TICKS) {
            DBG_GOTO_IDLE.set(0);
            DBG_GOTO.set(null);
            debugSay("goto → " + fmtPos(goal) + " 停在中途 ("
                    + Mth.floor(p.getX()) + "," + Mth.floor(p.getY()) + "," + Mth.floor(p.getZ()) + ") 未到达");
        }
    }

    /** A right-click's effect (sleeping, a screen) only exists once the server answered. */
    private static void announceUse(Map<String, Object> msg) {
        if (!DEBUG.get()) {
            return;
        }
        try {
            int[] pos = parsePos(msg, "pos");
            DBG_USE.set(new Object[]{pos, System.currentTimeMillis() + DEBUG_USE_CONFIRM_MS});
        } catch (Throwable ignored) {
            // narration only
        }
    }

    private static void pollDebugUse() {
        Object[] pending = DBG_USE.get();
        if (pending == null) {
            return;
        }
        if (System.currentTimeMillis() < ((Number) pending[1]).longValue()) {
            return;
        }
        if (!DBG_USE.compareAndSet(pending, null)) {
            return;
        }
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) {
            return;
        }
        debugSay("右键 " + fmtPos((int[]) pending[0]) + " → sleeping=" + p.isSleeping());
    }

    private static void announceClick(Map<String, Object> msg) {
        if (!DEBUG.get()) {
            return;
        }
        try {
            Object kind = msg.get("click");
            debugSay("点击槽位 " + msg.get("slot")
                    + (kind == null ? "" : " (" + kind.toString().toLowerCase(java.util.Locale.ROOT) + ")"));
        } catch (Throwable ignored) {
            // narration only
        }
    }

    private static void announceFollow(Map<String, Object> msg) {
        if (!DEBUG.get()) {
            return;
        }
        try {
            Object who = msg.get("name") != null ? msg.get("name") : msg.get("uuid");
            debugSay("follow → " + who);
        } catch (Throwable ignored) {
            // narration only
        }
    }

    private static void announceCraft(Map<String, Object> res) {
        if (!DEBUG.get()) {
            return;
        }
        try {
            String item = String.valueOf(res.get("item"));
            long done = res.get("done") instanceof Number n ? n.longValue() : 0L;
            long want = res.get("want") instanceof Number n ? n.longValue() : 0L;
            String counts = craftCounts(res, item);
            Object err = res.get("error");
            if (err != null) {
                debugSay("合成 " + item + " ×" + done + "/" + want + " → 失败: " + err);
            } else if (counts != null) {
                debugSay("合成 " + item + " ×" + done + " → 数量 " + counts);
            } else {
                debugSay("合成 " + item + " ×" + done);
            }
        } catch (Throwable ignored) {
            // narration only
        }
    }

    /** "6→10" from the craft reply's delta map, or null when nothing moved. */
    private static String craftCounts(Map<String, Object> res, String item) {
        if (!(res.get("delta") instanceof Map<?, ?> delta)) {
            return null;
        }
        for (Map.Entry<?, ?> e : delta.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> range) || !(range.get("before") instanceof Number before)
                    || !(range.get("after") instanceof Number after)) {
                continue;
            }
            if (keyMatches(String.valueOf(e.getKey()), item)) {
                return before.longValue() + "→" + after.longValue();
            }
        }
        return null;
    }

    private static void announceChopStart(Map<String, Object> res) {
        if (!DEBUG.get()) {
            return;
        }
        try {
            Object err = res.get("error");
            if (res.get("cancelling") instanceof Boolean cancelling) {
                debugSay(cancelling ? "取消砍树" : "取消砍树 → 没有进行中的任务");
            } else if (err != null) {
                debugSay("开始砍树 → 失败: " + err);
            } else {
                Object trees = res.get("trees");
                debugSay("开始砍树 → 找树中" + (trees == null ? "" : " (目标 " + trees + " 棵)"));
            }
        } catch (Throwable ignored) {
            // narration only
        }
    }

    private static String fmtPos(int[] a) {
        return a == null ? "?" : "(" + a[0] + "," + a[1] + "," + a[2] + ")";
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Object> chatLog(int limit, long since) {
        // Read the client's chat component directly: Minecraft.gui.hud.getChat().allMessages
        // holds every line the client displayed — Baritone's logDirect output (its replies to
        // #commands are written straight into this component, they are NOT network packets),
        // server system chat and other players' messages alike.
        List<Object> out = new ArrayList<>();
        int total = 0;
        try {
            Object chat = Minecraft.getInstance().gui.hud.getChat();
            java.lang.reflect.Field f = chat.getClass().getDeclaredField("allMessages");
            f.setAccessible(true);
            Object v = f.get(chat);
            if (v instanceof List<?> list) {
                total = list.size();
                // allMessages is NEWEST-FIRST, so take the first `limit` entries and emit
                // them oldest-first.
                int n = Math.min(limit, total);
                List<Object> newestFirst = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    Object m = list.get(i);
                    try {
                        Object content = m.getClass().getMethod("content").invoke(m);
                        String text = content instanceof Component c ? c.getString() : String.valueOf(content);
                        Object src = null;
                        Object time = null;
                        try {
                            src = m.getClass().getMethod("source").invoke(m);
                        } catch (Throwable ignored) {
                            // older/other message shape
                        }
                        try {
                            time = m.getClass().getMethod("addedTime").invoke(m);
                        } catch (Throwable ignored) {
                            // older/other message shape
                        }
                        long t = time instanceof Number nn ? nn.longValue() : 0L;
                        if (t <= since) {
                            continue;
                        }
                        newestFirst.add(Json.obj("t", t, "src", src == null ? "?" : String.valueOf(src), "text", text));
                    } catch (Throwable t) {
                        LAST_ERR.set("msg: " + t);
                    }
                }
                for (int i = newestFirst.size() - 1; i >= 0; i--) {
                    out.add(newestFirst.get(i));
                }
            }
        } catch (Throwable t) {
            LAST_ERR.set("chatlog: " + t);
        }
        return Json.obj("type", "chatlog", "count", (long) out.size(), "total", (long) total,
                "messages", out, "tick_events", TICK_EVENTS.get(), "last_err", LAST_ERR.get());
    }

    private static Map<String, Object> withId(Map<String, Object> m, Object id) {
        m.put("id", id);
        return m;
    }

    private static Map<String, Object> ackLine(Object id, String op) {
        return Json.obj("type", "ack", "id", id, "op", op, "bot", 0L);
    }

    private static String errorLine(Object id, String error) {
        return Json.write(Json.obj("type", "error", "id", id, "error", error));
    }

    private static String requireText(Map<String, Object> msg, String what) {
        Object v = msg.get("text");
        if (v == null || v.toString().isEmpty()) {
            throw new IllegalArgumentException(what);
        }
        return v.toString();
    }

    private static int[] parsePos(Map<String, Object> msg, String key) {
        Object v = msg.get(key);
        if (!(v instanceof List<?> a) || a.size() != 3) {
            throw new IllegalArgumentException(key + " needs [x, y, z]");
        }
        return new int[]{(int) num(a.get(0)), (int) num(a.get(1)), (int) num(a.get(2))};
    }

    private static int[] parsePosOrPlayerFeet(Map<String, Object> msg) {
        Object v = msg.get("center");
        if (v == null) {
            v = msg.get("pos");
        }
        if (v instanceof List<?> a && a.size() == 3) {
            return new int[]{(int) num(a.get(0)), (int) num(a.get(1)), (int) num(a.get(2))};
        }
        LocalPlayer p = player();
        return new int[]{(int) Math.floor(p.getX()), (int) Math.floor(p.getY()), (int) Math.floor(p.getZ())};
    }

    private static double num(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        throw new IllegalArgumentException("expected a number, got " + v);
    }

    private static String blockName(Block block) {
        try {
            return block.getName().getString();
        } catch (Throwable t) {
            return block.getDescriptionId();
        }
    }

    private static String itemName(ItemStack stack) {
        try {
            return stack.getHoverName().getString();
        } catch (Throwable t) {
            try {
                Method m = stack.getItem().getClass().getMethod("getName");
                return ((Component) m.invoke(stack.getItem())).getString();
            } catch (Throwable t2) {
                return "";
            }
        }
    }

    private static double healthOf(Entity e) {
        if (e instanceof LivingEntity living) {
            try {
                Method m = living.getClass().getMethod("getHealth");
                return ((Number) m.invoke(living)).doubleValue();
            } catch (Throwable t) {
                return -1.0;
            }
        }
        return -1.0;
    }

    private static boolean boolField(Object o, String field, String sub) {
        try {
            // getField() returns a Field object — read the value, then the sub-field's value.
            Object fieldVal = o.getClass().getField(field).get(o);
            Object subVal = fieldVal.getClass().getField(sub).get(fieldVal);
            return subVal instanceof Boolean b && b;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int chunksInView(Level world) {
        try {
            Object source = world.getChunkSource();
            Method m = source.getClass().getMethod("getChunksInView");
            List<?> list = (List<?>) m.invoke(source);
            return list.size();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Method findNoArg(Class<?> type, String... names) {
        for (String name : names) {
            for (Method m : type.getMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0) {
                    return m;
                }
            }
        }
        return null;
    }
}
