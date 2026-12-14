package com.google.bos.udmi.service.proxy;

import com.google.udmi.util.Common;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stateless parser and fail-closed bidirectional topic translator between legacy UDMI MQTT layouts
 * ({@code /devices/<D>/<subpath>}) and Mosquitto's UDMI layout ({@code /r/<R>/d/<D>/<subpath>}).
 */
public final class TopicRewriter {

  static final int MAX_CLIENT_ID_LENGTH = 256;
  private static final int MAX_ID_LENGTH = 128;

  // Aligned with Common.DEVICE_ID_ALLOWABLE (^[-._a-zA-Z0-9]+$) and schema/envelope.json
  // deviceRegistryId while excluding MQTT topic wildcards ('+', '#') and path separators.
  private static final String REGISTRY_ID_CHARS = "[-._~%a-zA-Z0-9]+";
  private static final String DEVICE_ID_CHARS = "[-._a-zA-Z0-9]+";

  private static final Pattern CLIENT_ID_PATTERN = Pattern.compile(
      "^projects/([a-zA-Z0-9._:-]+)/locations/([a-zA-Z0-9_-]+)"
          + "/registries/(" + REGISTRY_ID_CHARS + ")/devices/(" + DEVICE_ID_CHARS + ")$");

  private static final Pattern VALID_REGISTRY_ID_PATTERN =
      Pattern.compile("^" + REGISTRY_ID_CHARS + "$");

  private static final Pattern LEGACY_TOPIC_PATTERN =
      Pattern.compile("^/devices/(" + DEVICE_ID_CHARS + ")(/.+)$");

  private static final Pattern MODERN_TOPIC_PATTERN =
      Pattern.compile("^/r/(" + REGISTRY_ID_CHARS + ")/d/(" + DEVICE_ID_CHARS + ")(/.+)$");

  private TopicRewriter() {}

  /**
   * Parsed components of a legacy UDMI MQTT client identifier.
   */
  public record ClientIdentity(
      String rawClientId,
      String projectId,
      String location,
      String registryId,
      String deviceId) {}

  /**
   * Parses {@code projects/<P>/locations/<L>/registries/<R>/devices/<D>} into a
   * {@link ClientIdentity}.
   *
   * @throws IllegalArgumentException if the client ID does not match the required format
   */
  public static ClientIdentity parseClientId(String clientId) {
    if (clientId == null || clientId.isEmpty() || clientId.length() > MAX_CLIENT_ID_LENGTH) {
      throw new IllegalArgumentException("Client ID is empty or exceeds max length");
    }
    Matcher matcher = CLIENT_ID_PATTERN.matcher(clientId);
    if (!matcher.matches()) {
      throw new IllegalArgumentException(
          "Client ID does not match projects/<P>/locations/<L>/registries/<R>/devices/<D>");
    }
    String registryId = matcher.group(3);
    String deviceId = matcher.group(4);
    if (!isValidRegistryId(registryId) || !isValidDeviceId(deviceId)) {
      throw new IllegalArgumentException("Invalid registry or device ID");
    }
    return new ClientIdentity(
        clientId, matcher.group(1), matcher.group(2), registryId, deviceId);
  }

  /**
   * Returns true if {@code registryId} is a safe non-empty UDMI registry identifier (including
   * optional {@code namespace~} prefix and dotted names, excluding path traversal and MQTT
   * wildcards).
   */
  public static boolean isValidRegistryId(String registryId) {
    return registryId != null
        && !registryId.isEmpty()
        && registryId.length() <= MAX_ID_LENGTH
        && !".".equals(registryId)
        && !"..".equals(registryId)
        && VALID_REGISTRY_ID_PATTERN.matcher(registryId).matches();
  }

  /**
   * Returns true if {@code deviceId} is a safe non-empty UDMI device identifier matching
   * {@link Common#DEVICE_ID_ALLOWABLE} (excluding {@code .} and {@code ..} segments).
   */
  public static boolean isValidDeviceId(String deviceId) {
    return deviceId != null
        && !deviceId.isEmpty()
        && deviceId.length() <= MAX_ID_LENGTH
        && !".".equals(deviceId)
        && !"..".equals(deviceId)
        && Common.DEVICE_ID_ALLOWABLE.matcher(deviceId).matches();
  }

  /**
   * Builds the internal Mosquitto client identifier ({@code /r/<REG>/d/<DEV>}).
   */
  public static String modernClientId(String registryId, String deviceId) {
    return "/r/" + registryId + "/d/" + deviceId;
  }

  /**
   * Extracts the target device identifier from a valid legacy client topic
   * ({@code /devices/<D>/<subpath>}), or returns {@link Optional#empty()} if disallowed.
   */
  public static Optional<String> extractClientTopicDeviceId(String clientTopic) {
    if (clientTopic == null) {
      return Optional.empty();
    }
    Matcher matcher = LEGACY_TOPIC_PATTERN.matcher(clientTopic);
    if (!matcher.matches() || !isValidDeviceId(matcher.group(1))
        || !isSafeSuffix(matcher.group(2))) {
      return Optional.empty();
    }
    return Optional.of(matcher.group(1));
  }

  /**
   * Fail-closed translation from client-side topic ({@code /devices/<D>/<subpath>}) to broker
   * layout ({@code /r/<REG>/d/<D>/<subpath>}).
   *
   * <p>Returns {@link Optional#empty()} for any topic that does not strictly match the legacy
   * device namespace (for example {@code $CONTROL/...}, {@code /r/...}, {@code /uufi/...}, or
   * wildcards in the device segment).
   */
  public static Optional<String> rewriteClientToBroker(String clientTopic, String registryId) {
    if (clientTopic == null || !isValidRegistryId(registryId)) {
      return Optional.empty();
    }
    Matcher matcher = LEGACY_TOPIC_PATTERN.matcher(clientTopic);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    String deviceId = matcher.group(1);
    String suffix = matcher.group(2);
    if (!isValidDeviceId(deviceId) || !isSafeSuffix(suffix)) {
      return Optional.empty();
    }
    return Optional.of("/r/" + registryId + "/d/" + deviceId + suffix);
  }

  /**
   * Fail-closed translation from broker-side topic ({@code /r/<REG>/d/<D>/<subpath>}) back to
   * legacy device layout ({@code /devices/<D>/<subpath>}), enforcing registry isolation.
   */
  public static Optional<String> rewriteBrokerToClient(
      String brokerTopic, String expectedRegistryId) {
    if (brokerTopic == null || !isValidRegistryId(expectedRegistryId)) {
      return Optional.empty();
    }
    Matcher matcher = MODERN_TOPIC_PATTERN.matcher(brokerTopic);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    String matchedRegistry = matcher.group(1);
    if (!expectedRegistryId.equals(matchedRegistry)) {
      return Optional.empty();
    }
    String deviceId = matcher.group(2);
    String suffix = matcher.group(3);
    if (!isValidDeviceId(deviceId) || !isSafeSuffix(suffix)) {
      return Optional.empty();
    }
    return Optional.of("/devices/" + deviceId + suffix);
  }

  private static boolean isSafeSuffix(String suffix) {
    if (suffix == null || suffix.length() < 2 || suffix.contains("//")) {
      return false;
    }
    for (int i = 0; i < suffix.length(); i++) {
      char ch = suffix.charAt(i);
      if (ch < 0x20 || ch == 0x7F) {
        return false;
      }
    }
    String[] segments = suffix.substring(1).split("/", -1);
    for (String segment : segments) {
      if (segment.isEmpty() || "..".equals(segment) || ".".equals(segment)) {
        return false;
      }
    }
    return true;
  }
}
