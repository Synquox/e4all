package link.e4all.natives;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

public final class DesktopNativeFamily implements NativeFamily {
    public static final DesktopNativeFamily INSTANCE = new DesktopNativeFamily();
    private static final Set<String> KEYS = Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            "windows-x64", "windows-aarch64", "linux-x64", "linux-aarch64", "macos-x64", "macos-aarch64")));

    private DesktopNativeFamily() {
    }

    @Override
    public String id() {
        return "desktop";
    }

    @Override
    public String manifestName() {
        return "manifest-desktop.json";
    }

    @Override
    public String releaseTagPrefix() {
        return "natives-";
    }

    @Override
    public String nativeVersion() {
        Properties properties = new Properties();
        try (InputStream in = DesktopNativeFamily.class.getResourceAsStream("/e4all-native-config.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException ignored) {
        }
        String desktop = properties.getProperty("desktopNativeVersion");
        if (desktop != null && !desktop.trim().isEmpty()) {
            return desktop.trim();
        }
        return properties.getProperty("nativeVersion", System.getProperty("e4all.nativeVersion", "2"));
    }

    @Override
    public String releaseOwner() {
        Properties properties = new Properties();
        try (InputStream in = DesktopNativeFamily.class.getResourceAsStream("/e4all-native-config.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException ignored) {
        }
        return properties.getProperty("nativesOwner", "Synquox");
    }

    @Override
    public Set<String> platformKeys() {
        return KEYS;
    }

    @Override
    public String artifactFilename(String platformKey) {
        if (!KEYS.contains(platformKey)) {
            throw new IllegalArgumentException("Unregistered desktop platform key: " + platformKey);
        }
        String[] pieces = platformKey.split("-");
        String arch = "x64".equals(pieces[1]) ? "x64" : "aarch64";
        String extension = "windows".equals(pieces[0]) ? "dll" : "macos".equals(pieces[0]) ? "dylib" : "so";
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
