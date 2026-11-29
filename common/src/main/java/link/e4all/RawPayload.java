package link.e4all;

public interface RawPayload {
    byte[] data();

    Object channel();

    default boolean tryMarkHandled() {
        return true;
    }
}
