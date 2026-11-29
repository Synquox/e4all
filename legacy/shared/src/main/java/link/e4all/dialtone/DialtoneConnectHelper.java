package link.e4all.dialtone;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.util.concurrent.ScheduledFuture;
import link.e4all.DialtoneConnectionExtensions;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.net.SocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DialtoneConnectHelper {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final long FALLBACK_TIMEOUT_MS = 15_000L;

    private DialtoneConnectHelper() {
    }

    public static ChannelFuture withRelayFallback(
            final ChannelFuture directFuture,
            final SocketAddress relayAddress,
            final Class<? extends Channel> originalChannelClass,
            final EventLoopGroup originalGroup,
            final ChannelHandler originalHandler,
            final Object connectionObj,
            final Runnable onRelayFallback) {
        if (originalChannelClass == null || originalGroup == null || originalHandler == null) {
            LOGGER.warn("e4all: missing Minecraft connection setup for relay fallback (channel={}, group={}, handler={})",
                    originalChannelClass != null, originalGroup != null, originalHandler != null);
            return directFuture;
        }
        final EventLoop eventLoop = directFuture.channel().eventLoop();
        final DefaultChannelPromise result = new DefaultChannelPromise(directFuture.channel(), eventLoop);
        final AtomicBoolean fallbackStarted = new AtomicBoolean(false);

        final Runnable startFallback = () -> {
            if (!fallbackStarted.compareAndSet(false, true)) {
                return;
            }
            LOGGER.info("e4all: Dialtone game connection failed; retrying through the e4mc relay");
            if (onRelayFallback != null) {
                try {
                    onRelayFallback.run();
                } catch (Throwable ignored) {
                }
            }
            try {
                try {
                    if (directFuture.channel().pipeline().get("packet_handler") != null) {
                        directFuture.channel().pipeline().remove("packet_handler");
                    }
                } catch (Throwable ignored) {
                }
                if (connectionObj instanceof DialtoneConnectionExtensions) {
                    ((DialtoneConnectionExtensions) connectionObj).e4all$setAllowReattach(true);
                }
                @SuppressWarnings("unchecked")
                Class<? extends Channel> vanillaChannelClass = (Class<? extends Channel>) originalChannelClass;
                Bootstrap fallbackBootstrap = new Bootstrap()
                        .group(originalGroup)
                        .channel(vanillaChannelClass)
                        .handler(originalHandler);
                ChannelFuture fallback = fallbackBootstrap.connect(relayAddress);
                fallback.addListener((ChannelFutureListener) f -> {
                    if (connectionObj instanceof DialtoneConnectionExtensions) {
                        ((DialtoneConnectionExtensions) connectionObj).e4all$setAllowReattach(false);
                    }
                    if (f.isSuccess()) {
                        LOGGER.info("e4all: connected through the relay after Dialtone failed");
                        result.trySuccess();
                    } else {
                        LOGGER.warn(f.cause(), "e4all: relay fallback also failed");
                        result.tryFailure(f.cause());
                    }
                });
            } catch (Throwable t) {
                if (connectionObj instanceof DialtoneConnectionExtensions) {
                    ((DialtoneConnectionExtensions) connectionObj).e4all$setAllowReattach(false);
                }
                LOGGER.warn(t, "e4all: could not prepare the relay fallback connect");
                result.tryFailure(t);
            }
        };

        final ScheduledFuture<?> timeout = eventLoop.schedule(() -> {
            if (directFuture.isDone() || result.isDone()) {
                return;
            }
            LOGGER.warn("e4all: direct connection did not complete within {} ms, falling back to the relay", FALLBACK_TIMEOUT_MS);
            try {
                directFuture.cancel(false);
                directFuture.channel().close();
            } catch (Throwable ignored) {
            }
            startFallback.run();
        }, FALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);

        directFuture.addListener((ChannelFutureListener) f -> {
            try {
                if (!timeout.isDone()) {
                    timeout.cancel(false);
                }
            } catch (Throwable ignored) {
            }
            if (f.isSuccess()) {
                LOGGER.info("e4all: Dialtone game connection established");
                result.trySuccess();
            } else {
                LOGGER.warn("e4all: direct connection failed ({}), falling back to the relay", String.valueOf(f.cause()));
                try {
                    directFuture.channel().close();
                } catch (Throwable ignored) {
                }
                startFallback.run();
            }
        });
        return result;
    }
}
