package link.e4all.dialtone;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import link.e4all.natives.DesktopNatives;
import link.e4mc.iroh.Endpoint;
import link.e4mc.iroh.NativeException;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

public class DialtoneAmbientSession {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    public static final DialtoneAmbientSession INSTANCE = new DialtoneAmbientSession();

    public final EventLoopGroup group = new LocalEventLoopGroup(
            0, new DefaultThreadFactory("e4all-dialtone", true));
    volatile Endpoint endpoint;
    volatile Thread dispatcher;
    private CompletableFuture<Void> closeFuture = CompletableFuture.completedFuture(null);

    private DialtoneAmbientSession() {
    }

    public Endpoint getEndpoint() {
        return endpoint;
    }

    public boolean isStarted() {
        return endpoint != null;
    }

    public synchronized Endpoint getOrStart() throws Exception {
        if (endpoint != null) {
            return endpoint;
        }
        if (!closeFuture.isDone()) {
            throw new IllegalStateException("Dialtone endpoint shutdown is still in progress");
        }
        if (!DesktopNatives.ensureIrohLoaded()) {
            String err = DesktopNatives.lastError();
            LOGGER.warn("e4all: Dialtone unavailable because the desktop iroh native is not ready: {}", err);
            throw new UnsupportedOperationException("e4all desktop native is unavailable: " + err);
        }
        LOGGER.info("Starting DialtoneAmbientSession!");
        final Endpoint createdEndpoint = new Endpoint(
                new byte[][]{DialtoneAddress.GAME_ALPN.getBytes(StandardCharsets.UTF_8)},
                DialtoneRelayMap.getRelayMap());
        Thread createdDispatcher = new Thread(() -> {
            try {
                while (endpoint == createdEndpoint) {
                    try {
                        Runnable polled = createdEndpoint.pollCallbackLoop();
                        if (polled != null) {
                            polled.run();
                        }
                    } catch (NativeException e) {
                        if (endpoint != createdEndpoint) {
                            break;
                        }
                        LOGGER.error(e, "poll exc, stopping");
                        break;
                    } catch (Throwable e) {
                        if (endpoint != createdEndpoint) {
                            break;
                        }
                        LOGGER.error(e, "poll exc, continuing");
                    }
                }
            } finally {
                cleanupDeadDispatcher(createdEndpoint);
            }
        }, "Dialtone Session Dispatcher");
        createdDispatcher.setDaemon(true);
        this.endpoint = createdEndpoint;
        this.dispatcher = createdDispatcher;
        createdDispatcher.start();
        return createdEndpoint;
    }

    private synchronized void cleanupDeadDispatcher(Endpoint failedEndpoint) {
        if (this.endpoint != failedEndpoint) {
            return;
        }
        this.endpoint = null;
        this.dispatcher = null;
        try {
            failedEndpoint.close();
        } catch (Throwable t) {
            LOGGER.debug(t, "Error closing failed DialtoneAmbientSession endpoint");
        }
    }

    public synchronized void stop() {
        final Endpoint endpointRef = endpoint;
        final Thread dispatcherRef = dispatcher;
        endpoint = null;
        dispatcher = null;

        if (endpointRef != null) {
            try {
                closeFuture = endpointRef.closeAsync().handle((ignored, failure) -> {
                    if (failure != null) {
                        LOGGER.warn(failure, "Error closing DialtoneAmbientSession endpoint asynchronously");
                    }
                    try {
                        endpointRef.close();
                    } catch (Throwable e) {
                        LOGGER.warn(e, "Error during endpoint final close");
                    }
                    if (dispatcherRef != null) {
                        dispatcherRef.interrupt();
                    }
                    return null;
                });
            } catch (Throwable e) {
                LOGGER.warn(e, "Error closing DialtoneAmbientSession endpoint");
                try {
                    endpointRef.close();
                } catch (Throwable e2) {
                    LOGGER.warn(e2, "Error during fallback endpoint close");
                }
                if (dispatcherRef != null) {
                    dispatcherRef.interrupt();
                }
                closeFuture = CompletableFuture.completedFuture(null);
            }
        } else if (dispatcherRef != null) {
            dispatcherRef.interrupt();
        }
    }
}
