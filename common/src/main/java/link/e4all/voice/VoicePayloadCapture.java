package link.e4all.voice;

import link.e4all.RawPayload;
import net.minecraft.network.FriendlyByteBuf;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

// Per-payload capture and duplicate-delivery tracking across custom-payload mixins and receivers.
final class VoicePayloadCapture {
    private static final ThreadLocal<byte[]> STAGED_BYTES = new ThreadLocal<>();
    private static final ReferenceQueue<Object> CAPTURED_QUEUE = new ReferenceQueue<>();
    private static final ConcurrentHashMap<IdentityWeakRef, byte[]> CAPTURED_PAYLOADS = new ConcurrentHashMap<>();
    private static final ReferenceQueue<Object> HANDLED_QUEUE = new ReferenceQueue<>();
    private static final ConcurrentHashMap<IdentityWeakRef, Boolean> HANDLED_PAYLOADS = new ConcurrentHashMap<>();

    private VoicePayloadCapture() {}

    private static final class IdentityWeakRef extends WeakReference<Object> {
        private final int hash;

        IdentityWeakRef(Object referent) {
            super(referent);
            this.hash = System.identityHashCode(referent);
        }

        IdentityWeakRef(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof IdentityWeakRef other)) return false;
            Object selfRef = this.get();
            return selfRef != null && selfRef == other.get();
        }
    }

    private static void expungeStale(ReferenceQueue<Object> queue, ConcurrentHashMap<IdentityWeakRef, ?> map) {
        Object ref;
        while ((ref = queue.poll()) != null) {
            map.remove(ref);
        }
    }

    static void beginCapture(Object id, FriendlyByteBuf buf) {
        STAGED_BYTES.remove();
        if (buf == null || !VoiceControlPayload.isOwnChannel(id)) return;
        byte[] data = VoiceControlPayload.readRemaining(new FriendlyByteBuf(buf.slice()));
        STAGED_BYTES.set(data);
    }

    static void finishCapture(Object payload) {
        byte[] data = STAGED_BYTES.get();
        STAGED_BYTES.remove();
        if (data == null || payload == null || payload instanceof RawPayload) {
            return;
        }
        expungeStale(CAPTURED_QUEUE, CAPTURED_PAYLOADS);
        CAPTURED_PAYLOADS.put(new IdentityWeakRef(payload, CAPTURED_QUEUE), data);
    }

    static byte[] takeCaptured(Object payload) {
        if (payload == null) return null;
        expungeStale(CAPTURED_QUEUE, CAPTURED_PAYLOADS);
        return CAPTURED_PAYLOADS.remove(new IdentityWeakRef(payload));
    }

    static boolean tryMarkPayloadHandled(Object payload) {
        if (payload == null) return false;
        if (payload instanceof RawPayload raw) {
            return raw.tryMarkHandled();
        }
        expungeStale(HANDLED_QUEUE, HANDLED_PAYLOADS);
        return HANDLED_PAYLOADS.putIfAbsent(new IdentityWeakRef(payload, HANDLED_QUEUE), Boolean.TRUE) == null;
    }

    static byte[] consumePacketData(Object packet) {
        if (packet == null) return null;
        Object payload = VoiceControlPayload.extractPayloadObject(packet);
        if (!VoiceControlPayload.isOwnPacket(packet, payload)) {
            return null;
        }
        if (payload instanceof RawPayload raw) {
            return raw.tryMarkHandled() ? raw.data() : VoiceControlPayload.ALREADY_HANDLED;
        }
        if (payload != null) {
            byte[] captured = takeCaptured(payload);
            if (captured != null) {
                return tryMarkPayloadHandled(payload) ? captured : VoiceControlPayload.ALREADY_HANDLED;
            }
            byte[] extracted = VoiceControlPayload.extractDataFromPayload(payload);
            if (extracted != null) {
                return tryMarkPayloadHandled(payload) ? extracted : VoiceControlPayload.ALREADY_HANDLED;
            }
        }
        return VoiceControlPayload.ALREADY_HANDLED;
    }
}
