package forge.gamemodes.net.server;

import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAddLog;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.gamemodes.match.HostedMatch;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.match.YieldUpdate;
import forge.gamemodes.match.input.InputSynchronized;
import forge.gamemodes.net.server.HostingServer.AfkTimeout;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.CompatibleObjectDecoder;
import forge.gamemodes.net.CompatibleObjectEncoder;
import forge.gamemodes.net.EventPhase;
import forge.gamemodes.net.NetworkLogConfig;
import forge.gamemodes.net.draft.BoosterDraftHost;
import forge.util.IHasForgeLog;
import forge.gamemodes.net.event.*;
import forge.gui.GuiBase;
import forge.gui.interfaces.IDraftEventHandler;
import forge.gui.interfaces.IGuiGame;
import forge.gui.util.SOptionPane;
import forge.interfaces.IGameController;
import forge.interfaces.ILobbyListener;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.PlayerControllerHuman;
import forge.util.BuildInfo;
import forge.util.IterableUtil;
import forge.util.LogSafe;
import forge.util.Localizer;
import forge.localinstance.properties.ForgeNetPreferences;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.serialization.ClassResolvers;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;

import org.jupnp.UpnpService;
import org.jupnp.UpnpServiceImpl;
import org.jupnp.model.meta.Device;
import org.jupnp.registry.Registry;
import org.jupnp.support.igd.PortMappingListener;
import org.jupnp.support.model.PortMapping;
import org.jupnp.util.SpecificationViolationReporter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

public final class FServerManager implements IHasForgeLog, HostingServer.Server {

    static final int HEARTBEAT_TIMEOUT_SECONDS = Integer.getInteger("forge.net.heartbeatTimeout", 45);

    private static final int OUTBOUND_BUFFER_LOW_WATER = 64 * 1024;
    private static final int OUTBOUND_BUFFER_HIGH_WATER = 1024 * 1024;
    private static final int DEFAULT_RECONNECT_TIMEOUT_SECONDS = 300;

    /** Seconds a dropped player's seat is held; 0 holds it with no time limit. Read each time, so it can be set late. */
    private static int reconnectTimeoutSeconds() {
        return Integer.getInteger("forge.net.reconnectTimeout", DEFAULT_RECONNECT_TIMEOUT_SECONDS);
    }

    private static FServerManager instance = null;
    private final Map<Channel, RemoteClient> clients = new ConcurrentHashMap<>();
    private final Map<String, RemoteClient> disconnectedClients = new ConcurrentHashMap<>();
    /** Each seated player's hidden seat code (commander-agents 0.20.8), by name. Never shown or logged. */
    private final Map<String, String> seatCodes = new ConcurrentHashMap<>();
    /** The connection waiting for each held seat while the host is asked (commander-agents 0.20.9), by name. */
    private final Map<String, PendingLetIn> pendingLetIn = new ConcurrentHashMap<>();
    private static final java.security.SecureRandom SEAT_CODE_RANDOM = new java.security.SecureRandom();
    /**
     * Told the name and request number of a player refused a held seat for want of the right code, so the host can let
     * that exact request back in (commander-agents 0.22.7, Codex review: an approval by name could admit a newer
     * connection that arrived before the old prompt closed).
     */
    public static volatile java.util.function.BiConsumer<String, Long> onSeatHeld;
    private static final java.util.concurrent.atomic.AtomicLong LET_IN_REQUESTS = new java.util.concurrent.atomic.AtomicLong();
    /**
     * A held seat: the client and the hold's own number, in one entry (commander-agents 0.22.11, Codex review; one entry
     * since 0.22.12, so a login reads both at once). An approval is tied to the entry it was asked about, and whoever
     * removes that entry owns the claim; a later hold is a new entry. Forever is set by /skiptimeout, and is read and set
     * only inside a compute on this seat's entry (commander-agents 0.22.15, Codex review), so the timer can never hand a
     * seat to AI once the host chose to wait for ever.
     */
    private record Hold(RemoteClient client, long id, java.util.concurrent.atomic.AtomicBoolean forever) {
        Hold(final RemoteClient client, final long id) {
            this(client, id, new java.util.concurrent.atomic.AtomicBoolean());
        }
    }
    private final Map<String, Hold> holds = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong HOLDS = new java.util.concurrent.atomic.AtomicLong();
    /** For tests only: runs on the network thread just before a Let back in claims its seat. */
    public static volatile Runnable beforeLetInClaim;
    /** For tests only: runs on the network thread just before a dropped player's reconnect timer is registered. */
    public static volatile Runnable beforeReconnectTimer;
    /** The longest review flag a player may send (commander-agents 0.22.7). */
    private static final int FLAG_MAX_LENGTH = 4000;

    /** A new random seat code: 16 bytes as hex. */
    private static String newSeatCode() {
        final byte[] b = new byte[16];
        SEAT_CODE_RANDOM.nextBytes(b);
        return java.util.HexFormat.of().formatHex(b);
    }

