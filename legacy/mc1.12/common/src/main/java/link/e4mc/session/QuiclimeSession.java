package link.e4mc.session;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneServerChannel;
import link.e4all.natives.DesktopNatives;
import link.e4all.voice.HostVoiceNegotiator;
import link.e4all.voice.VoiceConnectionManager;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.iroh.Endpoint;
import link.e4mc.platform.Services;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.Style;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraft.util.text.event.HoverEvent;

import java.util.concurrent.atomic.AtomicBoolean;

public class QuiclimeSession implements E4mcSession {
    public volatile State state = State.STARTING;
    public volatile Throwable failureCause = null;
    public volatile String assignedDomain = null;

    private final ChannelHandler mcChildHandler;
    private final EventLoopGroup mcGroup;
    private final MinecraftServer ownerServer;

    private volatile DialtoneServerChannel dialtoneChannel;
    private volatile String cachedTicket;
    private final link.e4all.p2p.LegacyHostSessionCoordinator hostCoordinator =
            new link.e4all.p2p.LegacyHostSessionCoordinator(Config.INSTANCE.toP2PConfig());
    private final AtomicBoolean stopInitiated = new AtomicBoolean(false);
    private final AtomicBoolean announced = new AtomicBoolean(false);

    public QuiclimeSession() {
        this(null, null, null);
    }

    public QuiclimeSession(ChannelHandler mcChildHandler, EventLoopGroup mcGroup, MinecraftServer ownerServer) {
        this.mcChildHandler = mcChildHandler;
        this.mcGroup = mcGroup;
        this.ownerServer = ownerServer;
    }

    public MinecraftServer ownerServer() {
        return ownerServer;
    }

    public boolean ownsServer(MinecraftServer server) {
        return server != null && server == ownerServer;
    }

    public boolean isDialtoneActive() {
        return dialtoneChannel != null && dialtoneChannel.isActive();
    }

    @Override
    public void startAsync() {
        Thread thread = new Thread(this::start, "e4all_direct-init");
        thread.setDaemon(true);
        thread.start();
    }

