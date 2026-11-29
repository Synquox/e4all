package link.e4all.natives;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class NativeManifest {
    public static final class FileArtifact {
        public final String name;
        public final List<String> urls;
        public final String remoteSha256;
        public final long size;

        private FileArtifact(String name, List<String> urls, String remoteSha256, long size) {
            this.name = name;
            this.urls = Collections.unmodifiableList(urls);
            this.remoteSha256 = remoteSha256;
            this.size = size;
        }
    }

    public static final class Artifact {
        public final List<FileArtifact> files;

        private Artifact(List<FileArtifact> files) {
            this.files = Collections.unmodifiableList(files);
        }
    }

    public final String nativeVersion;
    public final Map<String, Artifact> platforms;

    private NativeManifest(String nativeVersion, Map<String, Artifact> platforms) {
        this.nativeVersion = nativeVersion;
        this.platforms = Collections.unmodifiableMap(platforms);
    }

    @SuppressWarnings("deprecation")
    public static NativeManifest parse(String json) {
        JsonObject root = new JsonParser().parse(json).getAsJsonObject();
        String version = requiredString(root, "nativeVersion");
        JsonObject entries = root.has("platforms") ? root.getAsJsonObject("platforms") : root;
        Map<String, Artifact> artifacts = new LinkedHashMap<String, Artifact>();
        for (Map.Entry<String, JsonElement> item : entries.entrySet()) {
            if ("nativeVersion".equals(item.getKey())) {
                continue;
            }
            JsonObject entry = item.getValue().getAsJsonObject();
            List<FileArtifact> files = new ArrayList<FileArtifact>();
            if (entry.has("files")) {
                JsonElement fileList = entry.get("files");
                if (!fileList.isJsonArray() || fileList.getAsJsonArray().size() == 0) {
                    throw new IllegalArgumentException("platform " + item.getKey() + " has no files");
                }
                JsonArray arr = fileList.getAsJsonArray();
                for (JsonElement file : arr) {
                    JsonObject descriptor = file.getAsJsonObject();
                    files.add(parseFile(item.getKey(), requiredString(descriptor, "name"), descriptor));
                }
            } else {
                files.add(parseFile(item.getKey(), null, entry));
            }
            artifacts.put(item.getKey(), new Artifact(files));
        }
        return new NativeManifest(version, artifacts);
    }

    private static FileArtifact parseFile(String platform, String name, JsonObject descriptor) {
        if (name != null && (!name.matches("[A-Za-z0-9_.+\\-]+") || ".".equals(name) || "..".equals(name))) {
            throw new IllegalArgumentException("platform " + platform + " has invalid file name");
        }
        JsonElement urlElement = descriptor.get("urls");
        if (urlElement == null || !urlElement.isJsonArray() || urlElement.getAsJsonArray().size() == 0) {
            throw new IllegalArgumentException("platform " + platform + " has no urls");
        }
        List<String> urls = new ArrayList<String>();
        for (JsonElement value : urlElement.getAsJsonArray()) {
            String raw = value.getAsString();
            URI uri = URI.create(raw);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
                throw new IllegalArgumentException("non-HTTPS native URL for " + platform);
            }
            urls.add(uri.toString());
        }
        String remoteHash = requiredString(descriptor, "sha256").toLowerCase(Locale.ROOT);
        if (!remoteHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("platform " + platform + " has invalid sha256");
        }
        long size = descriptor.has("size") ? descriptor.get("size").getAsLong() : -1L;
        if (size < 0) {
            throw new IllegalArgumentException("platform " + platform + " has invalid size");
        }
        return new FileArtifact(name, urls, remoteHash, size);
    }

    private static String requiredString(JsonObject obj, String name) {
        JsonElement value = obj.get(name);
        if (value == null || value.getAsString().trim().isEmpty()) {
            throw new IllegalArgumentException("manifest missing " + name);
        }
        return value.getAsString();
    }
}
