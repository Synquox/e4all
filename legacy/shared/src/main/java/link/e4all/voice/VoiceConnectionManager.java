package link.e4all.voice;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public final class VoiceConnectionManager {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    public static final VoiceConnectionManager INSTANCE = new VoiceConnectionManager();

    private static final GenericFutureListener<Future<? super Void>> LOG_WRITE_FAILURE = new GenericFutureListener<Future<? super Void>>() {
        @Override
        public void operationComplete(Future<? super Void> f) {
            if (!f.isSuccess()) {
                LOGGER.warn(f.cause(), "e4all voice: failed to write voice data to player");
            }
        }
    };

    private final ConcurrentHashMap<UUID, Channel> streams = new ConcurrentHashMap<UUID, Channel>();
    private final AtomicReference<VoicePacketConsumer> packetConsumer = new AtomicReference<VoicePacketConsumer>(null);
    private volatile long lastDropWarnMs = 0L;

    @FunctionalInterface
    public interface VoicePacketConsumer {
        void accept(byte[] data, long timestamp, SyntheticAddress address);
    }

    private VoiceConnectionManager() {}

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
        LOGGER.info("Registered voice stream for player {}", uuid);
    }

    public void removeStream(UUID uuid, Channel channel) {
        if (uuid == null || channel == null) return;
        // identity-guarded: a replaced stream's old channel must not unregister the new one
        if (!streams.remove(uuid, channel)) {
            LOGGER.debug("Voice stream for player {} was already replaced; keeping current mapping", uuid);
            return;
        }
        LOGGER.info("Removed voice stream for player {}", uuid);
    }

    public void sendToPlayer(UUID uuid, byte[] data) {
        Channel channel = streams.get(uuid);
        if (channel != null && channel.isActive()) {
            if (!channel.isWritable()) {
                long now = System.currentTimeMillis();
                if (now - lastDropWarnMs > 5000L) {
                    lastDropWarnMs = now;
                    LOGGER.warn("e4all voice: voice stream for player {} is backpressured, dropping packet", uuid);
                }
                return;
            }
            VoiceFraming.sendVoiceData(channel, data).addListener(LOG_WRITE_FAILURE);
        } else {
            long now = System.currentTimeMillis();
            if (now - lastDropWarnMs > 5000L) {
                lastDropWarnMs = now;
                LOGGER.warn("e4all voice: cannot send voice packet to player {}: stream is null or inactive (registered streams: {})",
                        uuid, streams.keySet());
            }
        }
    }

    public void closeAll() {
        Map<UUID, Channel> snapshot = new HashMap<UUID, Channel>(streams);
        streams.clear();
        for (final Channel ch : snapshot.values()) {
            try {
                if (ch.isActive()) {
                    ByteBuf buf = ch.alloc().buffer(1);
                    try {
                        buf.writeByte(VoiceFraming.MSG_CLOSE);
                    } catch (Throwable t) {
                        ReferenceCountUtil.safeRelease(buf);
                        throw t;
                    }
                    ch.writeAndFlush(buf).addListener((ChannelFutureListener) f -> ch.close());
                } else if (ch.isOpen()) {
                    ch.close();
                }
            } catch (Exception e) {
                LOGGER.debug(e, "Error closing voice channel");
            }
        }
    }
}
