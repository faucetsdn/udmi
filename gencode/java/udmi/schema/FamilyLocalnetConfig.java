
package udmi.schema;

import java.util.Map;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;


/**
 * Family Localnet Config
 * <p>
 * Local network configuration parameters for a family or named network
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class FamilyLocalnetConfig {

    /**
     * The family designator, used only when the entry is not keyed in a family map
     * 
     */
    @JsonProperty("family")
    @JsonPropertyDescription("The family designator, used only when the entry is not keyed in a family map")
    public java.lang.String family;
    /**
     * The address of a device on the fieldbus/local network
     * 
     */
    @JsonProperty("addr")
    @JsonPropertyDescription("The address of a device on the fieldbus/local network")
    public java.lang.String addr;
    /**
     * The network designator for this device in the family-defined format
     * 
     */
    @JsonProperty("network")
    @JsonPropertyDescription("The network designator for this device in the family-defined format")
    public java.lang.String network;
    /**
     * Protocol-specific network configuration parameters
     * 
     */
    @JsonProperty("adjunct")
    @JsonPropertyDescription("Protocol-specific network configuration parameters")
    public Map<String, String> adjunct;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.family == null)? 0 :this.family.hashCode()));
        result = ((result* 31)+((this.addr == null)? 0 :this.addr.hashCode()));
        result = ((result* 31)+((this.adjunct == null)? 0 :this.adjunct.hashCode()));
        result = ((result* 31)+((this.network == null)? 0 :this.network.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof FamilyLocalnetConfig) == false) {
            return false;
        }
        FamilyLocalnetConfig rhs = ((FamilyLocalnetConfig) other);
        return (((((this.family == rhs.family)||((this.family!= null)&&this.family.equals(rhs.family)))&&((this.addr == rhs.addr)||((this.addr!= null)&&this.addr.equals(rhs.addr))))&&((this.adjunct == rhs.adjunct)||((this.adjunct!= null)&&this.adjunct.equals(rhs.adjunct))))&&((this.network == rhs.network)||((this.network!= null)&&this.network.equals(rhs.network))));
    }

}
