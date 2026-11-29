/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.bos.udmi.bridgehead.proxy;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stateless parser and bidirectional topic translator between Cloud IoT Core legacy MQTT layouts
 * ({@code /devices/<D>/...}) and Bridgehead's modern Mosquitto layout ({@code /r/<R>/d/<D>/...}).
 */
public final class TopicRewriter {

  static final int MAX_CLIENT_ID_LENGTH = 256;
  private static final int MAX_DEVICE_ID_LENGTH = 128;

  private static final Pattern CLIENT_ID_PATTERN = Pattern.compile(
      "^projects/([a-zA-Z0-9._:-]+)/locations/([a-zA-Z0-9_-]+)"
          + "/registries/([a-zA-Z0-9_-]+)/devices/([a-zA-Z0-9_-]+)$");

  private static final Pattern VALID_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]+$");

  private static final Pattern LEGACY_TOPIC_PATTERN =
      Pattern.compile("^/devices/([a-zA-Z0-9_-]+)(/.*)?$");

  private static final Pattern GATEWAY_CONTROL_PATTERN =
      Pattern.compile("^/devices/([a-zA-Z0-9_-]+)/(attach|detach)$");

  private static final Pattern MODERN_TOPIC_PATTERN =
      Pattern.compile("^/r/[^/]+/d/([a-zA-Z0-9_-]+)(/.*)?$");

  private TopicRewriter() {}

  /**
   * Parsed components of a Cloud IoT Core MQTT client identifier.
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
    String deviceId = matcher.group(4);
    if (deviceId.length() > MAX_DEVICE_ID_LENGTH) {
      throw new IllegalArgumentException("Device ID exceeds max length");
    }
    return new ClientIdentity(
        clientId, matcher.group(1), matcher.group(2), matcher.group(3), deviceId);
  }

  /**
   * Returns true if {@code id} is a safe non-empty UDMI registry or device identifier.
   */
  public static boolean isValidId(String id) {
    return id != null
        && !id.isEmpty()
        && id.length() <= MAX_DEVICE_ID_LENGTH
        && VALID_ID_PATTERN.matcher(id).matches();
  }

  /**
   * Builds the internal Mosquitto client identifier ({@code /r/<REG>/d/<DEV>}).
   */
  public static String modernClientId(String registryId, String deviceId) {
    return "/r/" + registryId + "/d/" + deviceId;
  }

  /**
   * Returns true if {@code clientTopic} is a gateway {@code /devices/<D>/attach} or
   * {@code /devices/<D>/detach} control publish that must be acknowledged locally by the proxy.
   */
  public static boolean isGatewayControlTopic(String clientTopic) {
    return clientTopic != null && GATEWAY_CONTROL_PATTERN.matcher(clientTopic).matches();
  }

  /**
   * Translates a client-side topic ({@code /devices/<D>/...}) to the broker layout
   * ({@code /r/<REG>/d/<D>/...}). Unrecognized topics are returned unchanged.
   */
  public static String rewriteClientToBroker(String clientTopic, String registryId) {
    if (clientTopic == null) {
      return null;
    }
    Matcher matcher = LEGACY_TOPIC_PATTERN.matcher(clientTopic);
    if (!matcher.matches()) {
      return clientTopic;
    }
    String deviceId = matcher.group(1);
    String suffix = matcher.group(2) != null ? matcher.group(2) : "";
    return "/r/" + registryId + "/d/" + deviceId + suffix;
  }

  /**
   * Translates a broker-side topic ({@code /r/<REG>/d/<D>/...}) back to the legacy device layout
   * ({@code /devices/<D>/...}). Unrecognized topics are returned unchanged.
   */
  public static String rewriteBrokerToClient(String brokerTopic) {
    if (brokerTopic == null) {
      return null;
    }
    Matcher matcher = MODERN_TOPIC_PATTERN.matcher(brokerTopic);
    if (!matcher.matches()) {
      return brokerTopic;
    }
    String deviceId = matcher.group(1);
    String suffix = matcher.group(2) != null ? matcher.group(2) : "";
    return "/devices/" + deviceId + suffix;
  }
}
