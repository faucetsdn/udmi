package com.google.daq.mqtt.sequencer.sequences;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.daq.mqtt.TestCommon;
import com.google.daq.mqtt.sequencer.SequenceBase;
import com.google.udmi.util.SiteModel;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import udmi.lib.ProtocolFamily;
import udmi.schema.DiscoveryEvents;
import udmi.schema.DiscoveryModel;
import udmi.schema.Enumerations;
import udmi.schema.Enumerations.Depth;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.ExecutionConfiguration;
import udmi.schema.FamilyDiscovery;
import udmi.schema.FamilyDiscoveryModel;
import udmi.schema.FamilyLocalnetModel;
import udmi.schema.LocalnetModel;
import udmi.schema.Metadata;
import udmi.schema.Parent;

/**
 * Unit tests for {@link DiscoverySequences} self-enumeration and scan target filtering.
 */
public class DiscoverySequencesTest {

  private static final String PEER_DEVICE_ID = "GAT-123";

  @Rule
  public TemporaryFolder tempFolder = new TemporaryFolder();

  private ExecutionConfiguration savedExeConfig;
  private Metadata savedMetadata;
  private SiteModel savedSiteModel;

  /**
   * Configure sequencer execution config and capture original static metadata before each test.
   */
  @Before
  public void setUp() {
    savedExeConfig = SequenceBase.exeConfig;
    SequenceBase.exeConfig = TestCommon.testConfiguration();
    SequenceBase.exeConfig.device_id = TestCommon.DEVICE_ID;
    savedMetadata = SequenceAccessor.getMetadata();
    savedSiteModel = SequenceAccessor.getSiteModel();
    SequenceAccessor.setFacet(null, null);
  }

  /**
   * Restore static metadata after each test to prevent cross-test state leakage.
   */
  @After
  public void tearDown() {
    SequenceAccessor.setFacet(null, null);
    SequenceAccessor.setMetadata(savedMetadata);
    SequenceAccessor.setSiteModel(savedSiteModel);
    SequenceBase.exeConfig = savedExeConfig;
  }

  @Test
  public void checkSelfEnumerationHandlesNullLocalnetFamilies() {
    Metadata metadata = new Metadata();
    metadata.localnet = new LocalnetModel();
    metadata.localnet.parent = new Parent();
    metadata.localnet.parent.target = TestCommon.GATEWAY_ID;
    metadata.localnet.parent.family = "hardwired";
    SequenceAccessor.setMetadata(metadata);

    Enumerations depths = new Enumerations();
    depths.families = Depth.ENTRIES;

    DiscoveryEvents emptyEvent = new DiscoveryEvents();
    DiscoverySequences sequences = new DiscoverySequences();
    sequences.checkSelfEnumeration(emptyEvent, depths);

    DiscoveryEvents nonEmptyEvent = new DiscoveryEvents();
    nonEmptyEvent.families = new HashMap<>(Map.of("bacnet", new FamilyDiscovery()));
    IllegalStateException mismatch = assertThrows(IllegalStateException.class,
        () -> sequences.checkSelfEnumeration(nonEmptyEvent, depths));
    assertTrue(mismatch.getMessage().contains("family enumeration size matches"));
  }

