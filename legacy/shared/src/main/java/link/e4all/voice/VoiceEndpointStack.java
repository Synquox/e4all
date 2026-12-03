package link.e4all.voice;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneRelayMap;
import link.e4all.natives.DesktopNatives;
import link.e4mc.iroh.Endpoint;
import link.e4mc.iroh.NativeException;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.nio.charset.StandardCharsets;

// Client-side voice endpoint for Dialtone P2P voice
public final class VoiceEndpointStack {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    public static final VoiceEndpointStack INSTANCE = new VoiceEndpointStack();

    private final EventLoopGroup group = new LocalEventLoopGroup(1,
            new DefaultThreadFactory("e4all-voice-client", true));
    private volatile Endpoint endpoint;
    private volatile Thread dispatcher;

    private VoiceEndpointStack() {}

    public EventLoopGroup group() {
        return group;
    }

    public synchronized Endpoint getOrCreate() throws Exception {
        if (endpoint != null) {
            return endpoint;
        }
        if (!DesktopNatives.ensureIrohLoaded()) {
            throw new UnsupportedOperationException("e4all desktop native is unavailable: " + DesktopNatives.lastError());
        }
        LOGGER.info("e4all voice: starting voice endpoint");
        String[] relayMap;
        try {
            relayMap = DialtoneRelayMap.getRelayMap();
        } catch (Throwable t) {
            LOGGER.warn(t, "e4all voice: failed to fetch relay map, using default relay list");
            relayMap = DialtoneRelayMap.getDefaultRelayMap();
        }
        final Endpoint created = new Endpoint(
                new byte[][]{DialtoneAddress.VOICE_ALPN.getBytes(StandardCharsets.UTF_8)},
                relayMap);
        Thread createdDispatcher = new Thread(() -> {
            while (endpoint == created) {
                try {
                    Runnable polled = created.pollCallbackLoop();
                    if (polled != null) {
                        polled.run();
                    }
                } catch (NativeException e) {
                    if (endpoint != created) break;
                    LOGGER.debug("e4all voice: client native poll notice: {}", e.getMessage());
                } catch (Throwable e) {
                    if (endpoint != created) break;
                    LOGGER.debug(e, "e4all voice: client endpoint poll error, continuing");
                }
            }
        }, "e4all-voice-endpoint");
        createdDispatcher.setDaemon(true);
        this.endpoint = created;
        this.dispatcher = createdDispatcher;
        createdDispatcher.start();
        return created;
    }

    public synchronized void stop() {
        final Endpoint endpointRef = endpoint;
        final Thread dispatcherRef = dispatcher;
        endpoint = null;
        dispatcher = null;
        if (endpointRef != null) {
            try {
                endpointRef.closeAsync().handle((ignored, failure) -> {
                    if (failure != null) {
                        LOGGER.warn(failure, "e4all voice: error during async endpoint close");
                    }
                    try {
                        endpointRef.close();
                    } catch (Throwable e) {
                        LOGGER.warn(e, "e4all voice: error during endpoint final close");
                    }
                    if (dispatcherRef != null) {
                        dispatcherRef.interrupt();
                    }
                    return null;
                });
            } catch (Throwable e) {
                LOGGER.warn(e, "e4all voice: error closing voice endpoint");
                try {
                    endpointRef.close();
                } catch (Throwable ignored) {}
                if (dispatcherRef != null) {
                    dispatcherRef.interrupt();
                }
            }
        } else if (dispatcherRef != null) {
            dispatcherRef.interrupt();
        }
    }
}