    /**
     * True when a login's code may take the held seat: no code was kept for the seat (seated before 0.20.8), or the
     * codes are equal, compared in constant time.
     */
    public static boolean codeMatches(final String expected, final String given) {
        if (expected == null) {
            return true;
        }
        return given != null && java.security.MessageDigest.isEqual(
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8), given.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * This table's build stamp (commander-agents 0.24.0): a login from any other build, or with none, is turned away,
     * because the app's Forge patches change what goes over the network. Null or empty checks nothing, as Forge alone.
     */
    public static volatile String hostBuild;
    /**
     * How a build refusal reads (commander-agents 0.24.0): START, the host's build, FRIEND, the friend's build named
     * (or NO_BUILD), END. "The host is on build H; you are on build C. Join with that same build."
     */
    public static final String BUILD_REFUSAL_START = "The host is on build ";
    public static final String BUILD_REFUSAL_FRIEND = "; you are on ";
    public static final String BUILD_REFUSAL_END = ". Join with that same build.";
    /** A login build named in words: "build C", or this when the login sent none. */
    public static final String NO_BUILD = "no build";

    /** The build stamp in a login's version text, after the marker; null when there is none (commander-agents 0.24.0). */
    public static String buildIn(final String versionText) {
        if (versionText == null) {
            return null;
        }
        final int at = versionText.indexOf(forge.gamemodes.net.client.GameClientHandler.BUILD_MARKER);
        if (at < 0) {
            return null;
        }
        final String build = versionText.substring(at + forge.gamemodes.net.client.GameClientHandler.BUILD_MARKER.length()).trim();
        return build.isEmpty() ? null : build;
    }

    /** The Forge version in a login's version text, without the build stamp (commander-agents 0.24.0). */
    static String forgeVersionIn(final String versionText) {
        if (versionText == null) {
            return null;
        }
        final int at = versionText.indexOf(forge.gamemodes.net.client.GameClientHandler.BUILD_MARKER);
        return at < 0 ? versionText : versionText.substring(0, at);
    }

    /** A login's build in words: "build C", or "no build" when it sent none (commander-agents 0.24.0). */
    static String buildNamed(final String loginBuild) {
        return loginBuild == null || loginBuild.isEmpty() ? NO_BUILD : "build " + loginBuild;
    }

    /**
     * What a computer on another build is told before it is turned away, naming both builds (commander-agents
     * 0.24.0). The login's build is given already made safe for display.
     */
    public static String buildRefusal(final String hostBuild, final String loginBuild) {
        return BUILD_REFUSAL_START + hostBuild + BUILD_REFUSAL_FRIEND + buildNamed(loginBuild) + BUILD_REFUSAL_END;
    }

    /** The lobby line the host sees when a computer on another build is turned away (commander-agents 0.24.0). */
    public static String turnedAwayLine(final String username, final String loginBuild, final String hostBuild) {
        return username + " was turned away: " + buildNamed(loginBuild) + "; this table is on build " + hostBuild + ".";
    }

    /** A pending request for a held seat: the connection that asked, kept open while the host decides. */
    private record PendingLetIn(long id, Channel channel, RemoteClient client, LoginEvent login, Hold hold) { }

    /** Told the name and request number of a request that went away before the host answered, so its prompt closes. */
    public static volatile java.util.function.BiConsumer<String, Long> onSeatRequestGone;

    /**
     * Forgets the request waiting for this name's seat, refuses its connection and closes its prompt
     * (commander-agents 0.22.7, Codex review): once the seat is taken back with its code, or given up, an old request
     * must not be able to take it.
     */
    private void dropPending(final String username) {
        final PendingLetIn stale = username == null ? null : pendingLetIn.remove(username);
        if (stale == null) {
            return;
        }
        if (stale.channel() != null) {
            stale.channel().eventLoop().execute(() -> refuse(stale));
        }
        final java.util.function.BiConsumer<String, Long> gone = onSeatRequestGone;
        if (gone != null) {
            gone.accept(username, stale.id());
        }
    }

    /**
     * Gives a held seat back on the given connection (commander-agents 0.20.9, moved here from the login): the game
     * goes on with this connection in place of the dropped one. With renewCode, a new seat code is sent first.
     */
    private void reclaimSeat(final Channel channel, final String username, final RemoteClient disconnected,
                             final boolean renewCode) {
        // Cancel timeout timer
        final Timer timer = reconnectTimers.remove(username);
        if (timer != null) {
            timer.cancel();
        }

        // Remove the temporary client entry for the new channel
        clients.remove(channel);

        // Swap channel on the original RemoteClient
        disconnected.swapChannel(channel);

        // Re-register under the new channel
        clients.put(channel, disconnected);
        netLog.info("[Reconnect] Channel swapped for {} (slot {})", username, disconnected.getIndex());

        if (renewCode) {
            // Let back in from another computer: the old computer's code no longer takes the seat. Sent
            // before the game, so a reconnect straight after still has the right code.
            issueSeatCode(username, disconnected);
        }
        if (!isMatchActive() || disconnected.getGui() == null) {
            // The match ended while this reclaim was on its way (commander-agents 0.20.10, Codex review: a draw's
            // clean up): there is no game to resend, so the client is told so first, then given its lobby seat.
            broadcastTo(new forge.gamemodes.net.client.FGameClient.NoMatchEvent(), disconnected);
            broadcastTo(new LobbyUpdateEvent(localLobby.getData()), disconnected);
            netLog.info("[Reconnect] {} came back as the match ended; sent to the lobby", username);
            return;
        }
        // The seat, to this client only (commander-agents 0.20.9, Codex review): a computer taking the seat fresh
        // knows it is seated only from a lobby update; one reconnecting with the game on screen ignores it.
        broadcastTo(new LobbyUpdateEvent(localLobby.getData()), disconnected);
        // Resume and resync
        resumeAndResync(disconnected);

        // Draft-side resync: re-send the current pack and clear grace state.
        // The draft host broadcasts its own reconnect message, so suppress
        // the generic one below to avoid double-firing.
        final boolean draftInProgress = localLobby != null
                && localLobby.getCurrentEvent() != null
                && localLobby.getCurrentEvent().getPhase() == EventPhase.DRAFTING;
        if (draftInProgress) {
            final int seat = localLobby.findSeatForLobbySlot(disconnected.getIndex());
            final BoosterDraftHost host = localLobby.getDraftHost();
            if (seat >= 0 && host != null) {
                host.onSeatReconnected(seat);
            }
        } else {
            broadcast(new MessageEvent(String.format("%s has reconnected.", username)));
        }
        netLog.info("[Reconnect] Player reconnected: {}", username);
    }

    /**
     * The host lets back in the computer waiting for the named player's held seat (commander-agents 0.20.9): that very
     * connection takes the seat and gets a new code. Nothing happens when it has gone or the seat is no longer held.
     */
    public void letBackIn(final String username, final long requestId) {
        final PendingLetIn pending = username == null ? null : pendingLetIn.get(username);
        // Only the request the host was shown (0.22.7): a newer one under the same name waits for its own answer.
        if (pending == null || pending.id() != requestId || !pendingLetIn.remove(username, pending)) {
            netLog.info("[Reconnect] A let back in for {} no longer matches a waiting request", username);
            return;
        }
        pending.channel().eventLoop().execute(() -> {
            final Runnable hook = beforeLetInClaim;
            if (hook != null) {
                hook.run();
            }
            final Hold hold = pending.hold();
            final RemoteClient held = hold == null ? null : hold.client();
            // The very hold the host was asked about (0.22.11): a seat taken back and held again is a new entry.
            if (!pending.channel().isActive() || hold == null || !holds.remove(username, hold)) {
                netLog.info("[Reconnect] {} can no longer be let back in", username);
                refuse(pending);
                return;
            }
            disconnectedClients.remove(username, held);
            netLog.info("[Reconnect] Host let {} back in", username);
            if (isMatchActive()) {
                reclaimSeat(pending.channel(), username, held, true);
            } else {
                // The game ended while the host was asked (commander-agents 0.20.10): their own lobby seat.
                clients.put(pending.channel(), pending.client());
                returnToLobbySeat(pending.client(), username, held, pending.login());
            }
        });
    }

    /** The host said not now: the waiting computer is told, and its connection closes. */
    public void notNow(final String username, final long requestId) {
        final PendingLetIn pending = username == null ? null : pendingLetIn.get(username);
        if (pending != null && pending.id() == requestId && pendingLetIn.remove(username, pending)) {
            pending.channel().eventLoop().execute(() -> refuse(pending));
        }
    }

    /**
     * A player whose seat was held through a game that has since ended takes that same lobby seat again
     * (commander-agents 0.20.10, Codex review: 0.20.9 opened the seat for the next login with the name, code or not,
     * and the first open seat could be another row). Falls back to any open seat if the host changed that one.
     */
    private void returnToLobbySeat(final RemoteClient client, final String username, final RemoteClient held,
                                   final LoginEvent event) {
        final Timer stale = reconnectTimers.remove(username);
        if (stale != null) {
            stale.cancel();
        }
        final LobbySlot slot = localLobby.getSlot(held.getIndex());
        final int index = slot != null && slot.getType() == LobbySlotType.REMOTE && username.equalsIgnoreCase(slot.getName())
                ? held.getIndex()
                : localLobby.connectPlayer(username, event.getAvatarIndex(), event.getSleeveIndex());
        if (index < 0) {
            refuse(new PendingLetIn(-1, null, client, event, null));
            return;
        }
        netLog.info("[Reconnect] {} held a seat from a game that has ended; back in lobby seat {}", username, index);
        admitToLobby(client, username, index, event);
    }

    /** The end of every lobby login: the seat, a new seat code, the notices, and the lobby to everyone. */
    private void admitToLobby(final RemoteClient client, final String username, final int index, final LoginEvent event) {
        client.setIndex(index);
        client.setLibgdx(event.isLibgdx());
        if (index > 0) {
            issueSeatCode(username, client);
            broadcast(new MessageEvent(String.format("%s joined the lobby.", username)));
            broadcastTo(new MessageEvent(formatAfkTimeoutMessage()),
                    Collections.singleton(client));
        }
        // Warn if client version differs from host
        // The Forge version only: the build stamp after it was checked at login (commander-agents 0.24.0).
        final String clientVersion = forgeVersionIn(event.getVersion());
        final String hostVersion = BuildInfo.getVersionString();
        if (clientVersion == null) {
            broadcast(MessageEvent.warning(String.format(
                "Warning: Could not determine %s's Forge version. "
                + "Please use the same version as the host to avoid network compatibility issues.",
                username)));
        } else if (!clientVersion.equals(hostVersion)) {
            broadcast(MessageEvent.warning(String.format(
                "Warning: %s is using Forge version %s (host: %s). "
                + "Please use the same version as the host to avoid network compatibility issues.",
                username, clientVersion, hostVersion)));
        }
        // Passed on without its seat code (commander-agents 0.20.8): the code is for the host only.
        broadcast(new LoginEvent(event.getUsername(), event.getAvatarIndex(), event.getSleeveIndex(),
                event.getVersion(), event.isLibgdx()));
        if (!isMatchActive()) {
            // Tells a player who dropped during a game that it has ended (commander-agents 0.20.3).
            broadcastTo(new forge.gamemodes.net.client.FGameClient.NoMatchEvent(),
                    Collections.singleton(client));
        }
        updateLobbyState();
    }

    private void refuse(final PendingLetIn pending) {
        broadcastTo(new forge.gamemodes.net.client.FGameClient.SeatHeldEvent(false), pending.client());
        if (pending.channel() != null) {
            pending.channel().close();
        }
    }

    /** Gives the client a new code for its seat and sends it to that client only. */
    private void issueSeatCode(final String username, final RemoteClient client) {
        final String code = newSeatCode();
        seatCodes.put(username, code);
        // Its own event type, never a chat line: events are printed in logs, and this one prints without the code.
        broadcastTo(new forge.gamemodes.net.client.FGameClient.SeatCodeEvent(code), Collections.singleton(client));
    }
    private final Map<String, Timer> reconnectTimers = new ConcurrentHashMap<>();

    // Abuse limits. Read per call rather than into constants so a test can vary
    // them: Integer.getInteger in a static initialiser fixes the value at
    // class-load, and surefire shares one JVM across the suite.
    //
    // Every accepted channel allocates a RemoteClient and a decoder before the
    // peer has proved anything, so the connection caps sit far above the 8 seats
    // a pod can hold — enough that reconnect churn or a stray probe cannot lock
    // anyone out.
    private static int maxConnections() {
        return Integer.getInteger("forge.net.maxConnections", 64);
    }
    private static int maxConnectionsPerHost() {
        return Integer.getInteger("forge.net.maxConnectionsPerHost", 16);
    }
    /** A peer that has not logged in by now is not here to play. */
    private static int loginDeadlineSeconds() {
        return Integer.getInteger("forge.net.loginDeadlineSeconds", 60);
    }
    /** Names are echoed into chat and logs; bound them at intake. */
    private static int maxNameLength() {
        return Integer.getInteger("forge.net.maxNameLength", 64);
    }

    private static String hostOf(final SocketAddress address) {
        if (address instanceof InetSocketAddress inet) {
            final InetAddress host = inet.getAddress();
            return host == null ? inet.getHostString() : host.getHostAddress();
        }
        return String.valueOf(address);
    }

    /** Whether this channel is allowed to become a client at all. */
    private boolean admitConnection(final ChannelHandlerContext ctx) {
        if (clients.size() >= maxConnections()) {
            netLog.warn("Refusing connection from {}: server at {} connections",
                    ctx.channel().remoteAddress(), clients.size());
            return false;
        }
        final String host = hostOf(ctx.channel().remoteAddress());
        final long fromSameHost = clients.values().stream()
                .filter(c -> host.equals(hostOf(c.getRemoteAddress())))
                .count();
        if (fromSameHost >= maxConnectionsPerHost()) {
            netLog.warn("Refusing connection from {}: {} already open from that host",
                    ctx.channel().remoteAddress(), fromSameHost);
            return false;
        }
        return true;
    }

    /**
     * Close a channel that connects and then says nothing. Without this a peer
     * can sit in the accepted-but-unregistered state indefinitely, holding a
     * connection slot and a decoder for free.
     */
    private void scheduleLoginDeadline(final ChannelHandlerContext ctx) {
        final int deadline = loginDeadlineSeconds();
        afkExecutor.schedule(() -> {
            final RemoteClient client = clients.get(ctx.channel());
            if (client != null && !client.hasValidSlot()) {
                netLog.warn("Closing {}: no login within {}s",
                        ctx.channel().remoteAddress(), deadline);
                ctx.close();
            }
        }, deadline, TimeUnit.SECONDS);
    }

    // Created by startServer: an offline game reaches getInstance() but never needs the selectors
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private UpnpService upnpService = null;
    private ServerGameLobby localLobby;
    private ILobbyListener lobbyListener;
    private IDraftEventHandler draftHandler;
    private int port;
    private static final Localizer localizer = Localizer.getInstance();
    private final Thread shutdownHook = new Thread(() -> {
        if (HostingServer.isHosting()) {
            stopServer(false);
        }
    });

    // Network byte tracking for monitoring actual bandwidth usage
    private final forge.gamemodes.net.NetworkByteTracker byteTracker =
            FModel.getNetPreferences().getPrefBoolean(forge.localinstance.properties.ForgeNetPreferences.FNetPref.NET_BANDWIDTH_LOGGING) ? new forge.gamemodes.net.NetworkByteTracker() : null;

    private FServerManager() {
    }


    RemoteClient getClient(final Channel ch) {
        return clients.get(ch);
    }

    /** O(n) scan — pod size is capped at 8, so the map keyed by Channel stays the source of truth. */
    public RemoteClient getClientBySlotIndex(int slotIndex) {
        for (RemoteClient client : clients.values()) {
            if (client.getIndex() == slotIndex) {
                return client;
            }
        }
        return null;
    }

    /**
     * Send an event to the given slot. If the slot is a remote client, sends
     * the NetEvent over the wire; otherwise dispatches it to the local lobby
     * listener (the host's own path) via {@link #dispatchToLocalListener}.
     */
    public void sendToSlot(int slotIndex, NetEvent remoteEvent) {
        RemoteClient client = getClientBySlotIndex(slotIndex);
        if (client != null) {
            client.send(remoteEvent);
        } else {
            dispatchToLocalListener(remoteEvent);
        }
    }

    IGameController getController(final int index) {
        return localLobby.getController(index);
    }

    /**
     * Get the singleton instance of {@link FServerManager}.
     *
     * @return the singleton FServerManager.
     */
    public static FServerManager getInstance() {
        if (instance == null) {
            instance = new FServerManager();
        }
        return instance;
    }

    /**
     * Get the network byte tracker for monitoring actual bandwidth usage.
     *
     * @return the NetworkByteTracker instance
     */
    public forge.gamemodes.net.NetworkByteTracker getByteTracker() {
        return byteTracker;
    }

    public void startServer(final int port) {
        this.port = port;
        String UPnPOption = FModel.getNetPreferences().getPref(ForgeNetPreferences.FNetPref.UPnP);
        boolean startUPnP;
        if (UPnPOption.equalsIgnoreCase("ASK")) {
            startUPnP = callUPnPDialog();
        } else {
            startUPnP = UPnPOption.equalsIgnoreCase("ALWAYS");
        }
        netLog.info("Starting Multiplayer Server");
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        try {
            final ServerBootstrap b = new ServerBootstrap()
                    .group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_REUSEADDR, true)  // Allow quick port reuse after server shutdown
                    .handler(new LoggingHandler(LogLevel.INFO))
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        public void initChannel(final SocketChannel ch) throws Exception {
                            ch.config().setWriteBufferWaterMark(
                                    new WriteBufferWaterMark(OUTBOUND_BUFFER_LOW_WATER, OUTBOUND_BUFFER_HIGH_WATER));
                            final ChannelPipeline p = ch.pipeline();
                            p.addLast(
                                    new CompatibleObjectEncoder(byteTracker),
                                    new CompatibleObjectDecoder(9766 * 1024, ClassResolvers.cacheDisabled(null)),
                                    new IdleStateHandler(HEARTBEAT_TIMEOUT_SECONDS, 0, 0, TimeUnit.SECONDS),
                                    new MessageHandler(),
                                    new SaturationLoggingHandler(),
                                    new RegisterClientHandler(),
                                    new DeregisterClientHandler(),
                                    new GameServerHandler());
                        }
                    });

