package link.e4all.p2p;

import java.security.SecureRandom;
import java.util.Base64;

final class LegacyInviteTokens {
    private static final String SHORT_CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final SecureRandom RNG = new SecureRandom();

    private LegacyInviteTokens() {
    }

    static String generateShortCode() {
        byte[] bytes = new byte[8];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(9);
        for (int i = 0; i < bytes.length; i++) {
            if (i == 4) {
                sb.append('-');
            }
            sb.append(SHORT_CODE_ALPHABET.charAt(bytes[i] & 31));
        }
        return sb.toString();
    }

    static String generateDeleteToken() {
        byte[] bytes = new byte[24];
        RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String generateRequestId() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
