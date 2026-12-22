package com.google.daq.mqtt.util.providers;

import static com.google.common.base.Preconditions.checkState;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static udmi.lib.ProtocolFamily.BACNET;

import com.google.common.collect.ImmutableSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import udmi.schema.FamilyLocalnetModel;

/**
 * General family of bacnet addresses.
 */
public class BacnetFamilyProvider implements FamilyProvider {

  private static final Pattern BACNET_ADDR = Pattern.compile("[1-9][0-9]*");
  private static final int MAX_ADDR_VALUE = 4194303;
  private static final Pattern BACNET_NETWORK = Pattern.compile("[1-9][0-9]{0,4}");
  private static final int MAX_NETWORK_VALUE = 65534;
  private static final Pattern BACNET_POINT = Pattern.compile(
      "([A-Z]{2,4})/(0|[1-9][0-9]*)(#[_a-z]+)?");
  private static final Set<String> ALLOWED_ADJUNCT_KEYS = ImmutableSet.of(
      "protocol", "device", "baud", "parity", "data_bits", "stop_bits", "mac");
  private static final Set<String> MSTP_ONLY_KEYS = ImmutableSet.of(
      "device", "baud", "parity", "data_bits", "stop_bits", "mac");
  private static final Set<String> ALLOWED_PROTOCOLS = ImmutableSet.of("IP", "MSTP");
  private static final Pattern MSTP_MAC = Pattern.compile("^(0|[1-9][0-9]{0,2})$");
  private static final int MAX_MSTP_MAC = 127;

  @Override
  public String familyKey() {
    return BACNET;
  }

  @Override
  public boolean requiresNetworkMatch(String addrWithoutPort) {
    return false;
  }

  @Override
  public void validatePoint(String pointRef) {
    requireNonNull(pointRef, "missing required bacnet point ref");
    Matcher matcher = BACNET_POINT.matcher(pointRef);
    boolean matches = matcher.matches();
    if (!matches) {
      throw new RuntimeException(
          format("protocol ref %s does not match expression %s", pointRef, BACNET_POINT));
    }
  }

  @Override
  public void validateAddr(String scanAddr) {
    checkState(BACNET_ADDR.matcher(scanAddr).matches(),
        format("bacnet scan_addr %s does not match expression %s", scanAddr, BACNET_ADDR));
    checkState(Integer.parseInt(scanAddr) <= MAX_ADDR_VALUE,
        format("bacnet network %s exceeded maximum %d", scanAddr, MAX_ADDR_VALUE));
  }

  @Override
  public void validateNetwork(String networkAddr) {
    checkState(BACNET_NETWORK.matcher(networkAddr).matches(),
        format("bacnet network %s does not match expression %s", networkAddr, BACNET_NETWORK));
    checkState(Integer.parseInt(networkAddr) <= MAX_NETWORK_VALUE,
        format("bacnet network %s exceeded maximum %d", networkAddr, MAX_NETWORK_VALUE));
  }

  private static void validateAdjunctValue(String key, String value) {
    if ("protocol".equals(key)) {
      if (value == null || value.isBlank()) {
        throw new IllegalArgumentException(
            "invalid bacnet adjunct value for 'protocol': must be non-empty");
      }
      if (!ALLOWED_PROTOCOLS.contains(value)) {
        throw new IllegalArgumentException(format(
            "invalid bacnet adjunct protocol '%s'; allowed values are %s",
            value, ALLOWED_PROTOCOLS));
      }
      return;
    }
    if ("mac".equals(key)) {
      if (value == null || !MSTP_MAC.matcher(value).matches()
          || Integer.parseInt(value) > MAX_MSTP_MAC) {
        throw new IllegalArgumentException(format(
            "invalid bacnet adjunct mac '%s'; must be an integer from 0 to %d with no leading "
                + "zeroes", value, MAX_MSTP_MAC));
      }
      return;
    }
    SerialAdjunct.validateValue(BACNET, key, value);
  }

  @Override
  public void validateNetworkModel(String networkKey, FamilyLocalnetModel networkModel) {
    if (networkModel == null || networkModel.adjunct == null || networkModel.adjunct.isEmpty()) {
      return;
    }
    Map<String, String> adjunct = networkModel.adjunct;
    for (String key : adjunct.keySet()) {
      if (!ALLOWED_ADJUNCT_KEYS.contains(key)) {
        throw new IllegalArgumentException(format(
            "invalid bacnet adjunct key '%s'; allowed keys are %s", key, ALLOWED_ADJUNCT_KEYS));
      }
    }
    for (Map.Entry<String, String> entry : adjunct.entrySet()) {
      validateAdjunctValue(entry.getKey(), entry.getValue());
    }
    String protocol = adjunct.get("protocol");
    if (protocol == null) {
      throw new IllegalArgumentException(format(
          "bacnet network '%s' adjunct must specify protocol %s", networkKey, ALLOWED_PROTOCOLS));
    }
    if ("MSTP".equals(protocol)) {
      SerialAdjunct.requireAllKeys(BACNET, protocol, networkKey, adjunct);
    } else if ("IP".equals(protocol)) {
      SerialAdjunct.rejectKeys(BACNET, protocol, adjunct, MSTP_ONLY_KEYS);
    }
  }
}
