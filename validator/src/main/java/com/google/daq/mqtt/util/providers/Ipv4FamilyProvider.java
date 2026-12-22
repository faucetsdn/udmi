package com.google.daq.mqtt.util.providers;

import static com.google.common.base.Preconditions.checkState;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static udmi.lib.ProtocolFamily.IPV_4;

import com.google.common.net.InetAddresses;
import java.net.Inet4Address;

/**
 * General family of IPv4 addresses.
 */
public class Ipv4FamilyProvider implements FamilyProvider {

  private static final int MAX_PREFIX_LENGTH = 32;
  public static final String CIDR_SEPARATOR = "/";

  static boolean isValidIpv4(String addr) {
    return addr != null
        && InetAddresses.isInetAddress(addr)
        && InetAddresses.forString(addr) instanceof Inet4Address;
  }

  @Override
  public String familyKey() {
    return IPV_4;
  }

  @Override
  public boolean requiresNetworkMatch(String addrWithoutPort) {
    return false;
  }

  @Override
  public void validateAddr(String fullAddr) {
    requireNonNull(fullAddr, "missing required ipv4 scan_addr");

    checkState(isValidIpv4(fullAddr),
        format("ipv4 scan_addr %s is not a valid IPv4 address", fullAddr));
  }

  @Override
  public void validateNetwork(String networkAddr) {
    requireNonNull(networkAddr, "missing required ipv4 network");
    String[] parts = networkAddr.split(CIDR_SEPARATOR, 2);
    checkState(parts.length == 2,
        "ipv4 network must be in CIDR format (address/size)");

    validateAddr(parts[0]);

    int prefix = Integer.parseInt(parts[1]);
    checkState(prefix >= 0 && prefix <= MAX_PREFIX_LENGTH,
        format("ipv4 network prefix %s exceeds maximum %d", prefix, MAX_PREFIX_LENGTH));
  }

  private static final java.util.Set<String> ALLOWED_ADJUNCT_KEYS =
      com.google.common.collect.ImmutableSet.of("cidr", "bcast");

  @Override
  public void validateModel(udmi.schema.FamilyLocalnetModel familyModel) {
    if (familyModel.adjunct != null) {
      for (String key : familyModel.adjunct.keySet()) {
        if (!ALLOWED_ADJUNCT_KEYS.contains(key)) {
          throw new IllegalArgumentException(format(
              "invalid ipv4 adjunct key '%s'; allowed keys are %s",
              key, ALLOWED_ADJUNCT_KEYS));
        }
      }
    }
  }
}
