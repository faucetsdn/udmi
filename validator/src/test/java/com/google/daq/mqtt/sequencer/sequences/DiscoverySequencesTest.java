package com.google.daq.mqtt.sequencer.sequences;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.daq.mqtt.TestCommon;
import com.google.daq.mqtt.sequencer.SequenceBase;
import com.google.udmi.util.SiteModel;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import udmi.lib.ProtocolFamily;
import udmi.schema.DiscoveryEvents;
import udmi.schema.Enumerations;
import udmi.schema.Enumerations.Depth;
import udmi.schema.FamilyDiscovery;
import udmi.schema.FamilyLocalnetModel;
import udmi.schema.LocalnetModel;
import udmi.schema.Metadata;
import udmi.schema.Parent;
import udmi.schema.PointPointsetModel;
import udmi.schema.PointsetModel;
import udmi.schema.RefDiscovery;

/**
 * Unit tests for {@link DiscoverySequences} self-enumeration and scan enumeration validation.
 */
public class DiscoverySequencesTest {

  private Metadata savedMetadata;
  private SiteModel savedSiteModel;

  /**
   * Configure sequencer execution config and capture static state before each test.
   */
  @Before
  public void setUp() {
    SequenceBase.exeConfig = TestCommon.testConfiguration();
    SequenceBase.exeConfig.device_id = TestCommon.DEVICE_ID;
    savedMetadata = MetadataAccessor.get();
    savedSiteModel = MetadataAccessor.getSiteModel();
  }

  /**
   * Restore static metadata and site model after each test to prevent cross-test state leakage.
   */
  @After
  public void tearDown() {
    MetadataAccessor.set(savedMetadata);
    MetadataAccessor.setSiteModel(savedSiteModel);
  }

  @Test
  public void checkSelfEnumerationHandlesNullLocalnetFamilies() {
    Metadata metadata = new Metadata();
    metadata.localnet = new LocalnetModel();
    metadata.localnet.parent = new Parent();
    metadata.localnet.parent.target = TestCommon.GATEWAY_ID;
    metadata.localnet.parent.family = "hardwired";
    MetadataAccessor.set(metadata);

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
  public void checkSelfEnumerationFailsWhenPointsDepthNullAndPointsPresent() {
    MetadataAccessor.set(new Metadata());
    Enumerations depths = new Enumerations();
    DiscoverySequences sequences = new DiscoverySequences();

    DiscoveryEvents cleanEvent = new DiscoveryEvents();
    sequences.checkSelfEnumeration(cleanEvent, depths);

    DiscoveryEvents pointsEvent = new DiscoveryEvents();
    pointsEvent.points = new HashMap<>(Map.of("zone_temp", new PointPointsetModel()));
    IllegalStateException pointsError = assertThrows(IllegalStateException.class,
        () -> sequences.checkSelfEnumeration(pointsEvent, depths));
    assertTrue("Expected point enumeration failure, got: " + pointsError.getMessage(),
        pointsError.getMessage().contains("no point enumeration exists"));

    DiscoveryEvents refsEvent = new DiscoveryEvents();
    refsEvent.refs = new HashMap<>(Map.of("AI/1", new RefDiscovery()));
    IllegalStateException refsError = assertThrows(IllegalStateException.class,
        () -> sequences.checkSelfEnumeration(refsEvent, depths));
    assertTrue("Expected point enumeration failure for refs, got: " + refsError.getMessage(),
        refsError.getMessage().contains("no point enumeration exists"));
  }

  @Test
  public void checkEnumerationIotDetailsPassesWhenPointsMatchAndRefsNull() {
    installSiteModel(Map.of("SNS-4", deviceMetadata(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel(), "humidity", new PointPointsetModel()))));

    DiscoverySequences sequences = sequencesForFamily(ProtocolFamily.IOT);
    DiscoveryEvents marker = discoveryEvent(ProtocolFamily.IOT, null, null, null);
    DiscoveryEvents event = discoveryEvent(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel(), "humidity", new PointPointsetModel()), null);

