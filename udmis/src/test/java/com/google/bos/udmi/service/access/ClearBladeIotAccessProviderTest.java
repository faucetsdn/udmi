package com.google.bos.udmi.service.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.clearblade.cloud.iot.v1.DeviceManagerInterface;
import com.clearblade.cloud.iot.v1.deviceslist.DevicesListRequest;
import com.clearblade.cloud.iot.v1.deviceslist.DevicesListResponse;
import com.clearblade.cloud.iot.v1.devicetypes.Device;
import com.google.bos.udmi.service.messaging.impl.MessageTestCore;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.udmi.util.MetadataMapKeys;
import java.util.HashMap;
import java.util.Map;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import udmi.schema.CloudModel;
import udmi.schema.IotAccess;

class ClearBladeIotAccessProviderTest extends MessageTestCore {

  private final DeviceManagerInterface mockClient = mock(DeviceManagerInterface.class);

  @NotNull
  private ClearBladeIotAccessProvider getProvider() {
    IotAccess iotAccess = new IotAccess();
    iotAccess.project_id = TEST_PROJECT;
    ClearBladeIotAccessProviderMock providerMock = new ClearBladeIotAccessProviderMock(iotAccess);
    providerMock.activate();
    return providerMock;
  }

  private class ClearBladeIotAccessProviderMock extends ClearBladeIotAccessProvider {

    public ClearBladeIotAccessProviderMock(IotAccess iotAccess) {
      super(iotAccess);
    }

    @Override
    protected Map<String, String> fetchRegistryRegions() {
      return ImmutableMap.of(TEST_REGISTRY, TEST_REGION);
    }

    @Override
    protected DeviceManagerInterface getDeviceManager(int monitorSec) {
      return mockClient;
    }
  }

  @Test
  void fetchDevice() {
    ClearBladeIotAccessProvider provider = getProvider();
    when(mockClient.listDevices(Mockito.any(DevicesListRequest.class))).thenAnswer(
        this::makeDevicesListResponse);
    CloudModel cloudModel = provider.listDevices(TEST_REGISTRY, null);
    assertEquals(1, cloudModel.device_ids.size(), "number of listed devices");
    assertTrue(cloudModel.device_ids.containsKey(TEST_DEVICE), "listed device name");
  }

  @Test
  void limitMetadataSizesRedactsValuesOver32KbWithoutMutatingInput() {
    String withinLimit = "a".repeat(ClearBladeIotAccessProvider.METADATA_SIZE_LIMIT);
    String overLimit = "b".repeat(ClearBladeIotAccessProvider.METADATA_SIZE_LIMIT + 1);
    Map<String, String> input = new HashMap<>();
    input.put("small", withinLimit);
    input.put(MetadataMapKeys.UDMI_METADATA, overLimit);

    Map<String, String> bounded = ClearBladeIotAccessProvider.limitMetadataSizes(input);

    assertEquals(withinLimit, bounded.get("small"));
    assertEquals(ClearBladeIotAccessProvider.REDACTED_MESSAGE,
        bounded.get(MetadataMapKeys.UDMI_METADATA));
    assertEquals(overLimit, input.get(MetadataMapKeys.UDMI_METADATA),
        "caller map should not be mutated");
    assertNull(ClearBladeIotAccessProvider.limitMetadataSizes(null));
  }

  @Test
  void limitMetadataSizesCountsUtf8EncodedBytes() {
    // 16,384 '°' chars = 32,768 UTF-8 bytes (> 32,767 byte limit).
    String utf8Over32Kb = "°".repeat(16384);
    String utf8Within32Kb = "°".repeat(16383) + "a";
    Map<String, String> input = new HashMap<>();
    input.put("ok", utf8Within32Kb);
    input.put(MetadataMapKeys.UDMI_METADATA, utf8Over32Kb);

    Map<String, String> bounded = ClearBladeIotAccessProvider.limitMetadataSizes(input);

    assertEquals(utf8Within32Kb, bounded.get("ok"));
    assertEquals(ClearBladeIotAccessProvider.REDACTED_MESSAGE,
        bounded.get(MetadataMapKeys.UDMI_METADATA));
  }

  private DevicesListResponse makeDevicesListResponse(InvocationOnMock invocation) {
    String request = invocation.getArgument(0).toString();
    assertTrue(request.endsWith(TEST_REGISTRY));
    DevicesListResponse devicesListResponse = DevicesListResponse.Builder.newBuilder().build();
    Device device = Device.newBuilder()
        .setName(request + "/" + TEST_DEVICE)
        .setId(TEST_DEVICE)
        .build();
    devicesListResponse.setDevicesList(ImmutableList.of(device));
    return devicesListResponse;
  }
}