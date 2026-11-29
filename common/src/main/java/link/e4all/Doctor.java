package link.e4all;

import com.google.gson.Gson;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import link.e4all.natives.DesktopNatives;
import link.e4all.natives.DesktopNativeFamily;
import link.e4all.natives.NativeDownloader;

public class Doctor {
    private static final Duration DOCTOR_HTTP_TIMEOUT = Duration.ofSeconds(5);

    private static String formatException(Throwable t) {
        var baos = new ByteArrayOutputStream();
        t.printStackTrace(new PrintStream(baos, true, StandardCharsets.UTF_8));
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static String resolveDnsSection(String dnsHost) {
        var sb = new StringBuilder();
        sb.append("dns test results:\n");
        sb.append("  ").append(NetDns.describeResolver()).append("\n");
        try {
            long dnsStart = System.nanoTime();
            var dnsAddress = NetDns.resolve(dnsHost);
            long dnsMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dnsStart);
            sb.append("  resolved ").append(dnsHost).append(" to ").append(dnsAddress)
                    .append(" in ").append(dnsMillis).append("ms\n");
        } catch (Throwable t) {
            sb.append("  resolving ").append(dnsHost).append(" failed:\n");
            sb.append(formatException(t)).append("\n");
        }
        return sb.toString();
    }

    private static String fetchCdnTestSection() {
        var sb = new StringBuilder();
        sb.append("natives CDN test results:\n");
        try {
            var response = NetDns.httpFetch(new URI("https://natives.e4mc.link/doctor-test-target"), DOCTOR_HTTP_TIMEOUT);
            var exceptional = false;
            if (response.status != 200) {
                exceptional = true;
                sb.append("status code was not 200, it was: ").append(response.status).append("\n");
            }
            if (!"if you can read this, e4mc natives are available. qmqj8c13nzdr0kd10gihcila".equals(response.body)) {
                exceptional = true;
                sb.append("response was unexpected, got: ").append(response.body).append("\n");
            }
            if (!exceptional) {
                sb.append("no issues found.\n");
            }
        } catch (Exception e) {
            sb.append("exception during request:\n").append(formatException(e)).append("\n");
        }
        return sb.toString();
    }

    private static String fetchBrokerAndRelaySection() {
        var sb = new StringBuilder();
        sb.append("broker API test results:\n");
        QuiclimeSession.BrokerResponse brokerResponse = null;
        try {
            if (Config.INSTANCE.useBroker.value()) {
                sb.append("using broker ").append(Config.INSTANCE.brokerUrl.value()).append("\n");
                var response = NetDns.httpFetch(new URI(Config.INSTANCE.brokerUrl.value()), DOCTOR_HTTP_TIMEOUT);
                var exceptional = false;
                if (response.status != 200) {
                    exceptional = true;
                    sb.append("status code was not 200, it was: ").append(response.status).append("\n");
                }
                brokerResponse = new Gson().fromJson(response.body, QuiclimeSession.BrokerResponse.class);
                if (!exceptional) {
                    sb.append("no issues found.\n");
                }
            } else {
                sb.append("not using broker.\n");
                var resp = new QuiclimeSession.BrokerResponse();
                resp.id = "custom";
                resp.host = Config.INSTANCE.relayHost.value();
                resp.port = Config.INSTANCE.relayPort.value();
                brokerResponse = resp;
            }
        } catch (Exception e) {
            sb.append("exception during request:\n").append(formatException(e)).append("\n");
        }
        sb.append("broker response:\n");
        if (brokerResponse == null) {
            sb.append("none successfully received.\n");
        } else {
            sb.append(String.format("relay id is %s, host is %s, port is %d.\n",
                    brokerResponse.id, brokerResponse.host, brokerResponse.port));
        }
        sb.append("relay HTTP test results:\n");
        if (brokerResponse == null) {
            sb.append("no broker response.\n");
        } else if (brokerResponse.host == null || !brokerResponse.host.endsWith(".e4mc.link")) {
            sb.append("host is not standard. not attempting ping.\n");
        } else {
            try {
                var response = NetDns.httpFetch(
                        new URI(String.format("https://%s/ping", brokerResponse.host)), DOCTOR_HTTP_TIMEOUT);
                var exceptional = false;
                if (response.status != 200) {
                    exceptional = true;
                    sb.append("status code was not 200, it was: ").append(response.status).append("\n");
                }
                if (!"OK".equals(response.body)) {
                    exceptional = true;
                    sb.append("response was unexpected, got: ").append(response.body).append("\n");
                }
                if (!exceptional) {
                    sb.append("no issues found.\n");
                }
            } catch (Exception e) {
                sb.append("exception during request:\n").append(formatException(e)).append("\n");
            }
        }
        return sb.toString();
    }

