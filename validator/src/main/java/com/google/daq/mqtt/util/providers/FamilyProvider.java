package com.google.daq.mqtt.util.providers;

import static com.google.common.base.Preconditions.checkState;
import static com.google.udmi.util.GeneralUtils.ifTrueThen;
import static java.lang.String.format;

import com.google.common.collect.ImmutableSet;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import udmi.lib.ProtocolFamily;
import udmi.schema.FamilyLocalnetModel;

/**
 * Abstract collection of stuff for managing vendor families.
 */
public interface FamilyProvider {

  int MAX_PORT_VALUE = 65535;
  String PORT_SEPARATOR = ":";

  /**
   * Set of all the supported protocol families.
   */
  Set<Class<? extends FamilyProvider>> PROTOCOL_FAMILIES = ImmutableSet.of(
      IotFamilyProvider.class,
      VendorFamilyProvider.class,
      EtherFamilyProvider.class,
      Ipv4FamilyProvider.class,
      Ipv6FamilyProvider.class,
      BacnetFamilyProvider.class,
      FqdnFamilyProvider.class,
      ModbusFamilyProvider.class
  );

  /**
   * Map of family name to instance.
   */
  Map<String, FamilyProvider> NAMED_FAMILIES = generateFamilyMap(PROTOCOL_FAMILIES);

  /**
   * Generate a named map from the listed families.
   */
  static Map<String, FamilyProvider> generateFamilyMap(
      Set<Class<? extends FamilyProvider>> protocolFamilies) {
    return protocolFamilies.stream().map(clazz -> {
      try {
        return clazz.getDeclaredConstructor().newInstance();
      } catch (Exception e) {
        throw new RuntimeException("While creating protocol family map", e);
      }
    }).collect(Collectors.toMap(FamilyProvider::familyKey, family -> family));
  }

  /**
   * Construct a URL for the given family, device, and point.
   */
  static String constructUrl(String family, String device, String point) {
    return constructUrl(family, device, null, point);
  }

  /**
   * Construct a URL for the given family, device, unitId, and point.
   * When {@code device} is null and {@code unitId} is null, {@code point} is expected to supply
   * the remaining {@code <addr>[/<unitid>]/<ref>} suffix (family-only prefix factoring).
   */
  static String constructUrl(String family, String device, String unitId, String point) {
    if (device == null) {
      if (unitId != null) {
        return family + "://null/" + unitId + "/" + (point != null ? point : "");
      }
      return family + "://" + (point != null ? point : "");
    }
    if (unitId != null) {
      return family + "://" + device + "/" + unitId + "/" + (point != null ? point : "");
    }
    return family + "://" + device + "/" + (point != null ? point : "");
  }

  /**
   * Validate a complete URL for the family.
   */
  default void validateUrl(String url) {
    String[] parts = url.split("/", 4);
    checkState(parts.length >= 3, "Expected at least 3 parts, had " + parts.length);
    String familyPrefix = familyKey() + ":";
    checkState(familyPrefix.equals(parts[0]), format("Given family %s does not match expected %s",
        familyPrefix, parts[0]));
    ifTrueThen(parts[1].length() > 0, () -> validateNetwork(parts[1]));
    validateAddrUrl(parts[2]);
    ifTrueThen(parts.length > 3, () -> validatePoint(parts[3]));
  }

  /**
   * Return the family name represented by this class.
   */
  String familyKey();

  /**
   * Validate a family network identifier.
   */
  default void validateNetwork(String network) {
    throw new IllegalArgumentException("Network designator not allowed for family " + familyKey());
  }

  /**
   * Validate a standalone family address.
   */
  void validateAddr(String scanAddr);

  /**
   * Validate a family address as part of a URL, which may have an associated port with it.
   */
  default void validateAddrUrl(String urlAddr) {
    validateAddr(validatePort(urlAddr));
  }

