package com.google.daq.mqtt.registrar;

import static com.google.udmi.util.GeneralUtils.CSV_JOINER;
import static com.google.udmi.util.JsonUtil.OBJECT_MAPPER;
import static java.util.Optional.ofNullable;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Sets;
import com.google.daq.mqtt.registrar.LocalDevice.DeviceOutcome;
import com.google.udmi.util.JsonUtil;
import java.io.File;
import java.io.PrintWriter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import udmi.schema.CloudModel;
import udmi.schema.CloudModel.ModelOperation;

abstract class Summarizer {

  public static final String UNKNOWN_NUM_ID = "unknown";
  protected File outFile;

  public abstract void summarize(Map<String, LocalDevice> localDevices,
      Map<String, Object> errorSummary, Map<String, CloudModel> extraDevices) throws Exception;

  static class JsonSummarizer extends Summarizer {

    @Override
    public void summarize(Map<String, LocalDevice> localDevices, Map<String, Object> errorSummary,
        Map<String, CloudModel> extraDevices)
        throws Exception {
      OBJECT_MAPPER.writeValue(outFile, errorSummary);
    }
  }

  static class CsvSummarizer extends Summarizer {

    public static final String DEVICE_ID_HEADER = "Device Id";
    public static final String NUM_ID_HEADER = "Device Num Id";
    public static final String STATUS_HEADER = "Status";
    public static final String ACTIVE_HEADER = "Last Active";
    public static final String DETAIL_HEADER = "Detail";
    public static final String ACTION_HEADER = "Action";
    public static final String CONFIG_GENERATED_HEADER = "Config Generated";
    public static final String METADATA_NORMALIZED_HEADER = "Metadata Normalized";
    public static final String ERRORS_HEADER = "Errors";
    public static final String WARNINGS_HEADER = "Warnings";
    public static final String NO_DETAIL = "n/a";

    List<String> headers = ImmutableList.of(
        DEVICE_ID_HEADER,
        NUM_ID_HEADER,
        STATUS_HEADER,
        ACTIVE_HEADER,
        DETAIL_HEADER,
        ACTION_HEADER,
        CONFIG_GENERATED_HEADER,
        METADATA_NORMALIZED_HEADER,
        ERRORS_HEADER,
        WARNINGS_HEADER);

    @Override
    public void summarize(Map<String, LocalDevice> localDevices, Map<String, Object> errorSummary,
        Map<String, CloudModel> maybeCloudModels)
        throws Exception {
      Map<String, CloudModel> cloudModels = ofNullable(maybeCloudModels).orElse(ImmutableMap.of());
      Set<String> combined = new TreeSet<>(Sets.union(localDevices.keySet(), cloudModels.keySet()));
      try (PrintWriter writer = new PrintWriter(outFile)) {
        writer.println(CSV_JOINER.join(headers));
        combined.forEach(deviceId -> {
          LocalDevice localDevice = localDevices.get(deviceId);
          DeviceOutcome outcome = localDevice != null ? localDevice.getOutcome() : null;
          CloudModel cloudModel = cloudModels.get(deviceId);
          String numId;
          String status;
          String lastActive;
          String detail;
          String fallbackDetail = ofNullable(outcome)
              .map(o -> o.detail)
              .filter(s -> !s.isBlank())
              .orElse(NO_DETAIL);
          if (cloudModel != null) {
            ModelOperation operation = ofNullable(cloudModel.operation).orElse(ModelOperation.READ);
            if (outcome != null && outcome.error_count > 0) {
              operation = ModelOperation.ERROR;
            }
            numId = ofNullable(cloudModel.num_id).orElse(UNKNOWN_NUM_ID);
            status = operation.toString();
            lastActive = JsonUtil.isoConvert(cloudModel.last_event_time);
            detail = ofNullable(cloudModel.detail)
                .filter(s -> !s.isBlank())
                .orElse(fallbackDetail);
          } else {
            numId = ofNullable(localDevice.getDeviceNumIdRaw()).orElse(UNKNOWN_NUM_ID);
            status = outcome.status.toString();
            lastActive = localDevice.getLastActive();
            detail = fallbackDetail;
          }
          String action;
          String configGenerated;
          String metadataNormalized;
          int errorCount;
          int warningCount;
          if (outcome != null) {
            action = sanitizeCsv(ofNullable(outcome.action).map(Enum::toString).orElse(NO_DETAIL));
            configGenerated = Boolean.toString(outcome.config_generated);
            metadataNormalized = Boolean.toString(outcome.metadata_normalized);
            errorCount = outcome.error_count;
            warningCount = outcome.warning_count;
          } else {
            action = sanitizeCsv(status);
            configGenerated = NO_DETAIL;
            metadataNormalized = NO_DETAIL;
            errorCount = ModelOperation.ERROR.toString().equals(status) ? 1 : 0;
            warningCount = 0;
          }
          writer.println(CSV_JOINER.join(ImmutableList.of(
              sanitizeCsv(deviceId), sanitizeCsv(numId), sanitizeCsv(status),
              sanitizeCsv(lastActive), sanitizeCsv(detail),
              action, configGenerated, metadataNormalized,
              Integer.toString(errorCount), Integer.toString(warningCount))));
        });
      }
    }

    private static String sanitizeCsv(String value) {
      if (value == null) {
        return NO_DETAIL;
      }
      return value.replace(',', ';').replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ');
    }
  }
}
