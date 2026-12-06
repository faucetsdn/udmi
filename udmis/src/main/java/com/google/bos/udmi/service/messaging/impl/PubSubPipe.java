package com.google.bos.udmi.service.messaging.impl;

import static com.google.udmi.util.Common.SOURCE_SEPARATOR;
import static com.google.udmi.util.Common.SUBFOLDER_PROPERTY_KEY;
import static com.google.udmi.util.Common.SUBTYPE_PROPERTY_KEY;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.GeneralUtils.ifNotNullGet;
import static com.google.udmi.util.GeneralUtils.ifNotNullThen;
import static com.google.udmi.util.GeneralUtils.ifNullThen;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.stringify;
import static com.google.udmi.util.JsonUtil.toMap;
import static java.lang.String.format;
import static java.time.Instant.ofEpochSecond;
import static java.util.Optional.ofNullable;

import com.google.api.core.AbstractApiService;
import com.google.api.core.ApiFuture;
import com.google.api.core.ApiFutureCallback;
import com.google.api.core.ApiFutures;
import com.google.api.core.ApiService;
import com.google.api.core.ApiService.Listener;
import com.google.api.core.ApiService.State;
import com.google.api.gax.batching.FlowControlSettings;
import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.grpc.GrpcTransportChannel;
import com.google.api.gax.rpc.FixedTransportChannelProvider;
import com.google.api.gax.rpc.TransportChannelProvider;
import com.google.bos.udmi.service.messaging.MessagePipe;
import com.google.cloud.pubsub.v1.AckReplyConsumer;
import com.google.cloud.pubsub.v1.MessageReceiver;
import com.google.cloud.pubsub.v1.Publisher;
import com.google.cloud.pubsub.v1.Subscriber;
import com.google.cloud.pubsub.v1.SubscriptionAdminClient;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.protobuf.ByteString;
import com.google.pubsub.v1.ProjectSubscriptionName;
import com.google.pubsub.v1.ProjectTopicName;
import com.google.pubsub.v1.PubsubMessage;
import com.google.udmi.util.Common;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jetbrains.annotations.NotNull;
import udmi.schema.EndpointConfiguration;
import udmi.schema.Envelope;

/**
 * Message pipe using GCP PubSub messages.
 */
public class PubSubPipe extends MessageBase implements MessageReceiver {

  public static final String EMULATOR_HOST_ENV = "PUBSUB_EMULATOR_HOST";
  public static final String EMULATOR_HOST = System.getenv(EMULATOR_HOST_ENV);
  public static final String GCP_HOST = "gcp";
  public static final String PS_TXN_PREFIX = "PS:";
  public static final int MS_PER_SEC = 1000;
  public static final String SOURCE_KEY = "source";
  public static final String PUBSUB_SOURCE = "pubsub";
  private static final String UUFI_FLOW_NAME = "uufi";
  private static final String UUFI_FLOW_PREFIX = "uufi_";
  private final Publisher publisher;
  private final String projectId;
  private final String topicId;
  private final Set<String> subscriberSet;
  private final boolean rawUufiIngress;
  private final boolean uufiOutput;
  private List<Subscriber> subscribers;
  private final AtomicInteger publisherQueueSize = new AtomicInteger();

  /**
   * Create a new instance based off the configuration.
   */
  public PubSubPipe(EndpointConfiguration configuration) {
    super(configuration);
    rawUufiIngress = UUFI_FLOW_NAME.equals(configuration.name);
    uufiOutput = isUufiOutputFlow(configuration);
    try {
      projectId = variableSubstitution(configuration.hostname,
          "no project id defined in configuration as 'hostname'");
      topicId = variableSubstitution(configuration.send_id);
      publisher = ifNotNullGet(topicId, this::getPublisher);
      ifNotNullThen(publisher, this::checkPublisher);
      subscriberSet = multiSubstitution(configuration.recv_id);
      initializeSubscribers();
      String subscriptionNames = subscribers.stream().map(Subscriber::getSubscriptionNameString)
          .collect(Collectors.joining(", "));
      String topicName = ifNotNullGet(publisher, Publisher::getTopicNameString);
      debug("PubSub %s %s -> %s", super.toString(), subscriptionNames, topicName);
    } catch (Exception e) {
      throw new RuntimeException("While creating PubSub pipe", e);
    }
  }

  private static boolean isUufiOutputFlow(EndpointConfiguration configuration) {
    return (UUFI_FLOW_NAME.equals(configuration.name) && configuration.recv_id == null)
        || (configuration.name != null && configuration.name.startsWith(UUFI_FLOW_PREFIX));
  }

  private static void checkSubscription(ProjectSubscriptionName subscriptionName) {
    try (SubscriptionAdminClient client = SubscriptionAdminClient.create()) {
      client.getSubscription(subscriptionName).getAckDeadlineSeconds();
    } catch (Exception e) {
      throw new RuntimeException("Checking subscription " + subscriptionName, e);
    }
  }

