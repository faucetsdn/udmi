package com.google.daq.mqtt.util.providers;

import static com.google.common.base.Preconditions.checkState;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static udmi.lib.ProtocolFamily.IPV_6;
import static udmi.lib.ProtocolFamily.MODBUS;

import com.google.common.collect.ImmutableSet;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import udmi.schema.FamilyLocalnetModel;

/**
 * General family of modbus addresses.
 */
public class ModbusFamilyProvider implements FamilyProvider {

  // URL format:
  //   modbus://<addr>/<unitid>/<function>/<address>[/<quantity>][?params]
  // Note: the `split("/", 4)` in `FamilyProvider` splits the URL into:
  // parts[0]: modbus:
  // parts[1]: (empty string)
  // parts[2]: <addr>[:port] (IPv4, bracketed IPv6, single-label key, or lowercase FQDN)
  // parts[3]: <unitid>/<function>/<address>[/<quantity>][?interpretation]

  // Address: <unitid>
  private static final Pattern MODBUS_ADDR = Pattern.compile("0|[1-9][0-9]*");
  private static final int MAX_ADDR_VALUE = 255;

  // Point (parts[3]): <unitid>/<function>/<address>[/<quantity>][?interpretation]
  private static final Pattern MODBUS_POINT =
      Pattern.compile("^(\\d+)/(\\d+)/(\\d+)(?:/(\\d+))?(?:\\?(.*))?$");

  private static final Set<String> ALLOWED_FUNCTIONS =
      ImmutableSet.of("1", "2", "3", "4", "5", "6", "15", "16");

  private static final Set<String> ALLOWED_PARAMS =
      ImmutableSet.of("border", "type", "worder", "scale", "offset");

  private static final Set<String> ALLOWED_BORDERS = ImmutableSet.of("MSB", "LSB");
  private static final Set<String> ALLOWED_WORDERS = ImmutableSet.of("HWF", "LWF");
  private static final Set<String> ALLOWED_TYPES = ImmutableSet.of(
      "INT16", "INT32", "INT64", "UINT16", "UINT32", "UINT64",
      "FLOAT32", "FLOAT64", "BOOLEAN", "ASCII");

  @Override
  public String familyKey() {
    return MODBUS;
  }

  private static final Pattern SINGLE_LABEL_ADDR =
      Pattern.compile("^[a-z][a-z0-9]*(?:[_-][a-z0-9]+)*$");

  private boolean isSingleLabelIdentifier(String addr) {
    return addr != null && SINGLE_LABEL_ADDR.matcher(addr).matches();
  }

  private static boolean isValidExactHost(String addr) {
    return Ipv4FamilyProvider.isValidIpv4(addr)
        || Ipv6FamilyProvider.isValidCanonicalIpv6(addr)
        || FqdnFamilyProvider.isValidFqdn(addr);
  }

  private static final Set<String> ALLOWED_ADJUNCT_KEYS =
      ImmutableSet.of("protocol", "device", "baud", "parity", "data_bits", "stop_bits");
  private static final Set<String> ALLOWED_PROTOCOLS = ImmutableSet.of("RTU", "ASCII", "TCP");
  private static final Set<String> SERIAL_PROTOCOLS = ImmutableSet.of("RTU", "ASCII");

  @Override
  public void validateAddrUrl(String urlAddr) {
    requireNonNull(urlAddr, "missing required modbus url_addr");
    if (urlAddr.startsWith("[")) {
      NAMED_FAMILIES.get(IPV_6).validateAddrUrl(urlAddr);
      return;
    }
    String addrWithoutPort = validatePort(urlAddr);
    checkState(!addrWithoutPort.contains(PORT_SEPARATOR),
        format("modbus URL addr %s must bracket IPv6 addresses", urlAddr));
    validateAddr(addrWithoutPort);
  }

  @Override
  public void validateAddr(String scanAddr) {
    requireNonNull(scanAddr, "missing required modbus scan_addr");
    boolean valid;
    if (Ipv4FamilyProvider.isValidIpv4(scanAddr)
        || Ipv6FamilyProvider.isValidCanonicalIpv6(scanAddr)) {
      valid = true;
    } else if (scanAddr.contains(".")) {
      valid = FqdnFamilyProvider.isValidFqdn(scanAddr);
    } else {
      valid = isSingleLabelIdentifier(scanAddr);
    }
    checkState(valid,
        format("modbus addr %s is invalid; must be a valid IPv4 address, "
            + "canonical IPv6 address, lowercase single-label network key, or lowercase FQDN",
            scanAddr));
  }