    public static String doctor() {
        var androidResult = AndroidDetector.detect();
        String dnsHost = "broker.e4mc.link";
        try {
            var brokerHost = new URI(Config.INSTANCE.brokerUrl.value()).getHost();
            if (brokerHost != null && !brokerHost.isEmpty()) {
                dnsHost = brokerHost;
            }
        } catch (Exception ignored) {}

        // Run independent network probes concurrently so unreachable hosts don't stack timeouts
        var probeExec = NativeDownloader.probeExecutor();
        CompletableFuture<String> nativeHostFuture = CompletableFuture.supplyAsync(() -> {
            if (androidResult.isAndroid()) {
                return AndroidNatives.hostStatus();
            }
            if (DesktopNatives.usesUpstreamLoader()) {
                return NativeDownloader.probeHost("https://natives.e4mc.link/");
            }
            return NativeDownloader.probeHosts(DesktopNativeFamily.INSTANCE, DesktopNatives.platform());
        }, probeExec);
        final String resolvedDnsHost = dnsHost;
        CompletableFuture<String> dnsFuture = CompletableFuture.supplyAsync(
                () -> resolveDnsSection(resolvedDnsHost), probeExec);
        CompletableFuture<String> cdnFuture = CompletableFuture.supplyAsync(
                Doctor::fetchCdnTestSection, probeExec);
        CompletableFuture<String> brokerRelayFuture = CompletableFuture.supplyAsync(
                Doctor::fetchBrokerAndRelaySection, probeExec);

        var result = new StringBuilder();
        result.append("mod sha512sum: ");
        try {
            var bytes = Files.readAllBytes(Agnos.jarPath());
            var md = MessageDigest.getInstance("SHA-512");
            var digest = md.digest(bytes);
            result.append(HexFormat.of().formatHex(digest));
        } catch (Exception e) {
            result.append("exception during digest:\n");
            result.append(formatException(e));
        }
        result.append("\n");
        result.append("platform info:\n");
        result.append("  os.name: ").append(System.getProperty("os.name", "unknown")).append("\n");
        result.append("  os.arch: ").append(System.getProperty("os.arch", "unknown")).append("\n");
        result.append("  java.vm.name: ").append(System.getProperty("java.vm.name", "unknown")).append("\n");
        result.append("  java.runtime.name: ").append(System.getProperty("java.runtime.name", "unknown")).append("\n");
        if (!androidResult.isAndroid()) {
            result.append("desktop native diagnostics:\n");
            result.append("  detected os/arch/platform: ").append(DesktopNatives.platform()).append("\n");
            result.append("  cache path: ").append(DesktopNatives.cachePath()).append("\n");
            if (DesktopNatives.usesUpstreamLoader()) {
                result.append("  native source: iroh-java loader (natives.e4mc.link)\n");
                result.append("  manifest/download hosts: ").append(awaitProbe(nativeHostFuture)).append("\n");
                result.append("  hash result: pinned and checked by iroh-java when its native loads\n");
            } else {
                result.append("  native source: e4all GitHub Releases\n");
                result.append("  manifest/download hosts: ").append(awaitProbe(nativeHostFuture)).append("\n");
                result.append("  hash result: ").append(NativeDownloader.cacheHashStatus(DesktopNativeFamily.INSTANCE, DesktopNatives.platform())).append("; last load: ").append(NativeDownloader.lastHashResult()).append("\n");
            }
            result.append("  last load/download error: ").append(NativeDownloader.lastError()).append("\n");
            result.append("  desktop dialtone (iroh) native available: ").append(DesktopNatives.isLoaded()).append("\n");
            if (DesktopNatives.requiresQuicheNative()) {
                result.append("  desktop windows-aarch64 quiche native ready: ").append(DesktopNatives.hasQuicheNative()).append("\n");
            }
            try {
                result.append("  netty quic available: ").append(io.netty.incubator.codec.quic.Quic.isAvailable()).append("\n");
                if (!io.netty.incubator.codec.quic.Quic.isAvailable() && io.netty.incubator.codec.quic.Quic.unavailabilityCause() != null) {
                    result.append("  netty quic error: ").append(io.netty.incubator.codec.quic.Quic.unavailabilityCause().toString()).append("\n");
                }
            } catch (Throwable t) {
                result.append("  netty quic check error: ").append(t.getMessage()).append("\n");
            }
        }
        result.append("  user.home: ").append(System.getProperty("user.home", "unknown")).append("\n");
        result.append("  android detected: ").append(androidResult.isAndroid()).append("\n");
        result.append("  android detection reason: ").append(androidResult.reason()).append("\n");
        if (androidResult.isAndroid()) {
            result.append("  detected Android ABI/platform: ").append(AndroidPlatform.abi())
                  .append(" / ").append(AndroidNatives.platform().key()).append("\n");
            result.append("  Android native cache path: ").append(AndroidNatives.cachePath()).append("\n");
            result.append("  Android native load path: ").append(AndroidNatives.loadPath()).append("\n");
            result.append("  Android native hosts: ").append(awaitProbe(nativeHostFuture)).append("\n");
            result.append("  Android native hashes: ").append(AndroidNatives.hashStatus()).append("\n");
            result.append("  Android native load/download error: ").append(AndroidNatives.lastError())
                  .append("; ").append(NativeDownloader.lastError()).append("\n");
            result.append("  android quiche native available: ")
                  .append(AndroidNatives.hasQuicheNative()).append("\n");
            result.append("  android dialtone (iroh) native available: ")
                  .append(AndroidNatives.hasIrohNative()).append("\n");
        }
        String nativePath = System.getProperty("link.e4mc.native_path");
        if (nativePath != null) {
            result.append("  link.e4mc.native_path: ").append(nativePath).append("\n");
        }
        String nativeUrl = System.getProperty("link.e4mc.native_url");
        if (nativeUrl != null) {
            result.append("  link.e4mc.native_url: ").append(nativeUrl).append("\n");
        }
        String dialtoneNativePath = System.getProperty("link.e4mc.dialtone.native_path");
        if (dialtoneNativePath != null) {
            result.append("  link.e4mc.dialtone.native_path: ").append(dialtoneNativePath).append("\n");
        }
        String dialtoneNativeUrl = System.getProperty("link.e4mc.dialtone.native_url");
        if (dialtoneNativeUrl != null) {
            result.append("  link.e4mc.dialtone.native_url: ").append(dialtoneNativeUrl).append("\n");
        }
        result.append(awaitProbe(dnsFuture));
        result.append("QuiclimeSession state: ");
        var session = SessionManager.current();
        if (session != null) {
            result.append(session.state);
            result.append("\n");
            result.append("assigned domain: ");
            result.append(session.assignedDomain != null ? session.assignedDomain : "(none)");
            result.append("\n");
        } else {
            result.append("no session.\n");
        }
        result.append("QuiclimeSession recorded exception:\n");
        if (session != null && session.failureCause != null) {
            result.append(formatException(session.failureCause));
            result.append("\n");
        } else {
            result.append("none recorded.\n");
        }
        result.append(awaitProbe(cdnFuture));
        result.append(awaitProbe(brokerRelayFuture));
        return result.toString();
    }

    private static String awaitProbe(CompletableFuture<String> future) {
        try {
            return future.get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "probe timed out or failed: " + e + "\n";
        }
    }
}


