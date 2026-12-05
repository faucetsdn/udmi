
package udmi.schema;

import java.util.HashMap;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonValue;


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
    public UufiControlBlock.Action action;
    /**
     * System-originated terminal outcome closing the transaction; absence indicates a non-terminal message
     * 
     */
    @JsonProperty("result")
    @JsonPropertyDescription("System-originated terminal outcome closing the transaction; absence indicates a non-terminal message")
    public UufiControlBlock.Result result;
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


    /**
     * Client-originated control action requested on the target resource channel
     * 
     */
    public enum Action {

        QUERY("query"),
        DELETE("delete");
        private final String value;
        private final static Map<String, UufiControlBlock.Action> CONSTANTS = new HashMap<String, UufiControlBlock.Action>();

        static {
            for (UufiControlBlock.Action c: values()) {
                CONSTANTS.put(c.value, c);
            }
        }

        Action(String value) {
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
        public static UufiControlBlock.Action fromValue(String value) {
            UufiControlBlock.Action constant = CONSTANTS.get(value);
            if (constant == null) {
                throw new IllegalArgumentException(value);
            } else {
                return constant;
            }
        }

    }


    /**
     * System-originated terminal outcome closing the transaction; absence indicates a non-terminal message
     * 
     */
    public enum Result {

        DELETED("deleted"),
        MISSING("missing"),
        CONFLICT("conflict"),
        ERROR("error");
        private final String value;
        private final static Map<String, UufiControlBlock.Result> CONSTANTS = new HashMap<String, UufiControlBlock.Result>();

        static {
            for (UufiControlBlock.Result c: values()) {
                CONSTANTS.put(c.value, c);
            }
        }

        Result(String value) {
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
        public static UufiControlBlock.Result fromValue(String value) {
            UufiControlBlock.Result constant = CONSTANTS.get(value);
            if (constant == null) {
                throw new IllegalArgumentException(value);
            } else {
                return constant;
            }
        }

    }

}
