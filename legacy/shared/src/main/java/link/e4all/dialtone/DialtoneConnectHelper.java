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
import link.e4all.p2p.JoinStateMachine;
import link.e4all.p2p.LegacyHolePunchCoordinator;
import link.e4all.p2p.LegacyP2PConfig;
import link.e4all.p2p.LegacySignalingClient;
import link.e4mc.iroh.Endpoint;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class DialtoneConnectHelper {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final long DIRECT_CONNECT_TIMEOUT_MS = 15_000L;
    private static final ExecutorService SIGNALING_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "e4all-legacy-signaling-guest");
        t.setDaemon(true);
        return t;
    });

    private DialtoneConnectHelper() {
    }

    public static ChannelFuture connectDirectFirst(
            final Bootstrap bootstrap,
            final DialtoneTicketResolver.PendingTarget pending,
            final LegacyP2PConfig config
    ) {
        final long perRunTimeoutMs = config != null ? config.directConnectTimeoutMs : DIRECT_CONNECT_TIMEOUT_MS;
        final long thresholdMs = config != null ? config.directFirstSignalingThresholdMs : LegacyP2PConfig.DEFAULT_SIGNALING_THRESHOLD_MS;
        final long budgetMs = perRunTimeoutMs * 2L;
        final boolean signalingAvailable = config != null
                && config.signalingServiceUrl != null
                && pending != null
                && pending.sessionId != null;

        final JoinStateMachine sm = new JoinStateMachine(thresholdMs, budgetMs, signalingAvailable);
        final ChannelFuture firstFuture = bootstrap.connect(new DialtoneAddress(pending.ticket));
        final EventLoop eventLoop = firstFuture.channel().eventLoop();
        final DefaultChannelPromise result = new DefaultChannelPromise(firstFuture.channel(), eventLoop);

        final AtomicReference<ChannelFuture> activeFuture = new AtomicReference<ChannelFuture>(firstFuture);
        final AtomicReference<ScheduledFuture<?>> thresholdTask = new AtomicReference<ScheduledFuture<?>>();
        final AtomicReference<ScheduledFuture<?>> budgetTask = new AtomicReference<ScheduledFuture<?>>();
        final AtomicReference<ScheduledFuture<?>> runTimeoutTask = new AtomicReference<ScheduledFuture<?>>();
        final AtomicBoolean cleanedUp = new AtomicBoolean(false);
        final AtomicBoolean signalingDispatched = new AtomicBoolean(false);

        final Runnable cleanup = () -> {
            if (!cleanedUp.compareAndSet(false, true)) {
                return;
            }
            cancelFuture(thresholdTask.getAndSet(null));
            cancelFuture(budgetTask.getAndSet(null));
            cancelFuture(runTimeoutTask.getAndSet(null));
            LegacyHolePunchCoordinator.clearPendingGuestPunch(pending.ticket);
        };

        final Runnable cancelActiveTransport = () -> {
            ChannelFuture cf = activeFuture.get();
            if (cf != null) {
                try {
                    cf.cancel(false);
                    cf.channel().close();
                } catch (Throwable ignored) {
                }
            }
        };

        // Forward ConnectScreen / GuiConnecting cancel button to the state machine immediately.
        result.addListener((ChannelFutureListener) rf -> {
            if (rf.isCancelled()) {
                JoinStateMachine.Step step = sm.cancel(System.nanoTime());
                cleanup.run();
                if (step.action == JoinStateMachine.Action.CANCEL_TRANSPORT) {
                    cancelActiveTransport.run();
                }
            }
        });

        sm.beginDirect(System.nanoTime());

        final Runnable startSignalingAsync = () -> {
            if (!signalingAvailable || !signalingDispatched.compareAndSet(false, true) || sm.isTerminal()) {
                return;
            }
            final LegacySignalingClient client = new LegacySignalingClient(
                    config.signalingServiceUrl, 5_000, config.useInsecureTLS);
            SIGNALING_EXECUTOR.execute(() -> {
                if (sm.isTerminal()) {
                    return;
                }
                Endpoint ep = null;
                try {
                    ep = DialtoneAmbientSession.INSTANCE.getOrStart();
                } catch (Throwable ignored) {
                }
                LegacyHolePunchCoordinator.GuestPreparationResult prep = LegacyHolePunchCoordinator.prepareGuestJoin(
                        client,
                        pending.sessionId,
                        pending.ticket,
                        ep,
                        config.stunServers
                );
                if (sm.isTerminal()) {
                    LegacyHolePunchCoordinator.clearPendingGuestPunch(pending.ticket);
                    return;
                }
                eventLoop.execute(() -> {
                    JoinStateMachine.Step step = sm.signalingCompleted(prep.ok, prep.incompatible, System.nanoTime());
                    if (step.action == JoinStateMachine.Action.START_ADDITIONAL_RUN) {
                        startSecondRun(bootstrap, pending, sm, perRunTimeoutMs, eventLoop, result,
                                activeFuture, runTimeoutTask, cleanup, cancelActiveTransport);
                    } else if (step.terminal && !step.success) {
                        cleanup.run();
                        if (!result.isDone()) {
                            result.tryFailure(new IOException(describeFailure(null, step.failure == JoinStateMachine.FailureKind.TIMEOUT)));
                        }
                    }
                });
            });
        };

        // Shared budget timer
        budgetTask.set(eventLoop.schedule(() -> {
            JoinStateMachine.Step step = sm.budgetExpired(System.nanoTime());
            if (step.action == JoinStateMachine.Action.CANCEL_TRANSPORT) {
                cleanup.run();
                if (!result.isDone()) {
                    result.tryFailure(new IOException(describeFailure(null, true)));
                }
                cancelActiveTransport.run();
            }
        }, budgetMs, TimeUnit.MILLISECONDS));

        // Optional signaling threshold timer (never cancels the running direct attempt)
        if (signalingAvailable) {
            thresholdTask.set(eventLoop.schedule(() -> {
                JoinStateMachine.Step step = sm.thresholdElapsed(System.nanoTime());
                if (step.action == JoinStateMachine.Action.START_SIGNALING) {
                    LOGGER.debug("e4all: direct connect still pending after {} ms; starting signaling preparation in parallel.",
                            thresholdMs);
                    startSignalingAsync.run();
                }
            }, thresholdMs, TimeUnit.MILLISECONDS));
        }

        // Per-run timeout for attempt 1
        final long firstTimeout = Math.min(perRunTimeoutMs, Math.max(1L, sm.remainingBudgetMs(System.nanoTime())));
        runTimeoutTask.set(eventLoop.schedule(() -> {
            if (firstFuture.isDone() || sm.isTerminal()) {
                return;
            }
            JoinStateMachine.Step step = sm.runFailed(1, JoinStateMachine.FailureKind.TIMEOUT, System.nanoTime());
            try {
                firstFuture.cancel(false);
                firstFuture.channel().close();
            } catch (Throwable ignored) {
            }
            if (step.action == JoinStateMachine.Action.START_SIGNALING) {
                startSignalingAsync.run();
            } else if (step.action == JoinStateMachine.Action.START_ADDITIONAL_RUN) {
                startSecondRun(bootstrap, pending, sm, perRunTimeoutMs, eventLoop, result,
                        activeFuture, runTimeoutTask, cleanup, cancelActiveTransport);
            } else if (step.terminal && !step.success) {
                cleanup.run();
                if (!result.isDone()) {
                    result.tryFailure(new IOException(describeFailure(null, true)));
                }
            }
        }, firstTimeout, TimeUnit.MILLISECONDS));

        firstFuture.addListener((ChannelFutureListener) f -> {
            cancelFuture(runTimeoutTask.getAndSet(null));
            if (f.isCancelled()) {
                JoinStateMachine.Step step = sm.cancel(System.nanoTime());
                cleanup.run();
                if (step.action == JoinStateMachine.Action.CANCEL_TRANSPORT) {
                    cancelActiveTransport.run();
                }
                result.tryFailure(new ClosedChannelException());
                return;
            }
            if (f.isSuccess()) {
                JoinStateMachine.Step step = sm.runSucceeded(1, System.nanoTime());
                cleanup.run();
                if (step.success && !result.isDone()) {
                    LOGGER.info("e4all: Direct P2P game connection established (no relay)");
                    result.trySuccess();
                } else {
                    try {
                        f.channel().close();
                    } catch (Throwable ignored) {
                    }
                }
                return;
            }
            Throwable cause = f.cause();
            JoinStateMachine.FailureKind kind = classifyFailure(cause);
            JoinStateMachine.Step step = sm.runFailed(1, kind, System.nanoTime());
            try {
                f.channel().close();
            } catch (Throwable ignored) {
            }
            if (step.action == JoinStateMachine.Action.START_SIGNALING) {
                LOGGER.debug("e4all: direct connect failed ({}); starting signaling preparation.", kind);
                startSignalingAsync.run();
            } else if (step.action == JoinStateMachine.Action.START_ADDITIONAL_RUN) {
                startSecondRun(bootstrap, pending, sm, perRunTimeoutMs, eventLoop, result,
                        activeFuture, runTimeoutTask, cleanup, cancelActiveTransport);
            } else if (step.terminal && !step.success) {
                cleanup.run();
                if (!result.isDone()) {
                    String userMsg = describeFailure(cause, kind == JoinStateMachine.FailureKind.TIMEOUT);
                    LOGGER.warn("e4all: Direct P2P connection failed: {}", extractRawMessage(cause) != null ? extractRawMessage(cause) : userMsg);
                    result.tryFailure(wrapWithMessage(cause, userMsg));
                }
            }
        });

        return result;
    }

    private static void startSecondRun(
            final Bootstrap bootstrap,
            final DialtoneTicketResolver.PendingTarget pending,
            final JoinStateMachine sm,
            final long perRunTimeoutMs,
            final EventLoop eventLoop,
            final DefaultChannelPromise result,
            final AtomicReference<ChannelFuture> activeFuture,
            final AtomicReference<ScheduledFuture<?>> runTimeoutTask,
            final Runnable cleanup,
            final Runnable cancelActiveTransport
    ) {
        if (sm.isTerminal() || result.isDone()) {
            cleanup.run();
            return;
        }
        long remaining = sm.remainingBudgetMs(System.nanoTime());
        if (remaining <= 0L) {
            JoinStateMachine.Step step = sm.budgetExpired(System.nanoTime());
            cleanup.run();
            if (!result.isDone()) {
                result.tryFailure(new IOException(describeFailure(null, true)));
            }
            if (step.action == JoinStateMachine.Action.CANCEL_TRANSPORT) {
                cancelActiveTransport.run();
            }
            return;
        }
        LOGGER.info("e4all: Retrying direct P2P connection with signaling-assisted candidates (remaining budget={} ms)", remaining);
        final ChannelFuture secondFuture = bootstrap.connect(new DialtoneAddress(pending.ticket));
        activeFuture.set(secondFuture);
        final long timeoutMs = Math.min(perRunTimeoutMs, remaining);
        runTimeoutTask.set(eventLoop.schedule(() -> {
            if (secondFuture.isDone() || sm.isTerminal()) {
                return;
            }
            sm.runFailed(2, JoinStateMachine.FailureKind.TIMEOUT, System.nanoTime());
            cleanup.run();
            if (!result.isDone()) {
                result.tryFailure(new IOException(describeFailure(null, true)));
            }
            try {
                secondFuture.cancel(false);
                secondFuture.channel().close();
            } catch (Throwable ignored) {
            }
        }, timeoutMs, TimeUnit.MILLISECONDS));

        secondFuture.addListener((ChannelFutureListener) f -> {
            cancelFuture(runTimeoutTask.getAndSet(null));
            if (f.isCancelled()) {
                sm.cancel(System.nanoTime());
                cleanup.run();
                result.tryFailure(new ClosedChannelException());
                return;
            }
            if (f.isSuccess()) {
                JoinStateMachine.Step step = sm.runSucceeded(2, System.nanoTime());
                cleanup.run();
                if (step.success && !result.isDone()) {
                    LOGGER.info("e4all: Signaling-assisted direct P2P game connection established (no relay)");
                    result.trySuccess();
                } else {
                    try {
                        f.channel().close();
                    } catch (Throwable ignored) {
                    }
                }
                return;
            }
            Throwable cause = f.cause();
            JoinStateMachine.FailureKind kind = classifyFailure(cause);
            sm.runFailed(2, kind, System.nanoTime());
            cleanup.run();
            try {
                f.channel().close();
            } catch (Throwable ignored) {
            }
            if (!result.isDone()) {
                String userMsg = describeFailure(cause, kind == JoinStateMachine.FailureKind.TIMEOUT);
                LOGGER.warn("e4all: Signaling-assisted direct P2P connection failed: {}",
                        extractRawMessage(cause) != null ? extractRawMessage(cause) : userMsg);
                result.tryFailure(wrapWithMessage(cause, userMsg));
            }
        });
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
            String userMsg = describeFailure(null, true);
            LOGGER.warn("e4all: Direct P2P connection timed out after {} ms (relays are disabled).", DIRECT_CONNECT_TIMEOUT_MS);
            result.tryFailure(new IOException(userMsg));
            try {
                directFuture.cancel(false);
                directFuture.channel().close();
            } catch (Throwable ignored) {
            }
        }, DIRECT_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

        directFuture.addListener((ChannelFutureListener) f -> {
            cancelFuture(timeout);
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
                String rawDetail = extractRawMessage(cause);
                String userMsg = describeFailure(cause, false);
                LOGGER.warn("e4all: Direct P2P connection failed (relays are disabled): {}", rawDetail != null ? rawDetail : userMsg);
                result.tryFailure(wrapWithMessage(cause, userMsg));
                try {
                    directFuture.channel().close();
                } catch (Throwable ignored) {
                }
            }
        });
        return result;
    }

    static JoinStateMachine.FailureKind classifyFailure(Throwable cause) {
        String text = collectMessages(cause);
        if (containsAny(text, "password", "too many password attempts")) {
            return JoinStateMachine.FailureKind.AUTH_PASSWORD;
        }
        if (containsAny(text, "stale", "expired", "invalid ticket", "malformed")) {
            return JoinStateMachine.FailureKind.INVALID_CODE;
        }
        if (containsAny(text, "connection refused", "econnrefused")) {
            return JoinStateMachine.FailureKind.REFUSED;
        }
        if (containsAny(text, "incompatible", "protocol mismatch", "version mismatch", "unsupported")) {
            return JoinStateMachine.FailureKind.INCOMPATIBLE;
        }
        if (containsAny(text, "timed out", "timeout")) {
            return JoinStateMachine.FailureKind.TIMEOUT;
        }
        return JoinStateMachine.FailureKind.RETRYABLE;
    }

    private static void cancelFuture(ScheduledFuture<?> task) {
        if (task != null && !task.isDone()) {
            try {
                task.cancel(false);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String extractRawMessage(Throwable cause) {
        Throwable curr = cause;
        int depth = 0;
        while (curr != null && depth < 8) {
            String msg = curr.getMessage();
            if (msg != null && !msg.trim().isEmpty()) {
                return msg;
            }
            curr = curr.getCause();
            depth++;
        }
        return null;
    }

    private static String collectMessages(Throwable cause) {
        StringBuilder sb = new StringBuilder();
        Throwable curr = cause;
        int depth = 0;
        while (curr != null && depth < 8) {
            if (curr.getMessage() != null && !curr.getMessage().trim().isEmpty()) {
                sb.append(curr.getMessage()).append(' ');
            }
            curr = curr.getCause();
            depth++;
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static String describeFailure(Throwable cause, boolean timedOut) {
        String text = collectMessages(cause);
        if (text.contains("password") || text.contains("too many password attempts")) {
            String raw = extractRawMessage(cause);
            if (raw != null) return raw;
        }
        if (containsAny(text, "stale", "expired")) {
            return "This invite code is too old or expired. Try joining again first. If it still fails, ask the host to send a new code.";
        }
        if (containsAny(text, "address family not supported", "eafnosupport", "protocol not supported")) {
            return "Your internet and the host's internet aren't compatible (IPv4 vs IPv6).\nTry joining again first. If it still fails, try having the other person host, or switch to a different Wi-Fi/network.";
        }
        if (containsAny(text, "connection refused", "econnrefused")) {
            return "The host didn't accept the connection. Try joining again first. If it still fails, make sure their world is still open to LAN and ask for a new invite code.";
        }
        if (containsAny(text, "permission denied", "eacces", "firewall")) {
            return "A firewall or antivirus app is blocking the connection. Try joining again first. If it still fails, allow Minecraft/Java through your firewall or turn off any VPN.";
        }
        if (containsAny(text, "network is unreachable", "host is unreachable", "no route to host", "enetunreach", "ehostunreach")) {
            return "Couldn't find a path to the host's network. Try joining again first. If it still fails, check your internet, turn off any VPN, or try having the other person host.";
        }
        if (cause instanceof ClosedChannelException || containsAny(text, "closed before joining", "channel closed")) {
            return "The connection closed before you could join. Try joining again first. If it still fails, ask the host for a new invite code, or try having the other person host.";
        }
        if (timedOut || containsAny(text, "timed out", "timeout")) {
            return "The host didn't respond in time.\nTry joining again first. If it still fails, make sure their world is still open, turn off any VPN, or try having the other person host.";
        }
        return "Couldn't connect directly. Try joining again first. If it still fails, make sure the host's world is still open, turn off any VPN, or try having the other person host.";
    }

    private static boolean containsAny(String haystack, String... needles) {
        if (haystack == null || haystack.isEmpty()) {
            return false;
        }
        for (int i = 0; i < needles.length; i++) {
            if (haystack.contains(needles[i])) {
                return true;
            }
        }
        return false;
    }

    private static Throwable wrapWithMessage(Throwable cause, String userMessage) {
        IOException wrapped = new IOException(userMessage);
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
