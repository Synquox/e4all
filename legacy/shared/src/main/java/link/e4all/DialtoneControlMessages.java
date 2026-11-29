package link.e4all;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

public final class DialtoneControlMessages {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final Gson GSON = new Gson();

    private DialtoneControlMessages() {
    }

    public interface ControlMessage {
    }

    public static class ProbeCapabilitiesMessageServerbound implements ControlMessage {
        String kind = "probe_capabilities";

        public ProbeCapabilitiesMessageServerbound() {
        }
    }

    public static class RequestDomainAssignmentMessageServerbound implements ControlMessage {
        String kind = "request_domain_assignment";

        public RequestDomainAssignmentMessageServerbound() {
        }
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
        public String domain;

        public DomainAssignmentCompleteMessageClientbound(String domain) {
            this.domain = domain;
        }
    }

    public static class RequestMessageBroadcastMessageClientbound implements ControlMessage {
        String kind = "request_message_broadcast";
        public String message;

        public RequestMessageBroadcastMessageClientbound(String message) {
            this.message = message;
        }
    }

    public static class HasCapabilitiesMessageClientbound implements ControlMessage {
        String kind = "has_capabilities";
        public String[] caps;

        public HasCapabilitiesMessageClientbound(String[] caps) {
            this.caps = caps;
        }
    }

    public static class TicketRegisteredMessageClientbound implements ControlMessage {
        String kind = "ticket_registered";

        public TicketRegisteredMessageClientbound() {
        }
    }

    public static class UnknownMessageMessageClientbound implements ControlMessage {
        String kind = "unknown_message";

        public UnknownMessageMessageClientbound() {
        }
    }

    public static byte[] encodeWithVarInt(ControlMessage msg) {
        byte[] json = GSON.toJson(msg).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(json.length + 5);
        int value = json.length;
        while ((value & 0xffffff80) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
        out.write(json, 0, json.length);
        return out.toByteArray();
    }

    public static ControlMessage decodeJsonPayload(byte[] utf8Json) {
        JsonObject json = GSON.fromJson(new String(utf8Json, StandardCharsets.UTF_8), JsonObject.class);
        if (json == null) {
            LOGGER.warn("Received empty/malformed control message");
            return null;
        }
        JsonElement kindElement = json.get("kind");
        if (kindElement == null || kindElement.isJsonNull()) {
            LOGGER.warn("Received control message with no 'kind' field: {}", json);
            return null;
        }
        String kind = kindElement.getAsString();
        if ("domain_assignment_complete".equals(kind)) {
            return GSON.fromJson(json, DomainAssignmentCompleteMessageClientbound.class);
        } else if ("request_message_broadcast".equals(kind)) {
            return GSON.fromJson(json, RequestMessageBroadcastMessageClientbound.class);
        } else if ("has_capabilities".equals(kind)) {
            return GSON.fromJson(json, HasCapabilitiesMessageClientbound.class);
        } else if ("ticket_registered".equals(kind)) {
            return GSON.fromJson(json, TicketRegisteredMessageClientbound.class);
        } else if ("unknown_message".equals(kind)) {
            return GSON.fromJson(json, UnknownMessageMessageClientbound.class);
        } else {
            LOGGER.warn("Unknown control message kind: {}", kind);
            return null;
        }
    }
}
