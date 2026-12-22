package com.google.daq.mqtt.util.providers;

import static com.google.udmi.util.GeneralUtils.CSV_JOINER;
import static com.google.udmi.util.GeneralUtils.catchToMessage;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.common.collect.ImmutableSet;
import com.google.udmi.util.GeneralUtils;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Assert;
import org.junit.Test;
import udmi.schema.FamilyLocalnetModel;

/**
 * Simple tests for the modbus family provider.
 */
public class ModbusFamilyProviderTest {

  public static final Set<String> GOOD_REFERENCES = ImmutableSet.of(
      "modbus://modbus_rtu_1/1/3/40001",
      "modbus://modbus_rtu_1/1/3/40001/10",
      "modbus://modbus_rtu_1/1/3/40001/10?type=INT16&border=MSB",
      "modbus://192.168.1.1/2/4/30001?type=UINT32&worder=LWF",
      "modbus://localhost/2/4/3001",
      "modbus://my-host/1/3/40001/2?scale=0.1",
      "modbus://modbus_rtu_1/1/3/40001/1?offset=1.5",
      "modbus://modbus_rtu_1/1/3/40001/1?border=LSB",
      "modbus://modbus_rtu_1/1/3/40001/1?type=BOOLEAN",
      "modbus://modbus_rtu_1/1/3/40001/1?type=ASCII",
      "modbus://modbus_rtu_1/1/3/40001/1?type=FLOAT32",
      "modbus://modbus_rtu_1/1/3/40001/1?worder=HWF",
      "modbus://modbus_rtu_1/1/3/40001/1?type=UINT32&worder=HWF&border=LSB&scale=10&offset=5",
      "modbus://192.168.1.1:502/1/3/40001",
      "modbus://192.168.1.1:502/1/3/40001/10",
      "modbus://192.168.1.1/1/3/40001/10?type=INT16&border=MSB",
      "modbus://192.168.2.3:2833/1/3/40001",
      "modbus://hostname:2741/1/3/40001",
      "modbus://foo.google.com/1/3/40001",
      "modbus://sensor-1.local:502/1/3/40001",
      "modbus://my-host.com/2/4/30001?type=UINT32&worder=LWF",
      "modbus://networkname/2/4/3001",
      "modbus://10.0.0.1/1/3/40001/2?scale=0.1",
      "modbus://[fe80::1]/1/3/40001",
      "modbus://[2001:db8::1]:502/1/3/40001",
      "modbus://[::1]:2833/1/3/40001/10?type=INT16&border=MSB"
  );

  public static final Set<String> BAD_REFERENCES = ImmutableSet.of(
      "modbus://network@192.168.1.1:502/1/3/40001",
      "modbus://foo.google.com./1/3/40001",
      "modbus://Foo.google.com/1/3/40001",
      "modbus://1/3/40001",
      "modbus://1/3/40001/10",
      "modbus://1/3/40001/10?type=INT16&border=MSB",
      "modbus://2/4/30001?type=UINT32&worder=LWF",
      "modbus://2/4/3001",
      "modbus://1/3/40001/2?scale=0.1",
      "modbus://1/3/40001/1?offset=1.5",
      "modbus://1/3/40001/1?border=LSB",
      "modbus://1/3/40001/1?type=BOOLEAN",
      "modbus://1/3/40001/1?type=ASCII",
      "modbus://1/3/40001/1?type=FLOAT32",
      "modbus://1/3/40001/1?worder=HWF",
      "modbus://1/3/40001/1?type=UINT32&worder=HWF&border=LSB&scale=10&offset=5",
      "modbus://localhost/1/3",
      "modbus://localhost/1/3/40001/10/extra",
      "modbus://localhost/a/3/40001",
      "modbus://localhost/1/b/40001",
      "modbus://localhost/1/3/c",
      "modbus://localhost/1/7/40001", // Invalid function code 7
      "modbus://localhost/1/3/40001?foo=bar", // Invalid parameter foo
      "modbus://localhost/1/3/40001?byte_order=MSB", // Old parameter name
      "modbus://localhost/1/3/40001/1?type=BADTYPE",
      "modbus://localhost/1/3/40001/1?border=BADBORDER",
      "modbus://localhost/1/3/40001/1?worder=BADWORDER",
      "modbus://localhost/1/3/40001/1?scale=abc",
      "modbus://localhost/1/3/40001/1?offset=xyz",
      "modbus://localhost/1/3/40001/1?type", // Missing value
      "modbus://localhost/256/3/40001", // unitid exceeded maximum 255
      "modbus://localhost/01/3/40001", // unitid has leading zero
      "modbus://2001:db8::1/1/3/40001", // Unbracketed IPv6
      "modbus://2001:db8::1:502/1/3/40001", // Unbracketed IPv6 with port
      "modbus://Panel-A/1/3/40001", // Uppercase single-label key
      "modbus://[2001:0db8::1]/1/3/40001", // Non-canonical IPv6 leading zero
      "modbus://[2001:DB8::1]/1/3/40001", // Uppercase IPv6
      "modbus://[192.168.1.1]/1/3/40001", // IPv4 inside brackets
      "modbus://[2001:db8::1]:99999/1/3/40001", // IPv6 port out of range
      "modbus://192.168.1.1:502:502/1/3/40001", // Duplicate port
      "bacnet://192.168.1.1/1/3/40001"
  );

