package link.e4all.servers;

import link.e4all.E4allClient;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

    /**
     * Windows DPAPI, macOS Keychain, or Linux libsecret. Falls back to memory if none work.
     */
public final class CredentialVault {
    public static final CredentialVault INSTANCE = new CredentialVault();

    private record CacheEntry(char[] secret) {}

    private static final ConcurrentHashMap<String, CacheEntry> MEMORY = new ConcurrentHashMap<>();
    private static volatile boolean warnedNoBackend = false;

    private CredentialVault() {}

    public static String key(String service, String account) {
        return service + "\u0000" + account;
    }

    private static boolean memoryOnlyForTests() {
        return Boolean.getBoolean("e4all.vault.memoryOnly");
    }

    public boolean storeSecret(String service, String account, char[] secret) {
        if (secret == null) return false;
        putMemory(service, account, secret);
        if (memoryOnlyForTests()) return false;
        char[] work = secret.clone();
        boolean stored = false;
        try {
            String os = osName();
            if (os.contains("win")) {
                stored = dpapiStore(service, account, work);
            } else if (os.contains("mac")) {
                stored = macKeychainStore(service, account, work);
            } else {
                stored = linuxSecretServiceStore(service, account, work);
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: OS credential store unavailable: {}", t.getClass().getSimpleName());
        } finally {
            Arrays.fill(work, '\0');
        }
        if (!stored && !warnedNoBackend) {
            warnedNoBackend = true;
            E4allClient.LOGGER.warn("e4all: no OS secure credential store is available; saved passwords must be re-entered after restart.");
        }
        return stored;
    }

    public char[] loadSecret(String service, String account) {
        CacheEntry cached = MEMORY.get(key(service, account));
        if (cached != null && cached.secret() != null) {
            return cached.secret().clone();
        }
        if (memoryOnlyForTests()) return null;
        char[] loaded = null;
        try {
            String os = osName();
            if (os.contains("win")) {
                loaded = dpapiLoad(service, account);
            } else if (os.contains("mac")) {
                loaded = macKeychainLoad(service, account);
            } else {
                loaded = linuxSecretServiceLoad(service, account);
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: OS credential load failed: {}", t.getClass().getSimpleName());
        }
        if (loaded != null) {
            putMemory(service, account, loaded);
            return loaded.clone();
        }
        return null;
    }

    public void deleteSecret(String service, String account) {
        CacheEntry old = MEMORY.remove(key(service, account));
        if (old != null && old.secret() != null) {
            Arrays.fill(old.secret(), '\0');
        }
        if (memoryOnlyForTests()) return;
        try {
            String os = osName();
            if (os.contains("win")) {
                Path file = dpapiFile(service, account);
                if (file != null) Files.deleteIfExists(file);
            } else if (os.contains("mac")) {
                runCommand(new String[]{"/usr/bin/security", "delete-generic-password", "-a", account, "-s", service}, null);
            } else {
                runCommand(new String[]{"secret-tool", "clear", "service", service, "account", account}, null);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void putMemory(String service, String account, char[] secret) {
        CacheEntry previous = MEMORY.put(key(service, account), new CacheEntry(secret.clone()));
        if (previous != null && previous.secret() != null) {
            Arrays.fill(previous.secret(), '\0');
        }
    }

    private static String osName() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    }


    private static Path dpapiFile(String service, String account) {
        String id = sha256Hex((service + "|" + account).getBytes(StandardCharsets.UTF_8)).substring(0, 32);
        return ServerPaths.vaultDir().resolve("win-" + id + ".dpapi");
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            throw new IllegalStateException("SHA-256 unavailable", t);
        }
    }

    private static boolean dpapiStore(String service, String account, char[] secret) throws Exception {
        byte[] plain = new String(secret).getBytes(StandardCharsets.UTF_8);
        try {
            String input = Base64.getEncoder().encodeToString(plain);
            String script = "Add-Type -AssemblyName System.Security;"
                    + "$in=[Console]::In.ReadToEnd();"
                    + "$b=[Convert]::FromBase64String($in);"
                    + "$p=[System.Security.Cryptography.ProtectedData]::Protect($b,$null,[System.Security.Cryptography.DataProtectionScope]::CurrentUser);"
                    + "[Console]::Out.Write([Convert]::ToBase64String($p))";
            String out = runCommand(new String[]{"powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script}, input);
            if (out == null || out.isBlank()) return false;
            byte[] encrypted = Base64.getDecoder().decode(out.trim());
            Path file = dpapiFile(service, account);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, encrypted);
            ServerPaths.restrictPermissions(tmp);
            try {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicFailure) {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static char[] dpapiLoad(String service, String account) throws Exception {
        Path file = dpapiFile(service, account);
        if (file == null || !Files.isRegularFile(file)) return null;
        byte[] encrypted = Files.readAllBytes(file);
        String input = Base64.getEncoder().encodeToString(encrypted);
        String script = "Add-Type -AssemblyName System.Security;"
                + "$in=[Console]::In.ReadToEnd();"
                + "$b=[Convert]::FromBase64String($in);"
                + "$p=[System.Security.Cryptography.ProtectedData]::Unprotect($b,$null,[System.Security.Cryptography.DataProtectionScope]::CurrentUser);"
                + "[Console]::Out.Write([Convert]::ToBase64String($p))";
        String out = runCommand(new String[]{"powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script}, input);
        if (out == null || out.isBlank()) return null;
        byte[] plain = Base64.getDecoder().decode(out.trim());
        try {
            return new String(plain, StandardCharsets.UTF_8).toCharArray();
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }


    private static boolean macKeychainStore(String service, String account, char[] secret) throws Exception {
        // security(1) has no stdin option so we pass it as an arg, still short-lived and no shell
        String s = new String(secret);
        String out = runCommand(new String[]{"/usr/bin/security", "add-generic-password", "-U", "-a", account, "-s", service, "-w", s}, null);
        return out != null;
    }

    private static char[] macKeychainLoad(String service, String account) throws Exception {
        String out = runCommand(new String[]{"/usr/bin/security", "find-generic-password", "-a", account, "-s", service, "-w"}, null);
        if (out == null) return null;
        return out.trim().toCharArray();
    }


    private static boolean linuxSecretServiceStore(String service, String account, char[] secret) throws Exception {
        String s = new String(secret);
        String out = runCommand(new String[]{"secret-tool", "store", "--label=e4all", "service", service, "account", account}, s);
        return out != null;
    }

    private static char[] linuxSecretServiceLoad(String service, String account) throws Exception {
        String out = runCommand(new String[]{"secret-tool", "lookup", "service", service, "account", account}, null);
        if (out == null) return null;
        return out.trim().toCharArray();
    }

    private static String runCommand(String[] command, String stdinText) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);
        Process proc;
        try {
            proc = pb.start();
        } catch (Throwable t) {
            return null;
        }
        try {
            if (stdinText != null) {
                try (OutputStream out = proc.getOutputStream()) {
                    out.write(stdinText.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                proc.getOutputStream().close();
            }
            if (!proc.waitFor(15, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return null;
            }
            byte[] stdout = proc.getInputStream().readAllBytes();
            byte[] stderr = proc.getErrorStream().readAllBytes();
            if (proc.exitValue() != 0) {
                // don't log args/output, might contain a secret
                return null;
            }
            return new String(stdout, StandardCharsets.UTF_8);
        } finally {
            try {
                proc.getOutputStream().close();
            } catch (Throwable ignored) {
            }
            try {
                proc.getInputStream().close();
            } catch (Throwable ignored) {
            }
            try {
                proc.getErrorStream().close();
            } catch (Throwable ignored) {
            }
        }
    }
}
