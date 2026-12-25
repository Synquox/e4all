package link.e4all.dialtone;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.AbstractChannel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.util.internal.StringUtil;
import link.e4all.natives.DesktopNatives;
import link.e4all.voice.VoiceEndpointStack;
import link.e4mc.iroh.Connection;
import link.e4mc.iroh.Endpoint;
import link.e4mc.iroh.NativeException;
import link.e4mc.iroh.Stream;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class DialtoneChannel extends AbstractChannel {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    private static final int COALESCE_THRESHOLD = 2048;
    private static final int MAX_COALESCE_BYTES = 32 * 1024;
    private static final int READ_CHUNK_BYTES = 256 * 1024;

    private final ChannelConfig config = new DefaultChannelConfig(this);
    Endpoint endpoint;
    Connection connection;
    Stream stream;
    DialtoneAddress targetAddress;
    volatile boolean closed = false;
    final AtomicBoolean readInFlight = new AtomicBoolean(false);
    final AtomicBoolean writeInFlight = new AtomicBoolean(false);
    final AtomicBoolean writePending = new AtomicBoolean(false);
    private ChannelPromise connectPromise;

    public DialtoneChannel() {
        super(null);
    }

    DialtoneChannel(DialtoneServerChannel parent) {
        super(parent);
        this.endpoint = parent.endpoint;
    }

    public byte[] exportKeyingMaterial(byte[] label, byte[] context, int length) {
        return connection.exportKeyingMaterial(label, context, length);
    }

    public String debugInfo() {
        if (connection == null) {
            return "dialtone (connection not established yet)";
        }
        return connection.debugInfo();
    }

    @Override
    protected AbstractUnsafe newUnsafe() {
        return new DialtoneUnsafe();
    }

    @Override
    protected boolean isCompatible(EventLoop loop) {
        return true;
    }

    @Override
    protected SocketAddress localAddress0() {
        return endpoint != null ? new DialtoneAddress(endpoint.address()) : null;
    }

    @Override
    protected SocketAddress remoteAddress0() {
        if (connection != null) {
            return new DialtoneAddress(connection.peerAddress());
        }
        return targetAddress;
    }

    @Override
    protected void doBind(SocketAddress localAddress) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void doDisconnect() {
        doClose();
    }

    @Override
    protected void doClose() {
        if (closed) {
            return;
        }
        closed = true;
        ChannelPromise cp = this.connectPromise;
        if (cp != null && !cp.isDone()) {
            this.connectPromise = null;
            cp.tryFailure(new ClosedChannelException());
        }
        final Stream streamToClose = this.stream;
        this.stream = null;
        if (streamToClose != null) {
            try {
                streamToClose.close();
            } catch (Throwable e) {
                LOGGER.warn(e, "Error closing dialtone stream");
            }
        }
        final Connection connToClose = this.connection;
        this.connection = null;
        if (connToClose != null) {
            try {
                eventLoop().schedule(() -> {
                    try {
                        connToClose.close(0, new byte[0]);
                    } catch (Throwable e) {
                        LOGGER.debug(e, "Error closing delayed dialtone connection");
                    }
                }, 3, TimeUnit.SECONDS);
            } catch (Throwable t) {
                try {
                    connToClose.close(0, new byte[0]);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    protected void doBeginRead() {
        if (!isActive()) {
            return;
        }
        if (!readInFlight.compareAndSet(false, true)) {
            return;
        }
        final Stream currentStream = this.stream;
        if (currentStream == null) {
            readInFlight.set(false);
            return;
        }
        currentStream.readIrohStreamByteArray(READ_CHUNK_BYTES).thenAccept(arr -> {
            readInFlight.set(false);
            eventLoop().execute(() -> {
                if (arr == null || arr.length == 0) {
                    if (!closed) {
                        close();
                    }
                    return;
                }
                pipeline().fireChannelRead(Unpooled.wrappedBuffer(arr));
                pipeline().fireChannelReadComplete();
                if (isActive() && config().isAutoRead()) {
                    doBeginRead();
                }
            });
        }).exceptionally(t -> {
            readInFlight.set(false);
            eventLoop().execute(() -> {
                if (!closed) {
                    if (isConnectionLost(t)) {
                        close();
                    } else {
                        pipeline().fireExceptionCaught(t);
                        if (isActive() && config().isAutoRead()) {
                            doBeginRead();
                        }
                    }
                }
            });
            return null;
        });
    }

    public static boolean isConnectionLost(Throwable t) {
        Throwable curr = t;
        while (curr != null) {
            if (curr instanceof NativeException || curr instanceof IOException) {
                String msg = curr.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase();
                    if (lower.contains("connection lost")
                            || lower.contains("connection closed")
                            || lower.contains("reset")
                            || lower.contains("broken pipe")
                            || lower.contains("timed out")
                            || lower.contains("shutting down")
                            || lower.contains("not connected")) {
                        return true;
                    }
                }
            }
            curr = curr.getCause();
        }
        return false;
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) {
        if (!writeInFlight.compareAndSet(false, true)) {
            writePending.set(true);
            return;
        }
        doWriteNext(in);
    }

    private void doWriteNext(final ChannelOutboundBuffer in) {
        ByteBuf buf;
        while (true) {
            Object msg = in.current();
            if (msg == null) {
                writeInFlight.set(false);
                if (writePending.compareAndSet(true, false) && !closed) {
                    eventLoop().execute(() -> unsafe().flush());
                }
                return;
            }
            if (!(msg instanceof ByteBuf)) {
                in.remove(new UnsupportedOperationException(
                        "unsupported message type: " + StringUtil.simpleClassName(msg)));
                writeInFlight.set(false);
                return;
            }
            ByteBuf candidate = (ByteBuf) msg;
            if (!candidate.isReadable()) {
                in.remove();
                continue;
            }
            buf = candidate;
            break;
        }

        if (in.nioBufferCount() > 1 && buf.readableBytes() <= COALESCE_THRESHOLD && coalesceAndWrite(in)) {
            return;
        }

        final Stream currentStream = this.stream;
        if (currentStream == null || closed) {
            in.remove(new ClosedChannelException());
            writeInFlight.set(false);
            return;
        }

        ByteBuffer byteBuffer = null;
        try {
            if (buf.nioBufferCount() == 1) {
                byteBuffer = buf.nioBuffer();
                if (!byteBuffer.isDirect()) {
                    byteBuffer = null;
                }
            }
        } catch (UnsupportedOperationException ignored) {
        }

        try {
            if (byteBuffer == null) {
                int len = buf.readableBytes();
                byte[] arr = new byte[len];
                buf.readBytes(arr, 0, len);
                currentStream.writeIrohStreamByteArray(arr, 0, arr.length).thenAccept(nothing ->
                        eventLoop().execute(() -> {
                            in.remove();
                            doWriteNext(in);
                        })
                ).exceptionally(t -> {
                    eventLoop().execute(() -> writeFailed(in, t));
                    return null;
                });
            } else {
                final int pos = byteBuffer.position();
                final int rem = byteBuffer.remaining();
                currentStream.writeIrohStreamByteBuffer(byteBuffer, pos, rem).thenAccept(nothing ->
                        eventLoop().execute(() -> {
                            in.remove();
                            doWriteNext(in);
                        })
                ).exceptionally(t -> {
                    eventLoop().execute(() -> writeFailed(in, t));
                    return null;
                });
            }
        } catch (Throwable e) {
            writeFailed(in, e);
        }
    }

    private void finishWriteCycle() {
        writeInFlight.set(false);
        if (writePending.compareAndSet(true, false) && !closed) {
            eventLoop().execute(() -> unsafe().flush());
        }
    }

    private boolean coalesceAndWrite(final ChannelOutboundBuffer in) {
        int count = in.nioBufferCount();
        if (count <= 1) {
            return false;
        }
        ByteBuffer[] nioBuffers = in.nioBuffers();
        count = in.nioBufferCount();
        if (count <= 1 || nioBuffers == null) {
            return false;
        }
        int bytesToWrite = (int) Math.min(in.nioBufferSize(), MAX_COALESCE_BYTES);
        if (bytesToWrite <= 0) {
            return false;
        }

        byte[] arr = new byte[bytesToWrite];
        int written = 0;
        for (int i = 0; i < count && i < nioBuffers.length && written < bytesToWrite; i++) {
            ByteBuffer nioBuf = nioBuffers[i];
            if (nioBuf == null) {
                break;
            }
            int rem = Math.min(nioBuf.remaining(), bytesToWrite - written);
            nioBuf.get(arr, written, rem);
            written += rem;
        }

        if (written == 0) {
            return false;
        }

        final Stream currentStream = this.stream;
        if (currentStream == null || closed) {
            writeFailed(in, new ClosedChannelException());
            return true;
        }

        final int finalWritten = written;
        try {
            currentStream.writeIrohStreamByteArray(arr, 0, finalWritten).thenAccept(nothing ->
                    eventLoop().execute(() -> {
                        in.removeBytes(finalWritten);
                        doWriteNext(in);
                    })
            ).exceptionally(t -> {
                eventLoop().execute(() -> writeFailed(in, t));
                return null;
            });
        } catch (Throwable e) {
            writeFailed(in, e);
        }
        return true;
    }

    private void writeFailed(ChannelOutboundBuffer in, Throwable t) {
        if (in != null) {
            in.remove(t);
        }
        finishWriteCycle();
        if (!closed) {
            if (isConnectionLost(t)) {
                close();
            } else {
                pipeline().fireExceptionCaught(t);
            }
        }
    }

    private void discardLateConnection(Connection conn) {
        try {
            conn.close(0, new byte[0]);
        } catch (Throwable t) {
            LOGGER.debug(t, "e4all: error closing late dialtone connection");
        }
        if (connection == conn) {
            connection = null;
        }
        stream = null;
        closed = true;
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public boolean isOpen() {
        return !closed;
    }

    @Override
    public boolean isActive() {
        return stream != null && !closed;
    }

    @Override
    public ChannelMetadata metadata() {
        return METADATA;
    }

    private static void setPromiseSuccess(ChannelPromise promise) {
        if (promise != null) {
            promise.trySuccess();
        }
    }

    private static void setPromiseFailure(ChannelPromise promise, Throwable cause) {
        if (promise != null) {
            promise.tryFailure(cause);
        }
    }

    private class DialtoneUnsafe extends AbstractUnsafe {
        @Override
        public void connect(SocketAddress remoteAddress, SocketAddress localAddress, final ChannelPromise promise) {
            if (!promise.setUncancellable() || !ensureOpen(promise)) {
                return;
            }
            connectPromise = promise;

            try {
                if (!(remoteAddress instanceof DialtoneAddress)) {
                    connectPromise = null;
                    throw new UnsupportedOperationException("Expected DialtoneAddress");
                }
                DialtoneAddress dialtoneAddress = (DialtoneAddress) remoteAddress;
                targetAddress = dialtoneAddress;
                Endpoint connectEndpoint;
                if (DialtoneAddress.VOICE_ALPN.equals(dialtoneAddress.alpn)) {
                    connectEndpoint = VoiceEndpointStack.INSTANCE.getOrCreate();
                } else {
                    connectEndpoint = DialtoneAmbientSession.INSTANCE.getOrStart();
                }
                endpoint = connectEndpoint;
                String[] extraPeerAddrs = DialtoneAddress.VOICE_ALPN.equals(dialtoneAddress.alpn)
                        ? link.e4all.voice.ClientVoiceNegotiator.consumePendingHostAddrs(dialtoneAddress.actualAddress)
                        : link.e4all.p2p.LegacyHolePunchCoordinator.consumePendingHostAddrs(dialtoneAddress.actualAddress);
                connectEndpoint
                        .connectWithCandidates(dialtoneAddress.actualAddress, extraPeerAddrs, dialtoneAddress.alpn.getBytes(StandardCharsets.UTF_8))
                        .thenAccept(conn -> {
                            if (closed) {
                                discardLateConnection(conn);
                                connectPromise = null;
                                setPromiseFailure(promise, new ClosedChannelException());
                                return;
                            }
                            connection = conn;
                            conn.openBi().thenAccept(bidi -> {
                                if (closed) {
                                    try {
                                        bidi.close();
                                    } catch (Throwable ignored) {
                                    }
                                    discardLateConnection(conn);
                                    connectPromise = null;
                                    setPromiseFailure(promise, new ClosedChannelException());
                                    return;
                                }
                                stream = bidi;
                                eventLoop().execute(() -> {
                                    if (closed) {
                                        try {
                                            bidi.close();
                                        } catch (Throwable ignored) {
                                        }
                                        discardLateConnection(conn);
                                        connectPromise = null;
                                        setPromiseFailure(promise, new ClosedChannelException());
                                        return;
                                    }
                                    connectPromise = null;
                                    pipeline().fireChannelActive();
                                    setPromiseSuccess(promise);
                                });
                            }).exceptionally(t -> {
                                connectPromise = null;
                                if (!closed && !promise.isDone()) {
                                    eventLoop().execute(() -> setPromiseFailure(promise, t));
                                }
                                return null;
                            });
                        }).exceptionally(t -> {
                            connectPromise = null;
                            if (!closed && !promise.isDone()) {
                                eventLoop().execute(() -> setPromiseFailure(promise, t));
                            }
                            return null;
                        });
            } catch (Throwable t) {
                connectPromise = null;
                setPromiseFailure(promise, t);
            }
        }
    }
}
