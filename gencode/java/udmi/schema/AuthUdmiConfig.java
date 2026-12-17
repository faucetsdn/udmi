
package udmi.schema;

import java.util.Date;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;


/**
 * Auth Udmi Config
 * <p>
 * Short-lived session authentication credential issued by the System for the handshake principal.
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AuthUdmiConfig {

    /**
     * Opaque bearer token to include verbatim in envelope authToken on inbound Layer 2 messages.
     * (Required)
     * 
     */
    @JsonProperty("token")
    @JsonPropertyDescription("Opaque bearer token to include verbatim in envelope authToken on inbound Layer 2 messages.")
    public String token;
    /**
     * RFC 3339 UTC timestamp when the token expires.
     * (Required)
     * 
     */
    @JsonProperty("expires_at")
    @JsonPropertyDescription("RFC 3339 UTC timestamp when the token expires.")
    public Date expires_at;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.token == null)? 0 :this.token.hashCode()));
        result = ((result* 31)+((this.expires_at == null)? 0 :this.expires_at.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof AuthUdmiConfig) == false) {
            return false;
        }
        AuthUdmiConfig rhs = ((AuthUdmiConfig) other);
        return (((this.token == rhs.token)||((this.token!= null)&&this.token.equals(rhs.token)))&&((this.expires_at == rhs.expires_at)||((this.expires_at!= null)&&this.expires_at.equals(rhs.expires_at))));
    }

}
