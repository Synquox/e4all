package link.e4all.dialtone;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.util.concurrent.ScheduledFuture;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DialtoneConnectHelper {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final long DIRECT_CONNECT_TIMEOUT_MS = 15_000L;

    private DialtoneConnectHelper() {
    }

    public static ChannelFuture withDirectOnlyTimeout(final ChannelFuture directFuture) {
        final EventLoop eventLoop = directFuture.channel().eventLoop();
        final DefaultChannelPromise result = new DefaultChannelPromise(directFuture.channel(), eventLoop);
        final AtomicBoolean timedOut = new AtomicBoolean(false);

        final ScheduledFuture<?> timeout = eventLoop.schedule(() -> {
            if (directFuture.isDone() || result.isDone()) {
                return;
            }
            timedOut.set(true);
            String msg = "Direct P2P connection timed out after " + DIRECT_CONNECT_TIMEOUT_MS
                    + " ms (relays are disabled). If the host is on a mobile hotspot/CGNAT and you are on a different IPv4-only network, direct P2P cannot punch through without IPv6, UPnP/NAT-PMP/PCP, or UDP port forwarding.";
            LOGGER.warn("e4all: {}", msg);
            // fail promise before closing so ConnectScreen doesn't hit an NPE
            result.tryFailure(new IOException(msg));
            try {
                directFuture.cancel(false);
                directFuture.channel().close();
            } catch (Throwable ignored) {
            }
        }, DIRECT_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

        directFuture.addListener((ChannelFutureListener) f -> {
            try {
                if (!timeout.isDone()) {
                    timeout.cancel(false);
                }
            } catch (Throwable ignored) {
            }
            if (f.isSuccess()) {
                if (timedOut.get() || result.isDone()) {
                    try {
                        directFuture.channel().close();
                    } catch (Throwable ignored) {
                    }
                    return;
                }
                LOGGER.info("e4all: Direct P2P game connection established (no relay)");
                result.trySuccess();
            } else {
                if (timedOut.get() || result.isDone()) {
                    return;
                }
                Throwable cause = f.cause();
                String detail = describeConnectFailure(cause);
                LOGGER.warn("e4all: Direct P2P connection failed (relays are disabled): {}", detail);
                result.tryFailure(ensureNonNullMessage(cause, detail));
                try {
                    directFuture.channel().close();
                } catch (Throwable ignored) {
                }
            }
        });
        return result;
    }

    private static String describeConnectFailure(Throwable cause) {
        if (cause == null) {
            return "Direct P2P connection failed (relays are disabled).";
        }
        String msg = cause.getMessage();
        if (msg != null && !msg.trim().isEmpty()) {
            return msg;
        }
        Throwable curr = cause.getCause();
        while (curr != null) {
            String nested = curr.getMessage();
            if (nested != null && !nested.trim().isEmpty()) {
                return nested;
            }
            curr = curr.getCause();
        }
        return cause instanceof ClosedChannelException
                ? "Direct P2P connection closed before establishing (relays are disabled)."
                : "Direct P2P connection failed (" + cause.getClass().getSimpleName() + "; relays are disabled).";
    }

    private static Throwable ensureNonNullMessage(Throwable cause, String fallbackDetail) {
        if (cause != null && cause.getMessage() != null && !cause.getMessage().trim().isEmpty()) {
            return cause;
        }
        IOException wrapped = new IOException(fallbackDetail);
        if (cause != null) {
            wrapped.initCause(cause);
        }
        return wrapped;
    }

    @Deprecated
    public static ChannelFuture withRelayFallback(
            final ChannelFuture directFuture,
            final SocketAddress relayAddress,
            final Class<? extends Channel> originalChannelClass,
            final EventLoopGroup originalGroup,
            final ChannelHandler originalHandler,
            final Object connectionObj,
            final Runnable onRelayFallback) {
        return withDirectOnlyTimeout(directFuture);
    }
}
