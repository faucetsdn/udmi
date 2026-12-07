
package udmi.schema;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;


/**
 * Uufi Control Block
 * <p>
 * UUFI control-plane payload block
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class UufiControlBlock {

    /**
     * Client-originated control action requested on the target resource channel
     * 
     */
    @JsonProperty("action")
    @JsonPropertyDescription("Client-originated control action requested on the target resource channel")
    public String action;
    /**
     * System-originated terminal outcome closing the transaction; absence indicates a non-terminal message
     * 
     */
    @JsonProperty("result")
    @JsonPropertyDescription("System-originated terminal outcome closing the transaction; absence indicates a non-terminal message")
    public String result;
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
        result = ((result* 31)+((this.result == null)? 0 :this.result.hashCode()));
        result = ((result* 31)+((this.action == null)? 0 :this.action.hashCode()));
        result = ((result* 31)+((this.status == null)? 0 :this.status.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof UufiControlBlock) == false) {
            return false;
        }
        UufiControlBlock rhs = ((UufiControlBlock) other);
        return ((((this.result == rhs.result)||((this.result!= null)&&this.result.equals(rhs.result)))&&((this.action == rhs.action)||((this.action!= null)&&this.action.equals(rhs.action))))&&((this.status == rhs.status)||((this.status!= null)&&this.status.equals(rhs.status))));
    }

}