    public void start() {
        try {
            if (stopInitiated.get()) {
                return;
            }
            if (!Config.INSTANCE.dialtoneHostEnabled.value()) {
                throw new IllegalStateException("Direct P2P hosting is disabled in config (dialtoneHostEnabled=false).");
            }
            if (mcChildHandler == null || mcGroup == null) {
                throw new IllegalStateException("Missing Minecraft NetworkSystem handler/group for direct P2P hosting.");
            }
            if (!DesktopNatives.ensureIrohLoaded()) {
                throw new UnsupportedOperationException("iroh native library could not be loaded: " + DesktopNatives.lastError());
            }

            new ServerBootstrap()
                    .channel(DialtoneServerChannel.class)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                            super.userEventTriggered(ctx, evt);
                            if (evt instanceof DialtoneAddress) {
                                onDirectTicket(((DialtoneAddress) evt).actualAddress);
                            }
                        }

                        @Override
                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                            E4mcClient.LOGGER.warn("e4all: direct P2P listener error", cause);
                        }
                    })
                    .childHandler(mcChildHandler)
                    .group(mcGroup)
                    .localAddress(new DialtoneAddress(""))
                    .bind()
                    .addListener((ChannelFutureListener) future -> {
                        if (!future.isSuccess()) {
                            fail(future.cause());
                            return;
                        }
                        if (stopInitiated.get()) {
                            future.channel().close();
                            return;
                        }
                        dialtoneChannel = (DialtoneServerChannel) future.channel();
                        E4mcClient.LOGGER.info("e4all: direct-only iroh endpoint bound (relays disabled)");
                        try {
                            Endpoint ep = dialtoneChannel.getEndpoint();
                            if (ep != null) {
                                String initial = ep.address();
                                if (initial != null && !initial.trim().isEmpty()) {
                                    onDirectTicket(initial);
                                }
                            }
                        } catch (Throwable t) {
                            E4mcClient.LOGGER.debug("e4all: initial direct ticket unavailable yet", t);
                        }
                    });
        } catch (Throwable e) {
            fail(e);
        }
    }

    private void onDirectTicket(String rawTicket) {
        if (stopInitiated.get() || rawTicket == null || rawTicket.trim().isEmpty()) {
            return;
        }
        String sanitized = rawTicket.trim();
        try {
            String candidate = Endpoint.sanitizeTicket(sanitized);
            if (candidate != null && !candidate.trim().isEmpty()) {
                sanitized = candidate.trim();
            }
        } catch (Throwable t) {
            E4mcClient.LOGGER.warn("e4all: sanitizeTicket failed, using raw direct ticket", t);
        }
        if (sanitized.equals(cachedTicket)) {
            return;
        }
        cachedTicket = sanitized;
        String shareCode = sanitized.startsWith("v1_") ? sanitized : "v1_" + sanitized;
        shareCode = hostCoordinator.embedSessionId(shareCode);
        assignedDomain = shareCode;
        state = State.STARTED;

        if (announced.compareAndSet(false, true) && Services.AGNOS.isClient()) {
            String display = Config.INSTANCE.hideDomainInChat.value() ? "(share code hidden, click to copy)" : shareCode;
            ITextComponent codeComp = new TextComponentString(display);
            codeComp.setStyle(new Style()
                    .setColor(TextFormatting.GREEN)
                    .setUnderlined(true)
                    .setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, shareCode))
                    .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            new TextComponentString("Click to copy direct P2P Long Connection Code"))));
            ITextComponent msg = new TextComponentString("[e4all] Direct P2P ready (no relays). Share code: ");
            msg.appendSibling(codeComp);
            E4mcClient.sendClientMessage(msg);
        }

        final Endpoint ep = dialtoneChannel != null ? dialtoneChannel.getEndpoint() : null;
        final String shareCodeForWorker = shareCode;
        Thread regThread = new Thread(() -> {
            if (stopInitiated.get()) {
                return;
            }
            link.e4all.p2p.LegacyHostSessionCoordinator.RegistrationResult reg =
                    hostCoordinator.startOrUpdate(shareCodeForWorker, ep);
            if (!stopInitiated.get() && reg.shortCode != null && Services.AGNOS.isClient()) {
                String displayShort = Config.INSTANCE.hideDomainInChat.value() ? "(short code hidden, click to copy)" : reg.shortCode;
                ITextComponent shortComp = new TextComponentString(displayShort);
                shortComp.setStyle(new Style()
                        .setColor(TextFormatting.AQUA)
                        .setUnderlined(true)
                        .setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, reg.shortCode))
                        .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                new TextComponentString("Click to copy short invite code"))));
                ITextComponent shortMsg = new TextComponentString("[e4all] Short code: ");
                shortMsg.appendSibling(shortComp);
                E4mcClient.sendClientMessage(shortMsg);
            }
        }, "e4all-legacy-host-signaling-init");
        regThread.setDaemon(true);
        regThread.start();
    }

    private void fail(Throwable e) {
        if (stopInitiated.get() || state == State.STOPPED) {
            return;
        }
        state = State.UNHEALTHY;
        failureCause = e;
        cleanupChannels();
        String detail = e == null ? "unknown error" : (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        E4mcClient.LOGGER.error(e, "e4all: direct P2P session failed (relays are disabled): {}", detail);
        E4mcClient.sendClientMessage(new TextComponentString(
                "\u00A7c[e4all]\u00A7r Couldn't host a direct connection: " + detail + ". Try having another player host, turning off any VPN, or switching off mobile data/hotspot."));
    }

    private void cleanupChannels() {
        try {
            hostCoordinator.close();
        } catch (Throwable ignored) {
        }
        DialtoneServerChannel ch = dialtoneChannel;
        dialtoneChannel = null;
        if (ch != null) {
            try {
                ch.close();
            } catch (Throwable ignored) {
            }
        }
        try {
            HostVoiceNegotiator.INSTANCE.stop();
            VoiceConnectionManager.INSTANCE.closeAll();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void stop() {
        if (!stopInitiated.compareAndSet(false, true)) {
            return;
        }
        state = State.STOPPING;
        cleanupChannels();
        state = State.STOPPED;
    }

    @Override
    public State getState() {
        return state;
    }
}
