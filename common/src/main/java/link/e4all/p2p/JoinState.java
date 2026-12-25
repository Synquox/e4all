package link.e4all.p2p;

public enum JoinState {
    RESOLVING,
    DIRECT_CONNECTING,
    SIGNALING_PREPARING,
    CONNECTING,
    CONNECTED,
    CANCELLED,
    FAILED;

    public boolean isTerminal() {
        return this == CONNECTED || this == CANCELLED || this == FAILED;
    }
}
