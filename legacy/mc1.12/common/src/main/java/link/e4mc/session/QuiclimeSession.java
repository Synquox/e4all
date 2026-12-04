/**
 * MIT License
 *
 * Copyright (c) 2024 Skye
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package link.e4mc.session;

import com.google.gson.Gson;
import dev.xhyrom.e4mc.shadow.io.netty.bootstrap.Bootstrap;
import dev.xhyrom.e4mc.shadow.io.netty.buffer.ByteBuf;
import dev.xhyrom.e4mc.shadow.io.netty.buffer.Unpooled;
import dev.xhyrom.e4mc.shadow.io.netty.channel.Channel;
import dev.xhyrom.e4mc.shadow.io.netty.channel.ChannelFuture;
import dev.xhyrom.e4mc.shadow.io.netty.channel.ChannelFutureListener;
import dev.xhyrom.e4mc.shadow.io.netty.channel.ChannelHandler;
import dev.xhyrom.e4mc.shadow.io.netty.channel.ChannelHandlerContext;
import dev.xhyrom.e4mc.shadow.io.netty.channel.ChannelInboundHandlerAdapter;
import dev.xhyrom.e4mc.shadow.io.netty.channel.ChannelInitializer;
import dev.xhyrom.e4mc.shadow.io.netty.channel.ChannelOption;
import dev.xhyrom.e4mc.shadow.io.netty.channel.EventLoop;
import dev.xhyrom.e4mc.shadow.io.netty.channel.SimpleChannelInboundHandler;
import dev.xhyrom.e4mc.shadow.io.netty.channel.nio.NioEventLoopGroup;
import dev.xhyrom.e4mc.shadow.io.netty.channel.socket.ChannelInputShutdownReadComplete;
import dev.xhyrom.e4mc.shadow.io.netty.channel.socket.nio.NioDatagramChannel;
import dev.xhyrom.e4mc.shadow.io.netty.channel.socket.nio.NioSocketChannel;
import dev.xhyrom.e4mc.shadow.io.netty.handler.codec.ByteToMessageCodec;
import dev.xhyrom.e4mc.shadow.io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import dev.xhyrom.e4mc.shadow.io.netty.incubator.codec.quic.QuicChannel;
import dev.xhyrom.e4mc.shadow.io.netty.incubator.codec.quic.QuicClientCodecBuilder;
import dev.xhyrom.e4mc.shadow.io.netty.incubator.codec.quic.QuicSslContext;
import dev.xhyrom.e4mc.shadow.io.netty.incubator.codec.quic.QuicSslContextBuilder;
import dev.xhyrom.e4mc.shadow.io.netty.incubator.codec.quic.QuicStreamChannel;
import dev.xhyrom.e4mc.shadow.io.netty.incubator.codec.quic.QuicStreamType;
import dev.xhyrom.e4mc.shadow.io.netty.util.concurrent.ScheduledFuture;
import link.e4all.DialtoneControlMessages;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneServerChannel;
import link.e4all.natives.DesktopNatives;
import link.e4all.voice.HostVoiceNegotiator;
import link.e4all.voice.VoiceConnectionManager;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.iroh.Endpoint;
import link.e4mc.platform.Services;
import link.e4mc.util.SSLUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.Style;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraft.util.text.event.HoverEvent;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class QuiclimeSession implements E4mcSession {
    private static final Gson gson = new Gson();
    private static final long STOP_WATCHDOG_MS = 5000L;

    private static class ControlMessageCodec extends ByteToMessageCodec<DialtoneControlMessages.ControlMessage> {
        @Override
        protected void encode(ChannelHandlerContext ctx, DialtoneControlMessages.ControlMessage msg, ByteBuf out) {
            byte[] framed = DialtoneControlMessages.encodeWithVarInt(msg);
            out.writeBytes(framed);
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            in.markReaderIndex();
            int size = 0;
            int shift = 0;
            byte b;
            do {
                if (!in.isReadable()) {
                    in.resetReaderIndex();
                    return;
                }
                b = in.readByte();
                size |= (b & 0x7F) << shift;
                shift += 7;
                if (shift > 35) {
                    throw new RuntimeException("VarInt too big");
                }
            } while ((b & 0x80) != 0);

            if (in.readableBytes() < size) {
                in.resetReaderIndex();
                return;
            }

            byte[] buf = new byte[size];
            in.readBytes(buf);
            DialtoneControlMessages.ControlMessage decoded = DialtoneControlMessages.decodeJsonPayload(buf);
            if (decoded != null) {
                out.add(decoded);
            }
        }
    }

    private class ToMinecraftHandler extends ChannelInboundHandlerAdapter {
        final QuicStreamChannel toQuiclime;

        ToMinecraftHandler(QuicStreamChannel channel) {
            this.toQuiclime = channel;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            ctx.read();
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            toQuiclime.writeAndFlush(msg).addListener(it -> {
                if (it.isSuccess()) {
                    ctx.channel().read();
                } else {
                    E4mcClient.LOGGER.info(it.cause());
                    QuiclimeSession.this.state = State.UNHEALTHY;
                    E4mcClient.sendClientMessage(new TextComponentTranslation("text.e4all_minecraft.error"));
                    toQuiclime.close();
                }
            });
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            E4mcClient.LOGGER.info("channel inactive(from MC): {} (MC: {})", toQuiclime, ctx.channel());
            if (toQuiclime.isActive()) {
                toQuiclime.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
            super.exceptionCaught(ctx, cause);
            E4mcClient.LOGGER.info(cause);
            QuiclimeSession.this.state = State.UNHEALTHY;
            E4mcClient.sendClientMessage(new TextComponentTranslation("text.e4all_minecraft.error"));
            this.channelInactive(ctx);
        }
    }

    private class ToQuiclimeHandler extends ChannelInboundHandlerAdapter {
        Channel toMinecraft;

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            E4mcClient.LOGGER.info("channel active: {}", ctx.channel());
            ChannelFuture fut = new Bootstrap()
                    .group(group)
                    .channel(NioSocketChannel.class)
                    .handler(new ToMinecraftHandler((QuicStreamChannel) ctx.channel()))
                    .option(ChannelOption.AUTO_READ, false)
                    .connect("127.0.0.1", E4mcClient.localRelayPort);
            toMinecraft = fut.channel();
            fut.addListener(it -> {
                if (it.isSuccess()) {
                    ctx.channel().read();
                } else {
                    E4mcClient.LOGGER.info(it.cause());
                    QuiclimeSession.this.state = State.UNHEALTHY;
                    E4mcClient.sendClientMessage(new TextComponentTranslation("text.e4all_minecraft.error"));
                    ctx.channel().close();
                }
            });
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (toMinecraft != null && toMinecraft.isActive()) {
                toMinecraft.writeAndFlush(msg).addListener(it -> {
                    if (it.isSuccess()) {
                        ctx.channel().read();
                    } else {
                        E4mcClient.LOGGER.info(it.cause());
                        QuiclimeSession.this.state = State.UNHEALTHY;
                        E4mcClient.sendClientMessage(new TextComponentTranslation("text.e4all_minecraft.error"));
                        ((ChannelFuture) it).channel().close();
                    }
                });
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            E4mcClient.LOGGER.info("channel inactive(from Quiclime): {} (MC: {})", ctx.channel(), toMinecraft);
            if (toMinecraft != null && toMinecraft.isActive()) {
                toMinecraft.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt.equals(ChannelInputShutdownReadComplete.INSTANCE)) {
                this.channelInactive(ctx);
            }
            super.userEventTriggered(ctx, evt);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
            super.exceptionCaught(ctx, cause);
            E4mcClient.LOGGER.info(cause);
            QuiclimeSession.this.state = State.UNHEALTHY;
            E4mcClient.sendClientMessage(new TextComponentTranslation("text.e4all_minecraft.error"));
            this.channelInactive(ctx);
        }
    }

    public volatile State state = State.STARTING;
    public volatile Throwable failureCause = null;
    public volatile String assignedDomain = null;

    private static class BrokerResponse {
        String id;
        String host;
        int port;
    }

    private final NioEventLoopGroup group = new NioEventLoopGroup();
    private final io.netty.channel.ChannelHandler mcChildHandler;
    private final io.netty.channel.EventLoopGroup mcGroup;
    private final MinecraftServer ownerServer;

    private volatile NioDatagramChannel datagramChannel;
    private volatile QuicChannel quicChannel;
    private volatile QuicStreamChannel controlStreamChannel;
    private volatile DialtoneServerChannel dialtoneChannel;
    private volatile String cachedTicket;
    private volatile ScheduledFuture<?> keepaliveFuture;
    private volatile ScheduledFuture<?> connectWatchdogFuture;
    private final AtomicInteger missedKeepaliveCount = new AtomicInteger(0);
    private volatile boolean dialtoneAttempted = false;

    public QuiclimeSession() {
        this(null, null, null);
    }

    public QuiclimeSession(
            io.netty.channel.ChannelHandler mcChildHandler,
            io.netty.channel.EventLoopGroup mcGroup,
            MinecraftServer ownerServer) {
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
        Thread thread = new Thread(this::start, "e4mc_minecraft-init");
        thread.setDaemon(true);
        thread.start();
    }

    private static BrokerResponse getRelay() throws Exception {
        if (Config.INSTANCE.useBroker.value()) {
            URL url = new URL(Config.INSTANCE.brokerUrl.value());
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);

            if (conn instanceof HttpsURLConnection) {
                SSLContext sc = SSLContext.getInstance("TLS");

                if (Config.INSTANCE.useInsecureTLS.value()) {
                    E4mcClient.LOGGER.warn("Using insecure TLS for broker connection.\n"
                            + "This disables SSL certificate validation and is not secure.\n"
                            + "It is strongly recommended to install the Zulu 8 JDK or manually import the certificate.\n"
                            + "See https://github.com/xhyrom/e4all-legacy/issues/2#issuecomment-3102506009 for details.");

                    sc.init(null, InsecureTrustManagerFactory.INSTANCE.getTrustManagers(), new SecureRandom());
                    ((HttpsURLConnection) conn).setSSLSocketFactory(sc.getSocketFactory());
                } else {
                    try {
                        E4mcClient.LOGGER.info("Using system default TLS validation for broker connection.");
                        conn.connect();
                    } catch (SSLException e) {
                        E4mcClient.LOGGER.warn("System default TLS validation failed, falling back to bundled cert.");

                        sc.init(null, SSLUtil.createTrustManagersFromCert("/certs/broker.e4mc.link.cert"), new SecureRandom());

                        conn = (HttpsURLConnection) url.openConnection();
                        conn.setRequestMethod("GET");
                        conn.setRequestProperty("Accept", "application/json");
                        conn.setConnectTimeout(5000);
                        conn.setReadTimeout(10000);
                        ((HttpsURLConnection) conn).setSSLSocketFactory(sc.getSocketFactory());
                        conn.connect();
                    }
                }
            }

            E4mcClient.LOGGER.info("req: GET " + url);
            int status = conn.getResponseCode();

            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    status == 200 ? conn.getInputStream() : conn.getErrorStream(), "UTF-8"));
            StringBuilder responseBody = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                responseBody.append(line);
            }
            reader.close();

            E4mcClient.LOGGER.info("resp: HTTP " + status + " Body: " + responseBody);
            if (status != 200) {
                throw new RuntimeException("HTTP error code: " + status);
            }
            return gson.fromJson(responseBody.toString(), BrokerResponse.class);
        } else {
            BrokerResponse resp = new BrokerResponse();
            resp.id = "custom";
            resp.host = Config.INSTANCE.relayHost.value();
            resp.port = Config.INSTANCE.relayPort.value();
            return resp;
        }
    }

    public void start() {
        try {
            final BrokerResponse relayInfo = getRelay();
            E4mcClient.LOGGER.info("using relay {}", relayInfo.id);

            final QuicSslContext context = QuicSslContextBuilder
                    .forClient()
                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                    .applicationProtocols("quiclime")
                    .build();

            ChannelHandler codec = new QuicClientCodecBuilder()
                    .sslContext(context)
                    .sslEngineProvider(it -> context.newEngine(it.alloc(), relayInfo.host, relayInfo.port))
                    .initialMaxStreamsBidirectional(512)
                    .maxIdleTimeout(15, TimeUnit.SECONDS)
                    .initialMaxData(4611686018427387903L)
                    .initialMaxStreamDataBidirectionalRemote(1250000)
                    .initialMaxStreamDataBidirectionalLocal(1250000)
                    .initialMaxStreamDataUnidirectional(1250000)
                    .build();

            new Bootstrap()
                    .group(group)
                    .channel(NioDatagramChannel.class)
                    .handler(codec)
                    .bind(0)
                    .addListener(datagramChannelFuture -> {
                        if (!datagramChannelFuture.isSuccess()) {
                            fail(datagramChannelFuture.cause());
                            return;
                        }
                        if (state == State.STOPPING || state == State.STOPPED) {
                            ((ChannelFuture) datagramChannelFuture).channel().close();
                            return;
                        }
                        datagramChannel = (NioDatagramChannel) ((ChannelFuture) datagramChannelFuture).channel();
                        startConnectWatchdog(datagramChannel.eventLoop());

                        QuicChannel.newBootstrap(datagramChannel)
                                .streamOption(ChannelOption.ALLOW_HALF_CLOSURE, false)
                                .streamOption(ChannelOption.AUTO_READ, false)
                                .streamHandler(new ChannelInitializer<QuicStreamChannel>() {
                                    @Override
                                    protected void initChannel(QuicStreamChannel channel) {
                                        channel.config().setAllowHalfClosure(false);
                                        if (state == State.STOPPING || state == State.STOPPED || state == State.UNHEALTHY) {
                                            channel.close();
                                            return;
                                        }
                                        channel.pipeline().addLast(new ToQuiclimeHandler());
                                    }
                                })
                                .handler(new ChannelInboundHandlerAdapter() {
                                    @Override
                                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
                                        super.exceptionCaught(ctx, cause);
                                        E4mcClient.LOGGER.warn("QUIC channel exception", cause);
                                        fail(cause);
                                    }

                                    @Override
                                    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                        super.channelInactive(ctx);
                                        cancelKeepalive();
                                        if (state != State.STOPPING && state != State.STOPPED) {
                                            E4mcClient.LOGGER.warn("QUIC channel became inactive (relay connection lost)");
                                            stopWithRelayLostMessage();
                                        }
                                    }
                                })
                                .remoteAddress(new InetSocketAddress(resolvePreferIpv4(relayInfo.host), relayInfo.port))
                                .connect()
                                .addListener(quicChannelFuture -> {
                                    cancelConnectWatchdog();
                                    if (!quicChannelFuture.isSuccess()) {
                                        fail(quicChannelFuture.cause());
                                        return;
                                    }
                                    if (state == State.STOPPING || state == State.STOPPED) {
                                        return;
                                    }
                                    quicChannel = (QuicChannel) quicChannelFuture.get();
                                    startKeepalive(quicChannel);

                                    quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                                            new ChannelInitializer<QuicStreamChannel>() {
                                                @Override
                                                protected void initChannel(QuicStreamChannel ch) {
                                                    ch.pipeline().addLast(new ControlMessageCodec(), new SimpleChannelInboundHandler<DialtoneControlMessages.ControlMessage>() {
                                                        @Override
                                                        protected void channelRead0(ChannelHandlerContext ctx, DialtoneControlMessages.ControlMessage msg) {
                                                            missedKeepaliveCount.set(0);
                                                            if (msg instanceof DialtoneControlMessages.DomainAssignmentCompleteMessageClientbound) {
                                                                handleDomainAssigned(((DialtoneControlMessages.DomainAssignmentCompleteMessageClientbound) msg).domain);
                                                            } else if (msg instanceof DialtoneControlMessages.RequestMessageBroadcastMessageClientbound) {
                                                                if (Services.AGNOS.isClient()) {
                                                                    E4mcClient.sendClientMessage(new TextComponentString(
                                                                            ((DialtoneControlMessages.RequestMessageBroadcastMessageClientbound) msg).message));
                                                                }
                                                            } else if (msg instanceof DialtoneControlMessages.UnknownMessageMessageClientbound) {
                                                                E4mcClient.LOGGER.debug("Relay replied unknown_message to a control message");
                                                            } else if (msg instanceof DialtoneControlMessages.HasCapabilitiesMessageClientbound) {
                                                                handleCapabilities(ctx.channel(), ((DialtoneControlMessages.HasCapabilitiesMessageClientbound) msg).caps);
                                                            }
                                                        }
                                                    });
                                                }
                                            }).addListener(it -> {
                                        if (!it.isSuccess()) {
                                            fail(it.cause());
                                            return;
                                        }
                                        QuicStreamChannel streamChannel = (QuicStreamChannel) it.getNow();
                                        controlStreamChannel = streamChannel;
                                        E4mcClient.LOGGER.info("control channel open: {}", streamChannel);
                                        streamChannel
                                                .writeAndFlush(new DialtoneControlMessages.ProbeCapabilitiesMessageServerbound())
                                                .addListener(f -> {
                                                    if (!f.isSuccess()) {
                                                        fail(f.cause());
                                                    } else {
                                                        E4mcClient.LOGGER.info("probing capabilities");
                                                    }
                                                });
                                        streamChannel
                                                .writeAndFlush(new DialtoneControlMessages.RequestDomainAssignmentMessageServerbound())
                                                .addListener(f -> {
                                                    if (!f.isSuccess()) {
                                                        fail(f.cause());
                                                    } else {
                                                        E4mcClient.LOGGER.info("control channel write complete");
                                                    }
                                                });

                                        quicChannel.closeFuture().addListener(ignored -> {
                                            if (datagramChannel != null) {
                                                datagramChannel.close();
                                            }
                                        });
                                    });
                                });
                    });
        } catch (Throwable e) {
            fail(e);
        }
    }

    private void handleDomainAssigned(String domain) {
        state = State.STARTED;
        if (!Services.AGNOS.isClient()) {
            E4mcClient.LOGGER.warn("e4all running on Dedicated Server; This works, but isn't recommended as e4all is designed for short-lived LAN servers");
        }
        boolean isReassignment = assignedDomain != null;
        assignedDomain = domain;
        E4mcClient.LOGGER.info(isReassignment ? "Domain reassigned: {}" : "Domain assigned: {}", domain);

        if (Services.AGNOS.isClient()) {
            String displayDomain = Config.INSTANCE.hideDomainInChat.value() ? "hidden" : domain;
            String copyTarget = domain;
            int port = E4mcClient.localRelayPort > 0 ? E4mcClient.localRelayPort : 25565;

            ITextComponent domainComp = new TextComponentString(displayDomain);
            domainComp.setStyle(new Style()
                    .setColor(TextFormatting.GREEN)
                    .setUnderlined(true)
                    .setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, copyTarget))
                    .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            new TextComponentString("Click to copy domain"))));

            ITextComponent copyBtn = new TextComponentString("[Copy]");
            copyBtn.setStyle(new Style()
                    .setColor(TextFormatting.YELLOW)
                    .setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, copyTarget))
                    .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            new TextComponentString("Click to copy domain"))));

            ITextComponent stopBtn = new TextComponentString("[Stop]");
            stopBtn.setStyle(new Style()
                    .setColor(TextFormatting.RED)
                    .setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/e4all stop"))
                    .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            new TextComponentString("Stop hosting (/e4all stop)"))));

            ITextComponent chatMsg = new TextComponentString("\u00A76[e4all]\u00A7r World hosted!");
            chatMsg.appendSibling(new TextComponentString("\n\u00A77Domain: "));
            chatMsg.appendSibling(domainComp);
            chatMsg.appendSibling(new TextComponentString("\n\u00A77Port: \u00A7f" + port));
            chatMsg.appendSibling(new TextComponentString("\n"));
            chatMsg.appendSibling(copyBtn);
            chatMsg.appendSibling(new TextComponentString(" "));
            chatMsg.appendSibling(stopBtn);

            if (Config.INSTANCE.offlineMode.value()) {
                chatMsg.appendSibling(new TextComponentString(Config.INSTANCE.uuidFixer.value()
                        ? "\n\u00A7e\u26A0 Offline mode + UUID Fix: offline clients can join (Mojang UUIDs resolved)."
                        : "\n\u00A7e\u26A0 Offline mode: offline clients can join."));
            }

            E4mcClient.sendClientMessage(chatMsg);
        }
    }

    private void handleCapabilities(final Channel streamChannel, String[] caps) {
        boolean hasDialtoneSidecar = false;
        if (caps != null) {
            for (String cap : caps) {
                if ("dialtone_sidecar".equals(cap)) {
                    hasDialtoneSidecar = true;
                    break;
                }
            }
        }
        if (!hasDialtoneSidecar || !Config.INSTANCE.dialtoneHostEnabled.value()) {
            return;
        }
        if (mcChildHandler == null || mcGroup == null) {
            E4mcClient.LOGGER.warn("e4all: missing MC NetworkSystem handler/group; P2P disabled, using relay only");
            return;
        }
        if (dialtoneChannel != null && dialtoneChannel.isActive()) {
            String ticket = cachedTicket;
            if (ticket != null) {
                streamChannel
                        .writeAndFlush(new DialtoneControlMessages.DialtoneRegisterTicketMessageServerbound(ticket))
                        .addListener(ignored -> E4mcClient.LOGGER.info("notified server of our ticket (re-registered)"));
            }
            return;
        }
        if (dialtoneAttempted) {
            return;
        }
        dialtoneAttempted = true;

        if (!DesktopNatives.ensureIrohLoaded()) {
            String err = DesktopNatives.lastError();
            E4mcClient.LOGGER.warn("e4all: iroh native library failed to load ({}); hosting via relay only", err);
            E4mcClient.sendClientMessage(new TextComponentString(
                    "\u00A7e[e4all]\u00A7r P2P native library could not be loaded (" + err + "). Hosting via relay only."));
            return;
        }

        if (dialtoneChannel != null) {
            try {
                dialtoneChannel.close();
            } catch (Throwable ignored) {
            }
            dialtoneChannel = null;
        }

        E4mcClient.LOGGER.info("Binding new Dialtone endpoint");
        new io.netty.bootstrap.ServerBootstrap()
                .channel(DialtoneServerChannel.class)
                .handler(new io.netty.channel.ChannelInboundHandlerAdapter() {
                    @Override
                    public void userEventTriggered(io.netty.channel.ChannelHandlerContext ctx, Object evt) throws Exception {
                        super.userEventTriggered(ctx, evt);
                        if (evt instanceof DialtoneAddress) {
                            String ticket = ((DialtoneAddress) evt).actualAddress;
                            if (Config.INSTANCE.dialtoneSanitizeTicket.value()) {
                                ticket = Endpoint.sanitizeTicket(ticket);
                            }
                            String fullTicket = "v1_" + ticket;
                            cachedTicket = fullTicket;
                            streamChannel
                                    .writeAndFlush(new DialtoneControlMessages.DialtoneRegisterTicketMessageServerbound(fullTicket))
                                    .addListener(ignored -> E4mcClient.LOGGER.info("notified server of our ticket"));
                        }
                    }
                })
                .childHandler(mcChildHandler)
                .group(mcGroup)
                .localAddress(new DialtoneAddress(""))
                .bind()
                .addListener((io.netty.channel.ChannelFutureListener) dialtoneChannelFuture -> {
                    if (!dialtoneChannelFuture.isSuccess()) {
                        Throwable cause = dialtoneChannelFuture.cause();
                        E4mcClient.LOGGER.warn("e4all: failed to bind Dialtone P2P endpoint; relay hosting remains active", cause);
                        E4mcClient.sendClientMessage(new TextComponentString(
                                "\u00A7e[e4all]\u00A7r Could not start P2P listener ("
                                        + (cause != null ? cause.getMessage() : "unknown error")
                                        + "). Hosting via relay only."));
                        return;
                    }
                    dialtoneChannel = (DialtoneServerChannel) dialtoneChannelFuture.channel();
                    if (state == State.STOPPING || state == State.STOPPED) {
                        dialtoneChannel.close();
                        dialtoneChannel = null;
                    }
                });
    }

    private void startKeepalive(final QuicChannel channel) {
        cancelKeepalive();
        int interval = Math.max(5, Config.INSTANCE.keepaliveIntervalSeconds.value());
        keepaliveFuture = channel.eventLoop().scheduleAtFixedRate(() -> {
            if (!channel.isActive()) {
                cancelKeepalive();
                return;
            }
            QuicStreamChannel ctrlStream = controlStreamChannel;
            if (ctrlStream == null || !ctrlStream.isActive()) {
                return;
            }
            try {
                ctrlStream.writeAndFlush(new DialtoneControlMessages.ProbeCapabilitiesMessageServerbound())
                        .addListener(f -> {
                            if (!f.isSuccess()) {
                                E4mcClient.LOGGER.warn("Keepalive probe_capabilities write failed", f.cause());
                            }
                        });
                int missed = missedKeepaliveCount.incrementAndGet();
                if (missed >= 3) {
                    E4mcClient.LOGGER.warn("Relay link unhealthy: {} consecutive keepalive probes unanswered; closing channel", missed);
                    if (missed == 3) {
                        try {
                            channel.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable t) {
                E4mcClient.LOGGER.warn("Keepalive probe failed", t);
            }
        }, interval, interval, TimeUnit.SECONDS);
    }

    private void cancelKeepalive() {
        ScheduledFuture<?> future = keepaliveFuture;
        if (future != null && !future.isCancelled()) {
            future.cancel(false);
        }
        keepaliveFuture = null;
    }

    private void cancelConnectWatchdog() {
        ScheduledFuture<?> future = connectWatchdogFuture;
        if (future != null && !future.isCancelled()) {
            future.cancel(false);
        }
        connectWatchdogFuture = null;
    }

    private void startConnectWatchdog(EventLoop loop) {
        cancelConnectWatchdog();
        final int timeoutMs = Math.max(1000, Config.INSTANCE.relayConnectTimeoutMs.value());
        connectWatchdogFuture = loop.schedule(() -> {
            connectWatchdogFuture = null;
            if (quicChannel != null || state == State.STOPPING || state == State.STOPPED) {
                return;
            }
            E4mcClient.LOGGER.warn("Relay connect did not complete within {} ms", timeoutMs);
            NioDatagramChannel dc = datagramChannel;
            datagramChannel = null;
            if (dc != null) {
                try {
                    dc.close();
                } catch (Throwable ignored) {
                }
            }
            fail(new TimeoutException("relay connect timed out after " + timeoutMs + " ms"));
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void stopWithRelayLostMessage() {
        if (state == State.STOPPING || state == State.STOPPED) {
            return;
        }
        state = State.STOPPED;
        failureCause = null;
        cancelKeepalive();
        cancelConnectWatchdog();
        cleanupChannels();
        E4mcClient.sendClientMessage(new TextComponentString(
                "e4all: Relay connection lost. Re-open to LAN or run /e4all restart to host again."));
    }

    private void fail(Throwable e) {
        if (state == State.STOPPING || state == State.STOPPED) {
            return;
        }
        state = State.STOPPED;
        failureCause = e;
        cancelKeepalive();
        cancelConnectWatchdog();
        cleanupChannels();
        E4mcClient.LOGGER.error(e, "e4all: relay session failed");
        E4mcClient.sendClientMessage(new TextComponentTranslation("text.e4all_minecraft.error"));
    }

    private void cleanupChannels() {
        controlStreamChannel = null;
        if (dialtoneChannel != null) {
            try {
                dialtoneChannel.close();
            } catch (Throwable ignored) {
            }
            dialtoneChannel = null;
        }
        try {
            HostVoiceNegotiator.INSTANCE.stop();
            VoiceConnectionManager.INSTANCE.closeAll();
        } catch (Throwable ignored) {
        }
        if (quicChannel != null) {
            try {
                quicChannel.close();
            } catch (Throwable ignored) {
            }
            quicChannel = null;
        }
        if (datagramChannel != null) {
            try {
                datagramChannel.close();
            } catch (Throwable ignored) {
            }
            datagramChannel = null;
        }
        try {
            group.shutdownGracefully();
        } catch (Throwable ignored) {
        }
    }

    private static InetAddress resolvePreferIpv4(String host) throws java.net.UnknownHostException {
        InetAddress[] all = InetAddress.getAllByName(host);
        for (InetAddress addr : all) {
            if (addr instanceof Inet4Address) {
                return addr;
            }
        }
        return all[0];
    }

    private static void afterCloseIfPresent(Channel channel, Consumer<Boolean> callback) {
        if (channel == null) {
            callback.accept(false);
        } else {
            channel.close().addListener(it -> callback.accept(true));
        }
    }

    @Override
    public void stop() {
        if (state == State.STOPPING || state == State.STOPPED) {
            return;
        }
        state = State.STOPPING;
        cancelKeepalive();
        cancelConnectWatchdog();
        controlStreamChannel = null;
        if (dialtoneChannel != null) {
            try {
                dialtoneChannel.close();
            } catch (Throwable ignored) {
            }
            dialtoneChannel = null;
        }
        try {
            HostVoiceNegotiator.INSTANCE.stop();
            VoiceConnectionManager.INSTANCE.closeAll();
        } catch (Throwable ignored) {
        }
        afterCloseIfPresent(quicChannel, a ->
                afterCloseIfPresent(datagramChannel, b ->
                        group.shutdownGracefully().addListener(c -> state = State.STOPPED)));
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(STOP_WATCHDOG_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (state == State.STOPPING) {
                state = State.STOPPED;
            }
        }, "e4all_minecraft-stop-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    @Override
    public State getState() {
        return state;
    }
}
