package link.e4all.dialtone;

import io.netty.channel.AbstractServerChannel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import link.e4all.AndroidDetector;
import link.e4all.AndroidNatives;
import link.e4all.Agnos;
import link.e4all.E4allClient;
import link.e4all.Mirror;
import link.e4all.natives.DesktopNatives;
import link.e4mc.iroh.Endpoint;
import link.e4mc.iroh.NativeException;
import link.e4mc.iroh.Resolvable;
import net.minecraft.ChatFormatting;

import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

public class DialtoneServerChannel extends AbstractServerChannel {
    // bootstrap option for the dedicated voice-ALPN endpoint
    public static final ChannelOption<Boolean> VOICE_MODE = ChannelOption.valueOf("e4all:voice_mode");

    private final ChannelConfig config = new DefaultChannelConfig(this) {
        @Override
        public <T> boolean setOption(ChannelOption<T> option, T value) {
            if (option == VOICE_MODE) {
                voiceMode = Boolean.TRUE.equals(value);
                return true;
            }
            return super.setOption(option, value);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getOption(ChannelOption<T> option) {
            if (option == VOICE_MODE) {
                return (T) Boolean.valueOf(voiceMode);
            }
            return super.getOption(option);
        }
    };
    Endpoint endpoint;
    Thread dispatcher;
    volatile boolean closed = false;
    private final AtomicBoolean acceptInFlight = new AtomicBoolean(false);
    boolean voiceMode = false;
    private long lastEndpointErrorChatMs = 0L;
    private volatile java.util.function.Supplier<link.e4all.auth.PasswordAuthGate> hostPasswordGateSupplier;

    /** Sets the per-session password gate supplier; used only for game (not voice) children. */
    public void setHostPasswordGateSupplier(java.util.function.Supplier<link.e4all.auth.PasswordAuthGate> supplier) {
        this.hostPasswordGateSupplier = supplier;
    }

    @Override
    protected boolean isCompatible(EventLoop loop) {
        return true;
    }

    @Override
    protected SocketAddress localAddress0() {
        return new DialtoneAddress(endpoint.address(), voiceMode ? DialtoneAddress.VOICE_ALPN : DialtoneAddress.GAME_ALPN);
    }

    public Endpoint getEndpoint() {
        return endpoint;
    }

    @Override
    protected void doBind(SocketAddress localAddress) throws Exception {
        if (AndroidDetector.isAndroid() && !AndroidNatives.hasIrohNative()) {
            E4allClient.LOGGER.warn("e4all: Dialtone (iroh) unavailable on Android: no Bionic iroh native bundled.");
            throw new UnsupportedOperationException("Dialtone is not supported on Android without a Bionic iroh native");
        }
        if (!AndroidDetector.isAndroid() && !DesktopNatives.isLoaded()) {
            throw new UnsupportedOperationException("e4all desktop native is unavailable; run /e4all doctor for details");
        }
        if (config.getOption(VOICE_MODE) != null) {
            voiceMode = Boolean.TRUE.equals(config.getOption(VOICE_MODE));
        }
        if (voiceMode) {
            this.endpoint = new Endpoint(new byte[][]{DialtoneAddress.VOICE_ALPN.getBytes(StandardCharsets.UTF_8)});
            E4allClient.LOGGER.info("e4all voice: direct-only voice endpoint bound (ALPN: {})", DialtoneAddress.VOICE_ALPN);
        } else {
            this.endpoint = new Endpoint(new byte[][]{DialtoneAddress.GAME_ALPN.getBytes(StandardCharsets.UTF_8)});
        }
        this.dispatcher = new Thread(() -> {
                while (!closed && endpoint != null) {
                    try {
                        Endpoint ep = endpoint;
                        if (ep == null || closed) break;
                        Runnable polled = ep.pollCallbackLoop();
                        if (polled != null) {
                            polled.run();
                        }
                    } catch (NativeException e) {
                        if (closed || endpoint == null) break;
                        E4allClient.LOGGER.debug("e4all voice: server native poll notice: {}", e.getMessage());
                    } catch (Throwable e) {
                        if (closed || endpoint == null) break;
                        E4allClient.LOGGER.debug("e4all voice: server endpoint poll error, continuing", e);
                    }
                }
        }, "Dialtone Server Dispatcher");
        this.dispatcher.setDaemon(true);
        this.dispatcher.start();
        pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
                reportEndpointError(cause);
            }
        });
        endpoint.watchAddress(new Resolvable<>() {
            @Override
            public void resolve(String addr) {
                if (addr != null) {
                    E4allClient.LOGGER.info("got new session ticket (length={})", addr.length());
                    eventLoop().execute(() -> pipeline().fireUserEventTriggered(new DialtoneAddress(addr, voiceMode ? DialtoneAddress.VOICE_ALPN : DialtoneAddress.GAME_ALPN)));
                }
            }

            @Override
            public void reject(Throwable throwable) {
                E4allClient.LOGGER.warn("Dialtone address watch rejected", throwable);
            }
        });
    }

    @Override
    protected void doClose() {
        if (closed) {
            return;
        }
        closed = true;
        final Thread dispatcherRef = dispatcher;
        dispatcher = null;
        try {
            if (endpoint != null) {
                final Endpoint endpointRef = endpoint;
                endpoint = null;
                endpointRef.closeAsync().thenRun(() -> {
                    try {
                        endpointRef.close();
                    } catch (Throwable e) {
                        E4allClient.LOGGER.warn("Error during endpoint close", e);
                    }
                    if (dispatcherRef != null) {
                        dispatcherRef.interrupt();
                    }
                });
            } else {
                if (dispatcherRef != null) {
                    dispatcherRef.interrupt();
                }
            }
        } catch (Throwable e) {
            E4allClient.LOGGER.warn("Error during async endpoint close", e);
            endpoint = null;
            if (dispatcherRef != null) {
                dispatcherRef.interrupt();
            }
        }
    }

    @Override
    protected void doBeginRead() throws Exception {
        if (endpoint == null || closed) return;
        if (!acceptInFlight.compareAndSet(false, true)) return;
        final Endpoint activeEndpoint = endpoint;
        activeEndpoint.accept().thenAccept(preconn -> {
            acceptInFlight.set(false);
            if (closed) {
                preconn.thenAccept(conn -> {
                    try {
                        conn.close(0, new byte[0]);
                    } catch (Throwable ignored) {}
                });
                return;
            }
            E4allClient.LOGGER.debug("preconn accepted, dialtone child registered");
            var channel = new DialtoneChannel(this);
            eventLoop().execute(() -> {
                if (closed) {
                    channel.closed = true;
                    return;
                }
                pipeline().fireChannelRead(channel);
                pipeline().fireChannelReadComplete();
                if (!closed && config().isAutoRead()) {
                    try {
                        doBeginRead();
                    } catch (Exception e) {
                        pipeline().fireExceptionCaught(e);
                    }
                }
            });
            preconn.thenAccept(conn -> {
                if (closed || channel.closed) {
                    try {
                        conn.close(0, new byte[0]);
                    } catch (Throwable ignored) {}
                    return;
                }
                E4allClient.LOGGER.info("conn accepted, dialtone child pre-active");
                channel.connection = conn;
                conn.acceptBi().thenAccept(bidi -> {
                    if (closed || channel.closed) {
                        try {
                            bidi.close();
                        } catch (Throwable ignored) {}
                        return;
                    }
                    E4allClient.LOGGER.info("bidi accepted, dialtone child active");
                    channel.stream = bidi;
                    link.e4all.auth.PasswordAuthGate gate = (!voiceMode && hostPasswordGateSupplier != null)
                            ? hostPasswordGateSupplier.get()
                            : null;
                    channel.setHostPasswordGate(gate);
                    channel.eventLoop().execute(() -> channel.activateAfterOptionalHostAuth(gate));
                }).exceptionally(biErr -> {
                    E4allClient.LOGGER.warn("Failed to accept bidirectional stream", biErr);
                    channel.eventLoop().execute(() -> channel.pipeline().fireChannelInactive());
                    return null;
                });
            }).exceptionally(e -> {
                channel.eventLoop().execute(() -> channel.pipeline().fireChannelInactive());
                if (isIncomingHandshakeRejection(e)) {
                    E4allClient.LOGGER.debug("e4all {}: ignored rejected incoming preconn handshake: {}",
                            voiceMode ? "voice" : "game", e == null ? "unknown" : e.getMessage());
                } else {
                    E4allClient.LOGGER.warn("e4all {}: incoming preconn failed: {}",
                            voiceMode ? "voice" : "game", e == null ? "unknown" : e.toString());
                }
                return null;
            });
        }).exceptionally(e -> {
            acceptInFlight.set(false);
            if (!closed) {
                eventLoop().execute(() -> pipeline().fireExceptionCaught(e));
            }
            return null;
        });
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public boolean isOpen() {
        return !closed;
    }

    @Override
    public boolean isActive() {
        return !closed && endpoint != null;
    }

    private static boolean isIncomingHandshakeRejection(Throwable cause) {
        Throwable cur = cause;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("error 120")
                        || lower.contains("peer doesn't support any known protocol")
                        || lower.contains("cryptographic handshake failed")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private void reportEndpointError(Throwable cause) {
        if (isIncomingHandshakeRejection(cause)) {
            E4allClient.LOGGER.debug("e4all {}: ignored incoming handshake rejection: {}",
                    voiceMode ? "voice" : "game", cause == null ? "unknown" : cause.getMessage());
            return;
        }
        E4allClient.LOGGER.warn("e4all {}: dialtone endpoint error: {}",
                voiceMode ? "voice" : "game", cause == null ? "unknown" : cause.toString());
        try {
            if (!Agnos.isClient()) return;
            if (!voiceMode) return;
            if (!link.e4all.voice.HostVoiceNegotiator.INSTANCE.hasOpenVoiceSession()) {
                // Ignore stale endpoint failures when no voice session is active.
                E4allClient.LOGGER.debug("e4all voice: ignoring voice endpoint error with no active voice session");
                return;
            }
            Throwable nativeCause = cause;
            while (nativeCause != null && !(nativeCause instanceof NativeException)) {
                nativeCause = nativeCause.getCause();
            }
            if (nativeCause == null) return;
            long now = System.currentTimeMillis();
            if (now - lastEndpointErrorChatMs < 60_000L) return;
            lastEndpointErrorChatMs = now;
            String detail = nativeCause.getMessage() == null
                    ? nativeCause.getClass().getSimpleName()
                    : nativeCause.getMessage();
            Mirror.addMessage(Mirror.style(
                    Mirror.translatable("text.e4all_minecraft.voice.endpointLost", detail),
                    ChatFormatting.RED, null, null, null));
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: could not report dialtone endpoint error", t);
        }
    }
}
