package com.google.daq.mqtt.sequencer.sequences;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.daq.mqtt.TestCommon;
import com.google.daq.mqtt.sequencer.SequenceBase;
import com.google.daq.mqtt.sequencer.SequenceTestAccess;
import com.google.udmi.util.SiteModel;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Date;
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
import udmi.schema.PointPointsetModel;
import udmi.schema.PointsetModel;
import udmi.schema.RefDiscovery;
import udmi.schema.SystemDiscoveryData;

/**
 * Unit tests for {@link DiscoverySequences} self-enumeration and scan target filtering.
 */
public class DiscoverySequencesTest {

  private static final String PEER_DEVICE_ID = "GAT-123";
  private static final String SECOND_PEER_ID = "AHU-22";
  private static final String NAMED_SCAN = "sequencer_scan";
  private static final int BACNET_IPV4_PORT = 47808;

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
  public void expectedTargetsExcludeDutUniformlyAndKeepSelfEnumeration()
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
    assertEquals(TestCommon.DEVICE_ID, sequences.targetMetadata("27312").getKey());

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
    assertEquals(Set.of(PEER_DEVICE_ID), sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("reg-2"), sequences.expectedTargetNetworks(null));

    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.VENDOR);
    assertEquals(Set.of("20231"), sequences.expectedTargetDevices(null, null));
    assertEquals(Set.of("3"), sequences.expectedTargetNetworks(null));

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
  public void validateScanEventsAcceptsSelfIncludingAndSelfOmittingScansAcrossFamilies()
      throws IOException {
    SiteModel testSiteModel = createTestSiteModel();
    Metadata dutMetadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("27312", "9288"),
            ProtocolFamily.IPV_4, familyModel("10.0.0.1", "10.0.0.0/24"),
            ProtocolFamily.VENDOR, familyModel("28179023", "1")),
        List.of(ProtocolFamily.BACNET, ProtocolFamily.IPV_4, ProtocolFamily.VENDOR));
    dutMetadata.pointset = pointsetWithRef("AI/1");
    Metadata peerMetadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("217321", "9288"),
            ProtocolFamily.IPV_4, familyModel("10.0.1.2", "10.0.1.0/24"),
            ProtocolFamily.VENDOR, familyModel("20231", "3")),
        List.of());
    peerMetadata.pointset = pointsetWithRef("AI/2");
    testSiteModel.createNewDevice(TestCommon.DEVICE_ID, dutMetadata);
    testSiteModel.createNewDevice(PEER_DEVICE_ID, peerMetadata);
    SequenceAccessor.setSiteModel(testSiteModel);
    SequenceAccessor.setMetadata(dutMetadata);

    DiscoverySequences sequences = new DiscoverySequences();
    Date generation = new Date(1_700_000_000_000L);

    Map<String, List<String[]>> familyCases = Map.of(
        ProtocolFamily.BACNET, List.of(
            new String[]{"27312", "9288", "AI/1"},
            new String[]{"217321", "9288", "AI/2"}),
        ProtocolFamily.IPV_4, List.of(
            new String[]{"10.0.0.1", "10.0.0.0/24", null},
            new String[]{"10.0.1.2", "10.0.1.0/24", null}),
        ProtocolFamily.VENDOR, List.of(
            new String[]{"28179023", "1", "AI/1"},
            new String[]{"20231", "3", "AI/2"}));

    for (Map.Entry<String, List<String[]>> testCase : familyCases.entrySet()) {
      String family = testCase.getKey();
      String[] self = testCase.getValue().get(0);
      String[] peer = testCase.getValue().get(1);
      SequenceAccessor.setFacet(SubFolder.DISCOVERY, family);

      List<DiscoveryEvents> peerOnly = List.of(
          markerEvent(family, generation, 0, null),
          scanEntryEvent(family, generation, 1, peer[0], peer[1], null, null),
          markerEvent(family, generation, -2, null));
      sequences.validateScanEvents(peerOnly, generation, 1, Depth.ENTRIES, null, null);

      List<DiscoveryEvents> selfAndPeer = List.of(
          markerEvent(family, generation, 0, null),
          scanEntryEvent(family, generation, 1, self[0], self[1], null, null),
          scanEntryEvent(family, generation, 2, peer[0], peer[1], null, null),
          markerEvent(family, generation, -3, null));
      sequences.validateScanEvents(selfAndPeer, generation, 2, Depth.ENTRIES, null, null);
    }

    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.BACNET);
    List<DiscoveryEvents> detailsWithSelf = List.of(
        markerEvent(ProtocolFamily.BACNET, generation, 0, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 1, "27312", "9288", "AI/1", null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 2, "217321", "9288", "AI/2", null),
        markerEvent(ProtocolFamily.BACNET, generation, -3, null));
    sequences.validateScanEvents(detailsWithSelf, generation, 2, Depth.DETAILS, null, null);

    // Null selfScanAddr() safety: DUT configured for ipv4 scan without localnet.families.ipv4.
    Metadata dutWithoutIpv4Localnet = createDeviceMetadata(
        Map.of(ProtocolFamily.BACNET, familyModel("27312", "9288")),
        List.of(ProtocolFamily.IPV_4));
    testSiteModel.createNewDevice(TestCommon.DEVICE_ID, dutWithoutIpv4Localnet);
    SequenceAccessor.setMetadata(dutWithoutIpv4Localnet);
    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.IPV_4);
    List<DiscoveryEvents> ipv4PeerOnly = List.of(
        markerEvent(ProtocolFamily.IPV_4, generation, 0, null),
        scanEntryEvent(ProtocolFamily.IPV_4, generation, 1, "10.0.1.2", "10.0.1.0/24", null, null),
        markerEvent(ProtocolFamily.IPV_4, generation, -2, null));
    sequences.validateScanEvents(ipv4PeerOnly, generation, 1, Depth.ENTRIES, null, null);
  }

  @Test
  public void validateNamedScanEventsAcceptsSelfIncludingAndSelfOmittingScans()
      throws IOException {
    SiteModel testSiteModel = createTestSiteModel();
    Metadata dutMetadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("27312", "9288"),
            ProtocolFamily.VENDOR, familyModel("28179023", "1")),
        List.of(ProtocolFamily.BACNET, ProtocolFamily.VENDOR));
    Metadata peerMetadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("217321", "9288"),
            ProtocolFamily.VENDOR, familyModel("20231", "3")),
        List.of());
    testSiteModel.createNewDevice(TestCommon.DEVICE_ID, dutMetadata);
    testSiteModel.createNewDevice(PEER_DEVICE_ID, peerMetadata);
    SequenceAccessor.setSiteModel(testSiteModel);
    SequenceAccessor.setMetadata(dutMetadata);

    DiscoverySequences sequences = new DiscoverySequences();
    Date generation = new Date(1_700_000_000_000L);

    for (String[] pair : List.of(
        new String[]{ProtocolFamily.BACNET, "27312", "9288", "217321", "9288"},
        new String[]{ProtocolFamily.VENDOR, "28179023", "1", "20231", "3"})) {
      String family = pair[0];
      SequenceAccessor.setFacet(SubFolder.DISCOVERY, family);

      List<DiscoveryEvents> peerOnly = List.of(
          markerEvent(family, generation, 0, NAMED_SCAN),
          scanEntryEvent(family, generation, 1, pair[3], pair[4], null, NAMED_SCAN),
          markerEvent(family, generation, -2, NAMED_SCAN));
      sequences.validateNamedScanEvents(peerOnly, generation, 1);

      List<DiscoveryEvents> selfAndPeer = List.of(
          markerEvent(family, generation, 0, NAMED_SCAN),
          scanEntryEvent(family, generation, 1, pair[1], pair[2], null, NAMED_SCAN),
          scanEntryEvent(family, generation, 2, pair[3], pair[4], null, NAMED_SCAN),
          markerEvent(family, generation, -3, NAMED_SCAN));
      sequences.validateNamedScanEvents(selfAndPeer, generation, 2);
    }
  }

  @Test
  public void validateScanEventsBucketsHandlesSharedSingletonAndRogueNetworks()
      throws IOException {
    SiteModel testSiteModel = createTestSiteModel();
    Metadata dutMetadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("27312", "9288"),
            ProtocolFamily.VENDOR, familyModel("28179023", "1")),
        List.of(ProtocolFamily.BACNET, ProtocolFamily.VENDOR));
    Metadata peer1Metadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("217321", "9288"),
            ProtocolFamily.VENDOR, familyModel("20231", "3")),
        List.of());
    Metadata peer2Metadata = createDeviceMetadata(
        Map.of(
            ProtocolFamily.BACNET, familyModel("58231", "9289"),
            ProtocolFamily.VENDOR, familyModel("0x65", "22")),
        List.of());
    testSiteModel.createNewDevice(TestCommon.DEVICE_ID, dutMetadata);
    testSiteModel.createNewDevice(PEER_DEVICE_ID, peer1Metadata);
    testSiteModel.createNewDevice(SECOND_PEER_ID, peer2Metadata);
    SequenceAccessor.setSiteModel(testSiteModel);
    SequenceAccessor.setMetadata(dutMetadata);

    DiscoverySequences sequences = new DiscoverySequences();
    Date generation = new Date(1_700_000_000_000L);

    // BACnet shared network "9288" (DUT + PEER_DEVICE_ID) is REQUIRED alongside "9289".
    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.BACNET);
    List<DiscoveryEvents> bacnetAllNets = List.of(
        markerEvent(ProtocolFamily.BACNET, generation, 0, null),
        bucketEvent(ProtocolFamily.BACNET, generation, 1, "9288"),
        bucketEvent(ProtocolFamily.BACNET, generation, 2, "9289"),
        markerEvent(ProtocolFamily.BACNET, generation, -3, null));
    sequences.validateScanEvents(bacnetAllNets, generation, 2, Depth.BUCKETS, null, null);

    List<DiscoveryEvents> bacnetMissingShared = List.of(
        markerEvent(ProtocolFamily.BACNET, generation, 0, null),
        bucketEvent(ProtocolFamily.BACNET, generation, 1, "9289"),
        markerEvent(ProtocolFamily.BACNET, generation, -2, null));
    IllegalStateException missingShared = assertThrows(IllegalStateException.class, () ->
        sequences.validateScanEvents(
            bacnetMissingShared, generation, 1, Depth.BUCKETS, null, null));
    assertTrue(missingShared.getMessage().contains("all expected networks were found"));

    // Vendor singleton self-only network "1" is OPTIONAL when peer networks {"3", "22"} exist.
    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.VENDOR);
    List<DiscoveryEvents> vendorWithSelfSingleton = List.of(
        markerEvent(ProtocolFamily.VENDOR, generation, 0, null),
        bucketEvent(ProtocolFamily.VENDOR, generation, 1, "1"),
        bucketEvent(ProtocolFamily.VENDOR, generation, 2, "3"),
        bucketEvent(ProtocolFamily.VENDOR, generation, 3, "22"),
        markerEvent(ProtocolFamily.VENDOR, generation, -4, null));
    sequences.validateScanEvents(vendorWithSelfSingleton, generation, 3, Depth.BUCKETS, null, null);

    List<DiscoveryEvents> vendorPeerNetsOnly = List.of(
        markerEvent(ProtocolFamily.VENDOR, generation, 0, null),
        bucketEvent(ProtocolFamily.VENDOR, generation, 1, "3"),
        bucketEvent(ProtocolFamily.VENDOR, generation, 2, "22"),
        markerEvent(ProtocolFamily.VENDOR, generation, -3, null));
    sequences.validateScanEvents(vendorPeerNetsOnly, generation, 2, Depth.BUCKETS, null, null);

    List<DiscoveryEvents> vendorRogueNet = List.of(
        markerEvent(ProtocolFamily.VENDOR, generation, 0, null),
        bucketEvent(ProtocolFamily.VENDOR, generation, 1, "3"),
        bucketEvent(ProtocolFamily.VENDOR, generation, 2, "22"),
        bucketEvent(ProtocolFamily.VENDOR, generation, 3, "99"),
        markerEvent(ProtocolFamily.VENDOR, generation, -4, null));
    IllegalStateException rogueNet = assertThrows(IllegalStateException.class, () ->
        sequences.validateScanEvents(vendorRogueNet, generation, 3, Depth.BUCKETS, null, null));
    assertTrue(rogueNet.getMessage().contains("all expected networks were found"));
  }

  @Test
  public void validateScanEventsRejectsMissingUnknownDuplicateAndFramingErrors()
      throws IOException {
    SiteModel testSiteModel = createTestSiteModel();
    Metadata dutMetadata = createDeviceMetadata(
        Map.of(ProtocolFamily.BACNET, familyModel("27312", "9288")),
        List.of(ProtocolFamily.BACNET));
    Metadata peerMetadata = createDeviceMetadata(
        Map.of(ProtocolFamily.BACNET, familyModel("217321", "9289")),
        List.of());
    testSiteModel.createNewDevice(TestCommon.DEVICE_ID, dutMetadata);
    testSiteModel.createNewDevice(PEER_DEVICE_ID, peerMetadata);
    SequenceAccessor.setSiteModel(testSiteModel);
    SequenceAccessor.setMetadata(dutMetadata);
    SequenceAccessor.setFacet(SubFolder.DISCOVERY, ProtocolFamily.BACNET);

    DiscoverySequences sequences = new DiscoverySequences();
    Date generation = new Date(1_700_000_000_000L);

    // Missing peer: scanner emitted only itself (self stripped => missing expected peer "217321").
    List<DiscoveryEvents> missingPeer = List.of(
        markerEvent(ProtocolFamily.BACNET, generation, 0, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 1, "27312", "9288", null, null),
        markerEvent(ProtocolFamily.BACNET, generation, -2, null));
    IllegalStateException missingEx = assertThrows(IllegalStateException.class, () ->
        sequences.validateScanEvents(missingPeer, generation, 1, Depth.ENTRIES, null, null));
    assertTrue(missingEx.getMessage().contains("all expected addresses were found"));

    // Unknown peer: unmodeled address fails raw validation before self-normalization.
    List<DiscoveryEvents> unknownPeer = List.of(
        markerEvent(ProtocolFamily.BACNET, generation, 0, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 1, "217321", "9289", null, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 2, "999999", "9289", null, null),
        markerEvent(ProtocolFamily.BACNET, generation, -3, null));
    IllegalStateException unknownEx = assertThrows(IllegalStateException.class, () ->
        sequences.validateScanEvents(unknownPeer, generation, 2, Depth.ENTRIES, null, null));
    assertTrue(unknownEx.getMessage().contains("No device match found"));

    // Duplicate self event: raw duplicate check catches duplicate before normalization drops self.
    List<DiscoveryEvents> duplicateSelf = List.of(
        markerEvent(ProtocolFamily.BACNET, generation, 0, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 1, "27312", "9288", null, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 2, "27312", "9288", null, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 3, "217321", "9289", null, null),
        markerEvent(ProtocolFamily.BACNET, generation, -4, null));
    IllegalStateException dupEx = assertThrows(IllegalStateException.class, () ->
        sequences.validateScanEvents(duplicateSelf, generation, 3, Depth.ENTRIES, null, null));
    assertTrue(dupEx.getMessage().contains("all scan addresses are unique"));

    // Framing mismatch: active_count omits self even though self event was emitted.
    List<DiscoveryEvents> framingMismatch = List.of(
        markerEvent(ProtocolFamily.BACNET, generation, 0, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 1, "27312", "9288", null, null),
        scanEntryEvent(ProtocolFamily.BACNET, generation, 2, "217321", "9289", null, null),
        markerEvent(ProtocolFamily.BACNET, generation, -3, null));
    IllegalStateException framingEx = assertThrows(IllegalStateException.class, () ->
        sequences.validateScanEvents(framingMismatch, generation, 1, Depth.ENTRIES, null, null));
    assertTrue(framingEx.getMessage().contains("received expected number of discovery events"));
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

  private static PointsetModel pointsetWithRef(String ref) {
    PointsetModel pointset = new PointsetModel();
    PointPointsetModel point = new PointPointsetModel();
    point.ref = ref;
    pointset.points = new HashMap<>(Map.of("point_a", point));
    return pointset;
  }

  private static DiscoveryEvents markerEvent(
      String family, Date generation, int eventNo, String scanName) {
    DiscoveryEvents event = new DiscoveryEvents();
    event.family = family;
    event.generation = generation;
    event.event_no = eventNo;
    event.scan = scanName;
    return event;
  }

  private static DiscoveryEvents bucketEvent(
      String family, Date generation, int eventNo, String network) {
    DiscoveryEvents event = markerEvent(family, generation, eventNo, null);
    event.network = network;
    if (ProtocolFamily.BACNET.equals(family)) {
      FamilyDiscovery ipv4 = new FamilyDiscovery();
      ipv4.port = BACNET_IPV4_PORT;
      event.families = new HashMap<>(Map.of(ProtocolFamily.IPV_4, ipv4));
    }
    return event;
  }

  private static DiscoveryEvents scanEntryEvent(String family, Date generation, int eventNo,
      String addr, String network, String refKey, String scanName) {
    DiscoveryEvents event = markerEvent(family, generation, eventNo, scanName);
    event.addr = addr;
    event.network = network;
    if (refKey != null) {
      event.system = new SystemDiscoveryData();
      RefDiscovery ref = new RefDiscovery();
      ref.point = "point_a";
      event.refs = new HashMap<>(Map.of(refKey, ref));
    }
    return event;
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
      SequenceTestAccess.setActiveFacet(facetKey, value);
    }
  }
}
