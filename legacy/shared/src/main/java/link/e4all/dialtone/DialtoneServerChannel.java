package link.e4all.dialtone;

import io.netty.channel.AbstractServerChannel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelOption;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import link.e4all.natives.DesktopNatives;
import link.e4mc.iroh.Endpoint;
import link.e4mc.iroh.NativeException;
import link.e4mc.iroh.Resolvable;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

public class DialtoneServerChannel extends AbstractServerChannel {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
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

    @Override
    protected boolean isCompatible(EventLoop loop) {
        return true;
    }

    @Override
    protected SocketAddress localAddress0() {
        return endpoint != null ? new DialtoneAddress(endpoint.address(), voiceMode ? DialtoneAddress.VOICE_ALPN : DialtoneAddress.GAME_ALPN) : null;
    }

    public Endpoint getEndpoint() {
        return endpoint;
    }

    @Override
    protected void doBind(SocketAddress localAddress) throws Exception {
        if (!DesktopNatives.ensureIrohLoaded()) {
            throw new UnsupportedOperationException("e4all desktop native is unavailable: " + DesktopNatives.lastError());
        }
        if (config.getOption(VOICE_MODE) != null) {
            voiceMode = Boolean.TRUE.equals(config.getOption(VOICE_MODE));
        }
        String[] relayMap;
        try {
            relayMap = DialtoneRelayMap.getRelayMap();
        } catch (Throwable t) {
            LOGGER.warn(t, "e4all: failed to fetch relay map, using default relay list");
            relayMap = DialtoneRelayMap.getDefaultRelayMap();
        }
        String alpn = voiceMode ? DialtoneAddress.VOICE_ALPN : DialtoneAddress.GAME_ALPN;
        this.endpoint = new Endpoint(
                new byte[][]{alpn.getBytes(StandardCharsets.UTF_8)},
                relayMap);
        if (voiceMode) {
            LOGGER.info("e4all voice: voice endpoint bound (ALPN: {})", alpn);
        }
        this.dispatcher = new Thread(() -> {
            while (!closed && endpoint != null) {
                try {
                    Endpoint ep = endpoint;
                    if (ep == null || closed) {
                        break;
                    }
                    Runnable polled = ep.pollCallbackLoop();
                    if (polled != null) {
                        polled.run();
                    }
                } catch (NativeException e) {
                    if (closed || endpoint == null) {
                        break;
                    }
                    LOGGER.debug("e4all: server native poll notice: {}", e.getMessage());
                } catch (Throwable e) {
                    if (closed || endpoint == null) {
                        break;
                    }
                    LOGGER.debug(e, "e4all: server endpoint poll error, continuing");
                }
            }
        }, "Dialtone Server Dispatcher");
        this.dispatcher.setDaemon(true);
        this.dispatcher.start();

        final String activeAlpn = alpn;
        endpoint.watchAddress(new Resolvable<String>() {
            @Override
            public void resolve(String addr) {
                if (addr != null && !closed) {
                    LOGGER.info("got new session ticket (length={})", addr.length());
                    eventLoop().execute(() -> pipeline().fireUserEventTriggered(
                            new DialtoneAddress(addr, activeAlpn)));
                }
            }

            @Override
            public void reject(Throwable throwable) {
                LOGGER.warn(throwable, "Dialtone address watch rejected");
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
                endpointRef.closeAsync().handle((ignored, failure) -> {
                    if (failure != null) {
                        LOGGER.warn(failure, "Error during async endpoint close");
                    }
                    try {
                        endpointRef.close();
                    } catch (Throwable e) {
                        LOGGER.warn(e, "Error during endpoint close");
                    }
                    if (dispatcherRef != null) {
                        dispatcherRef.interrupt();
                    }
                    return null;
                });
            } else if (dispatcherRef != null) {
                dispatcherRef.interrupt();
            }
        } catch (Throwable e) {
            LOGGER.warn(e, "Error during async endpoint close");
            endpoint = null;
            if (dispatcherRef != null) {
                dispatcherRef.interrupt();
            }
        }
    }

    @Override
    protected void doBeginRead() {
        if (endpoint == null || closed) {
            return;
        }
        if (!acceptInFlight.compareAndSet(false, true)) {
            return;
        }
        final Endpoint activeEndpoint = endpoint;
        activeEndpoint.accept().thenAccept(preconn -> {
            acceptInFlight.set(false);
            if (closed) {
                preconn.thenAccept(conn -> {
                    try {
                        conn.close(0, new byte[0]);
                    } catch (Throwable ignored) {
                    }
                });
                return;
            }
            LOGGER.debug("preconn accepted, dialtone child registered");
            final DialtoneChannel channel = new DialtoneChannel(this);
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
                    } catch (Throwable ignored) {
                    }
                    return;
                }
                LOGGER.info("conn accepted, dialtone child pre-active");
                channel.connection = conn;
                conn.acceptBi().thenAccept(bidi -> {
                    if (closed || channel.closed) {
                        try {
                            bidi.close();
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    LOGGER.info("bidi accepted, dialtone child active");
                    channel.stream = bidi;
                    channel.eventLoop().execute(() -> channel.pipeline().fireChannelActive());
                }).exceptionally(biErr -> {
                    LOGGER.warn(biErr, "Failed to accept bidirectional stream");
                    channel.eventLoop().execute(() -> channel.pipeline().fireChannelInactive());
                    return null;
                });
            }).exceptionally(e -> {
                channel.eventLoop().execute(() -> channel.pipeline().fireChannelInactive());
                if (isIncomingHandshakeRejection(e)) {
                    LOGGER.debug("e4all {}: ignored rejected incoming preconn handshake: {}",
                            voiceMode ? "voice" : "game", e == null ? "unknown" : e.getMessage());
                } else {
                    LOGGER.warn("e4all {}: incoming preconn failed: {}",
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
}
