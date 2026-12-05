package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.core.UufiIngressProcessor.UDMIS_SOURCE;
import static com.google.bos.udmi.service.core.UufiIngressProcessor.copyCoordinates;
import static com.google.bos.udmi.service.core.UufiIngressProcessor.isExcludedErrorChannel;
import static com.google.bos.udmi.service.core.UufiIngressProcessor.publishUufiFrame;
import static com.google.bos.udmi.service.pod.UdmiServicePod.UDMI_VERSION;
import static com.google.udmi.util.GeneralUtils.catchToNull;
import static com.google.udmi.util.GeneralUtils.deepCopy;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.JsonUtil.convertTo;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.toMap;
import static java.util.Optional.ofNullable;

import com.google.bos.udmi.service.messaging.MessageContinuation;
import com.google.bos.udmi.service.messaging.ModelUpdate;
import com.google.bos.udmi.service.messaging.StateUpdate;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.udmi.util.Common;
import java.util.Arrays;
import java.util.Map;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Envelope;
import udmi.schema.Envelope.Plane;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.State;
import udmi.schema.SystemModel;

/**
 * Unsolicited outbound broadcast processor for the Unified UDMI Functional Interface (UUFI).
 *
 * <p>Emits {@code events/*}, sharded {@code state/*} (excluding {@code error}), and sharded
 * {@code model/system} frames on {@code plane="data"} with {@code source="udmis"} and no
 * {@code principal}. {@code config/*} and {@code model/cloud} are request-reply only and are not
 * broadcast.
 */
@ComponentName("uufi_broadcast")
public class UufiBroadcastProcessor extends ProcessorBase {

  private boolean pubSubProtocol;

  /**
   * Create a new UUFI broadcast processor instance.
   */
  public UufiBroadcastProcessor(EndpointConfiguration config) {
    super(config);
    this.pubSubProtocol = Protocol.PUBSUB.equals(config.protocol);
    info("UUFI Broadcast Processor initialized (name=%s, pubsub=%s)",
        config.name, pubSubProtocol);
  }

  @VisibleForTesting
  void setPubSubProtocolForTest(boolean pubSubProtocol) {
    this.pubSubProtocol = pubSubProtocol;
  }

  @Override
  protected void exceptionHandler(Exception e) {
    error("Unhandled UUFI broadcast exception (suppressed from reflect error channel): "
        + friendlyStackTrace(e));
  }

  @Override
  protected void defaultHandler(Object message) {
    MessageContinuation continuation = getContinuation(message);
    Envelope envelope = continuation.getEnvelope();
    try {
      handleOutbound(envelope, message);
    } catch (Exception e) {
      error("Error processing UUFI outbound broadcast: " + friendlyStackTrace(e));
    }
  }

  private void handleOutbound(Envelope envelope, Object message) {
    if (isExcludedErrorChannel(envelope)) {
      debug("Dropping excluded error channel %s/%s from UUFI broadcast",
          envelope.subType, envelope.subFolder);
      return;
    }

    if (envelope.subType == SubType.STATE
        && (envelope.subFolder == null || envelope.subFolder == SubFolder.UPDATE)) {
      shardStateUpdate(envelope, message);
      return;
    }

    if (envelope.subType == SubType.MODEL && envelope.subFolder == SubFolder.UPDATE) {
      shardModelUpdate(envelope, message);
      return;
    }

    if (envelope.subFolder == null) {
      debug("Dropping outbound message with null subFolder for subType=%s", envelope.subType);
      return;
    }

    boolean isAllowed = envelope.subType == SubType.EVENTS
        || envelope.subType == SubType.STATE
        || (envelope.subType == SubType.MODEL && envelope.subFolder == SubFolder.SYSTEM);
    if (!isAllowed) {
      debug("Dropping non-broadcast message %s/%s on %s",
          envelope.subType, envelope.subFolder, containerId);
      return;
    }

    Envelope uufiEnvelope = makeBroadcastEnvelope(envelope);
    if (envelope.subType == SubType.MODEL && envelope.subFolder == SubFolder.SYSTEM
        && uufiEnvelope.deviceGuid == null) {
      if (message instanceof SystemModel systemModel) {
        uufiEnvelope.deviceGuid = systemModel.guid;
      } else if (message instanceof Map<?, ?> map && map.get("guid") instanceof String guid) {
        uufiEnvelope.deviceGuid = guid;
      }
    }

    debug("Broadcasting %s/%s to UUFI clients", uufiEnvelope.subType, uufiEnvelope.subFolder);
    publishUufiFrame(this, pubSubProtocol, uufiEnvelope, message);
  }

