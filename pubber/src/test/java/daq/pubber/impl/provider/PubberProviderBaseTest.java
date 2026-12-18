package daq.pubber.impl.provider;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.google.udmi.util.SiteModel;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import udmi.lib.ProtocolFamily;
import udmi.lib.client.manager.LocalnetManager;
import udmi.schema.DiscoveryEvents;
import udmi.schema.Enumerations.Depth;
import udmi.schema.FamilyDiscoveryConfig;
import udmi.schema.FamilyLocalnetModel;
import udmi.schema.LocalnetModel;
import udmi.schema.Metadata;

/**
 * Unit tests verifying uniform self-inclusive scan emission in {@link PubberProviderBase}.
 */
public class PubberProviderBaseTest {

  private static final String DUT_ID = "AHU-1";
  private static final String PEER_ID = "GAT-123";

  @Rule
  public TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void bacnetProviderEmitsSelfAndPeersInEntriesAndBucketsWhileKeepingLocalnetState()
      throws IOException {
    SiteModel siteModel = createSiteModel();
    LocalnetManager host = mock(LocalnetManager.class);
    PubberBacnetProvider provider = new PubberBacnetProvider(host, ProtocolFamily.BACNET, DUT_ID);
    try {
      provider.setSiteModel(siteModel);
      verify(host).update(eq(ProtocolFamily.BACNET),
          argThat(state -> "27312".equals(state.addr)));

      Queue<DiscoveryEvents> entriesEvents = new ConcurrentLinkedQueue<>();
      FamilyDiscoveryConfig entriesConfig = new FamilyDiscoveryConfig();
      entriesConfig.depth = Depth.ENTRIES;
      provider.startScan(entriesConfig, (id, event) -> entriesEvents.add(event));
      provider.periodicUpdate();
      provider.periodicUpdate();
      provider.stopScan();

      Set<String> discoveredAddrs = entriesEvents.stream()
          .map(event -> event.addr)
          .collect(Collectors.toSet());
      assertEquals(Set.of("27312", "217321"), discoveredAddrs);

      Queue<DiscoveryEvents> bucketsEvents = new ConcurrentLinkedQueue<>();
      FamilyDiscoveryConfig bucketsConfig = new FamilyDiscoveryConfig();
      bucketsConfig.depth = Depth.BUCKETS;
      provider.startScan(bucketsConfig, (id, event) -> bucketsEvents.add(event));
      provider.periodicUpdate();
      provider.periodicUpdate();
      provider.stopScan();

      Set<String> discoveredNetworks = bucketsEvents.stream()
          .map(event -> event.network)
          .collect(Collectors.toSet());
      assertEquals(Set.of("9288", "9289"), discoveredNetworks);
    } finally {
      provider.shutdown();
    }
  }

  @Test
  public void vendorProviderEmitsSelfAndPeersUniformly() throws IOException {
    SiteModel siteModel = createSiteModel();
    LocalnetManager host = mock(LocalnetManager.class);
    PubberVendorProvider provider = new PubberVendorProvider(host, ProtocolFamily.VENDOR, DUT_ID);
    try {
      provider.setSiteModel(siteModel);
      verify(host).update(eq(ProtocolFamily.VENDOR),
          argThat(state -> "28179023".equals(state.addr)));

      Queue<DiscoveryEvents> vendorEvents = new ConcurrentLinkedQueue<>();
      FamilyDiscoveryConfig config = new FamilyDiscoveryConfig();
      config.depth = Depth.ENTRIES;
      provider.startScan(config, (id, event) -> vendorEvents.add(event));

      Set<String> discoveredAddrs = vendorEvents.stream()
          .map(event -> event.addr)
          .collect(Collectors.toSet());
      assertEquals(Set.of("28179023", "20231"), discoveredAddrs);
    } finally {
      provider.shutdown();
    }
  }

  private SiteModel createSiteModel() throws IOException {
    File siteDir = tempFolder.newFolder();
    Files.writeString(
        new File(siteDir, "cloud_iot_config.json").toPath(),
        "{\"registry_id\": \"ZZ-TRI-FECTA\"}",
        StandardCharsets.UTF_8);
    new File(siteDir, "devices").mkdirs();
    SiteModel siteModel = new SiteModel(siteDir.getAbsolutePath());
    siteModel.initialize();
    siteModel.createNewDevice(DUT_ID, deviceMetadata("27312", "9288", "28179023", "1"));
    siteModel.createNewDevice(PEER_ID, deviceMetadata("217321", "9289", "20231", "3"));
    return siteModel;
  }

  private static Metadata deviceMetadata(
      String bacnetAddr, String bacnetNet, String vendorAddr, String vendorNet) {
    Metadata metadata = new Metadata();
    metadata.localnet = new LocalnetModel();
    metadata.localnet.families = new HashMap<>(Map.of(
        ProtocolFamily.BACNET, familyModel(bacnetAddr, bacnetNet),
        ProtocolFamily.VENDOR, familyModel(vendorAddr, vendorNet)));
    return metadata;
  }

  private static FamilyLocalnetModel familyModel(String addr, String network) {
    FamilyLocalnetModel model = new FamilyLocalnetModel();
    model.addr = addr;
    model.network = network;
    return model;
  }
}
