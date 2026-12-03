package link.e4all.voice;

import de.maxhenkel.voicechat.api.ClientVoicechatSocket;
import de.maxhenkel.voicechat.api.RawUdpPacket;
import link.e4all.dialtone.DialtoneChannel;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

// SVC client socket over Dialtone
public final class DialtoneClientVoicechatSocket implements ClientVoicechatSocket {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final int MAX_PENDING_OUTGOING = 32;
    private static final AtomicReference<DialtoneClientVoicechatSocket> activeInstance =
            new AtomicReference<DialtoneClientVoicechatSocket>();

    public static DialtoneClientVoicechatSocket getActiveInstance() {
        return activeInstance.get();
    }

    public static void clearPending() {
        DialtoneClientVoicechatSocket active = activeInstance.get();
        if (active != null) {
            active.pendingOutgoing.clear();
            active.pendingCount.set(0);
        }
    }

    private final LinkedBlockingQueue<VoiceDataPacket> queue;
    private final ConcurrentLinkedQueue<byte[]> pendingOutgoing = new ConcurrentLinkedQueue<byte[]>();
    private final AtomicInteger pendingCount = new AtomicInteger(0);
    private final InetSocketAddress syntheticSource = new InetSocketAddress("127.0.0.1", 24454);
    private volatile boolean closed = false;
    private volatile long lastDropWarnMs = 0L;

    public DialtoneClientVoicechatSocket() {
        this.queue = ClientVoiceNegotiator.INSTANCE.getOrCreateReceiveQueue();
        activeInstance.set(this);
        ClientVoiceNegotiator.INSTANCE.setActiveSocketHooks(this::flushPending, DialtoneClientVoicechatSocket::clearPending);
    }

    @Override
    public void open() {
        LOGGER.info("e4all voice: SVC client socket installed; voice will use the negotiated Dialtone channel");
    }

    public void flushPending(DialtoneChannel ch) {
        if (ch == null || !ch.isActive() || pendingCount.get() <= 0) {
            return;
        }
        byte[] pending;
        while (ch.isWritable() && (pending = pendingOutgoing.poll()) != null) {
            pendingCount.decrementAndGet();
            try {
                VoiceFraming.sendVoiceData(ch, pending);
            } catch (Throwable t) {
                LOGGER.debug(t, "e4all voice: failed to flush pending voice packet");
            }
        }
    }

    @Override
    public RawUdpPacket read() throws Exception {
        while (!closed) {
            VoiceDataPacket packet = queue.take();
            if (closed) {
                throw new IOException("e4all voice socket closed");
            }
            if (packet == VoiceDataPacket.POISON_PILL) {
                if (closed) {
                    throw new IOException("e4all voice socket closed");
                }
                // Ignore stale poison pill from prior connection if this socket is still active
                continue;
            }
            return new RawUdpPacketImpl(packet.data(), packet.timestampAtReceipt(), syntheticSource);
        }
        throw new IOException("e4all voice socket closed");
    }

    @Override
    public void send(byte[] data, SocketAddress address) {
        if (closed) {
            return;
        }
        if (ClientVoiceNegotiator.INSTANCE.isNegotiationFailed()) {
            return;
        }
        DialtoneChannel ch = ClientVoiceNegotiator.INSTANCE.voiceChannel();
        if (ch == null || !ch.isActive()) {
            if (pendingCount.get() < MAX_PENDING_OUTGOING && pendingOutgoing.offer(data)) {
                pendingCount.incrementAndGet();
            }
            warnChannelNotReady();
            return;
        }
        flushPending(ch);
        if (!ch.isWritable()) {
            warnChannelNotReady();
            return;
        }
        VoiceFraming.sendVoiceData(ch, data);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (activeInstance.compareAndSet(this, null)) {
            ClientVoiceNegotiator.INSTANCE.setActiveSocketHooks(null, null);
        }
        pendingOutgoing.clear();
        pendingCount.set(0);
        // Wake a blocked read(); the negotiator closes the channel on disconnect
        ClientVoiceNegotiator.enqueuePoisonPill(queue);
        ClientVoiceNegotiator.INSTANCE.detachReceiveQueue(queue);
        LOGGER.info("e4all voice: SVC client socket closed");
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    private void warnChannelNotReady() {
        long now = System.currentTimeMillis();
        if (now - lastDropWarnMs > 5000L) {
            lastDropWarnMs = now;
            LOGGER.warn("e4all voice: voice channel not ready yet, buffering outgoing voice packets (negotiation still in progress?)");
        }
    }
}
