package link.e4all.voice;

import java.util.concurrent.atomic.AtomicReference;

public final class VoiceBridge {
    private static final AtomicReference<String> pendingDialtoneTicket = new AtomicReference<String>(null);
    private static volatile Boolean svcPresent;

    private VoiceBridge() {}

    public static boolean hasSvc() {
        Boolean cached = svcPresent;
        if (cached != null) {
            return cached;
        }
        boolean present;
        try {
            Class.forName("de.maxhenkel.voicechat.api.VoicechatApi", false, VoiceBridge.class.getClassLoader());
            present = true;
        } catch (ClassNotFoundException e) {
            present = false;
        }
        svcPresent = present;
        return present;
    }

    public static void setPendingDialtoneTicket(String ticket) {
        pendingDialtoneTicket.set(ticket);
    }

    public static String getAndClearPendingDialtoneTicket() {
        return pendingDialtoneTicket.getAndSet(null);
    }

    public static boolean hasPendingDialtoneTicket() {
        return pendingDialtoneTicket.get() != null;
    }
}
