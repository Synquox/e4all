package link.e4all.natives;

import java.util.Collections;
import java.util.List;
import java.util.Set;

public interface NativeFamily {
    String id();

    String manifestName();

    String nativeVersion();

    String releaseOwner();

    String releaseTagPrefix();

    Set<String> platformKeys();

    String artifactFilename(String platformKey);

    default List<String> artifactFilenames(String platformKey) {
        return Collections.singletonList(artifactFilename(platformKey));
    }
}
