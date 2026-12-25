package link.e4all;

import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.p2p.BackendClients;
import link.e4all.p2p.GuestJoinAttempt;
import link.e4all.p2p.HolePunchCoordinator;
import link.e4all.p2p.JoinState;
import link.e4all.p2p.JoinStateMachine;
import link.e4mc.iroh.Endpoint;
import net.minecraft.client.gui.screens.Screen;

import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GuestJoinController {
    private static final ExecutorService SIGNALING_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "e4all-guest-signaling");
        t.setDaemon(true);
        return t;
    });

    public interface Callbacks {
        void onState(JoinState state);

        void onOutcome(GuestJoinAttempt.JoinOutcome outcome);
    }

    private final Screen parent;
    private final String ticket;
    private final String serverName;
    private final String sessionId;
    private final Callbacks callbacks;
    private final Executor uiExecutor;
    private final char[] password;

    private GuestJoinAttempt attempt;
    private volatile long activeContextId;
    private volatile boolean started;

    public GuestJoinController(
            Screen parent,
            String ticket,
            String serverName,
            char[] passwordMemoryOnly,
            String sessionId,
            Callbacks callbacks,
            Executor uiExecutor
    ) {
        this.parent = parent;
        this.ticket = ticket;
        this.serverName = serverName;
        this.sessionId = sessionId;
        this.callbacks = callbacks;
        this.uiExecutor = uiExecutor == null ? Runnable::run : uiExecutor;
        this.password = passwordMemoryOnly == null || passwordMemoryOnly.length == 0
                ? null : passwordMemoryOnly.clone();
    }

    public void start() {
        if (started) {
            return;
        }
        started = true;
        int configuredBudget = 15_000;
        int configuredThreshold = 2_000;
        String signalingUrl = "";
        String stunRaw = "";
        int timeoutMs = 5_000;
        int maxRetries = 2;
        try {
            configuredBudget = Config.INSTANCE.directConnectTimeoutMs.value();
            configuredThreshold = Config.INSTANCE.directFirstSignalingThresholdMs.value();
            signalingUrl = Config.INSTANCE.signalingServiceUrl.value();
            stunRaw = Config.INSTANCE.stunServers.value();
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            maxRetries = Config.INSTANCE.backendMaxRetries.value();
        } catch (Throwable ignored) {}
        // The shared join budget covers the original direct attempt plus at most one
        // automatic signaling-assisted run; each individual run is still bounded by
        // the configured direct connection timeout inside ConnectionMixin.
        long budgetMs = Math.max(1_000L, Math.min(120_000L, configuredBudget)) * 2L;
        long thresholdMs = Math.max(0L, Math.min(configuredThreshold, budgetMs));
        boolean signalingAvailable = sessionId != null && !sessionId.isBlank()
                && signalingUrl != null && !signalingUrl.isBlank();
        if (stunRaw == null) stunRaw = "";
        timeoutMs = Math.max(500, Math.min(30_000, timeoutMs));
        maxRetries = Math.max(0, Math.min(5, maxRetries));
        String[] stunServers = HolePunchCoordinator.toStunServerStrings(stunRaw);

        final long finalThreshold = thresholdMs;
        final long finalBudget = budgetMs;
        final String finalSignalingUrl = signalingUrl == null ? "" : signalingUrl;
        final int finalTimeoutMs = timeoutMs;
        final int finalMaxRetries = maxRetries;
        final String[] finalStunServers = stunServers;
        final boolean finalSignalingAvailable = signalingAvailable;
        GuestJoinAttempt created = new GuestJoinAttempt(
                finalThreshold,
                finalBudget,
                finalSignalingAvailable,
                (contextId, runIndex, ignored) -> launchTransport(contextId, runIndex),
                (ignoredAttempt, callback, stillNeeded) -> startSignaling(
                        finalSignalingUrl, finalTimeoutMs, finalMaxRetries, finalStunServers, callback, stillNeeded),
                new GuestJoinAttempt.Listener() {
                    @Override
                    public void onStateChanged(JoinState state) {
                        deliver(() -> {
                            if (callbacks != null) {
                                callbacks.onState(state);
                            }
                        });
                    }

                    @Override
                    public void onTerminal(GuestJoinAttempt.JoinOutcome outcome) {
                        finishCleanup();
                        deliver(() -> {
                            if (callbacks != null) {
                                callbacks.onOutcome(outcome);
                            }
                        });
                    }
                });
        this.attempt = created;
        created.startDirect();
    }

    public void cancel() {
        GuestJoinAttempt current = this.attempt;
        if (current != null) {
            current.cancel();
        } else {
            wipePassword();
        }
    }

    public boolean isTerminal() {
        GuestJoinAttempt current = this.attempt;
        return current != null && current.isTerminal();
    }

    public JoinState state() {
        GuestJoinAttempt current = this.attempt;
        return current == null ? JoinState.RESOLVING : current.state();
    }

    private void launchTransport(long contextId, int runIndex) {
        GuestJoinAttempt.bindTicket(ticket, contextId);
        activeContextId = contextId;
        deliver(() -> {
            GuestJoinAttempt current = this.attempt;
            if (current == null || current.isTerminal()) {
                GuestJoinAttempt.unbindTicket(ticket, contextId);
                return;
            }
            boolean launched;
            try {
                launched = E4allConnect.launch(parent, ticket, serverName, password);
            } catch (Throwable t) {
                E4allClient.LOGGER.warn("e4all: failed to launch direct connection attempt {}", runIndex, t);
                launched = false;
            }
            if (!launched) {
                GuestJoinAttempt.unbindTicket(ticket, contextId);
                GuestJoinAttempt.transportLaunchFailed(contextId, JoinStateMachine.FailureKind.START_FAILURE);
            }
        });
    }

    private void startSignaling(
            String signalingUrl,
            int timeoutMs,
            int maxRetries,
            String[] stunServers,
            GuestJoinAttempt.SignalingCallback callback,
            java.util.function.BooleanSupplier stillNeeded
    ) {
        try {
            SIGNALING_EXECUTOR.execute(() -> {
                if (!stillNeeded.getAsBoolean()) {
                    callback.complete(false, false);
                    return;
                }
                try {
                    Endpoint endpoint = null;
                    try {
                        endpoint = DialtoneAmbientSession.INSTANCE.getOrStart();
                    } catch (Throwable epErr) {
                        E4allClient.LOGGER.debug("e4all: could not pre-start Dialtone endpoint for signaling: {}",
                                epErr.getMessage());
                    }
                    BackendClients.SignalingClient sigClient =
                            new BackendClients.SignalingClient(signalingUrl, timeoutMs, maxRetries);
                    HolePunchCoordinator.GuestPreparationResult result = HolePunchCoordinator.prepareGuestJoin(
                            sigClient, sessionId, ticket, endpoint, stunServers);
                    if (!stillNeeded.getAsBoolean()) {
                        callback.complete(false, result.incompatible());
                        return;
                    }
                    callback.complete(result.ok(), result.incompatible());
                } catch (Throwable t) {
                    E4allClient.LOGGER.warn("e4all: guest signaling preparation failed: {}", t.getMessage());
                    callback.complete(false, false);
                }
            });
        } catch (Throwable t) {
            callback.complete(false, false);
        }
    }

    private void finishCleanup() {
        link.e4all.auth.PendingPasswordAuth.remove(ticket);
        GuestJoinAttempt.unbindTicket(ticket, activeContextId);
        wipePassword();
    }

    private void wipePassword() {
        if (password != null) {
            Arrays.fill(password, '\0');
        }
    }

    private void deliver(Runnable task) {
        try {
            uiExecutor.execute(() -> {
                try {
                    task.run();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
