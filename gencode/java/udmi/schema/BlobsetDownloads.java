
package udmi.schema;

import java.util.Date;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;


/**
 * Blobset Downloads
 * <p>
 * Sequential chunk transport for ephemeral cloud-to-device blob delivery (opaque Base64 data) framed by `config.blobset` and `state.blobset`. [Uploads and Downloads Specification](../docs/specs/uploads_downloads.md)
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BlobsetDownloads {

    /**
     * RFC 3339 UTC timestamp the `downloads` chunk or marker was generated
     * (Required)
     * 
     */
    @JsonProperty("timestamp")
    @JsonPropertyDescription("RFC 3339 UTC timestamp the `downloads` chunk or marker was generated")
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
     * Generation timestamp matching `config.blobset.blobs.<blob>.generation`
     * (Required)
     * 
     */
    @JsonProperty("generation")
    @JsonPropertyDescription("Generation timestamp matching `config.blobset.blobs.<blob>.generation`")
    public Date generation;
    /**
     * Target blob key matching `config.blobset.blobs.<blob>` (leading underscore for universal system blobs)
     * (Required)
     * 
     */
    @JsonProperty("blob")
    @JsonPropertyDescription("Target blob key matching `config.blobset.blobs.<blob>` (leading underscore for universal system blobs)")
    public String blob;
    /**
     * Non-zero chunk sequence number: `1..N` for data chunks and `-(N+1)` for mandatory stream termination (EOF or abort; `event_no = -1` when `N = 0`)
     * (Required)
     * 
     */
    @JsonProperty("event_no")
    @JsonPropertyDescription("Non-zero chunk sequence number: `1..N` for data chunks and `-(N+1)` for mandatory stream termination (EOF or abort; `event_no = -1` when `N = 0`)")
    public Integer event_no;
    /**
     * Standard RFC 4648 Base64-encoded opaque blob chunk payload without line breaks or spaces (required when `event_no > 0`, omitted when `event_no < 0`)
     * 
     */
    @JsonProperty("data")
    @JsonPropertyDescription("Standard RFC 4648 Base64-encoded opaque blob chunk payload without line breaks or spaces (required when `event_no > 0`, omitted when `event_no < 0`)")
    public String data;
    /**
     * Expected SHA-256 lowercase hex digest of the complete decoded blob bytes (present on terminal `event_no < 0` EOF marker)
     * 
     */
    @JsonProperty("sha256")
    @JsonPropertyDescription("Expected SHA-256 lowercase hex digest of the complete decoded blob bytes (present on terminal `event_no < 0` EOF marker)")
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
        result = ((result* 31)+((this.blob == null)? 0 :this.blob.hashCode()));
        result = ((result* 31)+((this.data == null)? 0 :this.data.hashCode()));
        result = ((result* 31)+((this.sha256 == null)? 0 :this.sha256 .hashCode()));
        result = ((result* 31)+((this.event_no == null)? 0 :this.event_no.hashCode()));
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
        if ((other instanceof BlobsetDownloads) == false) {
            return false;
        }
        BlobsetDownloads rhs = ((BlobsetDownloads) other);
        return (((((((((this.generation == rhs.generation)||((this.generation!= null)&&this.generation.equals(rhs.generation)))&&((this.blob == rhs.blob)||((this.blob!= null)&&this.blob.equals(rhs.blob))))&&((this.data == rhs.data)||((this.data!= null)&&this.data.equals(rhs.data))))&&((this.sha256 == rhs.sha256)||((this.sha256 != null)&&this.sha256 .equals(rhs.sha256))))&&((this.event_no == rhs.event_no)||((this.event_no!= null)&&this.event_no.equals(rhs.event_no))))&&((this.version == rhs.version)||((this.version!= null)&&this.version.equals(rhs.version))))&&((this.timestamp == rhs.timestamp)||((this.timestamp!= null)&&this.timestamp.equals(rhs.timestamp))))&&((this.status == rhs.status)||((this.status!= null)&&this.status.equals(rhs.status))));
    }

}
