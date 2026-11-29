package forge.gamemodes.net.client;

import com.google.common.collect.Lists;
import forge.game.player.PlayerView;
import forge.gamemodes.net.CompatibleObjectDecoder;
import forge.gamemodes.net.CompatibleObjectEncoder;
import forge.gamemodes.net.NetworkLogConfig;
import forge.util.IHasForgeLog;
import forge.gamemodes.net.ReplyPool;
import forge.gamemodes.net.event.*;
import forge.gui.interfaces.IDraftEventHandler;
import forge.gui.interfaces.IGuiGame;
import forge.interfaces.ILobbyListener;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.serialization.ClassResolvers;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class FGameClient implements IToServer, IHasForgeLog {

    public enum ReconnectState { CONNECTED, RECONNECTING, FAILED, SEAT_LOST,
        /** Back after a drop, but the game this computer still shows has ended on the host (commander-agents 0.20.3). */
        BACK_IN_LOBBY }

    public enum DisconnectMode {
        /**
         * Simulates a hung client or a client-to-server network break. The client
         * stops sending heartbeats; the server's READER_IDLE fires, the server closes
         * the channel, and the client picks up the FIN via channelInactive and
         * reconnects. Reconnect is triggered by the channel event.
         */
        OUTBOUND,
        /**
         * Simulates a hung server or a server-to-client network break. The client
         * keeps sending heartbeats (so the server doesn't close), but nothing is
         * arriving back. The client's own READER_IDLE eventually fires and reconnect
         * is triggered by that timeout.
         */
        INBOUND
    }

    static final int HEARTBEAT_INTERVAL_SECONDS = Integer.getInteger("forge.net.heartbeatInterval", 15);
    static final int READER_IDLE_SECONDS = 45;
    private static final int[] DEFAULT_BACKOFF_SECONDS = {1, 5, 15, 45, 60};

    /** Delays between reconnect attempts, from forge.net.reconnectBackoff (comma separated seconds) when set. */
    private static int[] backoffSeconds() {
        final String setting = System.getProperty("forge.net.reconnectBackoff");
        if (setting == null || setting.isBlank()) {
            return DEFAULT_BACKOFF_SECONDS;
        }
        try {
            return java.util.Arrays.stream(setting.split(",")).map(String::trim).mapToInt(Integer::parseInt).toArray();
        } catch (NumberFormatException e) {
            return DEFAULT_BACKOFF_SECONDS;
        }
    }

    /** With forge.net.keepReconnecting, attempts past the end of the list keep going at the last delay. */
    private static boolean mayAttempt(final int attemptIndex) {
        return attemptIndex < backoffSeconds().length || Boolean.getBoolean("forge.net.keepReconnecting");
    }

    private static int delayBefore(final int attemptIndex) {
        final int[] backoff = backoffSeconds();
        return backoff[Math.min(attemptIndex, backoff.length - 1)];
    }
    private static final int RESUME_WATCH_SECONDS = 5;
    private final IGuiGame clientGui;
    private final String hostname;
    private final Integer port;
    private final String username;
    private final List<ILobbyListener> lobbyListeners = Lists.newArrayList();
    private IDraftEventHandler draftHandler;
    private final ReplyPool replies = new ReplyPool();
    private volatile boolean disconnectSimulated;
    private volatile Channel channel;
    // A server refuses a login by closing the connection, so only a client that held a seat reconnects
    private volatile boolean seated;

    private ReconnectState reconnectState = ReconnectState.CONNECTED;
    private boolean shuttingDown = false;
    private final Object reconnectLock = new Object();
    private final ScheduledExecutorService reconnectScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "Forge-Reconnect");
        t.setDaemon(true);
        return t;
    });
    private volatile ScheduledFuture<?> resumeWatch;
    private volatile ScheduledFuture<?> pendingAttempt;

    public FGameClient(String username, IGuiGame clientGui, String hostname, int port) {
        this.username = username;
        this.clientGui = clientGui;
        this.hostname = hostname;
        this.port = port;
    }

    public String getUsername() {
        return username;
    }

    final IGuiGame getGui() {
        return clientGui;
    }
    final ReplyPool getReplyPool() {
        return replies;
    }

    public void connect() {
        final EventLoopGroup group = new NioEventLoopGroup();
        boolean attached = false;
        try {
            final Bootstrap b = new Bootstrap()
             .group(group)
             .channel(NioSocketChannel.class)
             .handler(new ChannelInitializer<SocketChannel>() {
                @Override
                public void initChannel(final SocketChannel ch) throws Exception {
                    // Set before the login goes out: a refused login closes the channel at once, and channelInactive ignores any other channel
                    channel = ch;
                    final ChannelPipeline pipeline = ch.pipeline();
                    pipeline.addLast(
                            new LoggingHandler(LogLevel.INFO),
                            new CompatibleObjectEncoder(null), // Client doesn't need byte tracking
                            new CompatibleObjectDecoder(9766*1024, ClassResolvers.cacheDisabled(null)),
                            new IdleStateHandler(READER_IDLE_SECONDS, HEARTBEAT_INTERVAL_SECONDS, 0, TimeUnit.SECONDS),
                            new MessageHandler(),
                            new LobbyUpdateHandler(),
                            new GameClientHandler(FGameClient.this));
                }
             });

            // Start the connection attempt.
            final Channel newChannel = b.connect(this.hostname, this.port).sync().channel();
            synchronized (reconnectLock) {
                if (shuttingDown) {
                    newChannel.close();
                    return;
                }
            }
            final ChannelFuture ch = newChannel.closeFuture();
            attached = true;
            // A reconnect on a brand-new channel can't inherit the prior pipeline's
            // simulated-disconnect blockers, so clear the gate that would otherwise
            // keep dropping outbound writes after /simulatedisconnect.
            disconnectSimulated = false;
            new Thread(() -> {
                try {
                    ch.sync();
                } catch (final InterruptedException e) {
                    netLog.error(e, "Client channel interrupted");
                } finally {
                    group.shutdownGracefully();
                }
            }).start();
        } catch (final InterruptedException e) {
            netLog.error(e, "Client connect interrupted");
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } finally {
            if (!attached) {
                group.shutdownGracefully();
            }
        }
    }

    public void close() {
        beginShutdown();
        if (channel != null)
            channel.close();
        reconnectScheduler.shutdownNow();
        NetworkLogConfig.deactivateNetworkLogging();
    }

    @Override
    public void send(final NetEvent event) {
        trySend(event);
    }

    /**
     * Returns false when the event was dropped rather than written. The channel
     * is null or inactive while a reconnect is in progress (and after FAILED /
     * SEAT_LOST), so UI actions taken during that window are discarded; the
     * server replays the current Input prompt on resume.
     */
    private boolean trySend(final NetEvent event) {
        if (disconnectSimulated) {
            return false;
        }
        // Read the volatile once: the reconnect thread can null it between uses
        final Channel ch = channel;
        if (ch == null || !ch.isActive()) {
            netLog.warn("Client not connected (state={}), dropped {}", getReconnectState(), event);
            return false;
        }
        netLog.info("Client sent {}", event);
        final CompatibleObjectEncoder encoder = ch.pipeline().get(CompatibleObjectEncoder.class);
        if (encoder == null) {
            netLog.error("No encoder in client pipeline for {}", event);
            return false;
        }
        final ByteBuf encoded;
        try {
            encoded = encoder.encodeToBuf(event, ch.alloc());
        } catch (Exception e) {
            netLog.error(e, "Client encode error for {}", event);
            return false;
        }
        ch.writeAndFlush(encoded);
        return true;
    }

    /**
     * Test-only hook that silently drops traffic in one direction while keeping the
     * TCP connection open. Used by the {@code /simulatedisconnect} chat command to
     * exercise the two reconnect-detection paths. See {@link DisconnectMode}.
     */
    public void simulateDisconnect(final DisconnectMode mode) {
        netLog.info("[simulateDisconnect] mode={} - suspending network traffic", mode);
        // Pipeline modifications run on the event loop thread for atomicity
        channel.eventLoop().execute(() -> {
            if (mode == DisconnectMode.OUTBOUND) {
                // Gate user-initiated sends so they don't race past the pipeline writeBlocker
                disconnectSimulated = true;
                // Disable our own READER_IDLE so only the server's timer fires
                channel.pipeline().remove(IdleStateHandler.class);
                channel.pipeline().addFirst("writeBlocker", new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                        netLog.info("[writeBlocker] Dropped: {}", msg.getClass().getSimpleName());
                        promise.setSuccess();
                    }
                });
            } else {
                // INBOUND: drop reads, keep writes so heartbeats still flow to the server
                channel.pipeline().addFirst("readBlocker", new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        // Drop inbound messages; IdleStateEvents still propagate via userEventTriggered
                        // below so the client's READER_IDLE can still fire
                    }

                    @Override
                    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                        if (evt instanceof IdleStateEvent) {
                            ctx.fireUserEventTriggered(evt);
                        }
                    }
                });
            }
            netLog.info("[simulateDisconnect] Pipeline modified (mode={})", mode);
        });
    }

    @Override
    public Object sendAndWait(final IdentifiableNetEvent event) {
        replies.initialize(event.getId());

        if (!trySend(event)) {
            // No reply will ever arrive; unblock the caller instead of hanging it
            replies.complete(event.getId(), null);
        }

        // Wait for reply
        return replies.get(event.getId());
    }

    List<ILobbyListener> getLobbyListeners() {
        return lobbyListeners;
    }

    public void addLobbyListener(final ILobbyListener listener) {
        lobbyListeners.add(listener);
    }

    public void setDraftHandler(final IDraftEventHandler handler) {
        this.draftHandler = handler;
    }

    void setGameControllers(final Iterable<PlayerView> myPlayers) {
        // A client that takes back a parked seat gets its match without a lobby update
        seated = true;
        for (final PlayerView p : myPlayers) {
            NetGameController controller = new NetGameController(this);
            clientGui.setOriginalGameController(p, controller);
        }
    }

    public ReconnectState getReconnectState() {
        synchronized (reconnectLock) {
            return reconnectState;
        }
    }

    public static int getTotalReconnectAttempts() {
        return backoffSeconds().length;
    }

    /**
     * True when {@code c} is the channel currently considered live by this
     * client. Used by handlers to filter out late callbacks arriving on a
     * channel that's been closed and replaced during reconnect — without this
     * gate, a buffered {@code setGameView} on the dying channel would flip
     * state to {@code CONNECTED} even though no real reconnect has happened.
     */
    boolean isActiveChannel(final Channel c) {
        return channel != null && channel == c;
    }

    /**
     * Entry point from {@link LobbyUpdateHandler#channelInactive}. Short-circuits
     * during deliberate shutdown so the intentional close doesn't kick off a
     * retry loop. Proactively closes the old channel so a FIN reaches the server
     * ASAP — this collapses the window where the server's view of the session
     * lags behind the client's, preventing the reconnect LoginEvent from being
     * rejected as a duplicate login.
     */
    void onDisconnected() {
        synchronized (reconnectLock) {
            if (shuttingDown || reconnectState != ReconnectState.CONNECTED || !seated) {
                return;
            }
            reconnectState = ReconnectState.RECONNECTING;
        }
        if (channel != null && channel.isOpen()) {
            channel.close();
        }
        channel = null;
        notifyReconnectState(ReconnectState.RECONNECTING, 0, delayBefore(0));
        scheduleAttempt(0);
    }

    public void beginShutdown() {
        synchronized (reconnectLock) {
            shuttingDown = true;
        }
    }

    private void scheduleAttempt(final int attemptIndex) {
        if (!mayAttempt(attemptIndex)) {
            transitionToFailed();
            return;
        }
        pendingAttempt = reconnectScheduler.schedule(() -> attemptReconnect(attemptIndex),
                delayBefore(attemptIndex), TimeUnit.SECONDS);
    }

    private void attemptReconnect(final int attemptIndex) {
        synchronized (reconnectLock) {
            if (shuttingDown || reconnectState != ReconnectState.RECONNECTING) {
                return;
            }
        }
        netLog.info("[Reconnect] Attempt {}/{} - connecting to {}:{}",
                attemptIndex + 1, backoffSeconds().length, hostname, port);
        try {
            connect();
            awaitResumeOrLobby(attemptIndex);
        } catch (Exception e) {
            netLog.info("[Reconnect] Attempt {} failed: {}", attemptIndex + 1, e.getMessage());
            continueOrFail(attemptIndex);
        }
    }

    private void awaitResumeOrLobby(final int attemptIndex) {
        cancelResumeWatch();
        resumeWatch = reconnectScheduler.schedule(() -> {
            netLog.info("[Reconnect] Attempt {} - no response in {}s",
                    attemptIndex + 1, RESUME_WATCH_SECONDS);
            continueOrFail(attemptIndex);
        }, RESUME_WATCH_SECONDS, TimeUnit.SECONDS);
    }

    private void cancelResumeWatch() {
        if (resumeWatch != null) {
            resumeWatch.cancel(false);
            resumeWatch = null;
        }
    }

    private void continueOrFail(final int attemptIndex) {
        synchronized (reconnectLock) {
            if (shuttingDown || reconnectState != ReconnectState.RECONNECTING) return;
        }
        final int next = attemptIndex + 1;
        if (!mayAttempt(next)) {
            transitionToFailed();
            return;
        }
        notifyReconnectState(ReconnectState.RECONNECTING, next, delayBefore(next));
        scheduleAttempt(next);
    }

    private void transitionToFailed() {
        synchronized (reconnectLock) {
            if (reconnectState != ReconnectState.RECONNECTING) return;
            reconnectState = ReconnectState.FAILED;
        }
        notifyReconnectState(ReconnectState.FAILED, -1, 0);
    }

    void onResumeResponseReceived() {
        synchronized (reconnectLock) {
            if (shuttingDown || reconnectState != ReconnectState.RECONNECTING) return;
            reconnectState = ReconnectState.CONNECTED;
        }
        cancelResumeWatch();
        notifyReconnectState(ReconnectState.CONNECTED, 0, 0);
    }

    void onSeatLost() {
        synchronized (reconnectLock) {
            if (shuttingDown || reconnectState != ReconnectState.RECONNECTING) return;
            reconnectState = ReconnectState.SEAT_LOST;
        }
        cancelResumeWatch();
        notifyReconnectState(ReconnectState.SEAT_LOST, -1, 0);
    }

    /**
     * User clicked "Cancel" on the reconnect banner. Stops the retry loop and
     * any pending resume-watch, and marks the session as shutting down so a
     * subsequent {@code channelInactive} doesn't restart the loop. The caller
     * is responsible for UI teardown (hiding the banner, navigating away).
     */
    public void cancelReconnect() {
        synchronized (reconnectLock) {
            if (reconnectState != ReconnectState.RECONNECTING) return;
            shuttingDown = true;
        }
        cancelResumeWatch();
        final ScheduledFuture<?> pending = pendingAttempt;
        if (pending != null) {
            pending.cancel(false);
            pendingAttempt = null;
        }
        if (channel != null && channel.isOpen()) {
            channel.close();
        }
        channel = null;
        netLog.info("[Reconnect] User cancelled - retry loop stopped.");
    }

    /**
     * Triggered by the "Attempt Rejoin" button on the FAILED modal. Starts the
     * full backoff schedule from attempt 0 — same behaviour as the automatic
     * retry loop that kicks in on channelInactive.
     */
    public void rejoinManually() {
        synchronized (reconnectLock) {
            if (reconnectState != ReconnectState.FAILED) return;
            reconnectState = ReconnectState.RECONNECTING;
            shuttingDown = false;
        }
        notifyReconnectState(ReconnectState.RECONNECTING, 0, 0);
        reconnectScheduler.execute(() -> attemptReconnect(0));
    }

    /**
     * State-change hook for UI. Dispatches to {@link forge.gamemodes.net.NetworkGuiGame}
     * when the GUI supports it; always logs.
     */
    private void notifyReconnectState(final ReconnectState state, final int attemptIndex, final int nextDelaySeconds) {
        netLog.info("[Reconnect] state={} attempt={} nextDelay={}s", state, attemptIndex, nextDelaySeconds);
        if (clientGui instanceof forge.gamemodes.net.NetworkGuiGame networkGui) {
            networkGui.onReconnectStateChanged(state, attemptIndex, nextDelaySeconds);
        }
        for (final java.util.function.Consumer<ReconnectState> listener : RECONNECT_LISTENERS) {
            try {
                listener.accept(state);
            } catch (RuntimeException e) {
                netLog.warn("[Reconnect] Listener failed: {}", e.toString());
            }
        }
    }

    private static final java.util.List<java.util.function.Consumer<ReconnectState>> RECONNECT_LISTENERS =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * The host's note that no game is running, sent to a player who logs in to the lobby (commander-agents 0.20.3), so
     * a computer that dropped during a game and came back after it ended knows that game is over.
     */
    public static final class NoMatchEvent implements NetEvent {
        private static final long serialVersionUID = 1L;

        @Override
        public String toString() {
            return "NoMatch";
        }
    }

    /**
     * The host's word on a held seat this computer asked for without its code (commander-agents 0.20.9). Its own event
     * type, never a chat line, so another player cannot send it: the host passes on only chat lines.
     */
    public static final class SeatHeldEvent implements NetEvent {
        private static final long serialVersionUID = 1L;
        /** True while the host is asked; false when the host said no (or the seat is not free), and this is final. */
        private final boolean waiting;

        public SeatHeldEvent(final boolean waiting) {
            this.waiting = waiting;
        }

        public boolean isWaiting() {
            return waiting;
        }

        @Override
        public String toString() {
            return waiting ? "SeatHeld (asking the host)" : "SeatHeld (refused)";
        }
    }

    /**
     * The hidden seat code (commander-agents 0.20.8): the host sends a code for this player's seat, and every login sends
     * it back, so a held seat goes back only to the computer that held it. Never shown or logged.
     */
    public static final class SeatCodeEvent implements NetEvent {
        private static final long serialVersionUID = 1L;
        private final String code;

        public SeatCodeEvent(final String code) {
            this.code = code;
        }

        public String getCode() {
            return code;
        }

        /** Never the code: events are printed in logs. */
        @Override
        public String toString() {
            return "SeatCode (hidden)";
        }
    }

    private volatile String seatCode;
    private volatile java.util.function.Consumer<String> seatCodeListener;
    private volatile Runnable seatHeldListener;
    private volatile Runnable seatWaitingListener;

    public void setSeatCode(final String code) {
        seatCode = code;
    }

    public String getSeatCode() {
        return seatCode;
    }

    /** Told each new code from the host, to keep it for the next time. */
    public void setSeatCodeListener(final java.util.function.Consumer<String> listener) {
        seatCodeListener = listener;
    }

    /** Told when the host refused this computer a held seat. */
    public void setSeatHeldListener(final Runnable listener) {
        seatHeldListener = listener;
    }

    /** Told when the host is being asked to let this computer back in; the connection stays open meanwhile. */
    public void setSeatWaitingListener(final Runnable listener) {
        seatWaitingListener = listener;
    }

    /** Set by the host's no game note; read once by the next lobby update. */
    private volatile boolean hostSaysNoMatch;

    /**
     * True when a lobby update with this seat means a reconnecting client is back (commander-agents 0.20.1): no game
     * is held, or the held game is over (a drop between games), so there is no game to wait for. A game still on is
     * resumed by the game being resent instead.
     */
    public static boolean backInLobby(final boolean holdsGame, final boolean heldGameOver, final int slot) {
        return slot >= 0 && (!holdsGame || heldGameOver);
    }

    /** Told every reconnect state change of every client in this program (a drop, each attempt, back, failed). */
    public static void addReconnectListener(final java.util.function.Consumer<ReconnectState> listener) {
        RECONNECT_LISTENERS.add(listener);
    }

    private class MessageHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) throws Exception {
            if (msg instanceof HeartbeatEvent) {
                // Echo from server; its only purpose is to keep our READER_IDLE timer from firing
                netLog.debug("[Heartbeat] received");
                return;
            }
            if (msg instanceof SeatCodeEvent sce) {
                // The host's code for this seat (commander-agents 0.20.8): kept, and handed on to be saved.
                seatCode = sce.getCode();
                final java.util.function.Consumer<String> l = seatCodeListener;
                if (l != null) {
                    l.accept(sce.getCode());
                }
                return;
            }
            if (msg instanceof NoMatchEvent) {
                hostSaysNoMatch = true;
                return;
            }
            if (msg instanceof SeatHeldEvent held) {
                if (held.isWaiting()) {
                    netLog.info("[Reconnect] The host holds this seat; asking the host to let this computer in");
                    final Runnable l = seatWaitingListener;
                    if (l != null) {
                        l.run();
                    }
                    return;
                }
                // Retrying would only be refused again: stop, and say why.
                netLog.info("[Reconnect] The host holds this seat for another computer; not retrying");
                // The reason first, so it is what the player is told, then the connection closes.
                final Runnable l = seatHeldListener;
                if (l != null) {
                    l.run();
                }
                close();
                return;
            }
            if (msg instanceof MessageEvent event) {
                for (final ILobbyListener listener : lobbyListeners) {
                    listener.message(event.getSource(), event.getMessage(), event.getType());
                }
            }
            super.channelRead(ctx, msg);
        }
    }

    private class LobbyUpdateHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) throws Exception {
            if (msg instanceof SeatLostEvent) {
                if (isActiveChannel(ctx.channel())) {
                    onSeatLost();
                }
                return;
            }
            if (msg instanceof LobbyUpdateEvent event) {
                // The host's no game note is for the very next lobby update only (commander-agents 0.20.3).
                final boolean noMatch = hostSaysNoMatch;
                hostSaysNoMatch = false;
                // Suppress lobby UI updates while reconnecting so the lobby screen doesn't flash
                // back over the in-game UI; the resume payload (setGameView) is what tells us
                // we're back in the match. Seat-lost is signaled explicitly via SeatLostEvent.
                if (isActiveChannel(ctx.channel()) && getReconnectState() == ReconnectState.RECONNECTING) {
                    final boolean holdsGame = clientGui != null && clientGui.getGameView() != null;
                    final boolean heldGameOver = holdsGame && clientGui.getGameView().isGameOver();
                    if (!backInLobby(holdsGame, heldGameOver || noMatch, event.getSlot())) {
                        return;
                    }
                    // Dropped while still in the lobby: there is no game to resume, and a seat in the
                    // lobby means we are back. Without this the resume watch would log in again and again.
                    netLog.info("[Reconnect] Back in the lobby in slot {}", event.getSlot());
                    onResumeResponseReceived();
                    if (holdsGame && noMatch && !heldGameOver) {
                        // The game on this screen ended on the host while we were gone: the screen closes it.
                        netLog.info("[Reconnect] The game on screen ended on the host while we were away");
                        notifyReconnectState(ReconnectState.BACK_IN_LOBBY, 0, 0);
                    }
                }
                if (event.getSlot() >= 0) {
                    seated = true;
                }
                for (final ILobbyListener listener : lobbyListeners) {
                    listener.update(event.getState(), event.getSlot());
                }
            } else if (msg instanceof NetEvent netEvent && draftHandler != null
                    && draftHandler.dispatch(netEvent)) {
                return;
            }
            super.channelRead(ctx, msg);
        }

        @Override
        public void userEventTriggered(final ChannelHandlerContext ctx, final Object evt) throws Exception {
            if (evt instanceof IdleStateEvent ise) {
                if (ise.state() == IdleState.WRITER_IDLE) {
                    netLog.debug("[Heartbeat] sent");
                    ctx.writeAndFlush(new HeartbeatEvent());
                } else if (ise.state() == IdleState.READER_IDLE) {
                    netLog.warn("[Disconnect] No message from the host in {} seconds, closing the connection",
                            READER_IDLE_SECONDS);
                    ctx.close();
                }
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
            netLog.info("[Disconnect] Channel became inactive, notifying {} listeners", lobbyListeners.size());
            netLog.info("[Disconnect] Remote address was: {}", ctx.channel().remoteAddress());
            if (isActiveChannel(ctx.channel())) {
                onDisconnected();
                final boolean notifyListeners;
                synchronized (reconnectLock) {
                    notifyListeners = !shuttingDown && reconnectState != ReconnectState.RECONNECTING;
                }
                if (notifyListeners) {
                    for (final ILobbyListener listener : lobbyListeners) {
                        listener.close();
                    }
                }
            }
            super.channelInactive(ctx);
        }
    }
}
