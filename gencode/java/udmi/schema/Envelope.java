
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
    public String deviceId;
    /**
     * Identifier for a non-device backend provider emitting this message. Mutually exclusive with deviceId.
     * 
     */
    @JsonProperty("providerId")
    @JsonPropertyDescription("Identifier for a non-device backend provider emitting this message. Mutually exclusive with deviceId.")
    public String providerId;
    /**
     * Optional key scoping a logical subset of messages within a subFolder
     * 
     */
    @JsonProperty("subSetKey")
    @JsonPropertyDescription("Optional key scoping a logical subset of messages within a subFolder")
    public String subSetKey;
    /**
     * Globally unique identifier for the device
     * 
     */
    @JsonProperty("deviceGuid")
    @JsonPropertyDescription("Globally unique identifier for the device")
    public String deviceGuid;
    @JsonProperty("deviceNumId")
    public String deviceNumId;
    /**
     * 
     * (Required)
     * 
     */
    @JsonProperty("deviceRegistryId")
    public String deviceRegistryId;
    @JsonProperty("deviceRegistryLocation")
    public String deviceRegistryLocation;
    @JsonProperty("projectId")
    public String projectId;
    @JsonProperty("payload")
    public String payload;
    @JsonProperty("source")
    public String source;
    @JsonProperty("gatewayId")
    public String gatewayId;
    @JsonProperty("transactionId")
    public String transactionId;
    @JsonProperty("principal")
    public String principal;
    @JsonProperty("publishTime")
    public Date publishTime;
    /**
     * Timestamp of the base model message this update or proposal is derived from
     * 
     */
    @JsonProperty("updateFrom")
    @JsonPropertyDescription("Timestamp of the base model message this update or proposal is derived from")
    public String updateFrom;
    /**
     * UDMI schema version for payload interpretation, required for version-less value-only subSetKey payloads
     * 
     */
    @JsonProperty("schemaVersion")
    @JsonPropertyDescription("UDMI schema version for payload interpretation, required for version-less value-only subSetKey payloads")
    public String schemaVersion;
    /**
     * Monotonic device configuration version for optimistic concurrency preconditions and Ack reporting
     * 
     */
    @JsonProperty("configVersion")
    @JsonPropertyDescription("Monotonic device configuration version for optimistic concurrency preconditions and Ack reporting")
    public String configVersion;
    @JsonProperty("rawFolder")
    public String rawFolder;
    @JsonProperty("subFolder")
    public Envelope.SubFolder subFolder;
    @JsonProperty("subType")
    public Envelope.SubType subType;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.deviceRegistryLocation == null)? 0 :this.deviceRegistryLocation.hashCode()));
        result = ((result* 31)+((this.publishTime == null)? 0 :this.publishTime.hashCode()));
        result = ((result* 31)+((this.subFolder == null)? 0 :this.subFolder.hashCode()));
        result = ((result* 31)+((this.schemaVersion == null)? 0 :this.schemaVersion.hashCode()));
        result = ((result* 31)+((this.configVersion == null)? 0 :this.configVersion.hashCode()));
        result = ((result* 31)+((this.updateFrom == null)? 0 :this.updateFrom.hashCode()));
        result = ((result* 31)+((this.rawFolder == null)? 0 :this.rawFolder.hashCode()));
        result = ((result* 31)+((this.source == null)? 0 :this.source.hashCode()));
        result = ((result* 31)+((this.subSetKey == null)? 0 :this.subSetKey.hashCode()));
        result = ((result* 31)+((this.deviceId == null)? 0 :this.deviceId.hashCode()));
        result = ((result* 31)+((this.transactionId == null)? 0 :this.transactionId.hashCode()));
        result = ((result* 31)+((this.principal == null)? 0 :this.principal.hashCode()));
        result = ((result* 31)+((this.deviceNumId == null)? 0 :this.deviceNumId.hashCode()));
        result = ((result* 31)+((this.deviceGuid == null)? 0 :this.deviceGuid.hashCode()));
        result = ((result* 31)+((this.payload == null)? 0 :this.payload.hashCode()));
        result = ((result* 31)+((this.providerId == null)? 0 :this.providerId.hashCode()));
        result = ((result* 31)+((this.deviceRegistryId == null)? 0 :this.deviceRegistryId.hashCode()));
        result = ((result* 31)+((this.subType == null)? 0 :this.subType.hashCode()));
        result = ((result* 31)+((this.projectId == null)? 0 :this.projectId.hashCode()));
        result = ((result* 31)+((this.gatewayId == null)? 0 :this.gatewayId.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof Envelope) == false) {
            return false;
        }
        Envelope rhs = ((Envelope) other);
        return (((((((((((((((((((((this.deviceRegistryLocation == rhs.deviceRegistryLocation)||((this.deviceRegistryLocation!= null)&&this.deviceRegistryLocation.equals(rhs.deviceRegistryLocation)))&&((this.publishTime == rhs.publishTime)||((this.publishTime!= null)&&this.publishTime.equals(rhs.publishTime))))&&((this.subFolder == rhs.subFolder)||((this.subFolder!= null)&&this.subFolder.equals(rhs.subFolder))))&&((this.schemaVersion == rhs.schemaVersion)||((this.schemaVersion!= null)&&this.schemaVersion.equals(rhs.schemaVersion))))&&((this.configVersion == rhs.configVersion)||((this.configVersion!= null)&&this.configVersion.equals(rhs.configVersion))))&&((this.updateFrom == rhs.updateFrom)||((this.updateFrom!= null)&&this.updateFrom.equals(rhs.updateFrom))))&&((this.rawFolder == rhs.rawFolder)||((this.rawFolder!= null)&&this.rawFolder.equals(rhs.rawFolder))))&&((this.source == rhs.source)||((this.source!= null)&&this.source.equals(rhs.source))))&&((this.subSetKey == rhs.subSetKey)||((this.subSetKey!= null)&&this.subSetKey.equals(rhs.subSetKey))))&&((this.deviceId == rhs.deviceId)||((this.deviceId!= null)&&this.deviceId.equals(rhs.deviceId))))&&((this.transactionId == rhs.transactionId)||((this.transactionId!= null)&&this.transactionId.equals(rhs.transactionId))))&&((this.principal == rhs.principal)||((this.principal!= null)&&this.principal.equals(rhs.principal))))&&((this.deviceNumId == rhs.deviceNumId)||((this.deviceNumId!= null)&&this.deviceNumId.equals(rhs.deviceNumId))))&&((this.deviceGuid == rhs.deviceGuid)||((this.deviceGuid!= null)&&this.deviceGuid.equals(rhs.deviceGuid))))&&((this.payload == rhs.payload)||((this.payload!= null)&&this.payload.equals(rhs.payload))))&&((this.providerId == rhs.providerId)||((this.providerId!= null)&&this.providerId.equals(rhs.providerId))))&&((this.deviceRegistryId == rhs.deviceRegistryId)||((this.deviceRegistryId!= null)&&this.deviceRegistryId.equals(rhs.deviceRegistryId))))&&((this.subType == rhs.subType)||((this.subType!= null)&&this.subType.equals(rhs.subType))))&&((this.projectId == rhs.projectId)||((this.projectId!= null)&&this.projectId.equals(rhs.projectId))))&&((this.gatewayId == rhs.gatewayId)||((this.gatewayId!= null)&&this.gatewayId.equals(rhs.gatewayId))));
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
        MONITORING("monitoring"),
        STREAMS("streams");
        private final String value;
        private final static Map<String, Envelope.SubFolder> CONSTANTS = new HashMap<String, Envelope.SubFolder>();

        static {
            for (Envelope.SubFolder c: values()) {
                CONSTANTS.put(c.value, c);
            }
        }

        SubFolder(String value) {
            this.value = value;
        }

        @Override
        public String toString() {
            return this.value;
        }

        @JsonValue
        public String value() {
            return this.value;
        }

        @JsonCreator
        public static Envelope.SubFolder fromValue(String value) {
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
        PROPOSE("propose");
        private final String value;
        private final static Map<String, Envelope.SubType> CONSTANTS = new HashMap<String, Envelope.SubType>();

        static {
            for (Envelope.SubType c: values()) {
                CONSTANTS.put(c.value, c);
            }
        }

        SubType(String value) {
            this.value = value;
        }

        @Override
        public String toString() {
            return this.value;
        }

        @JsonValue
        public String value() {
            return this.value;
        }

        @JsonCreator
        public static Envelope.SubType fromValue(String value) {
            Envelope.SubType constant = CONSTANTS.get(value);
            if (constant == null) {
                throw new IllegalArgumentException(value);
            } else {
                return constant;
            }
        }

    }

}
