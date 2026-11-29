package link.e4all;

import io.netty.channel.Channel;

public interface DialtoneConnectionExtensions {
    byte[] e4mc$exportKeyingMaterial(byte[] label, byte[] context, int length);
    String e4mc$connInfo();
    Channel e4mc$channel();
}

