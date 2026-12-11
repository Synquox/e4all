package link.e4all;

import java.util.Locale;

/** Matches vanilla LAN publishing notices. */
public final class PublishNoticeMatcher {
    private PublishNoticeMatcher() {}

    public static boolean isPublishNotice(String translationKey, String plainText) {
        if (translationKey != null && translationKey.startsWith("commands.publish.")) {
            return true;
        }
        if (plainText == null) {
            return false;
        }
        String text = plainText.toLowerCase(Locale.ROOT);
        return text.startsWith("local game hosted on port")
                || text.contains("hosted on port")
                || text.startsWith("this world is now open to lan")
                || text.contains("world successfully hosted")
                || text.contains("world hosted successfully")
                || text.startsWith("lokales spiel auf port")
                || text.contains("gehostet auf port")
                || text.contains("erfolgreich im lan freigegeben")
                || text.startsWith("partie locale")
                || text.startsWith("partida local");
    }
}