  @Override
  public void validatePoint(String pointRef) {
    requireNonNull(pointRef, "missing required modbus point ref");
    Matcher matcher = MODBUS_POINT.matcher(pointRef);
    if (!matcher.matches()) {
      throw new RuntimeException(
          format("protocol ref %s does not match expression %s", pointRef, MODBUS_POINT));
    }

    String unitId = matcher.group(1);
    checkState(MODBUS_ADDR.matcher(unitId).matches(),
        format("modbus unitid %s does not match expression %s", unitId, MODBUS_ADDR));
    checkState(Integer.parseInt(unitId) <= MAX_ADDR_VALUE,
        format("modbus unitid %s exceeded maximum %d", unitId, MAX_ADDR_VALUE));

    String function = matcher.group(2);
    if (!ALLOWED_FUNCTIONS.contains(function)) {
      throw new RuntimeException(format("invalid modbus function code %s", function));
    }

    String query = matcher.group(5);
    if (query != null) {
      Arrays.stream(query.split("&")).forEach(param -> {
        String[] parts = param.split("=");
        String key = parts[0];
        if (!ALLOWED_PARAMS.contains(key)) {
          throw new RuntimeException(format("invalid modbus interpretation parameter %s", key));
        }
        if (parts.length < 2) {
          throw new RuntimeException(
              format("missing value for modbus interpretation parameter %s", key));
        }
        String value = parts[1];
        switch (key) {
          case "border":
            if (!ALLOWED_BORDERS.contains(value)) {
              throw new RuntimeException(format("invalid modbus border value %s", value));
            }
            break;
          case "worder":
            if (!ALLOWED_WORDERS.contains(value)) {
              throw new RuntimeException(format("invalid modbus worder value %s", value));
            }
            break;
          case "type":
            if (!ALLOWED_TYPES.contains(value)) {
              throw new RuntimeException(format("invalid modbus type value %s", value));
            }
            break;
          case "scale":
          case "offset":
            try {
              Double.parseDouble(value);
            } catch (NumberFormatException e) {
              throw new RuntimeException(format("invalid modbus %s value %s", key, value));
            }
            break;
          default:
            throw new RuntimeException(format("unhandled modbus interpretation parameter %s", key));
        }
      });
    }
  }

  @Override
  public void validateNetwork(String network) {
    // Network is part of the address string, so we don't expect it here
    FamilyProvider.super.validateNetwork(network);
  }

  private static void validateAdjunctValue(String key, String value) {
    if ("protocol".equals(key)) {
      if (value == null || value.isBlank()) {
        throw new IllegalArgumentException(
            "invalid modbus adjunct value for 'protocol': must be non-empty");
      }
      if (!ALLOWED_PROTOCOLS.contains(value)) {
        throw new IllegalArgumentException(format(
            "invalid modbus adjunct protocol '%s'; allowed values are %s",
            value, ALLOWED_PROTOCOLS));
      }
      return;
    }
    SerialAdjunct.validateValue(MODBUS, key, value);
  }

  private static void validateModbusModel(FamilyLocalnetModel familyModel) {
    if (familyModel == null || familyModel.adjunct == null) {
      return;
    }
    for (String key : familyModel.adjunct.keySet()) {
      if (!ALLOWED_ADJUNCT_KEYS.contains(key)) {
        throw new IllegalArgumentException(format(
            "invalid modbus adjunct key '%s'; allowed keys are %s",
            key, ALLOWED_ADJUNCT_KEYS));
      }
    }
    for (Map.Entry<String, String> entry : familyModel.adjunct.entrySet()) {
      validateAdjunctValue(entry.getKey(), entry.getValue());
    }
    if ("TCP".equals(familyModel.adjunct.get("protocol"))) {
      SerialAdjunct.rejectKeys(MODBUS, "TCP", familyModel.adjunct, SerialAdjunct.SERIAL_KEYS);
    }
  }

  static void validateModbusNetworkModel(String networkKey, FamilyLocalnetModel networkModel) {
    validateModbusModel(networkModel);
    if (networkModel == null || networkModel.adjunct == null
        || !networkModel.adjunct.containsKey("protocol")) {
      throw new IllegalArgumentException(format(
          "modbus network '%s' must specify adjunct.protocol %s", networkKey, ALLOWED_PROTOCOLS));
    }
    String protocol = networkModel.adjunct.get("protocol");
    if (SERIAL_PROTOCOLS.contains(protocol)) {
      SerialAdjunct.requireAllKeys(MODBUS, protocol, networkKey, networkModel.adjunct);
    } else if ("TCP".equals(protocol)) {
      String addr = networkModel.addr;
      if (addr == null || addr.isBlank() || !isValidExactHost(addr)) {
        throw new IllegalArgumentException(format(
            "modbus TCP network '%s' must specify addr as an explicit IPv4, canonical IPv6, "
                + "or lowercase FQDN (bare single-label hostnames are not allowed)",
            networkKey));
      }
    }
  }

  @Override
  public void validateMatchedNetworkUrl(
      String networkKey, FamilyLocalnetModel networkModel, String url) {
    if (networkKey.startsWith(".")) {
      return;
    }
    if (networkModel == null || !MODBUS.equals(networkModel.family)) {
      throw new IllegalArgumentException(format(
          "Single-label modbus network '%s' must declare family 'modbus' and adjunct.protocol %s",
          networkKey, ALLOWED_PROTOCOLS));
    }
    validateModbusNetworkModel(networkKey, networkModel);
    String protocol = networkModel.adjunct.get("protocol");
    if (SERIAL_PROTOCOLS.contains(protocol) && FamilyProvider.hasExplicitPort(url)) {
      throw new IllegalArgumentException(format(
          "TCP port not allowed on serial modbus network '%s' (protocol %s)",
          networkKey, protocol));
    }
  }

  @Override
  public void validateNetworkModel(String networkKey, FamilyLocalnetModel networkModel) {
    validateModbusNetworkModel(networkKey, networkModel);
  }

  @Override
  public void validateModel(FamilyLocalnetModel familyModel) {
    validateModbusModel(familyModel);
  }
}
