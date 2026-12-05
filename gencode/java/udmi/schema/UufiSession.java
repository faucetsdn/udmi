
package udmi.schema;

import java.util.Date;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;


/**
 * Uufi Session
 * <p>
 * UUFI session capability and liveness response returned on /uufi/c/config/udmi
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class UufiSession {

    /**
     * RFC 3339 UTC timestamp the session response was generated
     * (Required)
     * 
     */
    @JsonProperty("timestamp")
    @JsonPropertyDescription("RFC 3339 UTC timestamp the session response was generated")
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
     * Deployed UUFI protocol/service version identifier
     * (Required)
     * 
     */
    @JsonProperty("uufi_version")
    @JsonPropertyDescription("Deployed UUFI protocol/service version identifier")
    public String uufi_version;
    /**
     * Minimum supported functional capability version
     * (Required)
     * 
     */
    @JsonProperty("functions_min")
    @JsonPropertyDescription("Minimum supported functional capability version")
    public Integer functions_min;
    /**
     * Maximum supported functional capability version
     * (Required)
     * 
     */
    @JsonProperty("functions_max")
    @JsonPropertyDescription("Maximum supported functional capability version")
    public Integer functions_max;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.functions_max == null)? 0 :this.functions_max.hashCode()));
        result = ((result* 31)+((this.uufi_version == null)? 0 :this.uufi_version.hashCode()));
        result = ((result* 31)+((this.version == null)? 0 :this.version.hashCode()));
        result = ((result* 31)+((this.functions_min == null)? 0 :this.functions_min.hashCode()));
        result = ((result* 31)+((this.timestamp == null)? 0 :this.timestamp.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof UufiSession) == false) {
            return false;
        }
        UufiSession rhs = ((UufiSession) other);
        return ((((((this.functions_max == rhs.functions_max)||((this.functions_max!= null)&&this.functions_max.equals(rhs.functions_max)))&&((this.uufi_version == rhs.uufi_version)||((this.uufi_version!= null)&&this.uufi_version.equals(rhs.uufi_version))))&&((this.version == rhs.version)||((this.version!= null)&&this.version.equals(rhs.version))))&&((this.functions_min == rhs.functions_min)||((this.functions_min!= null)&&this.functions_min.equals(rhs.functions_min))))&&((this.timestamp == rhs.timestamp)||((this.timestamp!= null)&&this.timestamp.equals(rhs.timestamp))));
    }

}
