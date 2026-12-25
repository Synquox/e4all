package link.e4all.dialtone;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.util.internal.StringUtil;
import link.e4all.E4allClient;
import link.e4all.Mirror;
import link.e4all.auth.PasswordAuthGate;
import link.e4all.auth.PasswordHandshake;
import link.e4all.voice.VoiceEndpointStack;
import link.e4mc.iroh.Connection;
import link.e4mc.iroh.Endpoint;
import link.e4mc.iroh.Stream;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class DialtoneChannel extends AbstractChannel {
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    private static final int COALESCE_THRESHOLD = 2048;
    private static final int MAX_COALESCE_BYTES = 32 * 1024;
    // bigger reads = fewer round trips, guests used to fall through unloaded chunks
    private static final int READ_CHUNK_BYTES = 256 * 1024;
    private final ChannelConfig config = new DefaultChannelConfig(this);
    Endpoint endpoint;
    Connection connection;
    Stream stream;
    volatile boolean closed = false;
    AtomicBoolean readInFlight = new AtomicBoolean(false);
    AtomicBoolean writeInFlight = new AtomicBoolean(false);
    AtomicBoolean writePending = new AtomicBoolean(false);
    private long bytesRead;
    private ChannelPromise connectPromise;
    private PasswordAuthGate pendingHostPasswordGate;
    private PasswordAuthGate activeHostGate;
    private boolean hostHandshakeEntered = false;
    private boolean hostGateFailed = false;
    private volatile boolean authGateRunning = false;
    private ScheduledFuture<?> authGateTimeout;
    private byte[] authReadBuf = new byte[0];
    private int authReadLen = 0;
    private byte[] gateLeftover;
    private String authPeerKey;
    private char[] activeClientPassword;

    void setHostPasswordGate(PasswordAuthGate gate) {
        this.pendingHostPasswordGate = gate;
    }

    void activateAfterOptionalHostAuth(PasswordAuthGate gate) {
        if (closed || stream == null) {
            pipeline().fireChannelInactive();
            return;
        }
        if (gate == null) {
            pipeline().fireChannelActive();
            return;
        }
        this.authPeerKey = String.valueOf(remoteAddress());
        this.authGateRunning = true;
        this.hostGateFailed = false;
        this.activeHostGate = gate;
        scheduleAuthTimeout(gate);
        if (gate.isExpired()) {
            failHostGate(gate, PasswordHandshake.FAIL_PROTOCOL, true);
            return;
        }
        if (!gate.tryEnterHandshake(authPeerKey)) {
            failHostGate(gate, PasswordHandshake.FAIL_RATE_LIMITED, true);
            return;
        }
        this.hostHandshakeEntered = true;
        byte[] nonce = PasswordHandshake.newNonce();
        byte[] expected = gate.expectedResponse(nonce);
        gateWrite(PasswordHandshake.frameChallenge(nonce), ok -> {
            if (closed) {
                releaseHostHandshake(gate);
                return;
            }
            readHostResponseFrame(gate, expected);
        }, err -> failHostGate(gate, PasswordHandshake.FAIL_PROTOCOL, true));
    }

    private void readHostResponseFrame(PasswordAuthGate gate, byte[] expected) {
        readAuthFrame(frame -> {
            if (frame.type == PasswordHandshake.TYPE_HELLO && frame.payload.length == 0) {
                // Client preface sent solely to wake up QUIC acceptBi(); wait for TYPE_RESPONSE.
                readAuthFrame(responseFrame -> verifyHostResponseFrame(gate, expected, responseFrame),
                        err -> failHostGate(gate, PasswordHandshake.FAIL_PROTOCOL, true));
                return;
            }
            verifyHostResponseFrame(gate, expected, frame);
        }, err -> failHostGate(gate, PasswordHandshake.FAIL_PROTOCOL, true));
    }

    private void verifyHostResponseFrame(PasswordAuthGate gate, byte[] expected, AuthFrame frame) {
        if (frame.type != PasswordHandshake.TYPE_RESPONSE
                || frame.payload.length != PasswordHandshake.RESPONSE_LEN) {
            failHostGate(gate, PasswordHandshake.FAIL_PROTOCOL, true);
            return;
        }
        boolean valid = PasswordHandshake.constantTimeEquals(expected, frame.payload);
        if (!valid) {
            failHostGate(gate, PasswordHandshake.FAIL_BAD_PASSWORD, true);
            return;
        }
        gate.recordSuccess(authPeerKey);
        gateWrite(PasswordHandshake.frameOk(), ok2 -> {
            releaseHostHandshake(gate);
            completeAuthGateSuccess(null);
        }, err -> {
            failHostGate(gate, PasswordHandshake.FAIL_PROTOCOL, true);
        });
    }

    private void releaseHostHandshake(PasswordAuthGate gate) {
        if (hostHandshakeEntered) {
            hostHandshakeEntered = false;
            if (gate != null) gate.exitHandshake();
        }
        activeHostGate = null;
    }

    private void activateAfterClientAuth(char[] password, DialtoneAddress address, ChannelPromise promise) {
        if (closed || stream == null || password == null || password.length == 0) {
            address.wipeAuthPassword();
            connectPromise = null;
            setPromiseFailure(promise, new IOException(
                    Mirror.translatedString("text.e4all_minecraft.auth.passwordRequired")));
            close();
            return;
        }
        this.authGateRunning = true;
        this.activeClientPassword = password.clone();
        address.wipeAuthPassword();
        scheduleClientAuthTimeout(promise);
        // Wake up the host's Quinn/iroh acceptBi() before waiting for TYPE_CHALLENGE.
        gateWrite(PasswordHandshake.frameHello(), ignored -> {
            if (closed) {
                failClientAuth(promise, Mirror.translatedString("text.e4all_minecraft.auth.closedDuringAuthentication"));
                return;
            }
            readAuthFrame(frame -> {
            if (frame.type == PasswordHandshake.TYPE_FAIL) {
                failClientAuth(promise, authFailureMessage(PasswordHandshake.failReason(frame.payload)));
                return;
            }
            if (frame.type != PasswordHandshake.TYPE_CHALLENGE
                    || frame.payload.length != PasswordHandshake.NONCE_LEN) {
                failClientAuth(promise, authFailureMessage(PasswordHandshake.FAIL_PROTOCOL));
                return;
            }
            byte[] response;
            try {
                response = PasswordHandshake.responseFor(activeClientPassword, frame.payload);
            } catch (Throwable t) {
                failClientAuth(promise, authFailureMessage(PasswordHandshake.FAIL_PROTOCOL));
                return;
            } finally {
                wipeClientPassword();
            }
            gateWrite(PasswordHandshake.frameResponse(response), ok -> {
                if (closed) {
                    failClientAuth(promise, Mirror.translatedString("text.e4all_minecraft.auth.closedDuringAuthentication"));
                    return;
                }
                readAuthFrame(frame2 -> {
                    if (frame2.type == PasswordHandshake.TYPE_OK) {
                        cancelAuthTimeout();
                        connectPromise = null;
                        authGateRunning = false;
                        gateLeftover = drainAuthLeftover();
                        eventLoop().execute(() -> {
                            if (closed) {
                                setPromiseFailure(promise, new java.nio.channels.ClosedChannelException());
                                return;
                            }
                            pipeline().fireChannelActive();
                            if (gateLeftover != null) {
                                byte[] leftover = gateLeftover;
                                gateLeftover = null;
                                pipeline().fireChannelRead(Unpooled.wrappedBuffer(leftover));
                                pipeline().fireChannelReadComplete();
                            }
                            setPromiseSuccess(promise);
                        });
                        return;
                    }
                    int reason = frame2.type == PasswordHandshake.TYPE_FAIL
                            ? PasswordHandshake.failReason(frame2.payload)
                            : PasswordHandshake.FAIL_PROTOCOL;
                    failClientAuth(promise, authFailureMessage(reason));
                }, err -> failClientAuth(promise, Mirror.translatedString("text.e4all_minecraft.auth.closedDuringAuthentication")));
            }, err -> failClientAuth(promise, Mirror.translatedString("text.e4all_minecraft.auth.closedDuringAuthentication")));
        }, err -> failClientAuth(promise, Mirror.translatedString("text.e4all_minecraft.auth.couldNotReadChallenge")));
        }, err -> failClientAuth(promise, Mirror.translatedString("text.e4all_minecraft.auth.closedDuringAuthentication")));
    }

    private static String authFailureMessage(int reason) {
        if (reason == PasswordHandshake.FAIL_RATE_LIMITED) {
            return Mirror.translatedString("text.e4all_minecraft.auth.rateLimited");
        }
        if (reason == PasswordHandshake.FAIL_PROTOCOL) {
            return Mirror.translatedString("text.e4all_minecraft.auth.protocolMismatch");
        }
        return Mirror.translatedString("text.e4all_minecraft.auth.incorrectPassword");
    }

    private void wipeClientPassword() {
        if (activeClientPassword != null) {
            java.util.Arrays.fill(activeClientPassword, '\0');
            activeClientPassword = null;
        }
    }

    private void completeAuthGateSuccess(ChannelPromise clientPromise) {
        cancelAuthTimeout();
        authGateRunning = false;
        hostHandshakeEntered = false;
        activeHostGate = null;
        gateLeftover = drainAuthLeftover();
        pipeline().fireChannelActive();
        if (gateLeftover != null) {
            byte[] leftover = gateLeftover;
            gateLeftover = null;
            pipeline().fireChannelRead(Unpooled.wrappedBuffer(leftover));
            pipeline().fireChannelReadComplete();
        }
        if (clientPromise != null) {
            setPromiseSuccess(clientPromise);
        }
        if (isActive() && config().isAutoRead() && !readInFlight.get()) {
            doBeginRead();
        }
    }

    private void failHostGate(PasswordAuthGate gate, int reason, boolean sendFrame) {
        if (hostGateFailed) return;
        hostGateFailed = true;
        cancelAuthTimeout();
        authGateRunning = false;
        gate.recordFailure(authPeerKey);
        Runnable closeAction = () -> eventLoop().execute(this::close);
        if (sendFrame && !closed && stream != null) {
            gateWrite(PasswordHandshake.frameFail(reason), ok -> {
                releaseHostHandshake(gate);
                activeHostGate = null;
                closeAction.run();
            }, err -> {
                releaseHostHandshake(gate);
                activeHostGate = null;
                closeAction.run();
            });
        } else {
            releaseHostHandshake(gate);
            activeHostGate = null;
            closeAction.run();
        }
    }

    private void failClientAuth(ChannelPromise promise, String message) {
        cancelAuthTimeout();
        authGateRunning = false;
        connectPromise = null;
        wipeClientPassword();
        setPromiseFailure(promise, new IOException(message));
        eventLoop().execute(this::close);
    }

    private void scheduleAuthTimeout(PasswordAuthGate gate) {
        cancelAuthTimeout();
        try {
            authGateTimeout = eventLoop().schedule(() -> {
                if (authGateRunning) {
                    failHostGate(gate, PasswordHandshake.FAIL_PROTOCOL, false);
                }
            }, 10, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    private void scheduleClientAuthTimeout(ChannelPromise promise) {
        cancelAuthTimeout();
        try {
            authGateTimeout = eventLoop().schedule(() -> {
                if (authGateRunning) {
                    failClientAuth(promise, Mirror.translatedString("text.e4all_minecraft.auth.timeout"));
                }
            }, 10, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    private void cancelAuthTimeout() {
        ScheduledFuture<?> t = authGateTimeout;
        authGateTimeout = null;
        if (t != null) {
            try {
                t.cancel(false);
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class AuthFrame {
        final int type;
        final byte[] payload;

        AuthFrame(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }
    }

    private void readAuthFrame(Consumer<AuthFrame> onFrame, Consumer<Throwable> onError) {
        readAuthExact(PasswordHandshake.HEADER_LEN, header -> {
            if (!PasswordHandshake.looksLikeAuthMagic(header)
                    || (header[8] & 0xff) != PasswordHandshake.VERSION) {
                onError.accept(new IOException("invalid auth frame header"));
                return;
            }
            int type = header[9] & 0xff;
            int len = ((header[10] & 0xff) << 8) | (header[11] & 0xff);
            if (len < 0 || len > PasswordHandshake.MAX_PAYLOAD) {
                onError.accept(new IOException("auth frame too large"));
                return;
            }
            if (len == 0) {
                onFrame.accept(new AuthFrame(type, new byte[0]));
                return;
            }
            readAuthExact(len, payload -> onFrame.accept(new AuthFrame(type, payload)), onError);
        }, onError);
    }

    private void readAuthExact(int count, Consumer<byte[]> onDone, Consumer<Throwable> onError) {
        if (count <= 0) {
            onDone.accept(new byte[0]);
            return;
        }
        if (authReadLen >= count) {
            byte[] out = new byte[count];
            System.arraycopy(authReadBuf, 0, out, 0, count);
            int remaining = authReadLen - count;
            if (remaining > 0) System.arraycopy(authReadBuf, count, authReadBuf, 0, remaining);
            authReadLen = remaining;
            onDone.accept(out);
            return;
        }
        if (closed || stream == null) {
            onError.accept(new java.nio.channels.ClosedChannelException());
            return;
        }
        try {
            stream.readIrohStreamByteArray(512).thenAccept(chunk -> {
                eventLoop().execute(() -> {
                    if (closed || stream == null) {
                        onError.accept(new java.nio.channels.ClosedChannelException());
                        return;
                    }
                    if (chunk == null || chunk.length == 0) {
                        onError.accept(new java.io.EOFException("stream closed during password authentication"));
                        return;
                    }
                    appendAuthBytes(chunk);
                    readAuthExact(count, onDone, onError);
                });
            }).exceptionally(t -> {
                eventLoop().execute(() -> onError.accept(t == null ? new IOException("auth read failed") : t));
                return null;
            });
        } catch (Throwable t) {
            onError.accept(t);
        }
    }

    private void appendAuthBytes(byte[] chunk) {
        int needed = authReadLen + chunk.length;
        if (needed > authReadBuf.length) {
            int newLen = Math.max(needed, Math.max(64, authReadBuf.length * 2));
            byte[] grown = new byte[newLen];
            if (authReadLen > 0) System.arraycopy(authReadBuf, 0, grown, 0, authReadLen);
            authReadBuf = grown;
        }
        System.arraycopy(chunk, 0, authReadBuf, authReadLen, chunk.length);
        authReadLen += chunk.length;
    }

    private byte[] drainAuthLeftover() {
        if (authReadLen <= 0) return null;
        byte[] leftover = new byte[authReadLen];
        System.arraycopy(authReadBuf, 0, leftover, 0, authReadLen);
        authReadLen = 0;
        return leftover;
    }

    private void gateWrite(byte[] frame, Consumer<Void> onDone, Consumer<Throwable> onError) {
        if (closed || stream == null) {
            onError.accept(new java.nio.channels.ClosedChannelException());
            return;
        }
        try {
            stream.writeIrohStreamByteArray(frame, 0, frame.length).thenAccept(nothing -> {
                eventLoop().execute(() -> onDone.accept(null));
            }).exceptionally(t -> {
                eventLoop().execute(() -> onError.accept(t == null ? new IOException("auth write failed") : t));
                return null;
            });
        } catch (Throwable t) {
            onError.accept(t);
        }
    }


    public DialtoneChannel() {
        super(null);
    }

    DialtoneChannel(DialtoneServerChannel parent) {
        super(parent);
        endpoint = parent.endpoint;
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
        return connection != null ? new DialtoneAddress(connection.peerAddress()) : null;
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
        cancelAuthTimeout();
        if (authGateRunning) {
            authGateRunning = false;
            if (hostHandshakeEntered) {
                releaseHostHandshake(activeHostGate);
            }
            wipeClientPassword();
        } else {
            hostHandshakeEntered = false;
            activeHostGate = null;
        }
        if (authReadBuf != null) {
            java.util.Arrays.fill(authReadBuf, (byte) 0);
            authReadBuf = new byte[0];
            authReadLen = 0;
        }
        gateLeftover = null;
        ChannelPromise cp = this.connectPromise;
        if (cp != null && !cp.isDone()) {
            this.connectPromise = null;
            cp.tryFailure(new java.nio.channels.ClosedChannelException());
        }
        try {
            if (stream != null) {
                stream.close();
            }
        } catch (Throwable e) {
            E4allClient.LOGGER.warn("Error closing dialtone stream", e);
        }
        final Connection connToClose = this.connection;
        if (connToClose != null) {
            try {
                eventLoop().schedule(() -> {
                    try {
                        connToClose.close(0, new byte[0]);
                    } catch (Throwable e) {
                        E4allClient.LOGGER.debug("Error closing delayed dialtone connection", e);
                    }
                }, 3, TimeUnit.SECONDS);
            } catch (Throwable t) {
                try {
                    connToClose.close(0, new byte[0]);
                } catch (Throwable ignored) {
                }
            }
        }
        stream = null;
        connection = null;
    }

    @Override
    protected void doBeginRead() {
        if (!isActive()) {
            return;
        }
        if (!readInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            stream.readIrohStreamByteArray(READ_CHUNK_BYTES).thenAccept(arr -> {
                readInFlight.set(false);
                // fire pipeline events on the event loop, iroh might finish on a native thread
                eventLoop().execute(() -> {
                    if (arr == null || arr.length == 0) {
                        if (!closed) {
                            close();
                        }
                        return;
                    }
                    trackRead(arr.length);
                    pipeline().fireChannelRead(Unpooled.wrappedBuffer(arr));
                    pipeline().fireChannelReadComplete();
                    // next read on event loop to avoid stack overflow
                    if (isActive() && config().isAutoRead()) {
                        doBeginRead();
                    }
                });
            }).exceptionally(t -> {
                readInFlight.set(false);
                eventLoop().execute(() -> handleReadFailure(t));
                return null;
            });
        } catch (Throwable t) {
            readInFlight.set(false);
            handleReadFailure(t);
        }
    }

    void handleReadFailure(Throwable t) {
        if (closed) {
            return;
        }
        if (isConnectionLost(t)) {
            close();
            return;
        }
        pipeline().fireExceptionCaught(t);
        if (isActive() && config().isAutoRead()) {
            doBeginRead();
        }
    }

    public static boolean isConnectionLost(Throwable t) {
        if (t == null) return false;
        Throwable curr = t;
        while (curr != null) {
            if (curr instanceof link.e4mc.iroh.NativeException || curr instanceof java.io.IOException) {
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

    private void trackRead(int bytes) {
        bytesRead += bytes;
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) {
        if (!writeInFlight.compareAndSet(false, true)) {
            writePending.set(true);
            return;
        }
        doWriteNext(in);
    }

    private void doWriteNext(ChannelOutboundBuffer in) {
        ByteBuf buf = null;
        while (true) {
            Object msg = in.current();
            if (msg == null) {
                finishWriteCycle();
                return;
            }
            if (!(msg instanceof ByteBuf candidate)) {
                in.remove(new UnsupportedOperationException(
                        "unsupported message type: " + StringUtil.simpleClassName(msg)));
                finishWriteCycle();
                return;
            }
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

        ByteBuffer byteBuffer = null;
        try {
            byteBuffer = buf.nioBuffer();
            if (!byteBuffer.isDirect()) {
                byteBuffer = null;
            }
        } catch (UnsupportedOperationException ignored) {
        }
        try {
            if (byteBuffer == null) {
                int len = buf.readableBytes();
                byte[] arr = new byte[len];
                buf.readBytes(arr, 0, len);
                stream.writeIrohStreamByteArray(arr, 0, arr.length).thenAccept(nothing -> {
                    eventLoop().execute(() -> {
                        in.remove();
                        doWriteNext(in);
                    });
                }).exceptionally(t -> {
                    eventLoop().execute(() -> writeFailed(in, t));
                    return null;
                });
            } else {
                final int pos = byteBuffer.position();
                final int rem = byteBuffer.remaining();
                stream.writeIrohStreamByteBuffer(byteBuffer, pos, rem).thenAccept(nothing -> {
                    eventLoop().execute(() -> {
                        in.remove();
                        doWriteNext(in);
                    });
                }).exceptionally(t -> {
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

    private boolean coalesceAndWrite(ChannelOutboundBuffer in) {
        int count = in.nioBufferCount();
        if (count <= 1) {
            return false;
        }
        ByteBuffer[] nioBuffers = in.nioBuffers(1024, MAX_COALESCE_BYTES);
        count = in.nioBufferCount();
        if (count <= 1) {
            return false;
        }
        int bytesToWrite = (int) Math.min(in.nioBufferSize(), MAX_COALESCE_BYTES);
        if (bytesToWrite <= 0) {
            return false;
        }

        byte[] arr = new byte[bytesToWrite];
        int written = 0;
        for (int i = 0; i < count && written < bytesToWrite; i++) {
            ByteBuffer nioBuf = nioBuffers[i];
            int rem = Math.min(nioBuf.remaining(), bytesToWrite - written);
            nioBuf.get(arr, written, rem);
            written += rem;
        }

        final int finalWritten = written;
        try {
            stream.writeIrohStreamByteArray(arr, 0, finalWritten).thenAccept(nothing -> {
                eventLoop().execute(() -> {
                    in.removeBytes(finalWritten);
                    doWriteNext(in);
                });
            }).exceptionally(t -> {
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
            E4allClient.LOGGER.debug("e4all: error closing late dialtone connection", t);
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
        public void connect(SocketAddress remoteAddress, SocketAddress localAddress, ChannelPromise promise) {
            if (!promise.setUncancellable() || !ensureOpen(promise)) {
                return;
            }
            connectPromise = promise;

            try {
                if (remoteAddress instanceof DialtoneAddress dialtoneAddress) {
                    Endpoint connectEndpoint;
                    if (DialtoneAddress.VOICE_ALPN.equals(dialtoneAddress.alpn)) {
                        connectEndpoint = VoiceEndpointStack.INSTANCE.getOrCreate();
                    } else {
                        connectEndpoint = DialtoneAmbientSession.INSTANCE.getOrStart();
                    }
                    endpoint = connectEndpoint;
                    String[] extraPeerAddrs = DialtoneAddress.VOICE_ALPN.equals(dialtoneAddress.alpn)
                            ? link.e4all.voice.ClientVoiceNegotiator.consumePendingHostAddrs(dialtoneAddress.actualAddress)
                            : link.e4all.p2p.HolePunchCoordinator.consumePendingHostAddrs(dialtoneAddress.actualAddress);
                    connectEndpoint
                            .connectWithCandidates(dialtoneAddress.actualAddress, extraPeerAddrs, dialtoneAddress.alpn.getBytes(StandardCharsets.UTF_8))
                            .thenAccept(conn -> {
                                if (closed) {
                                    dialtoneAddress.wipeAuthPassword();
                                    discardLateConnection(conn);
                                    connectPromise = null;
                                    setPromiseFailure(promise, new java.nio.channels.ClosedChannelException());
                                    return;
                                }
                                connection = conn;
                                conn.openBi().thenAccept(bidi -> {
                                    if (closed) {
                                        try { bidi.close(); } catch (Throwable ignored) {}
                                        dialtoneAddress.wipeAuthPassword();
                                        discardLateConnection(conn);
                                        connectPromise = null;
                                        setPromiseFailure(promise, new java.nio.channels.ClosedChannelException());
                                        return;
                                    }
                                    stream = bidi;
                                    eventLoop().execute(() -> {
                                        if (closed) {
                                            try { bidi.close(); } catch (Throwable ignored) {}
                                            dialtoneAddress.wipeAuthPassword();
                                            discardLateConnection(conn);
                                            connectPromise = null;
                                            setPromiseFailure(promise, new java.nio.channels.ClosedChannelException());
                                            return;
                                        }
                                        connectPromise = null;
                                        if (dialtoneAddress.authPassword != null
                                                && DialtoneAddress.GAME_ALPN.equals(dialtoneAddress.alpn)) {
                                            activateAfterClientAuth(dialtoneAddress.authPassword, dialtoneAddress, promise);
                                        } else {
                                            dialtoneAddress.wipeAuthPassword();
                                            pipeline().fireChannelActive();
                                            setPromiseSuccess(promise);
                                        }
                                    });
                                }).exceptionally(t -> {
                                    dialtoneAddress.wipeAuthPassword();
                                    connectPromise = null;
                                    if (!closed && !promise.isDone()) {
                                        eventLoop().execute(() -> setPromiseFailure(promise, annotateConnectException(t, remoteAddress)));
                                    }
                                    return null;
                                });
                            }).exceptionally(t -> {
                                dialtoneAddress.wipeAuthPassword();
                                connectPromise = null;
                                if (!closed && !promise.isDone()) {
                                    eventLoop().execute(() -> setPromiseFailure(promise, annotateConnectException(t, remoteAddress)));
                                }
                                return null;
                            });
                } else {
                    connectPromise = null;
                    throw new UnsupportedOperationException();
                }
            } catch (Throwable t) {
                if (remoteAddress instanceof DialtoneAddress da) {
                    da.wipeAuthPassword();
                }
                connectPromise = null;
                setPromiseFailure(promise, annotateConnectException(t, remoteAddress));
            }
        }
    }
}
