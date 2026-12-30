package link.e4all.dialtone;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import link.e4all.Config;
import link.e4all.E4allClient;
import link.e4all.Mirror;
import link.e4all.p2p.ConnectionDiagnostics;
import link.e4all.p2p.GuestJoinAttempt;
import link.e4all.p2p.HolePunchCoordinator;
import link.e4all.p2p.JoinStateMachine;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

public final class DirectConnectHelper {
    private DirectConnectHelper() {}

    public static ChannelFuture wrap(
            Bootstrap bootstrap,
            DialtoneAddress dialtoneAddress,
            ChannelFuture directFuture
    ) {
        final String ticket = dialtoneAddress.actualAddress;
        final String alpn = dialtoneAddress.alpn;
        final char[] savedPassword = dialtoneAddress.authPassword == null
                ? null
                : Arrays.copyOf(dialtoneAddress.authPassword, dialtoneAddress.authPassword.length);
        final long initialContextId = GuestJoinAttempt.contextForTicket(ticket);
        final EventLoop eventLoop = directFuture.channel().eventLoop();
        final DefaultChannelPromise result = new DefaultChannelPromise(directFuture.channel(), eventLoop);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean passwordWiped = new AtomicBoolean(false);
        final AtomicLong activeContextId = new AtomicLong(initialContextId);
        final AtomicReference<ChannelFuture> activeFuture = new AtomicReference<>(directFuture);
        final AtomicReference<ScheduledFuture<?>> activeTimeout = new AtomicReference<>();
        final AtomicReference<Throwable> lastFailure = new AtomicReference<>();
        long configuredTimeoutMs = 15_000L;
        try {
            configuredTimeoutMs = Math.max(1_000L, Math.min(120_000L,
                    Config.INSTANCE.directConnectTimeoutMs.value()));
        } catch (Throwable ignored) {}
        final long baseTimeoutMs = configuredTimeoutMs;

        final Runnable wipePassword = () -> {
            if (savedPassword != null && passwordWiped.compareAndSet(false, true)) {
                Arrays.fill(savedPassword, '\0');
            }
        };

        final BiConsumer<Throwable, Boolean> cleanupAndFail = (failure, cancelled) -> {
            if (!finalized.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> oldTimeout = activeTimeout.getAndSet(null);
            if (oldTimeout != null) {
                try { oldTimeout.cancel(false); } catch (Throwable ignored) {}
            }
            long ctx = activeContextId.getAndSet(0L);
            if (ctx > 0L) {
                GuestJoinAttempt.unbindTicket(ticket, ctx);
            }
            Throwable toReport = failure;
            if (toReport == null && !cancelled) {
                ConnectionDiagnostics.Diagnosis diagnosis =
                        ConnectionDiagnostics.diagnoseForTicket(ticket, null, true);
                toReport = new IOException(diagnosis.message());
            }
            ConnectionDiagnostics.clearContext(ticket);
            HolePunchCoordinator.clearPendingGuestPunch(ticket);
            wipePassword.run();
            if (cancelled) {
                result.tryFailure(new IOException(tr(
                        "text.e4all_minecraft.direct.cancelled",
                        "Connection cancelled.")));
            } else {
                result.tryFailure(toReport);
            }
            ChannelFuture current = activeFuture.get();
            if (current != null) {
                try {
                    current.cancel(false);
                    current.channel().close();
                } catch (Throwable ignored) {}
            }
        };

        final class RunBinder {
            void bind(long runContextId, int runIndex, ChannelFuture runFuture) {
                if (finalized.get() || result.isDone()) {
                    try {
                        runFuture.cancel(false);
                        runFuture.channel().close();
                    } catch (Throwable ignored) {}
                    return;
                }
                activeContextId.set(runContextId);
                activeFuture.set(runFuture);
                if (runContextId > 0L) {
                    GuestJoinAttempt.bindTicket(ticket, runContextId);
                }
                final long connectTimeoutMs = runContextId > 0L
                        ? GuestJoinAttempt.transportTimeoutMs(runContextId, baseTimeoutMs)
                        : baseTimeoutMs;
                final AtomicBoolean runDone = new AtomicBoolean(false);
                ScheduledFuture<?> timeout = eventLoop.schedule(() -> {
                    if (!runDone.compareAndSet(false, true) || finalized.get() || runFuture.isDone() || result.isDone()) {
                        return;
                    }
                    ConnectionDiagnostics.Diagnosis diagnosis =
                            ConnectionDiagnostics.diagnoseForTicket(ticket, null, true);
                    Throwable timeoutError = new IOException(diagnosis.message());
                    lastFailure.set(timeoutError);
                    boolean canRetryInPlace = runContextId > 0L && runIndex == 1 && !runFuture.channel().isActive();
                    E4allClient.LOGGER.warn("e4all: Direct P2P connection timed out after {} ms (attempt={}, reason={}, relays are disabled).",
                            connectTimeoutMs, runIndex, diagnosis.reason());
                    try {
                        runFuture.cancel(false);
                        runFuture.channel().close();
                    } catch (Throwable ignored) {}
                    if (canRetryInPlace) {
                        GuestJoinAttempt.transportFailed(
                                runContextId, JoinStateMachine.FailureKind.TIMEOUT);
                    } else {
                        cleanupAndFail.accept(timeoutError, false);
                        if (runContextId > 0L) {
                            GuestJoinAttempt.transportFailed(
                                    runContextId, JoinStateMachine.FailureKind.TIMEOUT);
                        }
                    }
                }, connectTimeoutMs, TimeUnit.MILLISECONDS);
                ScheduledFuture<?> previousTimeout = activeTimeout.getAndSet(timeout);
                if (previousTimeout != null && previousTimeout != timeout) {
                    try { previousTimeout.cancel(false); } catch (Throwable ignored) {}
                }

                runFuture.addListener(f -> {
                    if (!runDone.compareAndSet(false, true)) {
                        return;
                    }
                    try {
                        if (!timeout.isDone()) timeout.cancel(false);
                    } catch (Throwable ignored) {}
                    if (f.isSuccess()) {
                        if (!finalized.compareAndSet(false, true)) {
                            try { runFuture.channel().close(); } catch (Throwable ignored) {}
                            return;
                        }
                        long ctx = activeContextId.getAndSet(0L);
                        ConnectionDiagnostics.clearContext(ticket);
                        HolePunchCoordinator.clearPendingGuestPunch(ticket);
                        wipePassword.run();
                        if (runIndex == 2) {
                            E4allClient.LOGGER.info("e4all: signaling-assisted direct P2P game connection established");
                        } else {
                            E4allClient.LOGGER.info("e4all: direct P2P game connection established");
                        }
                        result.trySuccess();
                        if (ctx > 0L) {
                            GuestJoinAttempt.unbindTicket(ticket, ctx);
                            GuestJoinAttempt.transportSucceeded(ctx);
                        }
                        return;
                    }
                    if (finalized.get() || result.isDone()) {
                        return;
                    }
                    Throwable cause = f.cause();
                    boolean cancelled = f.isCancelled();
                    String rawDetail = describeConnectFailure(cause);
                    ConnectionDiagnostics.Diagnosis diagnosis =
                            ConnectionDiagnostics.diagnoseForTicket(ticket, cause, false);
                    String userMessage = pickUserConnectError(cause, rawDetail, diagnosis);
                    Throwable wrapped = cancelled ? null : wrapWithUserMessage(cause, userMessage);
                    if (wrapped != null) {
                        lastFailure.set(wrapped);
                    }
                    JoinStateMachine.FailureKind kind = cancelled
                            ? JoinStateMachine.FailureKind.CANCELLED
                            : GuestJoinAttempt.classifyFailure(cause, false, diagnosis);
                    boolean canRetryInPlace = runContextId > 0L
                            && runIndex == 1
                            && !cancelled
                            && kind.automaticFallbackEligible()
                            && !runFuture.channel().isActive();
                    E4allClient.LOGGER.warn("e4all: direct P2P connection failed (attempt={}, reason={}, relays are disabled): {}",
                            runIndex, diagnosis.reason(), rawDetail);
                    try {
                        runFuture.channel().close();
                    } catch (Throwable ignored) {}
                    if (canRetryInPlace) {
                        GuestJoinAttempt.transportFailed(runContextId, kind);
                    } else {
                        cleanupAndFail.accept(wrapped, cancelled);
                        if (runContextId > 0L) {
                            GuestJoinAttempt.transportFailed(runContextId, kind);
                        }
                    }
                });
            }
        }

        final RunBinder binder = new RunBinder();

        result.addListener(rf -> {
            if (!rf.isCancelled()) {
                return;
            }
            long ctx = activeContextId.get();
            cleanupAndFail.accept(null, true);
            if (ctx > 0L) {
                GuestJoinAttempt.cancelContext(ctx);
            }
        });

        binder.bind(initialContextId, 1, directFuture);

        if (initialContextId > 0L) {
            GuestJoinAttempt.registerInPlaceTransport(
                    initialContextId,
                    new GuestJoinAttempt.InPlaceTransport() {
                        @Override
                        public void retry(long newContextId) {
                            Runnable launch = () -> {
                                if (finalized.get() || result.isDone()) {
                                    GuestJoinAttempt.transportLaunchFailed(
                                            newContextId, JoinStateMachine.FailureKind.CANCELLED);
                                    return;
                                }
                                long oldCtx = activeContextId.get();
                                if (oldCtx > 0L && oldCtx != newContextId) {
                                    GuestJoinAttempt.unbindTicket(ticket, oldCtx);
                                }
                                long remaining = GuestJoinAttempt.transportTimeoutMs(newContextId, baseTimeoutMs);
                                E4allClient.LOGGER.info("e4all: retrying direct P2P connection in-place with signaling-assisted candidates (remaining budget={} ms)",
                                        remaining);
                                DialtoneAddress retryAddr = new DialtoneAddress(ticket, alpn, savedPassword);
                                ChannelFuture secondFuture = bootstrap.connect(retryAddr);
                                binder.bind(newContextId, 2, secondFuture);
                            };
                            if (eventLoop.inEventLoop()) {
                                launch.run();
                            } else {
                                eventLoop.execute(launch);
                            }
                        }

                        @Override
                        public void fail(boolean cancelled) {
                            cleanupAndFail.accept(lastFailure.get(), cancelled);
                        }
                    });
        }
        return result;
    }

    private static String pickUserConnectError(
            Throwable cause,
            String rawDetail,
            ConnectionDiagnostics.Diagnosis diagnosis
    ) {
        if (cause != null && isAuthMessage(rawDetail)) {
            return rawDetail;
        }
        return diagnosis != null && diagnosis.message() != null && !diagnosis.message().isBlank()
                ? diagnosis.message()
                : rawDetail;
    }

    private static boolean isAuthMessage(String msg) {
        if (msg == null || msg.isBlank()) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("password") || lower.contains("too many password attempts");
    }

    private static Throwable wrapWithUserMessage(Throwable cause, String userMessage) {
        IOException wrapped = new IOException(userMessage);
        if (cause != null) {
            wrapped.initCause(cause);
        }
        return wrapped;
    }

    private static String describeConnectFailure(Throwable cause) {
        if (cause == null) {
            return tr(
                    "text.e4all_minecraft.direct.failed",
                    "Couldn't connect to the host directly. Try having the other player host, turning off any VPN, or asking for a new invite code.");
        }
        String msg = cause.getMessage();
        if (msg != null && !msg.isBlank()) {
            return msg;
        }
        Throwable curr = cause.getCause();
        while (curr != null) {
            String nested = curr.getMessage();
            if (nested != null && !nested.isBlank()) {
                return nested;
            }
            curr = curr.getCause();
        }
        return cause instanceof ClosedChannelException
                ? tr(
                        "text.e4all_minecraft.direct.closed",
                        "Connection closed before joining. Ask the host for a new invite code, or try having the other player host.")
                : tr(
                        "text.e4all_minecraft.direct.failedRetry",
                        "Couldn't connect directly. Try having the other player host, turning off any VPN, or using a different network.");
    }

    static String tr(String key, String fallback) {
        try {
            String resolved = Mirror.getString(Mirror.translatable(key));
            return (resolved == null || resolved.isBlank() || resolved.equals(key)) ? fallback : resolved;
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
