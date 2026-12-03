package link.e4all.voice;

public final class VoiceDataPacket {
    public static final VoiceDataPacket POISON_PILL = new VoiceDataPacket(new byte[0], 0L);

    private final byte[] data;
    private final long timestampAtReceipt;

    public VoiceDataPacket(byte[] data, long timestampAtReceipt) {
        this.data = data;
        this.timestampAtReceipt = timestampAtReceipt;
    }

    public byte[] data() {
        return data;
    }

    public long timestampAtReceipt() {
        return timestampAtReceipt;
    }
}
