package link.e4all.mixin;

import link.e4all.Config;
import link.e4all.DialtoneTicketCache;
import link.e4all.E4allClient;
import link.e4all.SmugglersInetSocketAddress;
import link.e4all.TicketSmuggler;
import link.e4all.p2p.BackendClients;
import link.e4all.p2p.ConnectionCode;
import link.e4all.voice.VoiceBridge;
import net.minecraft.client.multiplayer.resolver.ResolvedServerAddress;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.multiplayer.resolver.ServerAddressResolver;
import net.minecraft.client.multiplayer.resolver.ServerRedirectHandler;
import net.minecraft.client.multiplayer.resolver.ServerNameResolver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.Optional;

@Mixin(ServerNameResolver.class)
public class ServerNameResolverMixin {
    private static final String PSEUDO_SUFFIX = ".e4all";

    @ModifyArg(
            method = "<clinit>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/resolver/ServerNameResolver;<init>(Lnet/minecraft/client/multiplayer/resolver/ServerAddressResolver;Lnet/minecraft/client/multiplayer/resolver/ServerRedirectHandler;Lnet/minecraft/client/multiplayer/resolver/AddressCheck;)V"),
            index = 1,
            require = 0)
    private static ServerRedirectHandler addDialtoneRedirectHandler(ServerRedirectHandler innerHandler) {
        return serverAddress -> {
            boolean dialtoneActive = Config.INSTANCE.dialtonePlayerEnabled.value()
                    && !(link.e4all.AndroidDetector.isAndroid() && !link.e4all.AndroidNatives.hasIrohNative());
            if (dialtoneActive) {
                String smuggledTicket = ((TicketSmuggler) (Object) serverAddress).e4mc$getSmuggledTicket();
                if (smuggledTicket != null && !smuggledTicket.isBlank()) {
                    VoiceBridge.setPendingDialtoneTicket(smuggledTicket);
                    return Optional.of(serverAddress);
                }
            }
            var inner = innerHandler.lookupRedirect(serverAddress);
            if (!dialtoneActive) {
                return inner;
            }
            if (inner.isPresent()) {
                return inner;
            }
            String rawHost = serverAddress.getHost();
            if (rawHost == null) {
                return Optional.empty();
            }
            String ticket = e4all$extractDirectTicket(rawHost.trim());
            if (ticket != null) {
                e4all$smuggleTicket(serverAddress, ticket);
                return Optional.of(serverAddress);
            }
            String normalizedCode = ConnectionCode.normalizeShortCode(rawHost.trim());
            if (normalizedCode != null) {
                // Always resolve fresh: a saved code can be rebound to a new P2P session and an
                // offline code must never resolve an old ticket from a stale cache.
                String inviteUrl = "";
                try {
                    inviteUrl = Config.INSTANCE.inviteCodeServiceUrl.value();
                } catch (Throwable ignored) {}
                if (inviteUrl != null && !inviteUrl.isBlank()) {
                    try {
                        BackendClients.InviteCodeClient client = new BackendClients.InviteCodeClient(inviteUrl);
                        String resolvedLongCode = client.resolveInvite(normalizedCode);
                        ConnectionCode.Parsed parsed = ConnectionCode.parse(resolvedLongCode);
                        if (parsed.kind() == ConnectionCode.Kind.LONG_DIRECT && parsed.irohTicket() != null) {
                            if (!parsed.candidates().isEmpty()) {
                                link.e4all.p2p.ConnectionDiagnostics.recordHostCandidates(parsed.irohTicket(), parsed.candidates());
                            }
                            DialtoneTicketCache.putTicket(normalizedCode, parsed.irohTicket());
                            e4all$smuggleTicket(serverAddress, parsed.irohTicket());
                            return Optional.of(serverAddress);
                        }
                    } catch (Throwable t) {
                        E4allClient.LOGGER.warn("e4all: failed to resolve short invite code '{}' via Invite-Code server: {}",
                                normalizedCode, t.getMessage());
                    }
                } else {
                    E4allClient.LOGGER.debug("e4all: no Invite-Code server configured for short code '{}' (use a Long Connection Code v1_...)", normalizedCode);
                }
            }
            return Optional.empty();
        };
    }

    @Redirect(
            method = "resolveAddress",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/resolver/ServerAddressResolver;resolve(Lnet/minecraft/client/multiplayer/resolver/ServerAddress;)Ljava/util/Optional;"),
            require = 0)
    private Optional<ResolvedServerAddress> resolveBogus(ServerAddressResolver instance, ServerAddress serverAddress) {
        var smuggledTicket = ((TicketSmuggler) (Object) serverAddress).e4mc$getSmuggledTicket();
        if (smuggledTicket != null) {
            InetSocketAddress socketAddress = new InetSocketAddress(InetAddress.getLoopbackAddress(), serverAddress.getPort());
            return Optional.of(ResolvedServerAddress.from(new SmugglersInetSocketAddress(socketAddress, smuggledTicket)));
        }
        if (Config.INSTANCE.dialtonePlayerEnabled.value()
                && !(link.e4all.AndroidDetector.isAndroid() && !link.e4all.AndroidNatives.hasIrohNative())) {
            String host = serverAddress.getHost();
            if (host != null && (e4all$extractDirectTicket(host.trim()) != null
                    || DialtoneTicketCache.normalizeShortCode(host.trim()) != null)) {
                return Optional.empty();
            }
        }
        return instance.resolve(serverAddress);
    }

    @Unique
    private static String e4all$extractDirectTicket(String cleanHost) {
        if (cleanHost == null || cleanHost.isEmpty()) {
            return null;
        }
        ConnectionCode.Parsed parsed = ConnectionCode.parse(cleanHost);
        if (parsed.kind() == ConnectionCode.Kind.LONG_DIRECT && parsed.irohTicket() != null && !parsed.irohTicket().isBlank()) {
            if (!parsed.candidates().isEmpty()) {
                link.e4all.p2p.ConnectionDiagnostics.recordHostCandidates(parsed.irohTicket(), parsed.candidates());
            }
            if (parsed.errorMessage() != null) {
                E4allClient.LOGGER.warn("e4all: {}", parsed.errorMessage());
            }
            return parsed.irohTicket();
        }
        return null;
    }

    @Unique
    private static void e4all$smuggleTicket(ServerAddress serverAddress, String ticket) {
        ((TicketSmuggler) (Object) serverAddress).e4mc$setSmuggledTicket(ticket);
        VoiceBridge.setPendingDialtoneTicket(ticket);
    }
}
