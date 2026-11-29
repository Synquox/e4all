package link.e4all.natives;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class AndroidNativeFamily implements NativeFamily {
    public static final AndroidNativeFamily INSTANCE = new AndroidNativeFamily();
    public static final String ARM64_KEY = "android-arm64-v8a";
    private static final List<String> FILES = Collections.unmodifiableList(Arrays.asList(
            "libc++_shared.so", "libcxxpreload.so", "libiroh_java.so", "libnetty_quiche.so"));
    private static final Set<String> KEYS = Collections.unmodifiableSet(new LinkedHashSet<>(Collections.singletonList(ARM64_KEY)));

    private AndroidNativeFamily() {}
    public String id() { return "android"; }
    public String manifestName() { return "manifest-android.json"; }
    public String releaseTagPrefix() { return "natives-android-"; }
    public String nativeVersion() { return property("nativeVersion", "1"); }
    public String releaseOwner() { return property("nativesOwner", "Synquox"); }
    public Set<String> platformKeys() { return KEYS; }
    public List<String> artifactFilenames(String platformKey) {
        if (!KEYS.contains(platformKey)) throw new IllegalArgumentException("Unregistered Android platform key: " + platformKey);
        return FILES;
    }
    public String artifactFilename(String platformKey) {
        if (!KEYS.contains(platformKey)) throw new IllegalArgumentException("Unregistered Android platform key: " + platformKey);
        return "libnetty_quiche.so";
    }
    private static String property(String key, String fallback) {
        String configured = NativeDownloader.nativeConfigProperty(key);
        return configured != null ? configured : System.getProperty("e4all.native." + key, fallback);
    }
}