    List<String> errors = sequences.checkEnumeration(List.of(marker, event), true);
    assertTrue("Expected no errors for matching iot points, got: " + errors, errors.isEmpty());
  }

  @Test
  public void checkEnumerationIotDetailsFailsWhenRefsPresent() {
    installSiteModel(Map.of("SNS-4", deviceMetadata(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel()))));

    DiscoverySequences sequences = sequencesForFamily(ProtocolFamily.IOT);

    DiscoveryEvents nonEmptyRefsEvent = discoveryEvent(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel()), Map.of("AI/1", new RefDiscovery()));
    List<String> errors = sequences.checkEnumeration(List.of(nonEmptyRefsEvent), true);
    assertFalse("Expected error when iot discovery event has refs", errors.isEmpty());
    assertTrue("Expected iot point ref error, got: " + errors,
        errors.get(0).contains("Point reference not allowed for family iot"));

    DiscoveryEvents emptyRefsEvent = discoveryEvent(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel()), Map.of());
    List<String> emptyRefsErrors = sequences.checkEnumeration(List.of(emptyRefsEvent), true);
    assertFalse("Expected error when iot discovery event has non-null empty refs",
        emptyRefsErrors.isEmpty());
    assertTrue("Expected unexpected refs error, got: " + emptyRefsErrors,
        emptyRefsErrors.get(0).contains("unexpected refs for family iot"));
  }

  @Test
  public void checkEnumerationIotDetailsFailsWhenPointsMissingOrMismatched() {
    installSiteModel(Map.of("SNS-4", deviceMetadata(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel(), "humidity", new PointPointsetModel()))));

    DiscoverySequences sequences = sequencesForFamily(ProtocolFamily.IOT);

    DiscoveryEvents missingPoints = discoveryEvent(ProtocolFamily.IOT, "SNS-4", null, null);
    List<String> missingErrors = sequences.checkEnumeration(List.of(missingPoints), true);
    assertFalse("Expected missing discovered points error", missingErrors.isEmpty());
    assertTrue("Expected missing discovered points message, got: " + missingErrors,
        missingErrors.get(0).contains("missing discovered points"));

    DiscoveryEvents mismatchedPoints = discoveryEvent(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel(), "extra_pt", new PointPointsetModel()), null);
    List<String> mismatchErrors = sequences.checkEnumeration(List.of(mismatchedPoints), true);
    assertFalse("Expected mismatched points error", mismatchErrors.isEmpty());
    assertTrue("Expected extra metadata points in error, got: " + mismatchErrors,
        mismatchErrors.get(0).contains("extra metadata points [humidity]"));
    assertTrue("Expected extra discovered points in error, got: " + mismatchErrors,
        mismatchErrors.get(0).contains("extra discovered points [extra_pt]"));
  }

  @Test
  public void checkEnumerationIotDetailsPassesWhenMetadataEmptyAndPointsNull() {
    Metadata nullPointset = deviceMetadata(ProtocolFamily.IOT, "SNS-4", null);
    Metadata emptyPoints = deviceMetadata(ProtocolFamily.IOT, "SNS-5", Map.of());
    installSiteModel(Map.of("SNS-4", nullPointset, "SNS-5", emptyPoints));

    DiscoverySequences sequences = sequencesForFamily(ProtocolFamily.IOT);
    DiscoveryEvents eventNullPointset = discoveryEvent(ProtocolFamily.IOT, "SNS-4", null, null);
    DiscoveryEvents eventEmptyPoints = discoveryEvent(ProtocolFamily.IOT, "SNS-5", null, null);

    List<String> errors =
        sequences.checkEnumeration(List.of(eventNullPointset, eventEmptyPoints), true);
    assertTrue("Expected no errors for empty metadata points, got: " + errors, errors.isEmpty());
  }

  @Test
  public void checkEnumerationNonDetailsFailsWhenPointsPresent() {
    DiscoverySequences sequences = sequencesForFamily(ProtocolFamily.IOT);

    DiscoveryEvents eventWithPoints = discoveryEvent(ProtocolFamily.IOT, "SNS-4",
        Map.of("temp", new PointPointsetModel()), null);
    List<String> errors = sequences.checkEnumeration(List.of(eventWithPoints), false);
    assertFalse("Expected error when points present in non-details scan", errors.isEmpty());
    assertTrue("Expected check failure message, got: " + errors,
        errors.get(0).contains("no events have discovered refs"));

    DiscoveryEvents cleanEvent = discoveryEvent(ProtocolFamily.IOT, "SNS-4", null, null);
    List<String> cleanErrors = sequences.checkEnumeration(List.of(cleanEvent), false);
    assertTrue("Expected no errors when points and refs are null, got: " + cleanErrors,
        cleanErrors.isEmpty());
  }

  @Test
  public void checkEnumerationBacnetPreservesRefsBehaviorAndNullGuardsPointset() {
    PointPointsetModel tempModel = new PointPointsetModel();
    tempModel.ref = "AI/1";
    Metadata withRefs = deviceMetadata(ProtocolFamily.BACNET, "27312", Map.of("temp", tempModel));
    Metadata withoutPointset = deviceMetadata(ProtocolFamily.BACNET, "27313", null);
    installSiteModel(Map.of("AHU-1", withRefs, "SNS-4", withoutPointset));

    DiscoverySequences sequences = sequencesForFamily(ProtocolFamily.BACNET);
    DiscoveryEvents matching = discoveryEvent(ProtocolFamily.BACNET, "27312", null,
        Map.of("AI/1", new RefDiscovery()));
    DiscoveryEvents emptyNoPointset = discoveryEvent(ProtocolFamily.BACNET, "27313", null,
        Map.of());
    List<String> errors = sequences.checkEnumeration(List.of(matching, emptyNoPointset), true);
    assertTrue("Expected no errors for matching bacnet refs, got: " + errors, errors.isEmpty());

    DiscoveryEvents missingRefs = discoveryEvent(ProtocolFamily.BACNET, "27312", null, null);
    List<String> missingErrors = sequences.checkEnumeration(List.of(missingRefs), true);
    assertFalse("Expected missing discovered refs error", missingErrors.isEmpty());
    assertTrue("Expected missing discovered refs message, got: " + missingErrors,
        missingErrors.get(0).contains("missing discovered refs"));
  }

  private static DiscoverySequences sequencesForFamily(String family) {
    DiscoverySequences sequences = new DiscoverySequences();
    sequences.setScanFamily(family);
    return sequences;
  }

  private static void installSiteModel(Map<String, Metadata> metadataByDevice) {
    SiteModel mockSiteModel = mock(SiteModel.class);
    when(mockSiteModel.allMetadata()).thenReturn(metadataByDevice);
    MetadataAccessor.setSiteModel(mockSiteModel);
  }

  private static Metadata deviceMetadata(String family, String addr,
      Map<String, PointPointsetModel> points) {
    Metadata metadata = new Metadata();
    metadata.localnet = new LocalnetModel();
    FamilyLocalnetModel familyModel = new FamilyLocalnetModel();
    familyModel.addr = addr;
    metadata.localnet.families = new HashMap<>(Map.of(family, familyModel));
    if (points != null) {
      metadata.pointset = new PointsetModel();
      metadata.pointset.points = new HashMap<>(points);
    }
    return metadata;
  }

  private static DiscoveryEvents discoveryEvent(String family, String addr,
      Map<String, PointPointsetModel> points, Map<String, RefDiscovery> refs) {
    DiscoveryEvents event = new DiscoveryEvents();
    event.family = family;
    event.addr = addr;
    if (points != null) {
      event.points = new HashMap<>(points);
    }
    if (refs != null) {
      event.refs = new HashMap<>(refs);
    }
    return event;
  }

  private abstract static class MetadataAccessor extends SequenceBase {
    static Metadata get() {
      return deviceMetadata;
    }

    static void set(Metadata metadata) {
      deviceMetadata = metadata;
    }

    static SiteModel getSiteModel() {
      return siteModel;
    }

    static void setSiteModel(SiteModel model) {
      siteModel = model;
    }
  }
}
