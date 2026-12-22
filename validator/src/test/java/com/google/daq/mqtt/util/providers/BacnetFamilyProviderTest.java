package com.google.daq.mqtt.util.providers;

import static com.google.udmi.util.GeneralUtils.CSV_JOINER;
import static com.google.udmi.util.GeneralUtils.catchToMessage;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.common.collect.ImmutableSet;
import com.google.udmi.util.GeneralUtils;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;
import udmi.schema.FamilyLocalnetModel;

/**
 * Basic tests for the bacnet family provider.
 */
public class BacnetFamilyProviderTest {

  public static final Set<String> GOOD_ADDRS = ImmutableSet.of("1", "10", "23", "4194302");
  public static final Set<String> BAD_ADDRS = ImmutableSet.of(
      "", "0", "x", "snoop", "01293", "0x9122", "B87AC9", "87a8c", "4194305");

  public static final Set<String> GOOD_NETWORKS = ImmutableSet.of("1", "65534", "3242");
  public static final Set<String> BAD_NETWORKS = ImmutableSet.of("0", "snoop", "655351", "65535");

  public static final Set<String> GOOD_REFERENCES = ImmutableSet.of(
      "bacnet://291842/AI/2#present_value",
      "bacnet://29212/AI/2#something_else",
      "bacnet://3/DO/0",
      "bacnet://1/AI/2",
      "bacnet://291842/BO/21");

  public static final Set<String> BAD_REFERENCES = ImmutableSet.of(
      "bacnet://-82/AI/2#present_value",
      "bacnet://0/DO/2",
      "bacnet://091842/AI/2#present_value",
      "bacnet://other/AI/2#present_value",
      "bacnet://291842/AI/2#something-else",
      "bacnet://29A821/AI/2#present_value",
      "bacnet://23a87/AI/2#present_value",
      "bacnet://291842/nope/2#present_value",
      "bacnet://291842/AI#present_value",
      "bacnet://291842/AI",
      "bacnet://291842/VV/x",
      "bacnet://291842/AI2#present_value",
      "bacnet://291842/AI-2#present_value",
      "bacnet://291842/AI:2#present_value",
      "modbus://291842/AI/2#present_value");

  BacnetFamilyProvider provider = new BacnetFamilyProvider();

  private String validateUrl(String ref) {
    return catchToMessage(() -> provider.validateUrl(ref));
  }

  private String validateAddr(String addr) {
    return catchToMessage(() -> provider.validateAddr(addr));
  }

  private String validateNetwork(String network) {
    return catchToMessage(() -> provider.validateNetwork(network));
  }

  @Test
  public void bacnet_ref_validation() {
    List<String> goodErrors = GOOD_REFERENCES.stream().map(this::validateUrl)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected ref errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());
    List<String> badErrors = BAD_REFERENCES.stream().map(this::validateUrl)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Not enough validation errors", BAD_REFERENCES.size(), badErrors.size());
  }

  @Test
  public void bacnet_addr_validation() {
    List<String> goodErrors = GOOD_ADDRS.stream().map(this::validateAddr)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected ref errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());
    List<String> badErrors = BAD_ADDRS.stream().map(this::validateAddr)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Not enough validation errors", BAD_ADDRS.size(), badErrors.size());
  }

  @Test
  public void bacnet_network_validation() {
    List<String> goodErrors = GOOD_NETWORKS.stream().map(this::validateNetwork)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected ref errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());
    List<String> badErrors = BAD_NETWORKS.stream().map(this::validateNetwork)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Not enough validation errors", BAD_NETWORKS.size(), badErrors.size());
  }

  private static FamilyLocalnetModel mstpNetwork() {
    FamilyLocalnetModel model = new FamilyLocalnetModel();
    model.family = "bacnet";
    model.addr = "19234";
    model.network = "9289";
    model.adjunct = new HashMap<>(Map.of(
        "protocol", "MSTP",
        "device", "/dev/ttyUSB1",
        "baud", "38400",
        "parity", "none",
        "data_bits", "8",
        "stop_bits", "1"
    ));
    return model;
  }

  @Test
  public void bacnet_network_model_validation() {
    // Existing bacnet network without adjunct remains valid
    FamilyLocalnetModel plain = new FamilyLocalnetModel();
    plain.family = "bacnet";
    plain.addr = "19233";
    plain.network = "9288";
    FamilyProvider.validateGatewayNetwork("bacnet_1", plain);

    // Explicit IP network without serial keys is valid
    FamilyLocalnetModel ip = new FamilyLocalnetModel();
    ip.family = "bacnet";
    ip.adjunct = new HashMap<>(Map.of("protocol", "IP"));
    FamilyProvider.validateGatewayNetwork("bacnet_ip_1", ip);

    // MS/TP with and without optional mac (0..127) is valid
    FamilyLocalnetModel mstp = mstpNetwork();
    FamilyProvider.validateGatewayNetwork("bacnet_mstp_1", mstp);
    mstp.adjunct.put("mac", "0");
    FamilyProvider.validateGatewayNetwork("bacnet_mstp_1", mstp);
    mstp.adjunct.put("mac", "127");
    FamilyProvider.validateGatewayNetwork("bacnet_mstp_1", mstp);

    // Missing required serial key on MS/TP
    FamilyLocalnetModel missingKey = mstpNetwork();
    missingKey.adjunct.remove("parity");
    String missingErr = catchToMessage(() ->
        FamilyProvider.validateGatewayNetwork("bacnet_mstp_1", missingKey));
    assertTrue("Expected missing parity error",
        missingErr != null && missingErr.contains("parity"));

    // Invalid adjunct maps
    List<Map<String, String>> badAdjuncts = List.of(
        Map.of("device", "/dev/ttyUSB1"),
        Map.of("protocol", "RTU"),
        Map.of("protocol", "IP", "baud", "38400"),
        Map.of("protocol", "IP", "mac", "1"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "0",
            "parity", "none", "data_bits", "8", "stop_bits", "1"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "38400",
            "parity", "N", "data_bits", "8", "stop_bits", "1"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "38400",
            "parity", "none", "data_bits", "9", "stop_bits", "1"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "38400",
            "parity", "none", "data_bits", "8", "stop_bits", "3"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "38400",
            "parity", "none", "data_bits", "8", "stop_bits", "1", "mac", "128"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "38400",
            "parity", "none", "data_bits", "8", "stop_bits", "1", "mac", "01"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "38400",
            "parity", "none", "data_bits", "8", "stop_bits", "1", "mac", "-1"),
        Map.of("protocol", "MSTP", "device", "/dev/ttyUSB1", "baud", "38400",
            "parity", "none", "data_bits", "8", "stop_bits", "1", "unknown", "x")
    );
    for (Map<String, String> adjunct : badAdjuncts) {
      FamilyLocalnetModel invalid = new FamilyLocalnetModel();
      invalid.family = "bacnet";
      invalid.adjunct = new HashMap<>(adjunct);
      String err = catchToMessage(() ->
          FamilyProvider.validateGatewayNetwork("bacnet_bad", invalid));
      assertTrue("Expected error for bacnet adjunct " + adjunct, GeneralUtils.isNotEmpty(err));
    }

    // Device-level localnet.families.bacnet still rejects adjunct
    FamilyLocalnetModel familyLevel = new FamilyLocalnetModel();
    familyLevel.adjunct = new HashMap<>(Map.of("family", "ipv4"));
    String familyErr = catchToMessage(() -> provider.validateModel(familyLevel));
    assertEquals("Adjunct properties not allowed for family bacnet: [family]", familyErr);
  }
}
