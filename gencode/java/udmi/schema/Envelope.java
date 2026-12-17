
package udmi.schema;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonValue;


/**
 * Envelope
 * <p>
 * The UDMI `envelope` is not a message itself, per se, but the attributes and other information that is delivered along with a message. [Message Envelope Documentation](../docs/messages/envelope.md)
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Envelope {

    @JsonProperty("deviceId")
    public java.lang.String deviceId;
    /**
     * Identifier for a non-device backend provider emitting this message. Mutually exclusive with deviceId.
     * 
     */
    @JsonProperty("providerId")
    @JsonPropertyDescription("Identifier for a non-device backend provider emitting this message. Mutually exclusive with deviceId.")
    public java.lang.String providerId;
    /**
     * Optional key scoping a logical subset of messages within a subFolder
     * 
     */
    @JsonProperty("subSetKey")
    @JsonPropertyDescription("Optional key scoping a logical subset of messages within a subFolder")
    public java.lang.String subSetKey;
    /**
     * Globally unique identifier for the device
     * 
     */
    @JsonProperty("deviceGuid")
    @JsonPropertyDescription("Globally unique identifier for the device")
    public java.lang.String deviceGuid;
    @JsonProperty("deviceNumId")
    public java.lang.String deviceNumId;
    @JsonProperty("deviceRegistryId")
    public java.lang.String deviceRegistryId;
    @JsonProperty("deviceRegistryLocation")
    public java.lang.String deviceRegistryLocation;
    @JsonProperty("projectId")
    public java.lang.String projectId;
    @JsonProperty("payload")
    public java.lang.String payload;
    /**
     * Embedded JSON object payload (mutually exclusive with Base64 payload)
     * 
     */
    @JsonProperty("content")
    @JsonPropertyDescription("Embedded JSON object payload (mutually exclusive with Base64 payload)")
    public Map<String, Object> content;
    /**
     * Message plane separating domain payloads from control-plane directives
     * 
     */
    @JsonProperty("plane")
    @JsonPropertyDescription("Message plane separating domain payloads from control-plane directives")
    public java.lang.String plane;
    @JsonProperty("source")
    public java.lang.String source;
    @JsonProperty("gatewayId")
    public java.lang.String gatewayId;
    @JsonProperty("transactionId")
    public java.lang.String transactionId;
    /**
     * Optional total number of distinct parts composing the atomic transaction identified by transactionId, encoded as a positive decimal integer string. Defaults to 1 when omitted.
     * 
     */
    @JsonProperty("transactionParts")
    @JsonPropertyDescription("Optional total number of distinct parts composing the atomic transaction identified by transactionId, encoded as a positive decimal integer string. Defaults to 1 when omitted.")
    public java.lang.String transactionParts;
    /**
     * Caller or endpoint principal identifier (supports bare IDs, user@, user@domain, IAM prefixes, and /-delimited MQTT client paths)
     * 
     */
    @JsonProperty("principal")
    @JsonPropertyDescription("Caller or endpoint principal identifier (supports bare IDs, user@, user@domain, IAM prefixes, and /-delimited MQTT client paths)")
    public java.lang.String principal;
    /**
     * Short-lived opaque bearer token authenticating the envelope principal on inbound Layer 2 UUFI messages. Must never appear on outbound messages.
     * 
     */
    @JsonProperty("authToken")
    @JsonPropertyDescription("Short-lived opaque bearer token authenticating the envelope principal on inbound Layer 2 UUFI messages. Must never appear on outbound messages.")
    public java.lang.String authToken;
    @JsonProperty("publishTime")
    public Date publishTime;
    /**
     * Base model timestamp for proposals, or opaque optimistic-concurrency version token exchanged bidirectionally on UUFI config messages
     * 
     */
    @JsonProperty("updateFrom")
    @JsonPropertyDescription("Base model timestamp for proposals, or opaque optimistic-concurrency version token exchanged bidirectionally on UUFI config messages")
    public java.lang.String updateFrom;
    @JsonProperty("rawFolder")
    public java.lang.String rawFolder;
    @JsonProperty("subFolder")
    public Envelope.SubFolder subFolder;
    @JsonProperty("subType")
    public Envelope.SubType subType;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.deviceRegistryLocation == null)? 0 :this.deviceRegistryLocation.hashCode()));
        result = ((result* 31)+((this.plane == null)? 0 :this.plane.hashCode()));
        result = ((result* 31)+((this.publishTime == null)? 0 :this.publishTime.hashCode()));
        result = ((result* 31)+((this.subFolder == null)? 0 :this.subFolder.hashCode()));
        result = ((result* 31)+((this.updateFrom == null)? 0 :this.updateFrom.hashCode()));
        result = ((result* 31)+((this.rawFolder == null)? 0 :this.rawFolder.hashCode()));
        result = ((result* 31)+((this.authToken == null)? 0 :this.authToken.hashCode()));
        result = ((result* 31)+((this.source == null)? 0 :this.source.hashCode()));
        result = ((result* 31)+((this.subSetKey == null)? 0 :this.subSetKey.hashCode()));
        result = ((result* 31)+((this.deviceId == null)? 0 :this.deviceId.hashCode()));
        result = ((result* 31)+((this.content == null)? 0 :this.content.hashCode()));
        result = ((result* 31)+((this.transactionId == null)? 0 :this.transactionId.hashCode()));
        result = ((result* 31)+((this.principal == null)? 0 :this.principal.hashCode()));
        result = ((result* 31)+((this.deviceNumId == null)? 0 :this.deviceNumId.hashCode()));
        result = ((result* 31)+((this.deviceGuid == null)? 0 :this.deviceGuid.hashCode()));
        result = ((result* 31)+((this.payload == null)? 0 :this.payload.hashCode()));
        result = ((result* 31)+((this.providerId == null)? 0 :this.providerId.hashCode()));
        result = ((result* 31)+((this.transactionParts == null)? 0 :this.transactionParts.hashCode()));
        result = ((result* 31)+((this.deviceRegistryId == null)? 0 :this.deviceRegistryId.hashCode()));
        result = ((result* 31)+((this.subType == null)? 0 :this.subType.hashCode()));
        result = ((result* 31)+((this.projectId == null)? 0 :this.projectId.hashCode()));
        result = ((result* 31)+((this.gatewayId == null)? 0 :this.gatewayId.hashCode()));
        return result;
    }

    @Override
    public boolean equals(java.lang.Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof Envelope) == false) {
            return false;
        }
        Envelope rhs = ((Envelope) other);
        return (((((((((((((((((((((((this.deviceRegistryLocation == rhs.deviceRegistryLocation)||((this.deviceRegistryLocation!= null)&&this.deviceRegistryLocation.equals(rhs.deviceRegistryLocation)))&&((this.plane == rhs.plane)||((this.plane!= null)&&this.plane.equals(rhs.plane))))&&((this.publishTime == rhs.publishTime)||((this.publishTime!= null)&&this.publishTime.equals(rhs.publishTime))))&&((this.subFolder == rhs.subFolder)||((this.subFolder!= null)&&this.subFolder.equals(rhs.subFolder))))&&((this.updateFrom == rhs.updateFrom)||((this.updateFrom!= null)&&this.updateFrom.equals(rhs.updateFrom))))&&((this.rawFolder == rhs.rawFolder)||((this.rawFolder!= null)&&this.rawFolder.equals(rhs.rawFolder))))&&((this.authToken == rhs.authToken)||((this.authToken!= null)&&this.authToken.equals(rhs.authToken))))&&((this.source == rhs.source)||((this.source!= null)&&this.source.equals(rhs.source))))&&((this.subSetKey == rhs.subSetKey)||((this.subSetKey!= null)&&this.subSetKey.equals(rhs.subSetKey))))&&((this.deviceId == rhs.deviceId)||((this.deviceId!= null)&&this.deviceId.equals(rhs.deviceId))))&&((this.content == rhs.content)||((this.content!= null)&&this.content.equals(rhs.content))))&&((this.transactionId == rhs.transactionId)||((this.transactionId!= null)&&this.transactionId.equals(rhs.transactionId))))&&((this.principal == rhs.principal)||((this.principal!= null)&&this.principal.equals(rhs.principal))))&&((this.deviceNumId == rhs.deviceNumId)||((this.deviceNumId!= null)&&this.deviceNumId.equals(rhs.deviceNumId))))&&((this.deviceGuid == rhs.deviceGuid)||((this.deviceGuid!= null)&&this.deviceGuid.equals(rhs.deviceGuid))))&&((this.payload == rhs.payload)||((this.payload!= null)&&this.payload.equals(rhs.payload))))&&((this.providerId == rhs.providerId)||((this.providerId!= null)&&this.providerId.equals(rhs.providerId))))&&((this.transactionParts == rhs.transactionParts)||((this.transactionParts!= null)&&this.transactionParts.equals(rhs.transactionParts))))&&((this.deviceRegistryId == rhs.deviceRegistryId)||((this.deviceRegistryId!= null)&&this.deviceRegistryId.equals(rhs.deviceRegistryId))))&&((this.subType == rhs.subType)||((this.subType!= null)&&this.subType.equals(rhs.subType))))&&((this.projectId == rhs.projectId)||((this.projectId!= null)&&this.projectId.equals(rhs.projectId))))&&((this.gatewayId == rhs.gatewayId)||((this.gatewayId!= null)&&this.gatewayId.equals(rhs.gatewayId))));
    }

    public enum SubFolder {

        UDMI("udmi"),
        UPDATE("update"),
        INVALID("invalid"),
        ERROR("error"),
        CLOUD("cloud"),
        DISCOVERY("discovery"),
        MAPPING("mapping"),
        SYSTEM("system"),
        GATEWAY("gateway"),
        SWARM("swarm"),
        LOCALNET("localnet"),
        POINTSET("pointset"),
        VALIDATION("validation"),
        BLOBSET("blobset"),
        MONITORING("monitoring");
        private final java.lang.String value;
        private final static Map<java.lang.String, Envelope.SubFolder> CONSTANTS = new HashMap<java.lang.String, Envelope.SubFolder>();

        static {
            for (Envelope.SubFolder c: values()) {
                CONSTANTS.put(c.value, c);
            }
        }

        SubFolder(java.lang.String value) {
            this.value = value;
        }

        @Override
        public java.lang.String toString() {
            return this.value;
        }

        @JsonValue
        public java.lang.String value() {
            return this.value;
        }

        @JsonCreator
        public static Envelope.SubFolder fromValue(java.lang.String value) {
            Envelope.SubFolder constant = CONSTANTS.get(value);
            if (constant == null) {
                throw new IllegalArgumentException(value);
            } else {
                return constant;
            }
        }

    }

    public enum SubType {

        INVALID("invalid"),
        LOCAL("local"),
        REFLECT("reflect"),
        EVENTS("events"),
        ERRORS("errors"),
        COMMANDS("commands"),
        CONFIG("config"),
        STATE("state"),
        QUERY("query"),
        REPLY("reply"),
        MODEL("model"),
        PROPOSE("propose"),
        UPLOADS("uploads"),
        DOWNLOADS("downloads");
        private final java.lang.String value;
        private final static Map<java.lang.String, Envelope.SubType> CONSTANTS = new HashMap<java.lang.String, Envelope.SubType>();

        static {
            for (Envelope.SubType c: values()) {
                CONSTANTS.put(c.value, c);
            }
        }

        SubType(java.lang.String value) {
            this.value = value;
        }

        @Override
        public java.lang.String toString() {
            return this.value;
        }

        @JsonValue
        public java.lang.String value() {
            return this.value;
        }

        @JsonCreator
        public static Envelope.SubType fromValue(java.lang.String value) {
            Envelope.SubType constant = CONSTANTS.get(value);
            if (constant == null) {
                throw new IllegalArgumentException(value);
            } else {
                return constant;
            }
        }

    }

}
