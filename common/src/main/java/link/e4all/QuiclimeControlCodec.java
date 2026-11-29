package link.e4all;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;

final class QuiclimeControlCodec extends ByteToMessageCodec<QuiclimeControlCodec.ControlMessage> {
    private static final Gson GSON = new Gson();
    private static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);

    public interface ControlMessage {}

    public static class ProbeCapabilitiesMessageServerbound implements ControlMessage {
        String kind = "probe_capabilities";
        public ProbeCapabilitiesMessageServerbound() {}
    }

    public static class RequestDomainAssignmentMessageServerbound implements ControlMessage {
        String kind = "request_domain_assignment";
        public RequestDomainAssignmentMessageServerbound() {}
    }

    public static class DialtoneRegisterTicketMessageServerbound implements ControlMessage {
        String kind = "dialtone_register_ticket";
        String ticket;
        public DialtoneRegisterTicketMessageServerbound(String ticket) {
            this.ticket = ticket;
        }
    }

    public static class DomainAssignmentCompleteMessageClientbound implements ControlMessage {
        String kind = "domain_assignment_complete";
        String domain;
        public DomainAssignmentCompleteMessageClientbound(String domain) {
            this.domain = domain;
        }
    }

    public static class RequestMessageBroadcastMessageClientbound implements ControlMessage {
        String kind = "request_message_broadcast";
        String message;
        public RequestMessageBroadcastMessageClientbound(String message) {
            this.message = message;
        }
    }

    public static class HasCapabilitiesMessageClientbound implements ControlMessage {
        String kind = "has_capabilities";
        String[] caps;
        public HasCapabilitiesMessageClientbound(String[] caps) {
            this.caps = caps;
        }
    }

    public static class TicketRegisteredMessageClientbound implements ControlMessage {
        String kind = "ticket_registered";
        public TicketRegisteredMessageClientbound() {}
    }

    public static class UnknownMessageMessageClientbound implements ControlMessage {
        String kind = "unknown_message";
        public UnknownMessageMessageClientbound() {}
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ControlMessage msg, ByteBuf out) {
        LOGGER.debug("writing {}", msg);
        try {
            byte[] json = GSON.toJson(msg).getBytes(StandardCharsets.UTF_8);
            writeVarInt(out, json.length);
            out.writeBytes(json);
        } catch (Throwable e) {
            LOGGER.error("weird", e);
        }
        LOGGER.debug("writing {} bytes", out.readableBytes());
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
        JsonObject json = GSON.fromJson(new String(buf, StandardCharsets.UTF_8), JsonObject.class);
        if (json == null) {
            LOGGER.warn("Received empty/malformed control message");
            return;
        }
        var kindElement = json.get("kind");
        if (kindElement == null || kindElement.isJsonNull()) {
            LOGGER.warn("Received control message with no 'kind' field: {}", json);
            return;
        }
        String kind = kindElement.getAsString();
        switch (kind) {
            case "domain_assignment_complete" ->
                    out.add(GSON.fromJson(json, DomainAssignmentCompleteMessageClientbound.class));
            case "request_message_broadcast" ->
                    out.add(GSON.fromJson(json, RequestMessageBroadcastMessageClientbound.class));
            case "has_capabilities" ->
                    out.add(GSON.fromJson(json, HasCapabilitiesMessageClientbound.class));
            case "ticket_registered" ->
                    out.add(GSON.fromJson(json, TicketRegisteredMessageClientbound.class));
            case "unknown_message" ->
                    out.add(GSON.fromJson(json, UnknownMessageMessageClientbound.class));
            default -> LOGGER.warn("Unknown control message kind: {}", kind);
        }
    }

    private static ByteBuf writeVarInt(ByteBuf buf, int value) {
        while ((value & 0xffffff80) != 0) {
            buf.writeByte(value & 0x7F | 0x80);
            value >>>= 7;
        }
        buf.writeByte(value);
        return buf;
    }
}