  ModbusFamilyProvider provider = new ModbusFamilyProvider();

  private String validateUrl(String ref) {
    return catchToMessage(() -> provider.validateUrl(ref));
  }

  @Test
  public void modbus_ref_validation() {
    List<String> goodErrors = GOOD_REFERENCES.stream().map(this::validateUrl)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected ref errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());
    List<String> badErrors = BAD_REFERENCES.stream().map(this::validateUrl)
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Not enough validation errors", BAD_REFERENCES.size(), badErrors.size());
  }

  @Test
  public void modbus_standalone_addr_validation() {
    Set<String> goodAddrs = ImmutableSet.of(
        "192.168.1.1",
        "2001:db8::1",
        "::1",
        "modbus_rtu_1",
        "localhost",
        "panel-a.bms.local"
    );
    List<String> goodErrors = goodAddrs.stream()
        .map(addr -> catchToMessage(() -> provider.validateAddr(addr)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected addr errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());

    Set<String> badAddrs = ImmutableSet.of(
        "",
        "192.168.1.1:502",
        "[2001:db8::1]",
        "[2001:db8::1]:502",
        "2001:DB8::1",
        "panel-a.bms.local:502",
        "Panel-A",
        "Modbus_Rtu_1"
    );
    List<String> badErrors = badAddrs.stream()
        .map(addr -> catchToMessage(() -> provider.validateAddr(addr)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Expected all invalid standalone addrs to fail",
        badAddrs.size(), badErrors.size());
  }

  private static FamilyLocalnetModel serialNetwork(String protocol) {
    FamilyLocalnetModel model = new FamilyLocalnetModel();
    model.family = "modbus";
    model.adjunct = new HashMap<>(Map.of(
        "protocol", protocol,
        "device", "/dev/ttyUSB0",
        "baud", "9600",
        "parity", "none",
        "data_bits", "8",
        "stop_bits", "1"
    ));
    return model;
  }

  private static FamilyLocalnetModel tcpNetwork() {
    return tcpNetwork("127.0.0.1");
  }

  private static FamilyLocalnetModel tcpNetwork(String addr) {
    FamilyLocalnetModel model = new FamilyLocalnetModel();
    model.family = "modbus";
    model.addr = addr;
    model.adjunct = new HashMap<>(Map.of("protocol", "TCP"));
    return model;
  }

  @Test
  public void modbus_model_validation() {
    FamilyLocalnetModel goodModel = new FamilyLocalnetModel();
    goodModel.adjunct = new HashMap<>();
    goodModel.adjunct.put("protocol", "RTU");
    goodModel.adjunct.put("baud", "9600");
    goodModel.adjunct.put("parity", "none");
    goodModel.adjunct.put("data_bits", "8");
    goodModel.adjunct.put("stop_bits", "1");
    goodModel.adjunct.put("device", "/dev/ttyUSB0");
    provider.validateModel(goodModel);

    FamilyLocalnetModel badModel = new FamilyLocalnetModel();
    badModel.adjunct = new HashMap<>();
    badModel.adjunct.put("protocol", "RTU");
    badModel.adjunct.put("invalid_key", "some_value");
    try {
      provider.validateModel(badModel);
      Assert.fail("Expected validation to fail for invalid adjunct key");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage().contains(
          "invalid modbus adjunct key 'invalid_key'; allowed keys are "));
    }

    List<Map<String, String>> badAdjuncts = List.of(
        Map.of("protocol", "rtu"),
        Map.of("protocol", "UDP"),
        Map.of("baud", "0"),
        Map.of("baud", "09600"),
        Map.of("baud", "fast"),
        Map.of("parity", "N"),
        Map.of("parity", "NONE"),
        Map.of("data_bits", "9"),
        Map.of("stop_bits", "3"),
        Map.of("device", "   "),
        Map.of("protocol", "TCP", "baud", "9600")
    );
    for (Map<String, String> adjunct : badAdjuncts) {
      FamilyLocalnetModel invalid = new FamilyLocalnetModel();
      invalid.adjunct = new HashMap<>(adjunct);
      String error = catchToMessage(() -> provider.validateModel(invalid));
      assertTrue("Expected error for adjunct " + adjunct, GeneralUtils.isNotEmpty(error));
    }
  }

  @Test
  public void modbus_network_model_validation() {
    FamilyProvider.validateGatewayNetwork("modbus_rtu_1", serialNetwork("RTU"));
    FamilyProvider.validateGatewayNetwork("modbus_ascii_1", serialNetwork("ASCII"));
    FamilyProvider.validateGatewayNetwork("localhost", tcpNetwork("127.0.0.1"));
    FamilyProvider.validateGatewayNetwork("localhost6", tcpNetwork("::1"));
    FamilyProvider.validateGatewayNetwork("panel_alias", tcpNetwork("panel-a.bms.local"));

    // Bare TCP entry without addr or with invalid/single-label addr must be rejected
    for (String badAddr : new String[] {null, "", "   ", "panel-a", "2001:DB8::1", "Foo.local"}) {
      String err = catchToMessage(() ->
          FamilyProvider.validateGatewayNetwork("panel-a", tcpNetwork(badAddr)));
      assertTrue("Expected TCP network with addr=" + badAddr + " to fail",
          GeneralUtils.isNotEmpty(err));
    }

    // Unknown family must be rejected on both single-label and leading-dot keys
    FamilyLocalnetModel typoFamily = new FamilyLocalnetModel();
    typoFamily.family = "modbsu";
    String typoErr = catchToMessage(() ->
        FamilyProvider.validateGatewayNetwork("modbus_rtu_1", typoFamily));
    assertTrue("Expected unknown family on single-label key to fail",
        typoErr != null && typoErr.contains("modbsu"));
    String suffixTypoErr = catchToMessage(() ->
        FamilyProvider.validateGatewayNetwork(".bms.local", typoFamily));
    assertTrue("Expected unknown family on suffix key to fail",
        suffixTypoErr != null && suffixTypoErr.contains("modbsu"));

    // Leading-dot key must reject non-fqdn families
    String suffixModbusErr = catchToMessage(() ->
        FamilyProvider.validateGatewayNetwork(".bms.local", serialNetwork("RTU")));
    assertTrue("Expected non-fqdn family on suffix key to fail",
        suffixModbusErr != null && suffixModbusErr.contains("fqdn"));

    // Empty single-label entry must be rejected
    String emptyErr = catchToMessage(() ->
        FamilyProvider.validateGatewayNetwork("panel-a", new FamilyLocalnetModel()));
    assertTrue("Expected empty single-label network to fail", GeneralUtils.isNotEmpty(emptyErr));

    // Modbus network missing adjunct.protocol must be rejected
    FamilyLocalnetModel missingProtocol = new FamilyLocalnetModel();
    missingProtocol.family = "modbus";
    String missingProtoErr = catchToMessage(() ->
        FamilyProvider.validateGatewayNetwork("panel-a", missingProtocol));
    assertTrue("Expected missing protocol to fail", GeneralUtils.isNotEmpty(missingProtoErr));

    // Serial RTU network missing required serial keys must be rejected
    FamilyLocalnetModel partialSerial = serialNetwork("RTU");
    partialSerial.adjunct.remove("stop_bits");
    String partialErr = catchToMessage(() ->
        FamilyProvider.validateGatewayNetwork("modbus_rtu_1", partialSerial));
    assertTrue("Expected partial serial adjunct to fail",
        partialErr != null && partialErr.contains("stop_bits"));
  }

  @Test
  public void network_matching_validation() {
    Map<String, FamilyLocalnetModel> networks = new HashMap<>();
    networks.put("modbus_rtu_1", serialNetwork("RTU"));
    networks.put("localhost", tcpNetwork());
    networks.put("my-host", tcpNetwork());
    networks.put("empty-panel", new FamilyLocalnetModel());
    FamilyLocalnetModel missingProtocol = new FamilyLocalnetModel();
    missingProtocol.family = "modbus";
    networks.put("no-proto-panel", missingProtocol);
    FamilyLocalnetModel fqdnSuffix = new FamilyLocalnetModel();
    fqdnSuffix.family = "fqdn";
    networks.put(".google.com", fqdnSuffix);
    networks.put(".local", fqdnSuffix);

    // Exact matches (serial network & TCP single-label hostnames)
    FamilyProvider.validateUrlNetwork("modbus://modbus_rtu_1/1/3/40001", networks);
    FamilyProvider.validateUrlNetwork("modbus://localhost/2/4/3001", networks);
    FamilyProvider.validateUrlNetwork("modbus://my-host:502/1/3/40001", networks);

    // Strict suffix matches (FQDNs with and without port)
    FamilyProvider.validateUrlNetwork("modbus://foo.google.com/1/3/40001", networks);
    FamilyProvider.validateUrlNetwork("modbus://a.b.google.com:502/1/3/40001", networks);
    FamilyProvider.validateUrlNetwork("modbus://sensor-1.local:502/1/3/40001", networks);

    // Numeric / IPv4 / bracketed IPv6 addresses and vendor/iot do not require localnet.networks
    FamilyProvider.validateUrlNetwork("modbus://192.168.1.1:502/1/3/40001", null);
    FamilyProvider.validateUrlNetwork("modbus://[fe80::1]/1/3/40001", null);
    FamilyProvider.validateUrlNetwork("modbus://[2001:db8::1]:502/1/3/40001", null);
    FamilyProvider.validateUrlNetwork("bacnet://582312/BV/11#present_value", null);
    FamilyProvider.validateUrlNetwork("vendor://foo:bar", null);
    FamilyProvider.validateUrlNetwork("iot://DEV-1", null);

    // Invalid bracketed authority is not treated as a self-routed IPv6 literal
    String badBracketErr = catchToMessage(() ->
        FamilyProvider.validateUrlNetwork("modbus://[not-ipv6]/1/3/40001", null));
    assertTrue("Expected [not-ipv6] to require network match",
        GeneralUtils.isNotEmpty(badBracketErr));

    // Negative cases: unmatched domain, label-boundary violation, apex domain, unknown key,
    // empty/incomplete single-label entries, and TCP port on serial network
    Set<String> unmatchedUrls = ImmutableSet.of(
        "modbus://badgoogle.com/1/3/40001",
        "modbus://google.com/1/3/40001",
        "modbus://foo.other.com/1/3/40001",
        "modbus://modbus_rtu_2/1/3/40001",
        "modbus://empty-panel/1/3/40001",
        "modbus://no-proto-panel/1/3/40001",
        "modbus://modbus_rtu_1:502/1/3/40001"
    );
    List<String> unmatchedErrors = unmatchedUrls.stream()
        .map(url -> catchToMessage(() -> FamilyProvider.validateUrlNetwork(url, networks)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Expected all invalid/unmatched URLs to fail",
        unmatchedUrls.size(), unmatchedErrors.size());
  }

  @Test
  public void longest_suffix_match_is_deterministic() {
    FamilyLocalnetModel validFqdn = new FamilyLocalnetModel();
    validFqdn.family = "fqdn";
    FamilyLocalnetModel invalidSuffix = serialNetwork("RTU");

    Map<String, FamilyLocalnetModel> shortFirst = new LinkedHashMap<>();
    shortFirst.put(".local", validFqdn);
    shortFirst.put(".bms.local", invalidSuffix);

    Map<String, FamilyLocalnetModel> longFirst = new LinkedHashMap<>();
    longFirst.put(".bms.local", invalidSuffix);
    longFirst.put(".local", validFqdn);

    for (Map<String, FamilyLocalnetModel> map : List.of(shortFirst, longFirst)) {
      assertEquals(".bms.local",
          FamilyProvider.findMatchingNetworkKey("plc.bms.local", map.keySet()));
      assertEquals(".local",
          FamilyProvider.findMatchingNetworkKey("plc.local", map.keySet()));
      FamilyProvider.validateUrlNetwork("modbus://plc.local/1/3/40001", map);
      String err = catchToMessage(() ->
          FamilyProvider.validateUrlNetwork("modbus://plc.bms.local/1/3/40001", map));
      assertTrue("Expected plc.bms.local to match invalid .bms.local entry",
          err != null && err.contains(".bms.local"));
    }
  }
}