            // Bind and start to accept incoming connections.
            final ChannelFuture ch = b.bind(port).sync().channel().closeFuture();
            new Thread(() -> {
                try {
                    ch.sync();
                } catch (final InterruptedException e) {
                    netLog.error(e, "Server channel error");
                } finally {
                    stopServer();
                }
            }).start();
            if (startUPnP) {
                mapNatPort();
            }
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            HostingServer.set(this);
        } catch (final InterruptedException e) {
            netLog.error(e, "Server start interrupted");
        }
    }

    private boolean callUPnPDialog() {
        switch (SOptionPane.showOptionDialog(localizer.getMessageorUseDefault("lblUPnPQuestion", String.format("Attempt to open port %d automatically?", port), port),
                localizer.getMessageorUseDefault("lblUPnPTitle", "UPnP option"),
                null,
                List.of(localizer.getMessageorUseDefault("lblJustOnce", "Just Once"),
                        localizer.getMessageorUseDefault("lblNotNow", "Not Now"),
                        localizer.getMessageorUseDefault("lblAlways", "Always"),
                        localizer.getMessageorUseDefault("lblNever", "Never")), 0)) {
            case 2:
                FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.UPnP, "ALWAYS");
                FModel.getNetPreferences().save();
            case 0:
                //case 2 falls in here
                return true;
            case 3:
                FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.UPnP, "NEVER");
                FModel.getNetPreferences().save();
            default:
                //case 1 defaults to here
                return false;
        }
    }

    public void stopServer() {
        stopServer(true);
    }
    private synchronized void stopServer(final boolean removeShutdownHook) {
        // The shutdown hook and the channel-close thread both stop the server; only the first does the work
        if (!HostingServer.isHosting()) {
            return;
        }
        // Cancel all reconnect timers
        for (final Timer timer : reconnectTimers.values()) {
            timer.cancel();
        }
        reconnectTimers.clear();
        seatCodes.clear();
        pendingLetIn.clear();
        holds.clear();
        disconnectedClients.clear();
        clients.clear();
        afkSlots.clear();

        try {
            if (bossGroup != null) {
                bossGroup.shutdownGracefully().sync();
                workerGroup.shutdownGracefully().sync();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (upnpService != null) {
            try {
                upnpService.shutdown();
            } catch (Exception | AssertionError e) {
                // The JDK wraps a failed multicast leave in AssertionError, which jupnp doesn't catch
                netLog.debug("UPnP shutdown incomplete: {}", e.toString());
            }
            upnpService = null;
        }
        if (removeShutdownHook) {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        }
        HostingServer.set(null);
        NetworkLogConfig.deactivateNetworkLogging();
    }

    public int getTotalSendErrors() {
        int total = 0;
        for (final RemoteClient client : clients.values()) {
            total += client.getSendErrorCount();
        }
        for (final RemoteClient client : disconnectedClients.values()) {
            total += client.getSendErrorCount();
        }
        return total;
    }

    public void broadcast(final NetEvent event) {
        dispatchToLocalListener(event);
        broadcastTo(event, clients.values());
    }

    /**
     * Dispatch a broadcast event to the host's local listener — the host does
     * not receive its own broadcasts over the network, so we mirror them here.
     */
    private void dispatchToLocalListener(final NetEvent event) {
        if (event instanceof MessageEvent e) {
            if (lobbyListener != null) {
                lobbyListener.message(e.getSource(), e.getMessage(), e.getType());
            }
        } else if (draftHandler != null) {
            draftHandler.dispatch(event);
        }
    }

    public String formatAfkTimeoutMessage() {
        final int minutes = FModel.getNetPreferences().getPrefInt(ForgeNetPreferences.FNetPref.NET_AFK_TIMEOUT);
        if (minutes <= 0) {
            return Localizer.getInstance().getMessage("lblAfkTimeoutDisabled");
        }
        return Localizer.getInstance().getMessage("lblAfkTimeoutChat", minutes + ":00");
    }

    // Warnings must be one-shot — never use scheduleAtFixedRate here
    private static final ScheduledExecutorService afkExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "AFK-Timeout");
                t.setDaemon(true);
                return t;
            });

    private static final long AFK_REPEAT_TIMEOUT_MS = 10_000L;
    private static final long AFK_WARNING_LEAD_MS = 30_000L;
    private static final int HOST_SLOT = -1;

    private final Set<Integer> afkSlots = Collections.newSetFromMap(new ConcurrentHashMap<>());

    /**
     * {@code cancelAll()} is safe here only because this is armed exclusively from
     * {@code InputPassPriority}: the sole replies that can be pending on the channel
     * are sub-prompts like {@code getAbilityToPlay}, which treat null as pass.
     * Extending to other server-side waits (assignCombatDamage, getChoices, order,
     * ...) is blocked on those methods not being null-safe.
     */
    @Override
    public AfkTimeout armAfkTimeout(final PlayerControllerHuman controller, final InputSynchronized input) {
        if (!HostingServer.isHosting() || localLobby == null) {
            return AfkTimeout.NOOP;
        }
        final HostedMatch hostedMatch = localLobby.getHostedMatch();
        if (hostedMatch == null || controller.getGame() != hostedMatch.getGame()) {
            // Input belongs to a side-game the host started while waiting (e.g. local vs AI)
            return AfkTimeout.NOOP;
        }
        final int fullMinutes = FModel.getNetPreferences().getPrefInt(ForgeNetPreferences.FNetPref.NET_AFK_TIMEOUT);
        if (fullMinutes <= 0) {
            return AfkTimeout.NOOP;
        }
        final String displayName = controller.getPlayer().getName();
        final RemoteClient remoteClient = controller.getGui() instanceof RemoteClientGuiGame remoteGui
                ? remoteGui.getClient()
                : null;
        final int slot = remoteClient != null ? remoteClient.getIndex() : HOST_SLOT;
        final boolean alreadyAfk = afkSlots.contains(slot);
        final long timeoutMs = alreadyAfk ? AFK_REPEAT_TIMEOUT_MS : fullMinutes * 60_000L;
        final long warningDelayMs = alreadyAfk ? -1 : timeoutMs - AFK_WARNING_LEAD_MS;
        final AtomicBoolean settled = new AtomicBoolean(false);

        final ScheduledFuture<?> warningFuture = warningDelayMs > 0
                ? afkExecutor.schedule(() -> {
                    if (settled.get()) { return; }
                    broadcast(new MessageEvent(Localizer.getInstance().getMessage(
                            "lblAfkWarning", displayName, fullMinutes + ":00")));
                }, warningDelayMs, TimeUnit.MILLISECONDS)
                : null;

        final ScheduledFuture<?> timeoutFuture = afkExecutor.schedule(() -> {
            if (!settled.compareAndSet(false, true)) { return; }
            // Only first fire announces — subsequent shortened repeats pass silently
            final boolean firstTimeAfk = afkSlots.add(slot);
            if (firstTimeAfk) {
                broadcast(new MessageEvent(Localizer.getInstance().getMessage(
                        "lblAfkAutoPass", displayName, fullMinutes + ":00")));
            }
            if (remoteClient != null) {
                remoteClient.getReplyPool().cancelAll();
            }
            input.stop();
        }, timeoutMs, TimeUnit.MILLISECONDS);

        return () -> {
            if (!settled.compareAndSet(false, true)) { return; }
            afkSlots.remove(slot);
            if (warningFuture != null) { warningFuture.cancel(false); }
            timeoutFuture.cancel(false);
        };
    }

    public void broadcastExcept(final NetEvent event, final RemoteClient notTo) {
        broadcastExcept(event, Collections.singleton(notTo));
    }

    public void broadcastExcept(final NetEvent event, final Collection<RemoteClient> notTo) {
        Predicate<RemoteClient> filter = Predicate.not(notTo::contains);
        broadcastTo(event, IterableUtil.filter(clients.values(), filter));
    }

    private void broadcastTo(final NetEvent event, final Iterable<RemoteClient> to) {
        for (final RemoteClient client : to) {
            broadcastTo(event, client);
        }
    }

    private void broadcastTo(final NetEvent event, final RemoteClient to) {
        event.updateForClient(to);
        to.send(event);
    }

    public void setLobby(final ServerGameLobby lobby) {
        this.localLobby = lobby;
    }

    public void unsetReady() {
        if (this.localLobby != null && this.localLobby.getSlot(0) != null) {
            this.localLobby.getSlot(0).setIsReady(false);
            updateLobbyState();
        }
    }

    public boolean isMatchActive() {
        return this.localLobby != null && this.localLobby.isMatchActive();
    }

    public void setLobbyListener(final ILobbyListener listener) {
        this.lobbyListener = listener;
    }

    public void setDraftHandler(final IDraftEventHandler handler) {
        this.draftHandler = handler;
    }

    /**
     * Push lobby state to every client that has completed login. Deliberately
     * not a plain broadcast: {@code GameLobbyData} carries each slot's
     * {@link forge.deck.Deck}, so an unauthenticated peer would receive every
     * decklist in the lobby. A joining client gets its first update from the
     * login path, once {@code connectPlayer} has given it a slot.
     */
    public void updateLobbyState() {
        localLobby.getData().setMaximumCommanderBracket(
                FModel.getPreferences().getPrefInt(FPref.DECKGEN_MAXIMUM_COMMANDER_BRACKET));
        final LobbyUpdateEvent event = new LobbyUpdateEvent(localLobby.getData());
        broadcastTo(event, IterableUtil.filter(clients.values(), RemoteClient::hasValidSlot));
    }

    public void updateSlot(final int index, final UpdateLobbyPlayerEvent event) {
        localLobby.applyToSlot(index, event);

        if (event.getReady() != null) {
            broadcastReadyState(localLobby.getSlot(index).getName(), event.getReady());
        }
    }

    private void broadcastReadyState(String playerName, boolean isReady) {
        int readyCount = 0;
        int totalPlayers = 0;
        for (int i = 0; i < localLobby.getNumberOfSlots(); i++) {
            LobbySlot slot = localLobby.getSlot(i);
            if (slot.getType() == LobbySlotType.LOCAL || slot.getType() == LobbySlotType.REMOTE) {
                totalPlayers++;
                if (slot.isReady()) {
                    readyCount++;
                }
            }
        }
        if (isReady) {
            broadcast(new MessageEvent(String.format("%s is ready (%d/%d players ready)",
                playerName, readyCount, totalPlayers)));
        } else {
            broadcast(new MessageEvent(String.format("%s is not ready (%d/%d players ready)",
                playerName, readyCount, totalPlayers)));
        }
    }

    public IGuiGame getGui(final int index) {
        final LobbySlot slot = localLobby.getSlot(index);
        final LobbySlotType type = slot.getType();
        if (type == LobbySlotType.LOCAL) {
            final IGuiGame gui = GuiBase.getInterface().getNewGuiGame();
            gui.setNetGame();
            return gui;
        } else if (type == LobbySlotType.REMOTE) {
            final RemoteClient client = findClientByIndex(index);
            if (client != null) {
                RemoteClientGuiGame gui = client.getGui();
                if (gui == null) {
                    return new RemoteClientGuiGame(client);
                }
                return gui;
            }
        }
        return null;
    }

    /**
     * Look up a connected client by lobby slot index. Public for test harnesses
     * that have a slot index but not a RemoteClient; production code typically
     * receives the client via channel callbacks or reconnect-map lookups.
     */
    public RemoteClient findClientByIndex(final int index) {
        for (final RemoteClient client : clients.values()) {
            if (client.getIndex() == index) {
                return client;
            }
        }
        return null;
    }

    /** The client holding a removed slot loses it. The slots above move down, and their clients move with them. */
    public void slotRemoved(final int index) {
        for (final RemoteClient client : clients.values()) {
            if (client.getIndex() == index) {
                client.setIndex(RemoteClient.UNASSIGNED_SLOT);
            } else if (client.getIndex() > index) {
                client.setIndex(client.getIndex() - 1);
            }
        }
    }

    public void clearPlayerGuis() {
        for (final RemoteClient client : clients.values()) {
            client.setGui(null);
        }
        for (final RemoteClient client : disconnectedClients.values()) {
            client.setGui(null);
        }
    }

    // inspired by:
    //  https://stackoverflow.com/a/34873630
    //  https://stackoverflow.com/a/901943
    private static String getRoutableAddress(boolean preferIpv4, boolean preferIPv6) throws SocketException, UnknownHostException {
        try (DatagramSocket socket = new DatagramSocket()) {
            // Connect to a well-known external address (Google's public DNS server)
            socket.connect(InetAddress.getByName("8.8.8.8"), 12345); // Use a valid port instead of 0
            InetAddress localAddress = socket.getLocalAddress();

            // Check if the local address belongs to a valid network interface
            NetworkInterface networkInterface = NetworkInterface.getByInetAddress(localAddress);
            if (networkInterface != null && networkInterface.isUp()) {
                Enumeration<InetAddress> addresses = networkInterface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && preferIpv4) {
                        return addr.getHostAddress();
                    }
                    if (addr instanceof Inet6Address && preferIPv6) {
                        return addr.getHostAddress();
                    }
                }
            }
        }
        return "localhost";
    }

    public static String getLocalAddress() {
        try {
            return getRoutableAddress(true, false);
        } catch (final Exception e) {
            netLog.error(e, "Failed to get local address");
            return "localhost";
        }
    }

    /**
     * Returns all usable IPv4 addresses from all network interfaces.
     * Each entry maps a friendly display name to its IPv4 address.
     * Results are ordered: routable address first, then others alphabetically.
     */
    public static LinkedHashMap<String, String> getAllLocalAddresses() {
        final LinkedHashMap<String, String> result = new LinkedHashMap<>();
        final String routableAddress = getLocalAddress();

        try {
            final Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            final TreeMap<String, String> sorted = new TreeMap<>();

            while (interfaces.hasMoreElements()) {
                final NetworkInterface iface = interfaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                final Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    final InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        final String ip = addr.getHostAddress();
                        final String name = getFriendlyInterfaceName(iface.getName(), iface.getDisplayName(), ip);
                        if (ip.equals(routableAddress)) {
                            result.put(name, ip);
                        } else {
                            sorted.put(name, ip);
                        }
                    }
                }
            }
            result.putAll(sorted);
        } catch (final SocketException e) {
            netLog.error(e, "Failed to enumerate network interfaces");
        }

        if (result.isEmpty()) {
            result.put("Default", routableAddress);
        }
        return result;
    }

    private static String getFriendlyInterfaceName(final String ifName, final String displayName, final String ip) {
        final String lower = ifName.toLowerCase();
        final String lowerDisplay = displayName.toLowerCase();

        if (lower.startsWith("ham") || lowerDisplay.contains("hamachi")) {
            return "Hamachi";
        }
        if (lower.startsWith("zt") || lowerDisplay.contains("zerotier")) {
            return "ZeroTier";
        }
        if (isTailscaleAddress(ip)) {
            return "Tailscale";
        }
        if (lower.startsWith("wg")) {
            return "WireGuard";
        }
        if ((lower.startsWith("tun") && !lower.startsWith("utun")) || lower.startsWith("tap")) {
            return "VPN (" + ifName + ")";
        }
        if (lower.startsWith("utun")) {
            return "VPN Tunnel";
        }
        if (lower.startsWith("feth")) {
            return "Virtual Network";
        }
        if (lower.startsWith("en")) {
            if (lowerDisplay.contains("wi-fi") || lowerDisplay.contains("wifi") || lowerDisplay.contains("airport")) {
                return "Wi-Fi";
            }
            if (lowerDisplay.contains("thunderbolt") || lowerDisplay.contains("ethernet")) {
                return "Ethernet";
            }
            return "LAN (" + ifName + ")";
        }
        if (lower.startsWith("eth") || lower.startsWith("ens") || lower.startsWith("enp")) {
            return "Ethernet";
        }
        if (lower.startsWith("wl")) {
            return "Wi-Fi";
        }
        if (lowerDisplay.contains("radmin")) {
            return "Radmin VPN";
        }
        return displayName;
    }

    private static boolean isTailscaleAddress(final String ip) {
        try {
            final String[] parts = ip.split("\\.");
            if (parts.length == 4) {
                final int first = Integer.parseInt(parts[0]);
                final int second = Integer.parseInt(parts[1]);
                return first == 100 && second >= 64 && second <= 127;
            }
        } catch (final NumberFormatException ignored) { }
        return false;
    }

    public static String getExternalAddress() {
        BufferedReader in = null;
        try {
            URL whatismyip = new URL("https://checkip.amazonaws.com");
            in = new BufferedReader(new InputStreamReader(
                    whatismyip.openStream()));
            return in.readLine();
        } catch (IOException e) {
            netLog.error(e, "Failed to get external address");
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException e) {
                    netLog.error(e, "Failed to close address reader");
                }
            }
        }
        return null;
    }

    private void mapNatPort() {
        try {
            final String localAddress = getLocalAddress();
            final PortMapping portMapping = new PortMapping(port, localAddress, PortMapping.Protocol.TCP, "Forge");
            // Shutdown existing UPnP service if already running
            if (upnpService != null) {
                upnpService.shutdown();
            }

            // Gateways routinely break the UPnP spec in ways jupnp tolerates; don't log each one
            SpecificationViolationReporter.disableReporting();

            // Create a new UPnP service instance
            upnpService = new UpnpServiceImpl(GuiBase.getInterface().getUpnpPlatformService());
            upnpService.startup();

            final ForgePortMappingListener listener = new ForgePortMappingListener(portMapping);
            upnpService.getRegistry().addListener(listener);
            // Trigger device discovery
            upnpService.getControlPoint().search();

            // If no IGD responds within 5 seconds, report failure
            new Timer("upnp-timeout", true).schedule(new TimerTask() {
                @Override
                public void run() {
                    if (!listener.isCompleted()) {
                        listener.setCompleted();
                        netLog.warn("UPnP: no gateway confirmed a mapping for port {} within 5 seconds", port);
                        onUPnPResult(false);
                    }
                }
            }, 5000);
        } catch (LinkageError | Exception e) {
            // UPnP port mapping is optional (it makes the host reachable from the
            // internet; LAN/direct hosting works without it). jupnp is unavailable
            // on iOS/MobiVM (provided scope, no platform UPnP service), so the
            // PortMapping/UpnpService classes fail to load - NoClassDefFoundError
            // is a LinkageError and degrades gracefully instead of killing hosting,
            // while fatal Errors (OutOfMemoryError etc.) still propagate.
            netLog.error(e, "UPnP mapping unavailable");
        }
    }

    private void onUPnPResult(boolean success) {
        String msg = success
            ? localizer.getMessage("lblUPnPSuccess", String.valueOf(port))
            : localizer.getMessage("lblUPnPFailed", String.valueOf(port));
        if (lobbyListener != null) {
            broadcast(success ? new MessageEvent(msg) : MessageEvent.warning(msg));
        }
    }

    /**
     * Extends jupnp's PortMappingListener to report mapping success or failure.
     * The superclass runs port mapping actions synchronously inside deviceAdded(),
     * so by the time super.deviceAdded() returns, the result is known.
     */
    private class ForgePortMappingListener extends PortMappingListener {
        private volatile boolean completed = false;

        ForgePortMappingListener(PortMapping portMapping) {
            super(portMapping);
        }

        @Override
        public synchronized void deviceAdded(Registry registry, Device device) {
            super.deviceAdded(registry, device);
            if (!completed && !activePortMappings.isEmpty()) {
                completed = true;
                onUPnPResult(true);
            }
        }

        @Override
        protected void handleFailureMessage(String message) {
            super.handleFailureMessage(message);
            if (!completed) {
                completed = true;
                onUPnPResult(false);
            }
        }

        boolean isCompleted() { return completed; }
        void setCompleted() { completed = true; }
    }

    // --- Reconnection helper methods ---

    public boolean handleCommand(final String messageText) {
        if (messageText == null || !messageText.startsWith("/")) { return false; }
        final String trimmed = messageText.trim();
        final String lower = trimmed.toLowerCase();
        if (lower.equals("/skipreconnect") || lower.startsWith("/skipreconnect ")) {
            return handleSkipReconnectCommand(trimmed);
        } else if (lower.equals("/skiptimeout") || lower.startsWith("/skiptimeout ")) {
            return handleSkipTimeoutCommand(trimmed);
        }
        return false;
    }

    /**
     * commander-agents friend-gone (0.39.0): frees the held seat of a player who left on purpose (Leave the game), as
     * /skipreconnect does, with its own chat line. False when the seat was not held (taken back, or never held).
     */
    public boolean releaseLeftSeat(final String username) {
        final Hold hold = holds.remove(username);
        if (hold == null) {
            return false;
        }
        netLog.info("[Reconnect] {} left on purpose; the seat is free", username);
        disconnectedClients.remove(username, hold.client());
        final RemoteClient client = hold.client();
        dropPending(username);
        final Timer timer = reconnectTimers.remove(username);
        if (timer != null) { timer.cancel(); }
        if (isMatchActive()) {
            convertToAI(client);
        }
        localLobby.disconnectPlayer(client.getIndex());
        broadcast(new MessageEvent(String.format("%s left game night.", username)));
        return true;
    }

    private boolean handleSkipReconnectCommand(final String command) {
        final String target = resolveDisconnectedTarget(command, "/skipreconnect");
        if (target == null) { return true; }
        netLog.info("[Reconnect] Host used /skipreconnect for {}", target);
        // Only the caller that removes the hold may change the seat (0.22.13, Codex review): a reconnect at the same
        // moment that won the hold keeps it.
        final Hold hold = holds.remove(target);
        if (hold == null) {
            netLog.info("[Reconnect] {} was taken back before /skipreconnect", target);
            return true;
        }
        disconnectedClients.remove(target, hold.client());
        final RemoteClient client = hold.client();
        dropPending(target);
        final Timer timer = reconnectTimers.remove(target);
        if (timer != null) { timer.cancel(); }
        if (isMatchActive()) {
            convertToAI(client);
        }
        localLobby.disconnectPlayer(client.getIndex());
        broadcast(new MessageEvent(String.format("Host forced AI takeover for %s.", target)));
        return true;
    }

    private boolean handleSkipTimeoutCommand(final String command) {
        final String target = resolveDisconnectedTarget(command, "/skiptimeout");
        if (target == null) { return true; }
        netLog.info("[Reconnect] Host used /skiptimeout for {}", target);
        // Marked on the hold itself before anything is announced (commander-agents 0.22.15, Codex review): a timer that
        // registers or fires after this sees the mark in the same step as its own claim, and stands down.
        // The timer is cancelled in the same step (0.22.16, Codex review): a timer is registered only inside a compute on
        // this entry, so the one found here is the marked hold's own, never a later hold's after a reconnect and a drop.
        // The hold as the command found it (0.22.17, Codex review): a reconnect and a second drop before the mark make a
        // new hold, which keeps its own timeout.
        final Hold seen = holds.get(target);
        final boolean[] marked = {false};
        holds.computeIfPresent(target, (name, now) -> {
            if (now != seen) {
                return now;
            }
            now.forever().set(true);
            marked[0] = true;
            final Timer timer = reconnectTimers.remove(target);
            if (timer != null) { timer.cancel(); }
            return now;
        });
        if (!marked[0]) {
            netLog.info("[Reconnect] {} was no longer held at /skiptimeout", target);
            broadcast(new MessageEvent(String.format("%s is no longer waiting to reconnect.", target)));
            return true;
        }
        broadcast(new MessageEvent(
            String.format("Timeout disabled for %s. Waiting indefinitely for reconnect.", target)));
        return true;
    }

    private String resolveDisconnectedTarget(final String command, final String prefix) {
        if (disconnectedClients.isEmpty()) {
            broadcast(new MessageEvent("No players are currently disconnected."));
            return null;
        }
        final String arg = command.length() > prefix.length()
            ? command.substring(prefix.length()).trim() : "";
        if (arg.isEmpty()) {
            if (disconnectedClients.size() == 1) {
                return disconnectedClients.keySet().iterator().next();
            }
            broadcast(new MessageEvent(
                String.format("Multiple disconnected players. Specify a name: %s <name>", prefix)));
            return null;
        }
        if (!disconnectedClients.containsKey(arg)) {
            broadcast(new MessageEvent(String.format("No disconnected player named '%s'.", arg)));
            return null;
        }
        return arg;
    }

    private static String formatTime(final int totalSeconds) {
        return String.format("%d:%02d", totalSeconds / 60, totalSeconds % 60);
    }

    private PlayerControllerHuman findRemoteController(final int slotIndex) {
        final IGameController controller = localLobby.getController(slotIndex);
        if (controller instanceof PlayerControllerHuman) {
            return (PlayerControllerHuman) controller;
        }
        return null;
    }

    private void pauseRemoteClientGuiGame(final RemoteClient client) {
        final RemoteClientGuiGame gui = client.getGui();
        if (gui == null) { return; }
        gui.pause();
        netLog.info("[Reconnect] Paused RemoteClientGuiGame for slot {} ({})", client.getIndex(), client.getUsername());
    }

    private void resumeAndResync(final RemoteClient client) {
        final int slotIndex = client.getIndex();
        final RemoteClientGuiGame netGui = client.getGui();
        if (netGui == null) { return; }

        netLog.info("[Reconnect] Resuming RemoteClientGuiGame for slot {} ({})", slotIndex, client.getUsername());
        netGui.resume();

        // Reset delta sync state — reconnecting client has no prior baseline
        netGui.resetForReconnect();
        netLog.info("[Reconnect] Delta sync state reset for slot {}", slotIndex);

        // Send game state via setGameView protocol (client needs gameView set before openView)
        netGui.updateGameView();
        netGui.openView(new forge.trackable.TrackableCollection<>(netGui.getLocalPlayers()));
        netLog.info("[Reconnect] Sent game state and openView to slot {}", slotIndex);

        // Replay the host's log entries to rebuild the client's log on re-connect
        final GameView gameView = netGui.getGameView();
        if (gameView != null && gameView.getGameLog() != null) {
            final List<GameEvent> logEvents = new ArrayList<>();
            for (final GameLogEntry entry : gameView.getGameLog().getAllEntries()) {
                logEvents.add(new GameEventAddLog(entry.type(), entry.message(), entry.sourceCard()));
            }
            if (!logEvents.isEmpty()) {
                netGui.replayEvents(logEvents);
                netLog.info("[Reconnect] Replayed {} game log entries for slot {} ({})", logEvents.size(), slotIndex, client.getUsername());
            }
        }

        // Replay current prompt
        final PlayerControllerHuman pch = findRemoteController(slotIndex);
        if (pch != null) {
            // openView gives the client new controllers with empty yield caches, so resend the active yields
            final PlayerView local = pch.getLocalPlayerView();
            if (local != null) {
                for (final YieldUpdate u : pch.getYieldController().activeYieldUpdates(local)) {
                    netGui.applyYieldUpdate(u);
                }
            }
            pch.getInputQueue().updateObservers();
            netLog.info("[Reconnect] Replayed current prompt for slot {}", slotIndex);
        }
        // The player has the game again: a question held for them is asked again now.
        netGui.releaseHeldDialogs(false);
    }

    private void handleReconnectTimeout(final String username, final Hold hold) {
        // This timer's own hold only (0.22.13, Codex review): a seat taken back, or held again, is not this timer's. Nor
        // one the host chose to wait for ever on (0.22.15): checked and removed in one step, against /skiptimeout.
        final boolean[] mine = {false};
        holds.computeIfPresent(username, (name, now) -> {
            if (now == hold && !now.forever().get()) {
                mine[0] = true;
                return null;
            }
            return now;
        });
        if (!mine[0]) {
            netLog.info("[Reconnect] Timer for {} stood down: the seat was taken back or the host waits for ever", username);
            return;
        }
        reconnectTimers.remove(username);
        disconnectedClients.remove(username, hold.client());
        final RemoteClient client = hold.client();
        dropPending(username);
        if (client == null) { return; }

        // If match already ended, just clean up
        if (!isMatchActive()) {
            localLobby.disconnectPlayer(client.getIndex());
            return;
        }

        netLog.info("[Reconnect] Timeout for {}. Converting to AI.", username);
        convertToAI(client);

        // Reset lobby slot
        localLobby.disconnectPlayer(client.getIndex());

        broadcast(MessageEvent.warning(String.format("%s did not reconnect in time. AI has taken over.", username)));
    }

    public void convertToAI(final RemoteClient client) {
        final int slotIndex = client.getIndex();
        final PlayerControllerHuman pch = findRemoteController(slotIndex);
        // The instanceof check filters out LOCAL host slots — only convert remote players
        if (pch == null || !(pch.getGui() instanceof RemoteClientGuiGame)) { return; }
        final HostedMatch hostedMatch = localLobby.getHostedMatch();
        if (hostedMatch == null) { return; }
        final Game game = hostedMatch.getGame();
        if (game == null) { return; }
        final Player p = pch.getPlayer();

        final LobbyPlayerAi aiLobbyPlayer = new LobbyPlayerAi(p.getName(), null);
        final PlayerControllerAi aiCtrl = new PlayerControllerAi(game, p, aiLobbyPlayer);
        p.dangerouslySetController(aiCtrl);
        // The match's later games seat players from here
        p.getRegisteredPlayer().setPlayer(aiLobbyPlayer);
        netLog.info("[Reconnect] Converted slot {} ({}) to AI controller", slotIndex, p.getName());

        // A question held for the player is answered with nothing, as before holding existed
        ((RemoteClientGuiGame) pch.getGui()).releaseHeldDialogs(true);
        // Clear InputQueue to unblock the game thread (waiting on cdlDone)
        pch.getInputQueue().clearInputs();
        netLog.info("[Reconnect] Cleared input queue for slot {}", slotIndex);
        hostedMatch.tallyNextGameDecisions();
    }

    private class MessageHandler extends ChannelInboundHandlerAdapter {
        @Override
        public final void channelRead(final ChannelHandlerContext ctx, final Object msg) throws Exception {
            if (msg instanceof HeartbeatEvent) {
                final RemoteClient from = clients.get(ctx.channel());
                netLog.debug("[Heartbeat] received from {}, sent back", from != null ? from.getUsername() : ctx.channel().remoteAddress());
                ctx.writeAndFlush(new HeartbeatEvent());
                return;
            }
            if (msg instanceof MessageEvent) {
                final String raw = ((MessageEvent) msg).getMessage();
                if (raw != null && raw.startsWith(FLAG_COMMAND)) {
                    // A player's review flag: it goes to the host's listener only, never into chat, and
                    // the listener's reply (if any) goes back to that player only.
                    final RemoteClient from = clients.get(ctx.channel());
                    final java.util.function.BiFunction<String, String, String> listener = flagListener;
                    // Only a seated player, with a bounded flag (commander-agents 0.22.7, Codex review): an unseated
                    // connection could write into the host's review. A seated friend's flag still counts after the
                    // game ends: flags are resent until the host confirms them, so one made late arrives then.
                    if (from != null && from.hasValidSlot() && listener != null
                            && raw.length() <= FLAG_COMMAND.length() + FLAG_MAX_LENGTH) {
                        final String reply = listener.apply(from.getUsername(), raw.substring(FLAG_COMMAND.length()));
                        if (reply != null) {
                            broadcastTo(new MessageEvent(reply), Collections.singleton(from));
                        }
                    }
                    return;
                }
                if (raw != null && raw.startsWith("/")) {
                    return; // Suppress slash commands from remote clients
                }
                final RemoteClient client = clients.get(ctx.channel());
                if (client == null) {
                    return;
                }
                // Strip control characters before echoing to other players: a
                // carriage return lets one player paint fake system lines in
                // everyone else's chat pane.
                final String text = LogSafe.forDisplay(raw);
                String username = client.getUsername();
                // Append (Host) indicator for the host player
                if (client.getIndex() == 0) {
                    username = username + " (Host)";
                }
                broadcast(new MessageEvent(username, text));
            }
            super.channelRead(ctx, msg);
        }
    }

    private class SaturationLoggingHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelWritabilityChanged(final ChannelHandlerContext ctx) throws Exception {
            final RemoteClient client = clients.get(ctx.channel());
            if (client != null) {
                if (!ctx.channel().isWritable()) {
                    client.saturationStartMs = System.currentTimeMillis();
                    client.sendsDuringSaturation.set(0);
                    netLog.warn("Outbound buffer saturated for {} (pending {} bytes)",
                            client.getUsername(), ctx.channel().bytesBeforeWritable());
                } else if (client.saturationStartMs > 0L) {
                    long durationMs = System.currentTimeMillis() - client.saturationStartMs;
                    int sends = client.sendsDuringSaturation.get();
                    client.saturationStartMs = 0L;
                    netLog.info("{} recovered after {}.{}s outbound buffer saturation ({} server sends)",
                            client.getUsername(), durationMs / 1000, (durationMs % 1000) / 100, sends);
                }
            }
            super.channelWritabilityChanged(ctx);
        }
    }

    private class RegisterClientHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelActive(final ChannelHandlerContext ctx) throws Exception {
            if (!admitConnection(ctx)) {
                ctx.close();
                return;
            }
            final RemoteClient client = new RemoteClient(ctx.channel());
            clients.put(ctx.channel(), client);
            netLog.info("Client connected to server at {}", ctx.channel().remoteAddress());
            // No lobby state here: this peer has not logged in, and the state
            // includes every slot's decklist. It receives its first update from
            // the login path once it holds a slot.
            scheduleLoginDeadline(ctx);
            super.channelActive(ctx);
        }

        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) throws Exception {
            final RemoteClient client = clients.get(ctx.channel());
            if (msg instanceof LoginEvent event) {
                // One login per connection (commander-agents 0.22.7, Codex review): a second one, or one from a
                // connection already waiting for the host, is ignored before anything changes, so it cannot rename
                // a seated connection or strand a seat.
                if (client == null || client.getUsername() != null) {
                    netLog.info("Ignoring a repeated login from {}", ctx.channel().remoteAddress());
                    return;
                }
                // Sanitise once, here, and use the result everywhere. The name
                // is echoed into chat and into log lines, so a newline in it
                // forges log records and fake system messages. It is also the
                // key for disconnectedClients, so cleaning it at the single
                // point of intake keeps the parked key and the reconnect
                // lookup in agreement.
                final String username = LogSafe.forDisplay(event.getUsername(), maxNameLength());
                client.setUsername(username);

                // The same build or none (commander-agents 0.24.0): a computer on another build is told both builds
                // and refused before any seat, held or open, is looked at. The host sees one lobby line saying so.
                final String tableBuild = hostBuild;
                final String loginBuild = buildIn(event.getVersion());
                if (tableBuild != null && !tableBuild.isEmpty() && !tableBuild.equals(loginBuild)) {
                    final String shownBuild = loginBuild == null ? null : LogSafe.forDisplay(loginBuild, 80);
                    netLog.info("Refusing login for {}: build {} (host: {})", username,
                            shownBuild == null ? "none" : shownBuild, tableBuild);
                    broadcastTo(new MessageEvent(buildRefusal(tableBuild, shownBuild)), client);
                    if (lobbyListener != null) {
                        lobbyListener.message(null, turnedAwayLine(username, shownBuild, tableBuild),
                                ChatMessage.MessageType.SYSTEM);
                    }
                    refuse(new PendingLetIn(-1, ctx.channel(), client, event, null));
                    return;
                }

                // Check if this is a reconnecting player. The hold stays in place until a claim is proven
                // (commander-agents 0.20.10, Codex review), so a reconnect at the same moment never finds it missing.
                final Hold hold = holds.get(username);
                final RemoteClient held = hold == null ? null : hold.client();
                if (held != null && !codeMatches(seatCodes.get(username), event.getSeatCode())) {
                    // The hidden seat code (0.20.8): without it the held seat is not given back, during a game or
                    // after it. This connection waits while the host is asked, and only it can be let in (0.20.9).
                    clients.remove(ctx.channel());
                    final PendingLetIn request = new PendingLetIn(LET_IN_REQUESTS.incrementAndGet(), ctx.channel(), client, event,
                            hold);
                    if (pendingLetIn.putIfAbsent(username, request) != null) {
                        netLog.info("[Reconnect] {} is already waiting for the host; another request refused", username);
                        refuse(request);
                        return;
                    }
                    // A request whose computer leaves before the host answers is dropped, and its prompt closed
                    // (0.20.10, Codex review), so the next attempt is not refused as a second one.
                    ctx.channel().closeFuture().addListener(f -> {
                        if (pendingLetIn.remove(username, request)) {
                            final java.util.function.BiConsumer<String, Long> gone = onSeatRequestGone;
                            if (gone != null) {
                                gone.accept(username, request.id());
                            }
                        }
                    });
                    netLog.info("[Reconnect] {} asked for a held seat without its code; asking the host", username);
                    broadcastTo(new forge.gamemodes.net.client.FGameClient.SeatHeldEvent(true), client);
                    final java.util.function.BiConsumer<String, Long> asked = onSeatHeld;
                    if (asked != null) {
                        asked.accept(username, request.id());
                    }
                    return;
                }
                if (hold != null && holds.remove(username, hold)) {
                    disconnectedClients.remove(username, held);
                    // Taken back with its code: a request still waiting for this seat goes (0.22.7, Codex review).
                    dropPending(username);
                    if (isMatchActive()) {
                        reclaimSeat(ctx.channel(), username, held, false);
                    } else {
                        returnToLobbySeat(client, username, held, event);
                    }
                } else if (isMatchActive()) {
                    // Match is in progress and this user isn't on the disconnected list —
                    // either their reconnect window expired, or they were never in this match.
                    // Tell them explicitly so the client surfaces the seat-lost modal instead
                    // of inferring it from a lobby update.
                    netLog.info("[Reconnect] LoginEvent for {} during active match - seat unavailable", username);
                    if (client != null) {
                        broadcastTo(new SeatLostEvent(), client);
                    }
                    ctx.close();
                } else if (nameTakenByAnother(client, username)) {
                    // A seated player's name is how a dropped player gets their seat back, so two people
                    // sharing one would let either take the other's seat.
                    netLog.info("Refusing login for {}: the name is already taken at this table", username);
                    broadcastTo(MessageEvent.warning(String.format(
                        "The name %s is already taken at this table. Choose another name.", username)),
                        Collections.singleton(client));
                    ctx.close();
                } else {
                    // Normal login flow
                    final int index = localLobby.connectPlayer(username, event.getAvatarIndex(), event.getSleeveIndex());
                    if (index == -1) {
                        ctx.close();
                    } else {
                        admitToLobby(client, username, index, event);
                    }
                }
            } else if (msg instanceof UpdateLobbyPlayerEvent event) {
                // A peer that has not completed login owns no slot; applying
                // its update would index the lobby with UNASSIGNED_SLOT.
                if (!client.hasValidSlot()) {
                    netLog.warn("Ignoring lobby update from unregistered peer at {}",
                            ctx.channel().remoteAddress());
                    return;
                }
                // Clients may configure their own seat, not the server-owned
                // state that decides who occupies it.
                if (event.clearServerOwnedFields()) {
                    netLog.warn("Rejecting server-owned lobby fields from slot {} ({}) at {}",
                            client.getIndex(), client.getUsername(), ctx.channel().remoteAddress());
                }
                // Clean the name before it reaches the slot, not just before it
                // reaches our own record of the client: the slot name is what
                // every peer renders and what broadcastReadyState echoes.
                String newName = LogSafe.forDisplay(event.getName(), maxNameLength());
                if (newName != null && Boolean.getBoolean("forge.net.lockNames") && !newName.equals(client.getUsername())) {
                    // The name a player joined with is how they get their seat back after a drop, so it stays.
                    netLog.info("Refusing rename of {} to {}: names are fixed", client.getUsername(), newName);
                    broadcastTo(MessageEvent.warning(String.format(
                        "Your name cannot be changed here; it is how you get your seat back after a drop. "
                        + "To use another name, leave and join again with it.")), Collections.singleton(client));
                    newName = null;
                }
                event.setName(newName);
                localLobby.applyToSlot(client.getIndex(), event);
                if (newName != null) {
                    final String oldName = client.getUsername();
                    if (!newName.equals(oldName)) {
                        client.setUsername(newName);
                        broadcast(new MessageEvent(String.format("%s changed their name to %s", oldName, newName)));
                    }
                }
                if (event.getReady() != null) {
                    broadcastReadyState(client.getUsername(), event.getReady());
                }
                return;
            } else if (msg instanceof DraftPickEvent pickEvent) {
                if (localLobby != null) {
                    localLobby.handleDraftPick(pickEvent, client.getIndex());
                }
                return;
            }
            // Note: MessageEvent is handled by MessageHandler, not here
            // to avoid duplicate display on host's chat
            super.channelRead(ctx, msg);
        }
    }

    private volatile java.util.function.Consumer<String> disconnectListener;

    /** Told the user name of each seated player whose connection drops during a match. */
    public void setDisconnectListener(final java.util.function.Consumer<String> listener) {
        this.disconnectListener = listener;
    }

    /** A chat line starting with this carries a player's review flag. */
    public static final String FLAG_COMMAND = "/flag ";
    private volatile java.util.function.BiFunction<String, String, String> flagListener;

    /** Gets each player's flag (their name, the text after FLAG_COMMAND) and returns a reply for that player, or null. */
    public void setFlagListener(final java.util.function.BiFunction<String, String, String> listener) {
        this.flagListener = listener;
    }

    /** True when another connected, seated player already has this name (names compare ignoring case). */
    private boolean nameTakenByAnother(final RemoteClient self, final String username) {
        for (final RemoteClient other : clients.values()) {
            if (other != self && other.hasValidSlot() && username.equalsIgnoreCase(other.getUsername())) {
                return true;
            }
        }
        return false;
    }

    private class DeregisterClientHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void userEventTriggered(final ChannelHandlerContext ctx, final Object evt) throws Exception {
            if (evt instanceof IdleStateEvent ise && ise.state() == IdleState.READER_IDLE) {
                final RemoteClient client = clients.get(ctx.channel());
                final String name = client != null ? client.getUsername() : ctx.channel().remoteAddress().toString();
                final String msg = name + " timed out after " + HEARTBEAT_TIMEOUT_SECONDS
                    + " seconds without a network response. Closing connection.";
                netLog.warn(msg);
                broadcast(MessageEvent.warning(msg));
                ctx.close();
                return;
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
            final RemoteClient client = clients.remove(ctx.channel());
            if (client == null) {
                // Already handled (e.g. reconnect swapped the channel)
                super.channelInactive(ctx);
                return;
            }

            if (Boolean.getBoolean("forge.net.holdDialogs") && isMatchActive() && client.hasValidSlot()) {
                // Pause first, so the open question waiting on this player is held for them, not answered with nothing.
                pauseRemoteClientGuiGame(client);
            }
            // Cancel any pending replies immediately to unblock game thread
            netLog.info("[Disconnect] Canceling pending replies for disconnected client");
            client.getReplyPool().cancelAll();

            final String username = client.getUsername();
            final int playerIndex = client.getIndex();

            netLog.info("[Disconnect] Client disconnected: index={}, username={}", playerIndex, username);

            final boolean draftInProgress = localLobby != null
                    && localLobby.getCurrentEvent() != null
                    && localLobby.getCurrentEvent().getPhase() == EventPhase.DRAFTING;

            if (isMatchActive() && client.hasValidSlot()) {
                // Match is active — pause, store for reconnect, run 5-minute reclaim timer.
                pauseRemoteClientGuiGame(client);
                final Hold hold = new Hold(client, HOLDS.incrementAndGet());
                holds.put(username, hold);
                disconnectedClients.put(username, client);
                final java.util.function.Consumer<String> dropListener = disconnectListener;
                if (dropListener != null) {
                    try {
                        dropListener.accept(username);
                    } catch (RuntimeException e) {
                        netLog.warn("[Disconnect] Drop listener failed: {}", e.toString());
                    }
                }

                final int timeoutSeconds = reconnectTimeoutSeconds();
                if (timeoutSeconds <= 0) {
                    broadcast(MessageEvent.warning(
                        String.format("%s disconnected. Waiting for them to reconnect, with no time limit.", username)));
                    lobbyListener.message(null, "(Host can use /skipreconnect to replace disconnected player with AI.)", ChatMessage.MessageType.SYSTEM);
                    netLog.info("[Disconnect] Player disconnected mid-game: {} (slot {}). Waiting for reconnect with no time limit.", username, playerIndex);
                    super.channelInactive(ctx);
                    return;
                }

                // Start periodic countdown timer (ticks every 30s)
                final int[] remaining = {timeoutSeconds};
                final Timer timer = new Timer("reconnect-timeout-" + username, true);
                // Registered only while its own hold is still the current one, checked in the same step as any claim
                // on this seat (commander-agents 0.22.14, Codex review): if the seat was taken back and held again in
                // the meantime, this older timer is cancelled instead of overwriting the newer hold's timer.
                final boolean[] current = {false};
                final boolean[] waitsForEver = {false};
                final Runnable beforeTimer = beforeReconnectTimer;
                if (beforeTimer != null) {
                    beforeTimer.run();
                }
                holds.computeIfPresent(username, (name, now) -> {
                    if (now != hold) {
                        return now;
                    }
                    // Not when the host already chose to wait for ever (0.22.15, Codex review).
                    if (now.forever().get()) {
                        waitsForEver[0] = true;
                        return now;
                    }
                    final Timer older = reconnectTimers.put(username, timer);
                    if (older != null) {
                        older.cancel();
                    }
                    current[0] = true;
                    return now;
                });
                if (!current[0]) {
                    timer.cancel();
                    if (waitsForEver[0]) {
                        broadcast(MessageEvent.warning(
                            String.format("%s disconnected. Waiting for them to reconnect, with no time limit.", username)));
                        netLog.info("[Disconnect] Player disconnected mid-game: {} (slot {}). The host chose no time limit.", username, playerIndex);
                    } else {
                        netLog.info("[Reconnect] {} was taken back before its timer started", username);
                    }
                    super.channelInactive(ctx);
                    return;
                }
                timer.scheduleAtFixedRate(new TimerTask() {
                    @Override
                    public void run() {
                        remaining[0] -= 30;
                        if (remaining[0] <= 0) {
                            cancel();
                            handleReconnectTimeout(username, hold);
                        } else {
                            broadcast(new MessageEvent(
                                String.format("%s: %s remaining to reconnect.", username, formatTime(remaining[0]))));
                        }
                    }
                }, 30_000L, 30_000L);

                broadcast(MessageEvent.warning(
                    String.format("%s disconnected. Waiting %s for reconnect...", username, formatTime(timeoutSeconds))));
                lobbyListener.message(null, "(Host can use /skipreconnect to replace disconnected player with AI, or /skiptimeout to wait indefinitely.)", ChatMessage.MessageType.SYSTEM);
                netLog.info("[Disconnect] Player disconnected mid-game: {} (slot {}). Waiting for reconnect.", username, playerIndex);
            } else if (draftInProgress && client.hasValidSlot()) {
                // Draft is in progress — let the draft host own the grace window and
                // chat announcements. Keep the client in disconnectedClients so the
                // reconnect handshake can find them; no 5-minute slot-reclaim timer.
                final int seat = localLobby.findSeatForLobbySlot(playerIndex);
                final BoosterDraftHost host = localLobby.getDraftHost();
                if (seat >= 0 && host != null) {
                    host.onSeatDisconnected(seat);
                }
                holds.put(username, new Hold(client, HOLDS.incrementAndGet()));
                disconnectedClients.put(username, client);
                netLog.info("[Disconnect] Draft client disconnected: {} (slot {}). Grace started.", username, playerIndex);
            } else if (client.hasValidSlot()) {
                // Peer completed registration but match isn't active (or slot was freed earlier)
                localLobby.disconnectPlayer(playerIndex);
                broadcast(new MessageEvent(String.format("%s left the lobby.", username)));
                broadcast(new LogoutEvent(username));
            } else {
                // Peer disconnected before completing registration — probe, crashed handshake, or rejection
                netLog.info("[Disconnect] Unregistered peer disconnected from {}",
                    ctx.channel().remoteAddress());
            }
            super.channelInactive(ctx);
        }
    }
}
