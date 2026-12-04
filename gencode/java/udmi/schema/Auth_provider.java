
package udmi.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class Auth_provider {

    @JsonProperty("basic")
    public Basic basic;
    @JsonProperty("jwt")
    public Jwt jwt;
    /**
     * Inline PEM-encoded mTLS credentials for ephemeral download delivery
     * 
     */
    @JsonProperty("mtls")
    @JsonPropertyDescription("Inline PEM-encoded mTLS credentials for ephemeral download delivery")
    public Mtls mtls;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.basic == null)? 0 :this.basic.hashCode()));
        result = ((result* 31)+((this.mtls == null)? 0 :this.mtls.hashCode()));
        result = ((result* 31)+((this.jwt == null)? 0 :this.jwt.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof Auth_provider) == false) {
            return false;
        }
        Auth_provider rhs = ((Auth_provider) other);
        return ((((this.basic == rhs.basic)||((this.basic!= null)&&this.basic.equals(rhs.basic)))&&((this.mtls == rhs.mtls)||((this.mtls!= null)&&this.mtls.equals(rhs.mtls))))&&((this.jwt == rhs.jwt)||((this.jwt!= null)&&this.jwt.equals(rhs.jwt))));
    }

}
