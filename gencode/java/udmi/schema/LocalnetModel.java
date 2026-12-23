
package udmi.schema;

import java.util.HashMap;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;


/**
 * Localnet Model
 * <p>
 * Used to describe device local network parameters
 * 
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LocalnetModel {

    /**
     * Parent device to which the device is physically connected
     * 
     */
    @JsonProperty("parent")
    @JsonPropertyDescription("Parent device to which the device is physically connected")
    public Parent parent;
    /**
     * Local network parameters keyed by protocol family
     * 
     */
    @JsonProperty("families")
    @JsonPropertyDescription("Local network parameters keyed by protocol family")
    public HashMap<String, FamilyLocalnetModel> families;
    /**
     * Named local network parameters, allowing multiple entries per protocol family
     * 
     */
    @JsonProperty("networks")
    @JsonPropertyDescription("Named local network parameters, allowing multiple entries per protocol family")
    public HashMap<String, FamilyLocalnetModel> networks;

    @Override
    public int hashCode() {
        int result = 1;
        result = ((result* 31)+((this.families == null)? 0 :this.families.hashCode()));
        result = ((result* 31)+((this.networks == null)? 0 :this.networks.hashCode()));
        result = ((result* 31)+((this.parent == null)? 0 :this.parent.hashCode()));
        return result;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if ((other instanceof LocalnetModel) == false) {
            return false;
        }
        LocalnetModel rhs = ((LocalnetModel) other);
        return ((((this.families == rhs.families)||((this.families!= null)&&this.families.equals(rhs.families)))&&((this.networks == rhs.networks)||((this.networks!= null)&&this.networks.equals(rhs.networks))))&&((this.parent == rhs.parent)||((this.parent!= null)&&this.parent.equals(rhs.parent))));
    }

}
