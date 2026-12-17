package com.google.bos.udmi.service.support;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.udmi.util.JsonUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import udmi.schema.EndpointConfiguration;
import udmi.schema.MosquittoClientResponse;

class MosquittoBrokerTest {

  @Test
  void testBrokerAuthFalseNoDynamicSecurityRequests() {
    EndpointConfiguration endpoint = new EndpointConfiguration();
    endpoint.hostname = "invalid.localhost.nonexistent";
    endpoint.port = 1883;

    // With brokerAuth=false, no connection to invalid broker should be attempted
    MosquittoBroker broker = new MosquittoBroker(null, endpoint, true, false);

    assertDoesNotThrow(() -> broker.authorize("/r/reg/d/dev", "secret").join());
    assertDoesNotThrow(() -> broker.bindGateway("/r/reg/d/gw", "/r/reg/d/dev").join());
    assertDoesNotThrow(() -> broker.unbindGateway("/r/reg/d/gw", "/r/reg/d/dev").join());

    broker.shutdown();
  }

  @Test
  @SuppressWarnings("unchecked")
  void testProvisionClientGrantsUploadsAndDownloadsAclsButBindGatewayDoesNot() throws Exception {
    EndpointConfiguration endpoint = new EndpointConfiguration();
    endpoint.hostname = "localhost";
    endpoint.port = 1883;

    MosquittoDynamicSecurityService mockDynSec = mock(MosquittoDynamicSecurityService.class);
    List<Map<String, Object>> capturedCommands = new ArrayList<>();
    when(mockDynSec.enqueueCommand(any(MosquittoDynamicSecurityService.CommandRequest.class)))
        .thenAnswer(invocation -> {
          MosquittoDynamicSecurityService.CommandRequest req = invocation.getArgument(0);
          capturedCommands.add(
              JsonUtil.OBJECT_MAPPER.readValue(req.serializedPayload, Map.class));
          return CompletableFuture.completedFuture(new MosquittoClientResponse());
        });

    MosquittoBroker broker = new MosquittoBroker(null, endpoint, true, true);
    broker.setDynSecServiceForTest(mockDynSec);

    broker.authorize("/r/reg/d/dev", "secret").join();

    List<String> authorizeAcls = capturedCommands.stream()
        .filter(cmd -> "addRoleACL".equals(cmd.get("command")))
        .map(cmd -> cmd.get("acltype") + ":" + cmd.get("topic") + ":" + cmd.get("allow"))
        .toList();
    assertTrue(authorizeAcls.contains("publishClientSend:/r/reg/d/dev/uploads/#:true"));
    assertTrue(authorizeAcls.contains("subscribePattern:/r/reg/d/dev/downloads/#:true"));
    assertTrue(authorizeAcls.contains("publishClientSend:/r/reg/d/dev/events/#:true"));
    assertTrue(authorizeAcls.contains("subscribePattern:/r/reg/d/dev/config:true"));

    capturedCommands.clear();
    broker.bindGateway("/r/reg/d/gw", "/r/reg/d/proxy").join();

    List<String> gatewayAcls = capturedCommands.stream()
        .filter(cmd -> "addRoleACL".equals(cmd.get("command")))
        .map(cmd -> cmd.get("acltype") + ":" + cmd.get("topic"))
        .toList();
    assertTrue(gatewayAcls.contains("publishClientSend:/r/reg/d/proxy/events/#"));
    assertFalse(gatewayAcls.stream().anyMatch(acl -> acl.contains("/uploads/")));
    assertFalse(gatewayAcls.stream().anyMatch(acl -> acl.contains("/downloads/")));

    broker.shutdown();
  }
}
