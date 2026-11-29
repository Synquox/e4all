package link.e4all;

import link.e4all.forge.AgnosImpl;

import java.nio.file.Path;

public class Agnos {
    public static boolean isClient() {
        return AgnosImpl.isClient();
    }

    public static Path configDir() {
        return AgnosImpl.configDir();
    }

    public static Path jarPath() {
        return AgnosImpl.jarPath();
    }
}
