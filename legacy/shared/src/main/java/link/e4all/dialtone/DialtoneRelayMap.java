package link.e4all.dialtone;

public final class DialtoneRelayMap {
    private static final String[] EMPTY_RELAY_MAP = new String[0];

    private DialtoneRelayMap() {
    }

    public static void setUrl(String url) {
    }

    public static String[] getDefaultRelayMap() {
        return EMPTY_RELAY_MAP;
    }

    public static synchronized String[] getRelayMap() {
        return EMPTY_RELAY_MAP;
    }
}
