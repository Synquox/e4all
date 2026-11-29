package link.e4all.dialtone;

import com.google.gson.Gson;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public final class DialtoneRelayMap {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final Gson GSON = new Gson();
    private static final String DEFAULT_URL = "https://natives.e4mc.link/relaymap.json";
    private static final String[] DEFAULT_RELAY_MAP = new String[]{
            "https://ap.e4mc.link:8443",
            "https://de.e4mc.link:8443",
            "https://eu.e4mc.link:8443",
            "https://jp.e4mc.link:8443",
            "https://na.e4mc.link:8443",
            "https://oc.e4mc.link:8443",
            "https://sg.e4mc.link:8443",
            "https://us.e4mc.link:8443",
            "https://cl.e4mc.link:8443",
            "https://ca.e4mc.link:8443"
    };

    private static volatile String configuredUrl = DEFAULT_URL;
    private static String[] cachedRelayMap = null;

    private DialtoneRelayMap() {
    }

    public static void setUrl(String url) {
        if (url != null && !url.trim().isEmpty()) {
            configuredUrl = url.trim();
        }
    }

    public static String[] getDefaultRelayMap() {
        return DEFAULT_RELAY_MAP;
    }

    public static synchronized String[] getRelayMap() {
        if (cachedRelayMap == null) {
            cachedRelayMap = fetchRelayMap(configuredUrl);
        }
        return cachedRelayMap;
    }

    private static String[] fetchRelayMap(String mapUrl) {
        try {
            URL url = new URL(mapUrl);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept", "application/json");
            try {
                if (conn.getResponseCode() == 200) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            sb.append(line);
                        }
                    }
                    String[] parsed = GSON.fromJson(sb.toString(), String[].class);
                    if (parsed != null && parsed.length > 0) {
                        return parsed;
                    }
                }
            } finally {
                conn.disconnect();
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to fetch dynamic relay map, using default relay list", t);
        }
        return DEFAULT_RELAY_MAP;
    }
}
