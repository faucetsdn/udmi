
package udmi.schema;

import java.util.Date;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;


/**
 * Discovery Upload
 * <p>
 * Sequential chunk transport for bulk device-to-cloud discovery uploads (such as PCAP traces), framed by `config.discovery` and `state.discovery`. [Upload/Download Specification](../docs/specs/upload_download.md)
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DiscoveryUpload {

    /**
     * RFC 3339 UTC timestamp the upload chunk or marker was emitted
     * (Required)
     * 
     */
    @JsonProperty("timestamp")
    @JsonPropertyDescription("RFC 3339 UTC timestamp the upload chunk or marker was emitted")
    public Date timestamp;
    /**
     * Version of the UDMI schema
     * (Required)
     * 
     */
    @JsonProperty("version")
    @JsonPropertyDescription("Version of the UDMI schema")
    public String version;
    /**
     * Trigger timestamp / session generation ID matching `config.discovery` and `state.discovery`
     * (Required)
     * 
     */
    @JsonProperty("generation")
    @JsonPropertyDescription("Trigger timestamp / session generation ID matching `config.discovery` and `state.discovery`")
    public Date generation;
    /**
     * Protocol family identifier for this discovery upload (e.g. `bacnet`, `ipv4`, `ethmac`)
     * (Required)
     * 
     */
    @JsonProperty("family")
    @JsonPropertyDescription("Protocol family identifier for this discovery upload (e.g. `bacnet`, `ipv4`, `ethmac`)")
    public String family;
    /**
     * Optional name of the configured scan in `config.discovery.scans` that produced this upload
     * 
     */
    @JsonProperty("scan")
    @JsonPropertyDescription("Optional name of the configured scan in `config.discovery.scans` that produced this upload")
    public String scan;
    /**
     * Chunk sequence number: `0` for start marker, `1..N` for data chunks, and `-(N+1)` for mandatory stream termination (EOF)
     * (Required)
     * 
     */
    @JsonProperty("event_no")
    @JsonPropertyDescription("Chunk sequence number: `0` for start marker, `1..N` for data chunks, and `-(N+1)` for mandatory stream termination (EOF)")
    public Integer event_no;
    /**
     * Standard RFC 4648 Base64-encoded binary chunk payload without line breaks or spaces (required when `event_no > 0`, omitted when `event_no <= 0`)
     * 
     */
    @JsonProperty("data")
    @JsonPropertyDescription("Standard RFC 4648 Base64-encoded binary chunk payload without line breaks or spaces (required when `event_no > 0`, omitted when `event_no <= 0`)")
    public String data;
    /**
     * Expected SHA-256 lowercase hex digest of the complete unencoded payload (present on terminal `event_no < 0` EOF marker)
     * 
     */
    @JsonProperty("sha256")
    @JsonPropertyDescription("Expected SHA-256 lowercase hex digest of the complete unencoded payload (present on terminal `event_no < 0` EOF marker)")
    public String sha256;
    /**
     * Entry
     * <p>
     * 
     * 
     */
    @JsonProperty("status")
    public Entry status;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.generation == null)? 0 :this.generation.hashCode()));
        result = ((result* 31)+((this.data == null)? 0 :this.data.hashCode()));
        result = ((result* 31)+((this.sha256 == null)? 0 :this.sha256 .hashCode()));
        result = ((result* 31)+((this.event_no == null)? 0 :this.event_no.hashCode()));
        result = ((result* 31)+((this.scan == null)? 0 :this.scan.hashCode()));
        result = ((result* 31)+((this.family == null)? 0 :this.family.hashCode()));
        result = ((result* 31)+((this.version == null)? 0 :this.version.hashCode()));
        result = ((result* 31)+((this.timestamp == null)? 0 :this.timestamp.hashCode()));
        result = ((result* 31)+((this.status == null)? 0 :this.status.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof DiscoveryUpload) == false) {
            return false;
        }
        DiscoveryUpload rhs = ((DiscoveryUpload) other);
        return ((((((((((this.generation == rhs.generation)||((this.generation!= null)&&this.generation.equals(rhs.generation)))&&((this.data == rhs.data)||((this.data!= null)&&this.data.equals(rhs.data))))&&((this.sha256 == rhs.sha256)||((this.sha256 != null)&&this.sha256 .equals(rhs.sha256))))&&((this.event_no == rhs.event_no)||((this.event_no!= null)&&this.event_no.equals(rhs.event_no))))&&((this.scan == rhs.scan)||((this.scan!= null)&&this.scan.equals(rhs.scan))))&&((this.family == rhs.family)||((this.family!= null)&&this.family.equals(rhs.family))))&&((this.version == rhs.version)||((this.version!= null)&&this.version.equals(rhs.version))))&&((this.timestamp == rhs.timestamp)||((this.timestamp!= null)&&this.timestamp.equals(rhs.timestamp))))&&((this.status == rhs.status)||((this.status!= null)&&this.status.equals(rhs.status))));
    }

}