  @Test
  public void expectedTargetsExcludeDutForNetworkProtocolsAndKeepSelfEnumeration()
      throws IOException {
    SiteModel testSiteModel = createTestSiteModel();
    Metadata dutMetadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("27312", "9288"),
            ProtocolFamily.IPV_4, familyModel("10.0.0.1", "10.0.0.0/24"),
            ProtocolFamily.ETHER, familyModel("00:11:22:33:44:55", "10"),
            ProtocolFamily.MODBUS, familyModel("1", "1"),
            ProtocolFamily.IOT, familyModel(TestCommon.DEVICE_ID, "reg-1"),
            ProtocolFamily.VENDOR, familyModel("28179023", "1")),
        List.of(ProtocolFamily.BACNET, ProtocolFamily.IPV_4, ProtocolFamily.ETHER,
            ProtocolFamily.MODBUS, ProtocolFamily.IOT, ProtocolFamily.VENDOR));
    Metadata peerMetadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("217321", "9289"),
            ProtocolFamily.IPV_4, familyModel("10.0.1.2", "10.0.1.0/24"),
            ProtocolFamily.ETHER, familyModel("00:11:22:33:44:66", "20"),
            ProtocolFamily.MODBUS, familyModel("2", "2"),
            ProtocolFamily.IOT, familyModel(PEER_DEVICE_ID, "reg-2"),
            ProtocolFamily.VENDOR, familyModel("20231", "3")),
        List.of());
    testSiteModel.createNewDevice(TestCommon.DEVICE_ID, dutMetadata);
    testSiteModel.createNewDevice(PEER_DEVICE_ID, peerMetadata);
    SequenceAccessor.setSiteModel(testSiteModel);
    SequenceAccessor.setMetadata(dutMetadata);

    DiscoverySequences sequences = new DiscoverySequences();
    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.BACNET);
    assertEquals(Set.of("217321"), sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("9289"), sequences.expectedTargetNetworks(null));
    assertEquals(PEER_DEVICE_ID, sequences.targetMetadata("217321").getKey());
    assertThrows(IllegalStateException.class, () -> sequences.targetMetadata("27312"));

    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.IPV_4);
    assertEquals(Set.of("10.0.1.2"), sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("10.0.1.0/24"), sequences.expectedTargetNetworks(null));

    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.ETHER);
    assertEquals(Set.of("00:11:22:33:44:66"), sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("20"), sequences.expectedTargetNetworks(null));

    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.MODBUS);
    assertEquals(Set.of("2"), sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("2"), sequences.expectedTargetNetworks(null));

    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.IOT);
    assertEquals(Set.of(TestCommon.DEVICE_ID, PEER_DEVICE_ID),
        sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("reg-1", "reg-2"), sequences.expectedTargetNetworks(null));

    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.VENDOR);
    assertEquals(Set.of("20231", "28179023"), sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("1", "3"), sequences.expectedTargetNetworks(null));

    Enumerations depths = new Enumerations();
    depths.families = Depth.ENTRIES;
    DiscoveryEvents enumEvent = new DiscoveryEvents();
    enumEvent.families = new HashMap<>();
    dutMetadata.localnet.families.keySet()
        .forEach(fam -> enumEvent.families.put(fam, new FamilyDiscovery()));
    sequences.checkSelfEnumeration(enumEvent, depths);

    enumEvent.families.remove(ProtocolFamily.BACNET);
    IllegalStateException enumMismatch = assertThrows(IllegalStateException.class,
        () -> sequences.checkSelfEnumeration(enumEvent, depths));
    assertTrue(enumMismatch.getMessage().contains("family enumeration size matches"));
  }

  @Test
  public void expectedTargetsEmptyWhenGatewayHasNoBacnetPeers() throws IOException {
    SiteModel testSiteModel = createTestSiteModel();
    Metadata dutMetadata = createDeviceMetadata(
        Map.of(ProtocolFamily.BACNET, familyModel("27312", "9288")),
        List.of(ProtocolFamily.BACNET));
    testSiteModel.createNewDevice(TestCommon.DEVICE_ID, dutMetadata);
    SequenceAccessor.setSiteModel(testSiteModel);
    SequenceAccessor.setMetadata(dutMetadata);

    DiscoverySequences sequences = new DiscoverySequences();
    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.BACNET);
    assertTrue(sequences.expectedTargetDevices(null, null).isEmpty());
    assertTrue(sequences.expectedTargetNetworks(null).isEmpty());
  }

  private SiteModel createTestSiteModel() throws IOException {
    File siteDir = tempFolder.newFolder();
    Files.writeString(
        new File(siteDir, "cloud_iot_config.json").toPath(),
        "{\"registry_id\": \"ZZ-TRI-FECTA\"}",
        StandardCharsets.UTF_8);
    new File(siteDir, "devices").mkdirs();
    SiteModel model = new SiteModel(siteDir.getAbsolutePath());
    model.initialize();
    return model;
  }

  private static Metadata createDeviceMetadata(
      Map<String, FamilyLocalnetModel> localnetFamilies, List<String> discoveryFamilies) {
    Metadata metadata = new Metadata();
    metadata.localnet = new LocalnetModel();
    metadata.localnet.families = new HashMap<>(localnetFamilies);
    metadata.discovery = new DiscoveryModel();
    metadata.discovery.families = new HashMap<>();
    discoveryFamilies.forEach(
        family -> metadata.discovery.families.put(family, new FamilyDiscoveryModel()));
    return metadata;
  }

  private static FamilyLocalnetModel familyModel(String addr, String network) {
    FamilyLocalnetModel model = new FamilyLocalnetModel();
    model.addr = addr;
    model.network = network;
    return model;
  }

  private abstract static class SequenceAccessor extends SequenceBase {
    static Metadata getMetadata() {
      return deviceMetadata;
    }

    static void setMetadata(Metadata metadata) {
      deviceMetadata = metadata;
    }

    static SiteModel getSiteModel() {
      return siteModel;
    }

    static void setSiteModel(SiteModel model) {
      siteModel = model;
    }

    static void setFacet(SubFolder facetKey, String value) {
      setActiveFacet(facetKey, value);
    }
  }
}
