package link.e4mc.dialtone;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import link.e4all.DialtoneConnectionExtensions;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneConnectHelper;
import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4all.natives.DesktopNatives;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

public final class DialtoneMixinHelper {
    private DialtoneMixinHelper() {
    }

    public static InetAddress resolveDialtoneHost(String host, int port) throws UnknownHostException {
        DialtoneTicketResolver.PendingTarget target = DialtoneTicketResolver.resolve(
                host,
                port,
                Config.INSTANCE.dialtonePlayerEnabled.value(),
                Config.INSTANCE.inviteCodeServiceUrl.value()
        );
        DialtoneTicketResolver.setPendingTarget(target);

        if (target != null && !target.hasRelayFallback) {
            return InetAddress.getByAddress(host, new byte[]{127, 0, 0, 1});
        }
        if (target == null && DialtoneTicketResolver.isDirectTicketOrShortCode(host)) {
            throw new UnknownHostException("Could not resolve invite code or P2P address: " + host);
        }
        return InetAddress.getByName(host);
    }

    @SuppressWarnings("unchecked")
    public static ChannelFuture handleHijackedConnect(
            DialtoneTicketResolver.PendingTarget pending,
            Bootstrap instance,
            InetAddress inetHost,
            int inetPort,
            Class<?> originalChannelClass,
            EventLoopGroup originalGroup,
            ChannelHandler originalHandler,
            NetworkManager conn) {
        if (!DesktopNatives.ensureIrohLoaded()) {
            String err = DesktopNatives.lastError();
            E4mcClient.LOGGER.warn("e4all: P2P native failed to load during join: {}", err);
            E4mcClient.sendClientMessage(new TextComponentString(
                    "\u00A7c[e4all]\u00A7r P2P native library could not be loaded (" + err + ")."));
            if (pending.hasRelayFallback && originalChannelClass != null && originalGroup != null && originalHandler != null) {
                return new Bootstrap()
                        .group(originalGroup)
                        .channel((Class<? extends Channel>) originalChannelClass)
                        .handler(originalHandler)
                        .connect(new InetSocketAddress(inetHost, inetPort));
            }
            Channel ch = instance.register().channel();
            return ch.newFailedFuture(
                    new UnsupportedOperationException("e4all P2P native library failed to load: " + err));
        }

        E4mcClient.LOGGER.info("e4all: Dialtone ticket found; attempting Direct First game connection");
        if (!pending.hasRelayFallback) {
            return DialtoneConnectHelper.connectDirectFirst(instance, pending, Config.INSTANCE.toP2PConfig());
        }

        ChannelFuture directFuture = instance.connect(new DialtoneAddress(pending.ticket));
        return DialtoneConnectHelper.withRelayFallback(
                directFuture,
                new InetSocketAddress(inetHost, inetPort),
                (Class<? extends Channel>) originalChannelClass,
                originalGroup,
                originalHandler,
                conn,
                () -> E4mcClient.sendClientMessage(new TextComponentString(
                        "\u00A76[e4all]\u00A7r Direct connection unavailable - joining through the relay instead."))
        );
    }

    public static byte[] exportKeyingMaterialDigest(NetworkManager networkManager) {
        return ((DialtoneConnectionExtensions) networkManager).e4mc$exportKeyingMaterial(
                "EXPERIMENTAL mojang authentication".getBytes(StandardCharsets.UTF_8),
                new byte[0],
                20
        );
    }

    public static ITextComponent sanitizeDisconnectReason(ITextComponent reason) {
        if (reason != null) {
            String text = reason.getUnformattedText();
            if (text.contains("SocketException") || text.contains("IOException")
                    || text.contains("NativeException") || text.contains("CompletionException")) {
                String detail = text.substring(text.lastIndexOf(':') + 1).trim();
                if (detail.isEmpty() || detail.equals(text)) {
                    detail = text;
                }
                E4mcClient.LOGGER.warn("e4all: replaced raw IO disconnect reason '{}' with a friendly message", text);
                return new TextComponentString("e4all: Connection lost (" + detail + ").");
            }
        }
        return reason;
    }
}