  /**
   * Validate and remove the port (if present), from a URL hostname designator.
   */
  default String validatePort(String urlAddr) {
    int lastBracket = urlAddr.lastIndexOf(']');
    int separatorIndex = urlAddr.lastIndexOf(PORT_SEPARATOR);
    if (separatorIndex > lastBracket) {
      checkState(lastBracket < 0 || separatorIndex == lastBracket + 1,
          format("%s ref port separator must immediately follow ']': %s", familyKey(), urlAddr));
      int port = Integer.parseInt(urlAddr.substring(separatorIndex + 1));
      checkState(port >= 0 && port <= MAX_PORT_VALUE,
          format("%s ref port %s exceeds maximum %d", familyKey(), port, MAX_PORT_VALUE));
      return urlAddr.substring(0, separatorIndex);
    }
    return urlAddr;
  }

  /**
   * Validate the given point ref for the address family.
   */
  default void validatePoint(String metadataRef) {
    throw new IllegalArgumentException("Point reference not allowed for family " + familyKey());
  }

  /**
   * Resolve the {@link FamilyProvider} for a point URL scheme (defaulting to {@code vendor} when
   * no {@code ://} scheme is present).
   */
  static FamilyProvider providerForUrl(String url) {
    String targetFamily = url.contains("://")
        ? url.substring(0, url.indexOf("://"))
        : ProtocolFamily.VENDOR;
    FamilyProvider provider = NAMED_FAMILIES.get(targetFamily);
    if (provider == null) {
      throw new IllegalArgumentException(format(
          "Unknown protocol family '%s' in URL '%s'", targetFamily, url));
    }
    return provider;
  }

  private static FamilyProvider requireProvider(String family, String networkKey) {
    FamilyProvider provider = NAMED_FAMILIES.get(family);
    if (provider == null) {
      throw new IllegalArgumentException(format(
          "Unknown family '%s' for network '%s'", family, networkKey));
    }
    return provider;
  }

  /**
   * Extract the host/network authority component (without port) from a full point URL, delegating
   * port stripping to the URL scheme's {@link FamilyProvider}.
   */
  static String extractUrlAddr(String url) {
    String[] parts = url.split("/", 4);
    checkState(parts.length >= 3, "Expected at least 3 parts, had " + parts.length);
    return providerForUrl(url).validatePort(parts[2]);
  }

  /**
   * Return true if URLs of this family participate in gateway {@code localnet.networks} matching.
   */
  default boolean usesGatewayNetworks() {
    return true;
  }

  /**
   * Return true if the given non-port address authority requires matching against a gateway's
   * localnet.networks map (named network key or FQDN rather than a numeric/IP literal).
   */
  default boolean requiresNetworkMatch(String addrWithoutPort) {
    if (addrWithoutPort == null || addrWithoutPort.isEmpty()) {
      return false;
    }
    if (Ipv4FamilyProvider.isValidIpv4(addrWithoutPort)
        || Ipv6FamilyProvider.isValidBracketedIpv6(addrWithoutPort)) {
      return false;
    }
    return !addrWithoutPort.chars().allMatch(Character::isDigit);
  }

  /**
   * Check whether a localnet.networks key matches the given address authority:
   * leading-dot keys (e.g. ".google.com") use strict suffix match; all other keys use exact match.
   */
  static boolean matchesNetworkKey(String networkKey, String addrWithoutPort) {
    return networkKey.startsWith(".")
        ? addrWithoutPort.endsWith(networkKey)
        : addrWithoutPort.equals(networkKey);
  }

