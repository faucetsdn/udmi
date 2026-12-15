package com.google.daq.mqtt.validator;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import org.junit.Test;
import udmi.lib.ProtocolFamily;
import udmi.schema.DiscoveryEvents;
import udmi.schema.Metadata;
import udmi.schema.PointPointsetModel;
import udmi.schema.RefDiscovery;

/**
 * Unit tests for {@link DiscoveryValidator}.
 */
public class DiscoveryValidatorTest {

  private final DiscoveryValidator validator =
      new DiscoveryValidator((error, category, detail) -> {}, new Metadata());

  @Test
  public void iotEventWithAddrPointsAndNullRefsPasses() {
    DiscoveryEvents event = new DiscoveryEvents();
    event.family = ProtocolFamily.IOT;
    event.addr = "SNS-4";
    event.points = Map.of("temperature", new PointPointsetModel());
    event.refs = null;

    validator.validateMessage(event);
  }

  @Test
  public void iotEventWithRefsThrows() {
    DiscoveryEvents event = new DiscoveryEvents();
    event.family = ProtocolFamily.IOT;
    event.addr = "SNS-4";
    event.refs = Map.of("AI/1", new RefDiscovery());

    IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
        () -> validator.validateMessage(event));
    assertTrue("Expected iot point ref rejection, got: " + error.getMessage(),
        error.getMessage().contains("Point reference not allowed for family iot"));
  }

  @Test
  public void iotEventWithNetworkThrows() {
    DiscoveryEvents event = new DiscoveryEvents();
    event.family = ProtocolFamily.IOT;
    event.addr = "SNS-4";
    event.network = "1";

    IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
        () -> validator.validateMessage(event));
    assertTrue("Expected iot network rejection, got: " + error.getMessage(),
        error.getMessage().contains("Network designator not allowed for family iot"));
  }

  @Test
  public void markerEventPassesForBacnetAndIot() {
    DiscoveryEvents bacnetMarker = new DiscoveryEvents();
    bacnetMarker.family = ProtocolFamily.BACNET;
    bacnetMarker.event_no = 0;
    bacnetMarker.addr = null;
    bacnetMarker.refs = null;
    validator.validateMessage(bacnetMarker);

    DiscoveryEvents iotMarker = new DiscoveryEvents();
    iotMarker.family = ProtocolFamily.IOT;
    iotMarker.event_no = -1;
    iotMarker.addr = null;
    iotMarker.refs = null;
    validator.validateMessage(iotMarker);
  }

  @Test
  public void bacnetValidRefsPasses() {
    DiscoveryEvents event = new DiscoveryEvents();
    event.family = ProtocolFamily.BACNET;
    event.addr = "27312";
    event.network = "1";
    event.refs = Map.of("AI/1", new RefDiscovery());

    validator.validateMessage(event);
  }

  @Test
  public void bacnetInvalidRefsFails() {
    DiscoveryEvents event = new DiscoveryEvents();
    event.family = ProtocolFamily.BACNET;
    event.addr = "27312";
    event.refs = Map.of("not-a-bacnet-ref", new RefDiscovery());

    assertThrows(RuntimeException.class, () -> validator.validateMessage(event));
  }

  @Test
  public void bacnetInvalidAddrAndNetworkFail() {
    DiscoveryEvents badAddr = new DiscoveryEvents();
    badAddr.family = ProtocolFamily.BACNET;
    badAddr.addr = "not-numeric";
    assertThrows(IllegalStateException.class, () -> validator.validateMessage(badAddr));

    DiscoveryEvents badNetwork = new DiscoveryEvents();
    badNetwork.family = ProtocolFamily.BACNET;
    badNetwork.addr = "27312";
    badNetwork.network = "not-numeric";
    assertThrows(IllegalStateException.class, () -> validator.validateMessage(badNetwork));
  }

  @Test
  public void addrWithOptionalPortPassesThroughValidateAddrUrl() {
    DiscoveryEvents ipv4Event = new DiscoveryEvents();
    ipv4Event.family = ProtocolFamily.IPV_4;
    ipv4Event.addr = "10.0.0.1:47808";
    validator.validateMessage(ipv4Event);

    DiscoveryEvents ipv6Event = new DiscoveryEvents();
    ipv6Event.family = ProtocolFamily.IPV_6;
    ipv6Event.addr = "[::1]:47808";
    validator.validateMessage(ipv6Event);

    DiscoveryEvents fqdnEvent = new DiscoveryEvents();
    fqdnEvent.family = ProtocolFamily.FQDN;
    fqdnEvent.addr = "sensor.example.com:47808";
    validator.validateMessage(fqdnEvent);

    DiscoveryEvents badPortEvent = new DiscoveryEvents();
    badPortEvent.family = ProtocolFamily.IPV_4;
    badPortEvent.addr = "10.0.0.1:99999";
    assertThrows(IllegalStateException.class, () -> validator.validateMessage(badPortEvent));
  }
}