  private void shardStateUpdate(Envelope envelope, Object message) {
    final StateUpdate stateUpdate;
    try {
      stateUpdate = convertTo(StateUpdate.class, message);
    } catch (Exception e) {
      error("Error converting monolithic outbound state update: " + friendlyStackTrace(e));
      return;
    }
    if (stateUpdate == null) {
      return;
    }
    Arrays.stream(State.class.getFields()).forEach(field -> {
      try {
        Object fieldMessage = field.get(stateUpdate);
        if (fieldMessage == null) {
          return;
        }
        SubFolder subFolder = catchToNull(() -> SubFolder.fromValue(field.getName()));
        if (subFolder == null || subFolder == SubFolder.ERROR) {
          return;
        }
        Map<String, Object> shardedPayload = toMap(fieldMessage);
        shardedPayload.put(Common.VERSION_KEY, stateUpdate.version);
        shardedPayload.put(Common.TIMESTAMP_KEY, stateUpdate.timestamp);

        Envelope shardedEnvelope = deepCopy(envelope);
        shardedEnvelope.subFolder = subFolder;
        handleOutbound(shardedEnvelope, shardedPayload);
      } catch (Exception e) {
        error("Error sharding outbound state field " + field.getName() + ": "
            + friendlyStackTrace(e));
      }
    });
  }

  private void shardModelUpdate(Envelope envelope, Object message) {
    if (Strings.isNullOrEmpty(envelope.deviceId)) {
      debug("Dropping non-device model/update broadcast");
      return;
    }
    final ModelUpdate modelUpdate;
    try {
      modelUpdate = message instanceof ModelUpdate existing
          ? existing : convertTo(ModelUpdate.class, message);
    } catch (Exception e) {
      debug("Ignoring non-device ModelUpdate on %s: %s", containerId, friendlyStackTrace(e));
      return;
    }
    if (modelUpdate == null || modelUpdate.system == null) {
      debug("Dropping model/update without system block for %s/%s",
          envelope.deviceRegistryId, envelope.deviceId);
      return;
    }
    Map<String, Object> payloadMap = toMap(modelUpdate.system);
    String timestamp = modelUpdate.timestamp != null
        ? isoConvert(modelUpdate.timestamp)
        : ofNullable(envelope.publishTime).map(t -> isoConvert(t)).orElseGet(() -> isoConvert());
    payloadMap.put(Common.TIMESTAMP_KEY, timestamp);
    payloadMap.put(Common.VERSION_KEY, ofNullable(modelUpdate.version).orElse(UDMI_VERSION));

    Envelope uufiEnvelope = makeBroadcastEnvelope(envelope);
    uufiEnvelope.subFolder = SubFolder.SYSTEM;
    uufiEnvelope.subSetKey = null;
    if (uufiEnvelope.deviceGuid == null) {
      uufiEnvelope.deviceGuid = modelUpdate.system.guid;
    }
    debug("Broadcasting sharded model/system for %s/%s to UUFI clients",
        uufiEnvelope.deviceRegistryId, uufiEnvelope.deviceId);
    publishUufiFrame(this, pubSubProtocol, uufiEnvelope, payloadMap);
  }

  private static Envelope makeBroadcastEnvelope(Envelope source) {
    Envelope uufiEnvelope = copyCoordinates(source);
    uufiEnvelope.gatewayId = null;
    uufiEnvelope.plane = Plane.DATA;
    uufiEnvelope.source = UDMIS_SOURCE;
    uufiEnvelope.principal = null;
    uufiEnvelope.updateFrom = null;
    uufiEnvelope.transactionId = source.transactionId;
    uufiEnvelope.publishTime = source.publishTime;
    return uufiEnvelope;
  }
}