  /**
   * Return the most specific (longest) matching {@code localnet.networks} key for the given
   * address authority, or {@code null} if no key matches.
   */
  static String findMatchingNetworkKey(String addrWithoutPort, Set<String> networkKeys) {
    return networkKeys.stream()
        .filter(key -> matchesNetworkKey(key, addrWithoutPort))
        .max(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()))
        .orElse(null);
  }

  /**
   * Return true if the given full point URL authority specifies an explicit :port suffix.
   */
  static boolean hasExplicitPort(String url) {
    String[] parts = url.split("/", 4);
    checkState(parts.length >= 3, "Expected at least 3 parts, had " + parts.length);
    return !extractUrlAddr(url).equals(parts[2]);
  }

  /**
   * Validate a gateway localnet.networks key and its entry model.
   */
  static void validateGatewayNetwork(String networkKey, FamilyLocalnetModel networkModel) {
    if (networkKey.startsWith(".")) {
      NAMED_FAMILIES.get(ProtocolFamily.FQDN).validateNetwork(networkKey);
      if (networkModel != null && networkModel.family != null) {
        FamilyProvider provider = requireProvider(networkModel.family, networkKey);
        if (!ProtocolFamily.FQDN.equals(networkModel.family)) {
          throw new IllegalArgumentException(format(
              "Domain suffix network '%s' must specify family '%s', got '%s'",
              networkKey, ProtocolFamily.FQDN, networkModel.family));
        }
        provider.validateNetworkModel(networkKey, networkModel);
      }
      return;
    }
    if (networkModel == null || networkModel.family == null) {
      throw new IllegalArgumentException(format(
          "Single-label network '%s' must specify a family", networkKey));
    }
    requireProvider(networkModel.family, networkKey)
        .validateNetworkModel(networkKey, networkModel);
  }

  /**
   * Return true if the given full point URL requires matching against a gateway's
   * {@code localnet.networks} map.
   */
  static boolean urlRequiresNetworkMatch(String url) {
    FamilyProvider provider = providerForUrl(url);
    return provider.usesGatewayNetworks()
        && provider.requiresNetworkMatch(extractUrlAddr(url));
  }

  /**
   * Validate that the given full URL's authority matches at least one entry in the gateway's
   * localnet.networks map when required.
   */
  static void validateUrlNetwork(String url, Map<String, FamilyLocalnetModel> gatewayNetworks) {
    FamilyProvider provider = providerForUrl(url);
    if (!provider.usesGatewayNetworks()) {
      return;
    }
    String addrWithoutPort = extractUrlAddr(url);
    if (!provider.requiresNetworkMatch(addrWithoutPort)) {
      return;
    }
    if (gatewayNetworks == null || gatewayNetworks.isEmpty()) {
      throw new IllegalArgumentException(format(
          "No localnet.networks defined on gateway to match address '%s'", addrWithoutPort));
    }
    String matchedKey = findMatchingNetworkKey(addrWithoutPort, gatewayNetworks.keySet());
    if (matchedKey == null) {
      throw new IllegalArgumentException(format(
          "Address '%s' does not match any network in gateway localnet.networks %s",
          addrWithoutPort, gatewayNetworks.keySet()));
    }
    FamilyLocalnetModel matchedModel = gatewayNetworks.get(matchedKey);
    validateGatewayNetwork(matchedKey, matchedModel);
    provider.validateMatchedNetworkUrl(matchedKey, matchedModel, url);
  }

  /**
   * Validate a full point URL against the matched gateway {@code localnet.networks} entry.
   */
  default void validateMatchedNetworkUrl(
      String networkKey, FamilyLocalnetModel networkModel, String url) {
  }

  /**
   * Validate a gateway localnet.networks entry model for this family.
   */
  default void validateNetworkModel(String networkKey, FamilyLocalnetModel networkModel) {
    validateModel(networkModel);
  }

  /**
   * Validate a family localnet model.
   */
  default void validateModel(FamilyLocalnetModel familyModel) {
    if (familyModel.adjunct != null && !familyModel.adjunct.isEmpty()) {
      throw new IllegalArgumentException(String.format(
          "Adjunct properties not allowed for family %s: %s",
          familyKey(), familyModel.adjunct.keySet()));
    }
  }
}
