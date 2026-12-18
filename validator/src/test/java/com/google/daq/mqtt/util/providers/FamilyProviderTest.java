package com.google.daq.mqtt.util.providers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import udmi.lib.ProtocolFamily;

/**
 * Unit tests for shared {@link FamilyProvider} URL construction and validation helpers.
 */
public class FamilyProviderTest {

  @Test
  public void constructUrlOmitsTrailingSlashWhenPointIsNull() {
    assertEquals("iot://SNS-4", FamilyProvider.constructUrl("iot", "SNS-4", null));
    assertEquals("iot://SNS-4", FamilyProvider.constructUrl("iot", "SNS-4", null, null));
    assertEquals("bacnet://27312", FamilyProvider.constructUrl("bacnet", "27312", null));
    assertEquals("ipv4://10.0.0.1", FamilyProvider.constructUrl("ipv4", "10.0.0.1", null));
    assertEquals("ipv6://[::1]", FamilyProvider.constructUrl("ipv6", "[::1]", null));
    assertEquals("ether://00:1a:2b:3c:4d:5e",
        FamilyProvider.constructUrl("ether", "00:1a:2b:3c:4d:5e", null));
    assertEquals("fqdn://example.com", FamilyProvider.constructUrl("fqdn", "example.com", null));
    assertEquals("modbus://modbus_rtu_1/2",
        FamilyProvider.constructUrl("modbus", "modbus_rtu_1", "2", null));
  }

  @Test
  public void constructUrlPreservesNonNullAndExplicitEmptyPoints() {
    assertEquals("iot://TEST-05053/281",
        FamilyProvider.constructUrl("iot", "TEST-05053", "281"));
    assertEquals("iot://SNS-4/", FamilyProvider.constructUrl("iot", "SNS-4", ""));
    assertEquals("bacnet://27312/AI/1", FamilyProvider.constructUrl("bacnet", "27312", "AI/1"));
    assertEquals("modbus://modbus_rtu_1/2/3/40001",
        FamilyProvider.constructUrl("modbus", "modbus_rtu_1", "2", "3/40001"));
    assertEquals("modbus://modbus_rtu_1/2/",
        FamilyProvider.constructUrl("modbus", "modbus_rtu_1", "2", ""));
    assertEquals("modbus://null/1/40001",
        FamilyProvider.constructUrl("modbus", null, null, "1/40001"));
    assertEquals("vendor://null/BO:1.present_value",
        FamilyProvider.constructUrl("vendor", null, null, "BO:1.present_value"));
  }

  @Test
  public void validateUrlIotAcceptsPointlessAndRejectsPointOrTrailingSlash() {
    FamilyProvider iot = FamilyProvider.NAMED_FAMILIES.get(ProtocolFamily.IOT);

    iot.validateUrl("iot://SNS-4");
    iot.validateUrl(FamilyProvider.constructUrl(ProtocolFamily.IOT, "SNS-4", null));

    IllegalArgumentException trailingSlash = assertThrows(IllegalArgumentException.class,
        () -> iot.validateUrl("iot://SNS-4/"));
    assertTrue(trailingSlash.getMessage().contains("Point reference not allowed for family iot"));

    IllegalArgumentException emptyPoint = assertThrows(IllegalArgumentException.class,
        () -> iot.validateUrl(FamilyProvider.constructUrl(ProtocolFamily.IOT, "SNS-4", "")));
    assertTrue(emptyPoint.getMessage().contains("Point reference not allowed for family iot"));

    IllegalArgumentException explicitPoint = assertThrows(IllegalArgumentException.class,
        () -> iot.validateUrl("iot://TEST-05053/281"));
    assertTrue(explicitPoint.getMessage().contains("Point reference not allowed for family iot"));

    IllegalArgumentException withNetwork = assertThrows(IllegalArgumentException.class,
        () -> iot.validateUrl("iot:/1/SNS-4"));
    assertTrue(withNetwork.getMessage().contains("Network designator not allowed for family iot"));
  }

  @Test
  public void validateUrlHandlesPointlessTrailingSlashAndValidPointAcrossFamilies() {
    String[][] nonRefFamilies = {
        {ProtocolFamily.IPV_4, "10.0.0.1"},
        {ProtocolFamily.IPV_6, "[::1]"},
        {ProtocolFamily.ETHER, "00:1a:2b:3c:4d:5e"},
        {ProtocolFamily.FQDN, "example.com"}
    };
    for (String[] entry : nonRefFamilies) {
      String family = entry[0];
      String addr = entry[1];
      FamilyProvider provider = FamilyProvider.NAMED_FAMILIES.get(family);
      String pointless = FamilyProvider.constructUrl(family, addr, null);
      provider.validateUrl(pointless);
      IllegalArgumentException trailing = assertThrows(IllegalArgumentException.class,
          () -> provider.validateUrl(pointless + "/"));
      assertTrue(trailing.getMessage().contains("Point reference not allowed for family "
          + family));
    }

    FamilyProvider bacnet = FamilyProvider.NAMED_FAMILIES.get(ProtocolFamily.BACNET);
    bacnet.validateUrl("bacnet://27312");
    bacnet.validateUrl("bacnet://27312/AI/1#present_value");
    assertThrows(RuntimeException.class, () -> bacnet.validateUrl("bacnet://27312/"));

    FamilyProvider modbus = FamilyProvider.NAMED_FAMILIES.get(ProtocolFamily.MODBUS);
    modbus.validateUrl("modbus://modbus_rtu_1");
    modbus.validateUrl("modbus://modbus_rtu_1/2/3/40001");
    assertThrows(RuntimeException.class, () -> modbus.validateUrl("modbus://modbus_rtu_1/"));

    FamilyProvider vendor = FamilyProvider.NAMED_FAMILIES.get(ProtocolFamily.VENDOR);
    vendor.validateUrl("vendor://SNS-4");
    vendor.validateUrl("vendor://SNS-4/");
    vendor.validateUrl("vendor://SNS-4/anything");
  }
}
