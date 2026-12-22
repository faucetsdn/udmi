package com.google.daq.mqtt.util.providers;

import static java.lang.String.format;

import com.google.common.collect.ImmutableSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared validation for serial-bus {@code localnet} adjunct parameters.
 */
final class SerialAdjunct {

  static final Set<String> SERIAL_KEYS =
      ImmutableSet.of("device", "baud", "parity", "data_bits", "stop_bits");
  private static final Set<String> ALLOWED_PARITIES =
      ImmutableSet.of("none", "odd", "even", "mark", "space");
  private static final Set<String> ALLOWED_DATA_BITS = ImmutableSet.of("5", "6", "7", "8");
  private static final Set<String> ALLOWED_STOP_BITS = ImmutableSet.of("1", "1.5", "2");
  private static final Pattern POSITIVE_INT = Pattern.compile("^[1-9][0-9]*$");

  private SerialAdjunct() {
  }

  static void validateValue(String family, String key, String value) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(
          format("invalid %s adjunct value for '%s': must be non-empty", family, key));
    }
    switch (key) {
      case "device":
        break;
      case "baud":
        if (!POSITIVE_INT.matcher(value).matches()) {
          throw new IllegalArgumentException(format(
              "invalid %s adjunct baud '%s'; must be a positive integer string", family, value));
        }
        break;
      case "parity":
        if (!ALLOWED_PARITIES.contains(value)) {
          throw new IllegalArgumentException(format(
              "invalid %s adjunct parity '%s'; allowed values are %s",
              family, value, ALLOWED_PARITIES));
        }
        break;
      case "data_bits":
        if (!ALLOWED_DATA_BITS.contains(value)) {
          throw new IllegalArgumentException(format(
              "invalid %s adjunct data_bits '%s'; allowed values are %s",
              family, value, ALLOWED_DATA_BITS));
        }
        break;
      case "stop_bits":
        if (!ALLOWED_STOP_BITS.contains(value)) {
          throw new IllegalArgumentException(format(
              "invalid %s adjunct stop_bits '%s'; allowed values are %s",
              family, value, ALLOWED_STOP_BITS));
        }
        break;
      default:
        throw new IllegalArgumentException(
            format("unhandled %s adjunct key '%s'", family, key));
    }
  }

  static void requireAllKeys(
      String family, String protocol, String networkKey, Map<String, String> adjunct) {
    List<String> missing = SERIAL_KEYS.stream()
        .filter(key -> !adjunct.containsKey(key))
        .toList();
    if (!missing.isEmpty()) {
      throw new IllegalArgumentException(format(
          "%s %s network '%s' is missing required adjunct key(s): %s",
          family, protocol, networkKey, missing));
    }
  }

  static void rejectKeys(
      String family, String protocol, Map<String, String> adjunct, Set<String> disallowedKeys) {
    List<String> disallowed = disallowedKeys.stream()
        .filter(adjunct::containsKey)
        .toList();
    if (!disallowed.isEmpty()) {
      throw new IllegalArgumentException(format(
          "%s %s adjunct cannot specify serial key(s): %s", family, protocol, disallowed));
    }
  }
}
