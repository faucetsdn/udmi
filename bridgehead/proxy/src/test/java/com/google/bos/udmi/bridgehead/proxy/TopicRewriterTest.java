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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.bridgehead.proxy.TopicRewriter.ClientIdentity;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link TopicRewriter}.
 */
class TopicRewriterTest {

  @Test
  void parseClientIdStandard() {
    String raw = "projects/bos-platform-dev/locations/us-central1"
        + "/registries/ZZ-TRI-FECTA/devices/DDC-10";
    ClientIdentity id = TopicRewriter.parseClientId(raw);
    assertEquals(raw, id.rawClientId());
    assertEquals("bos-platform-dev", id.projectId());
    assertEquals("us-central1", id.location());
    assertEquals("ZZ-TRI-FECTA", id.registryId());
    assertEquals("DDC-10", id.deviceId());
  }

  @Test
  void parseClientIdDomainScopedProject() {
    String raw = "projects/google.com:phred-autopush/locations/us-central1"
        + "/registries/UK-LON-GLAB/devices/AHU_1";
    ClientIdentity id = TopicRewriter.parseClientId(raw);
    assertEquals("google.com:phred-autopush", id.projectId());
    assertEquals("UK-LON-GLAB", id.registryId());
    assertEquals("AHU_1", id.deviceId());
  }

  @Test
  void parseClientIdRejectsMalformedAndTraversal() {
    assertThrows(IllegalArgumentException.class, () -> TopicRewriter.parseClientId(null));
    assertThrows(IllegalArgumentException.class, () -> TopicRewriter.parseClientId(""));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId("/r/ZZ-TRI-FECTA/d/AHU-1"));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/r/devices/../escape"));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/r/devices/dev/extra"));
  }

  @Test
  void rewriteClientToBrokerAndBack() {
    assertEquals(
        "/r/ZZ-TRI-FECTA/d/DDC-10/events/pointset",
        TopicRewriter.rewriteClientToBroker("/devices/DDC-10/events/pointset", "ZZ-TRI-FECTA"));
    assertEquals(
        "/r/ZZ-TRI-FECTA/d/DDC-10/state",
        TopicRewriter.rewriteClientToBroker("/devices/DDC-10/state", "ZZ-TRI-FECTA"));
    assertEquals(
        "/r/ZZ-TRI-FECTA/d/DDC-10/config",
        TopicRewriter.rewriteClientToBroker("/devices/DDC-10/config", "ZZ-TRI-FECTA"));
    assertEquals(
        "/r/ZZ-TRI-FECTA/d/DDC-10/commands/#",
        TopicRewriter.rewriteClientToBroker("/devices/DDC-10/commands/#", "ZZ-TRI-FECTA"));
    assertEquals(
        "/r/ZZ-TRI-FECTA/d/DDC-10",
        TopicRewriter.rewriteClientToBroker("/devices/DDC-10", "ZZ-TRI-FECTA"));

    assertEquals(
        "/devices/DDC-10/config",
        TopicRewriter.rewriteBrokerToClient("/r/ZZ-TRI-FECTA/d/DDC-10/config"));
    assertEquals(
        "/devices/DDC-10/commands/foo",
        TopicRewriter.rewriteBrokerToClient("/r/ANY-REG/d/DDC-10/commands/foo"));
    assertEquals(
        "/devices/DDC-10",
        TopicRewriter.rewriteBrokerToClient("/r/ZZ-TRI-FECTA/d/DDC-10"));
    assertEquals(
        "unrecognized/topic",
        TopicRewriter.rewriteBrokerToClient("unrecognized/topic"));
  }

  @Test
  void detectGatewayControlTopics() {
    assertTrue(TopicRewriter.isGatewayControlTopic("/devices/SNS-4/attach"));
    assertTrue(TopicRewriter.isGatewayControlTopic("/devices/SNS-4/detach"));
    assertFalse(TopicRewriter.isGatewayControlTopic("/devices/SNS-4/events/attach"));
    assertFalse(TopicRewriter.isGatewayControlTopic("/devices/SNS-4/state"));
    assertFalse(TopicRewriter.isGatewayControlTopic(null));
  }
}