  public static MessagePipe fromConfig(EndpointConfiguration configuration) {
    return new PubSubPipe(configuration);
  }

  /**
   * Get the appropriate host to use with the PubSub emulator.
   */
  public static String getEmulatorHost() {
    if (EMULATOR_HOST == null) {
      return null;
    }
    int lastIndex = EMULATOR_HOST.lastIndexOf(":");
    String useHost;
    if (lastIndex < 0) {
      useHost = EMULATOR_HOST;
    } else {
      useHost = String.format("%s:%s", "localhost", EMULATOR_HOST.substring(lastIndex + 1));
    }
    return useHost;
  }

  @NotNull
  public static TransportChannelProvider getTransportChannelProvider(String useHost) {
    ManagedChannel channel = ManagedChannelBuilder.forTarget(useHost).usePlaintext().build();
    return FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel));
  }

  @Override
  protected double getPublishQueueSize() {
    // TODO: Ensure parity with actual pubSub publisher queue size.
    return publisherQueueSize.get() / (double) queueCapacity;
  }

  @Override
  protected void publishRaw(Bundle bundle) {
    if (publisher == null) {
      trace("Dropping message because publisher is null");
      return;
    }
    throttleQueue();
    try {
      int currentQueueSize = publisherQueueSize.incrementAndGet();
      Envelope envelope = ofNullable(bundle.envelope).orElse(new Envelope());
      Map<String, String> stringMap = toMap(envelope).entrySet().stream()
          .collect(Collectors.toMap(Entry::getKey, entry -> (String) entry.getValue()));
      String dataString;
      if (bundle.message != null) {
        dataString = stringify(bundle.message);
      } else {
        dataString = ofNullable(bundle.payload).orElse("null");
      }
      PubsubMessage message = PubsubMessage.newBuilder()
          .putAllAttributes(stringMap)
          .setData(ByteString.copyFromUtf8(dataString))
          .build();
      randomlyFail();

      debug(
          format("Preparing to publish PubSub message for %s/%s. Current internal queue size: %d",
          envelope.deviceRegistryId, envelope.deviceId, currentQueueSize));

      long publishStartTime = System.currentTimeMillis();
      long sleepTime = publishDelaySec * MS_PER_SEC;
      ApiFuture<String> publish;
      try {
        publish = publisher.publish(message);
      } catch (Exception e) {
        publisherQueueSize.decrementAndGet();
        throttleQueue();
        throw new RuntimeException(
            "While publishing bundle to " + publisher.getTopicNameString(), e);
      }

      ApiFutures.addCallback(publish, new ApiFutureCallback<String>() {
        @Override
        public void onFailure(Throwable t) {
          publisherQueueSize.decrementAndGet();
          throttleQueue();
          error(format("Failed to publish PubSub message for %s/%s: %s",
              envelope.deviceRegistryId, envelope.deviceId, friendlyStackTrace(t)));
        }

        @Override
        public void onSuccess(String result) {
          publisherQueueSize.decrementAndGet();
          throttleQueue();
          long gcpAckLatencyMs = (System.currentTimeMillis() - publishStartTime) - sleepTime;

          String publishedTransactionId = PS_TXN_PREFIX + result;
          debug(format("Published PubSub %s/%s to %s as %s/%s %s -> %s",
              stringMap.get(SUBTYPE_PROPERTY_KEY), stringMap.get(SUBFOLDER_PROPERTY_KEY),
              topicId, envelope.deviceRegistryId, envelope.deviceId, envelope.transactionId,
              publishedTransactionId));
          debug(format("PubSub Message %s published with GCP Ack Latency %dms",
              publishedTransactionId, gcpAckLatencyMs));
        }
      }, MoreExecutors.directExecutor());

      try {
        if (sleepTime > 0) {
          Thread.sleep(sleepTime);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RuntimeException("Interrupted while waiting for publish delay", e);
      }
    } catch (Exception e) {
      boolean alreadyHandled = e instanceof RuntimeException
          && e.getMessage() != null
          && e.getMessage().contains("While publishing bundle");
      if (!alreadyHandled) {
        // Only throttle/decrement if the exception happened BEFORE publisher.publish()
        publisherQueueSize.decrementAndGet();
        throttleQueue();
      }
      throw new RuntimeException("While publishing bundle to " + publisher.getTopicNameString(), e);
    }
  }

  private void awaitTerminated() {
    stopAsyncSubscribers().forEach(ApiService::awaitTerminated);
  }

  private void checkPublisher() {
    publish(uufiOutput ? makeUufiHelloBundle() : makeHelloBundle());
  }

  private List<Subscriber> getSubscribers(Set<String> names) {
    return names.stream().map(this::getSubscriber).toList();
  }

  private void initializeSubscribers() {
    subscribers = ifNotNullGet(subscriberSet, this::getSubscribers);
  }

  private List<ApiService> stopAsyncSubscribers() {
    List<ApiService> apiServices = subscribers.stream().map(AbstractApiService::stopAsync).toList();
    subscribers = null;
    return apiServices;
  }

  @Override
  public void activate(Consumer<Bundle> bundleConsumer) {
    super.activate(bundleConsumer);
    subscribers.forEach(Subscriber::startAsync);
  }

  @Override
  public void receiveMessage(PubsubMessage message, AckReplyConsumer reply) {
    // Ack first to prevent a recurring loop of processing a faulty message.
    reply.ack();
    String messageId = message.getMessageId();

    String messageTransactionId = PS_TXN_PREFIX + messageId;
    Instant publishTime = Instant.ofEpochSecond(
        message.getPublishTime().getSeconds(),
        message.getPublishTime().getNanos()
    );
    long latencyMs = Duration.between(publishTime, Instant.now()).toMillis();
    debug(format("PubSub message %s received. Processing latency from publish time %s: %dms",
        messageTransactionId, publishTime, latencyMs));

    Map<String, String> attributesMap = new HashMap<>(message.getAttributesMap());
    if (rawUufiIngress) {
      // Preserve client attributes verbatim for MQTT/PubSub parity on the UUFI ingress pipe.
      receiveRawObjectMessage(attributesMap, message.getData().toStringUtf8());
      return;
    }

    attributesMap.computeIfAbsent("publishTime",
        key -> isoConvert(ofEpochSecond(message.getPublishTime().getSeconds())));
    attributesMap.computeIfAbsent(Common.TRANSACTION_KEY, key -> PS_TXN_PREFIX + messageId);

    String source = attributesMap.get(SOURCE_KEY);
    String fullSource = null;
    if (source != null) {
      if (source.startsWith(PUBSUB_SOURCE)) {
        fullSource = source;
      } else if (source.startsWith(SOURCE_SEPARATOR)) {
        fullSource = PUBSUB_SOURCE + source;
      } else {
        fullSource = PUBSUB_SOURCE + SOURCE_SEPARATOR + source;
      }
    } else {
      fullSource = PUBSUB_SOURCE;
    }
    attributesMap.put(SOURCE_KEY, fullSource);

    receiveMessage(attributesMap, message.getData().toStringUtf8());
  }

  @Override
  public void shutdown() {
    awaitTerminated();
    super.shutdown();
  }

  Publisher getPublisher(String topicName) {
    try {
      ProjectTopicName projectTopicName = ProjectTopicName.of(projectId, topicName);
      Publisher.Builder builder = Publisher.newBuilder(projectTopicName);
      String emu = getEmulatorHost();
      ifNotNullThen(emu, host -> builder.setChannelProvider(getTransportChannelProvider(host)));
      ifNotNullThen(emu, host -> builder.setCredentialsProvider(NoCredentialsProvider.create()));
      info(format("Publisher %s to %s:%s", containerId, ofNullable(emu).orElse(GCP_HOST),
          projectTopicName));
      return builder.build();
    } catch (Exception e) {
      throw new RuntimeException("While creating publisher", e);
    }
  }

  Subscriber getSubscriber(String subName) {
    try {
      ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(projectId, subName);
      FlowControlSettings flowControlSettings = FlowControlSettings.newBuilder()
          .setMaxOutstandingElementCount((long) queueCapacity).build();
      Subscriber.Builder builder = Subscriber.newBuilder(subscriptionName, this)
          .setParallelPullCount(EXECUTION_THREADS)
          .setFlowControlSettings(flowControlSettings);
      String emu = getEmulatorHost();
      ifNullThen(emu, () -> checkSubscription(subscriptionName));
      ifNotNullThen(emu, host -> builder.setChannelProvider(getTransportChannelProvider(host)));
      ifNotNullThen(emu, host -> builder.setCredentialsProvider(NoCredentialsProvider.create()));
      Subscriber built = builder.build();
      info(format("Subscriber %s:%s", ofNullable(emu).orElse(GCP_HOST), subscriptionName));
      built.addListener(new Listener() {
        @Override
        public void failed(State from, Throwable failure) {
          debug("Subscriber state %s: %s", from, friendlyStackTrace(failure));
        }
      }, Executors.newSingleThreadExecutor());
      return built;
    } catch (Exception e) {
      throw new RuntimeException("While creating subscriber", e);
    }
  }

  @Override
  void resetForTest() {
    super.resetForTest();
    try {
      awaitTerminated();
      publisher.shutdown();
    } catch (Exception e) {
      throw new RuntimeException("While shutting down connections", e);
    }
  }
}
