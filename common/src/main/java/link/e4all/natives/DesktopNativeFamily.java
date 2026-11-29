package link.e4all.natives;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class DesktopNativeFamily implements NativeFamily {
    public static final DesktopNativeFamily INSTANCE = new DesktopNativeFamily();
    private static final Set<String> KEYS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
            "windows-x64", "windows-aarch64", "linux-x64", "linux-aarch64", "macos-x64", "macos-aarch64")));
    private DesktopNativeFamily() {}
    public String id() { return "desktop"; }
    public String manifestName() { return "manifest-desktop.json"; }
    public String releaseTagPrefix() { return "natives-"; }
    public String nativeVersion() {
        String desktop = NativeDownloader.nativeConfigProperty("desktopNativeVersion");
        if (desktop != null && !desktop.trim().isEmpty()) return desktop.trim();
        String configured = NativeDownloader.nativeConfigProperty("nativeVersion");
        return configured != null ? configured : System.getProperty("e4all.nativeVersion", "2");
    }
    public String releaseOwner() {
        String owner = NativeDownloader.nativeConfigProperty("nativesOwner");
        return owner != null ? owner : "Synquox";
    }
    public Set<String> platformKeys() { return KEYS; }
    public String artifactFilename(String platformKey) {
        if (!KEYS.contains(platformKey)) throw new IllegalArgumentException("Unregistered desktop platform key: " + platformKey);
        String[] pieces = platformKey.split("-");
        String arch = pieces[1].equals("x64") ? "x64" : "aarch64";
        String extension = pieces[0].equals("windows") ? "dll" : pieces[0].equals("macos") ? "dylib" : "so";
        return "e4all-native-" + nativeVersion() + "-" + pieces[0] + "-" + arch + "." + extension;
    }

    public String quicheFilename(String platformKey) {
        if ("windows-aarch64".equals(platformKey)) {
            return "e4all-quiche-" + nativeVersion() + "-windows-aarch64.dll";
        }
        return null;
    }

    @Override
    public List<String> artifactFilenames(String platformKey) {
        String quiche = quicheFilename(platformKey);
        if (quiche != null) {
            return Collections.unmodifiableList(Arrays.asList(artifactFilename(platformKey), quiche));
        }
        return Collections.singletonList(artifactFilename(platformKey));
    }
}
