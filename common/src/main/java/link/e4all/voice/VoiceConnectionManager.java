package link.e4all.voice;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import link.e4all.E4allClient;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class VoiceConnectionManager {
    public static final VoiceConnectionManager INSTANCE = new VoiceConnectionManager();
    private static final GenericFutureListener<Future<? super Void>> LOG_WRITE_FAILURE = f -> {
        if (!f.isSuccess()) {
            E4allClient.LOGGER.warn("e4all voice: failed to write voice data to player", f.cause());
        }
    };
    private final ConcurrentHashMap<UUID, Channel> streams = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicReference<VoicePacketConsumer> packetConsumer = new java.util.concurrent.atomic.AtomicReference<>(null);
    private volatile long lastDropWarnMs = 0L;

    @FunctionalInterface
    public interface VoicePacketConsumer {
        void accept(byte[] data, long timestamp, SyntheticAddress address);
    }

    public void setPacketConsumer(VoicePacketConsumer consumer) {
        this.packetConsumer.set(consumer);
    }

    public VoicePacketConsumer getPacketConsumer() {
        return packetConsumer.get();
    }

    public boolean clearPacketConsumer(VoicePacketConsumer expected) {
        return packetConsumer.compareAndSet(expected, null);
    }

    public boolean hasStream(UUID uuid) {
        if (uuid == null) return false;
        Channel ch = streams.get(uuid);
        return ch != null && ch.isActive();
    }

    public int activeStreamCount() {
        int count = 0;
        for (Channel ch : streams.values()) {
            if (ch != null && ch.isActive()) {
                count++;
            }
        }
        return count;
    }

    public void registerStream(UUID uuid, Channel channel) {
        Channel old = streams.put(uuid, channel);
        if (old != null && old != channel && old.isOpen()) {
            old.close();
        }
        E4allClient.LOGGER.info("Registered voice stream for player {}", uuid);
    }

    public void removeStream(UUID uuid, Channel channel) {
        if (uuid == null || channel == null) return;
        // identity-guarded: a replaced stream's old channel must not unregister the new one
        if (!streams.remove(uuid, channel)) {
            E4allClient.LOGGER.debug("Voice stream for player {} was already replaced; keeping current mapping", uuid);
            return;
        }
        E4allClient.LOGGER.info("Removed voice stream for player {}", uuid);
    }

    public void sendToPlayer(UUID uuid, byte[] data) {
        Channel channel = streams.get(uuid);
        if (channel != null && channel.isActive()) {
            if (!channel.isWritable()) {
                long now = System.currentTimeMillis();
                if (now - lastDropWarnMs > 5_000L) {
                    lastDropWarnMs = now;
                    E4allClient.LOGGER.warn("e4all voice: voice stream for player {} is backpressured, dropping packet", uuid);
                }
                return;
            }
            VoiceFraming.sendVoiceData(channel, data).addListener(LOG_WRITE_FAILURE);
        } else {
            long now = System.currentTimeMillis();
            if (now - lastDropWarnMs > 5_000L) {
                lastDropWarnMs = now;
                E4allClient.LOGGER.warn("e4all voice: cannot send voice packet to player {}: stream is null or inactive (registered streams: {})",
                        uuid, streams.keySet());
            }
        }
    }

    public void closeAll() {
        Map<UUID, Channel> snapshot = new HashMap<>(streams);
        streams.clear();
        for (Channel ch : snapshot.values()) {
            try {
                if (ch.isActive()) {
                    ByteBuf buf = ch.alloc().buffer(1);
                    try {
                        buf.writeByte(VoiceFraming.MSG_CLOSE);
                    } catch (Throwable t) {
                        io.netty.util.ReferenceCountUtil.safeRelease(buf);
                        throw t;
                    }
                    ch.writeAndFlush(buf).addListener(f -> ch.close());
                } else if (ch.isOpen()) {
                    ch.close();
                }
            } catch (Exception e) {
                E4allClient.LOGGER.debug("Error closing voice channel", e);
            }
        }
    }
}
