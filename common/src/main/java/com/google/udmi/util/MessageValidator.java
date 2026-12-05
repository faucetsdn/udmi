package com.google.udmi.util;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.lang.String.format;
import static java.util.Optional.ofNullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Maps;
import com.networknt.schema.AbsoluteIri;
import com.networknt.schema.ExecutionContext;
import com.networknt.schema.JsonMetaSchema;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.NonValidationKeyword;
import com.networknt.schema.ValidationMessage;
import com.networknt.schema.format.DateTimeFormat;
import com.networknt.schema.resource.InputStreamSource;
import com.networknt.schema.resource.SchemaLoader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Validation wrapper for processing individual messages.
 */
public class MessageValidator {

  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
  @SuppressWarnings("checkstyle:linelength")
  private static final List<String> IGNORE_LIST = ImmutableList.of(
      ".*: string found, (number|\\[integer, number\\]) expected$");
  private static final List<Pattern> IGNORE_PATTERNS = IGNORE_LIST.stream().map(Pattern::compile)
      .toList();
  private static final List<String> UDMI_NON_VALIDATION_KEYWORDS = ImmutableList.of(
      "$defaultPresentation",
      "$presentation",
      "$section",
      "$udmi_version",
      "descritpion",
      "examples",
      "existingJavaType",
      "note",
      "status");
  private static final List<NonValidationKeyword> NON_VALIDATION_KEYWORDS =
      UDMI_NON_VALIDATION_KEYWORDS.stream()
          .map(NonValidationKeyword::new)
          .toList();
  // UDMI requires UTC timestamps; normalize +0000 to Z for strict RFC 3339 date-time validation.
  private static final DateTimeFormat DATE_TIME_FORMAT = new DateTimeFormat() {
    @Override
    public boolean matches(ExecutionContext executionContext, String value) {
      return super.matches(executionContext,
          value == null ? null : value.replaceFirst("\\+0000$", "Z"));
    }
  };
  // Strict RFC 3339 UTC-only date-time format (requires trailing 'Z') for UUFI ingress.
  private static final DateTimeFormat STRICT_UTC_DATE_TIME_FORMAT = new DateTimeFormat() {
    @Override
    public boolean matches(ExecutionContext executionContext, String value) {
      return value != null && value.endsWith("Z") && super.matches(executionContext, value);
    }
  };
  private static final JsonMetaSchema V4_META_SCHEMA = JsonMetaSchema.builder(
      JsonMetaSchema.getV4().getUri(), JsonMetaSchema.getV4())
      .addKeywords(NON_VALIDATION_KEYWORDS)
      .addFormat(DATE_TIME_FORMAT)
      .build();
  private static final JsonMetaSchema V7_META_SCHEMA = JsonMetaSchema.builder(
      JsonMetaSchema.getV7().getUri(), JsonMetaSchema.getV7())
      .addKeywords(NON_VALIDATION_KEYWORDS)
      .addFormat(DATE_TIME_FORMAT)
      .build();
  private static final JsonMetaSchema STRICT_V4_META_SCHEMA = JsonMetaSchema.builder(
      JsonMetaSchema.getV4().getUri(), JsonMetaSchema.getV4())
      .addKeywords(NON_VALIDATION_KEYWORDS)
      .addFormat(STRICT_UTC_DATE_TIME_FORMAT)
      .build();
  private static final JsonMetaSchema STRICT_V7_META_SCHEMA = JsonMetaSchema.builder(
      JsonMetaSchema.getV7().getUri(), JsonMetaSchema.getV7())
      .addKeywords(NON_VALIDATION_KEYWORDS)
      .addFormat(STRICT_UTC_DATE_TIME_FORMAT)
      .build();

  private final Map<String, JsonSchema> schemaMap = Maps.newConcurrentMap();
  private final File schemaRoot;
  private final String classpathPrefix;
  private final boolean strictMode;

  /**
   * Create a message validator for the given schema root path.
   *
   * @param schemaRootPath path to schema
   */
  public MessageValidator(String schemaRootPath) {
    this(new File(schemaRootPath), false);
  }

  private MessageValidator(File schemaRootDir, boolean strictMode) {
    schemaRoot = schemaRootDir;
    classpathPrefix = null;
    this.strictMode = strictMode;
    if (!schemaRoot.isDirectory()) {
      throw new IllegalStateException(
          "Could not find schema directory " + schemaRoot.getAbsolutePath());
    }
  }

  /**
   * Return true iff {@code value} is a valid RFC 3339 / ISO-8601 UTC date-time ending with 'Z'.
   */
  public static boolean isStrictUtcDateTime(String value) {
    if (value == null || !value.endsWith("Z")) {
      return false;
    }
    try {
      Instant.parse(value);
      return true;
    } catch (DateTimeParseException e) {
      return false;
    }
  }

  private MessageValidator(String classpathPrefix, boolean strictMode) {
    this.schemaRoot = null;
    this.classpathPrefix = classpathPrefix.replaceAll("^/+|/+$", "");
    this.strictMode = strictMode;
  }

  /**
   * Create a message validator that loads schemas from classpath resources under the given prefix.
   *
   * @param resourcePrefix classpath resource directory prefix (e.g., "schema")
   * @return configured MessageValidator
   */
  public static MessageValidator fromClasspath(String resourcePrefix) {
    return new MessageValidator(resourcePrefix, false);
  }

  static MessageValidator strictFromDirectory(String schemaRootPath) {
    return new MessageValidator(new File(schemaRootPath), true);
  }

  /**
   * Create a strict classpath schema validator with no legacy ignore list and UTC 'Z'-only
   * RFC 3339 date-time validation (leaving default UDMI/Reflector validation untouched).
   *
   * @param resourcePrefix classpath resource directory prefix (e.g., "schema")
   * @return configured strict MessageValidator
   */
  public static MessageValidator strictFromClasspath(String resourcePrefix) {
    return new MessageValidator(resourcePrefix, true);
  }

  /**
   * From an external processing report.
   *
   * @param report Report to convert
   * @return Converted exception.
   */
  public static ValidationException fromProcessingReport(Set<ValidationMessage> report) {
    return fromProcessingReport(report, false);
  }

  private static ValidationException fromProcessingReport(
      Set<ValidationMessage> report, boolean strict) {
    checkArgument(!report.isEmpty(), "Report must not be empty");
    Set<String> failedOneOfPrefixes = report.stream()
        .filter(msg -> "oneOf".equals(msg.getType()))
        .map(msg -> oneOfKey(msg) + "[")
        .collect(Collectors.toSet());
    ImmutableList<ValidationException> causingExceptions =
        report.stream()
            .filter(msg -> isNotPrunedByOneOf(msg, failedOneOfPrefixes))
            .filter(msg -> strict || notOnIgnoreList(msg))
            .map(MessageValidator::convertMessage).collect(toImmutableList());
    return causingExceptions.isEmpty() ? null : new ValidationException(
        format("%d schema violations found", causingExceptions.size()), causingExceptions);
  }

  private static String oneOfKey(ValidationMessage validationMessage) {
    return validationMessage.getInstanceLocation() + "|" + validationMessage.getEvaluationPath();
  }

  private static boolean isNotPrunedByOneOf(
      ValidationMessage validationMessage, Set<String> failedOneOfPrefixes) {
    String key = oneOfKey(validationMessage);
    return failedOneOfPrefixes.stream().noneMatch(key::startsWith);
  }

  private static boolean notOnIgnoreList(ValidationMessage validationMessage) {
    return IGNORE_PATTERNS.stream()
        .noneMatch(p -> p.matcher(validationMessage.getMessage()).matches());
  }

  private static ValidationException convertMessage(ValidationMessage validationMessage) {
    return new ValidationException(validationMessage.getMessage());
  }

  /**
   * Validate the indicated message.
   *
   * @param subFolder indicates the type of message for validation
   * @param data message data
   * @return list of validation results
   */
  public List<String> validateMessage(String subFolder, String data) {
    try {
      return validateNode(subFolder, OBJECT_MAPPER.readTree(data));
    } catch (IOException ex) {
      return ImmutableList.of(ex.getMessage());
    }
  }

  /**
   * Validate an in-memory object (e.g., Map or POJO) against the named schema.
   *
   * @param schemaName schema base name (without .json)
   * @param payload in-memory payload object
   * @return list of validation messages (empty if valid)
   */
  public List<String> validateObject(String schemaName, Object payload) {
    return validateNode(schemaName, OBJECT_MAPPER.valueToTree(payload));
  }

  /**
   * Validate a raw Jackson {@link JsonNode} directly without POJO/Map coercion.
   *
   * @param schemaName schema base name (without .json)
   * @param node raw JSON node
   * @return list of validation messages (empty if valid)
   */
  public List<String> validateJsonNode(String schemaName, JsonNode node) {
    return validateNode(schemaName, node);
  }

  private List<String> validateNode(String schemaName, JsonNode node) {
    JsonSchema schema = schemaMap.computeIfAbsent(schemaName, this::getSchema);
    try {
      Set<ValidationMessage> report = schema.validate(node);
      if (report.isEmpty()) {
        return ImmutableList.of();
      }
      ValidationException exception = fromProcessingReport(report, strictMode);
      if (exception == null) {
        return ImmutableList.of();
      }
      throw exception;
    } catch (ValidationException e) {
      return e.getAllMessages();
    }
  }

  private JsonSchema getSchema(String subFolder) {
    if (classpathPrefix != null) {
      return getClasspathSchema(classpathPrefix, subFolder + ".json", strictMode);
    }
    return getSchema(new File(schemaRoot, subFolder + ".json"), strictMode);
  }

  private static JsonSchema getClasspathSchema(
      String prefix, String resourceFile, boolean strict) {
    String path = prefix + "/" + resourceFile;
    ClassLoader loader = MessageValidator.class.getClassLoader();
    try (InputStream schemaStream = loader.getResourceAsStream(path)) {
      checkState(schemaStream != null, "Could not find classpath schema resource " + path);
      JsonNode rawSchema = OBJECT_MAPPER.readTree(schemaStream);
      ClasspathSchemaLoader schemaLoader = new ClasspathSchemaLoader(prefix, loader);
      JsonSchemaFactory factory = strict
          ? getStrictSchemaFactory(schemaLoader)
          : getSchemaFactory(schemaLoader);
      return factory.getSchema(rawSchema);
    } catch (Exception e) {
      throw new RuntimeException("While loading classpath schema " + path, e);
    }
  }

  private static JsonSchemaFactory getStrictSchemaFactory(SchemaLoader schemaLoader) {
    return JsonSchemaFactory.builder()
        .defaultMetaSchemaURI(STRICT_V7_META_SCHEMA.getUri())
        .addMetaSchema(STRICT_V4_META_SCHEMA)
        .addMetaSchema(STRICT_V7_META_SCHEMA)
        .schemaLoaders(schemaLoaders -> schemaLoaders.add(schemaLoader))
        .build();
  }

  /**
   * Create a schema factory configured for UDMI Draft-07 schemas and date-time formats.
   *
   * @param schemaLoader loader for relative schema references
   * @return configured JsonSchemaFactory
   */
  public static JsonSchemaFactory getSchemaFactory(SchemaLoader schemaLoader) {
    return JsonSchemaFactory.builder()
        .defaultMetaSchemaURI(V7_META_SCHEMA.getUri())
        .addMetaSchema(V4_META_SCHEMA)
        .addMetaSchema(V7_META_SCHEMA)
        .schemaLoaders(schemaLoaders -> schemaLoaders.add(schemaLoader))
        .build();
  }

  /**
   * Load and compile a JSON schema file, resolving relative file references from its directory.
   *
   * @param schemaFile schema file to load
   * @return compiled JsonSchema
   */
  public static JsonSchema getSchema(File schemaFile) {
    return getSchema(schemaFile, false);
  }

  private static JsonSchema getSchema(File schemaFile, boolean strict) {
    File baseDir = ofNullable(schemaFile.getParentFile()).orElse(new File("."));
    try (InputStream schemaStream = Files.newInputStream(schemaFile.toPath())) {
      JsonNode rawSchema = OBJECT_MAPPER.readTree(schemaStream);
      RelativeDownloader loader = new RelativeDownloader(baseDir);
      JsonSchemaFactory factory = strict
          ? getStrictSchemaFactory(loader)
          : getSchemaFactory(loader);
      return factory.getSchema(rawSchema);
    } catch (Exception e) {
      throw new RuntimeException("While loading schema " + schemaFile.getAbsolutePath(), e);
    }
  }

  static class RelativeDownloader implements SchemaLoader {

    public static final String FILE_URL_PREFIX = "file:";
    private final File baseDir;

    RelativeDownloader(File baseDir) {
      this.baseDir = baseDir;
    }

    @Override
    public InputStreamSource getSchema(AbsoluteIri iri) {
      return () -> {
        String url = iri.toString();
        try {
          checkState(url.startsWith(FILE_URL_PREFIX),
              "Expected path to start with " + FILE_URL_PREFIX);
          File targetFile = new File(baseDir, url.substring(FILE_URL_PREFIX.length()));
          return Files.newInputStream(targetFile.toPath());
        } catch (Exception e) {
          throw new RuntimeException("While loading URL " + url, e);
        }
      };
    }
  }

  static class ClasspathSchemaLoader implements SchemaLoader {

    private final String prefix;
    private final ClassLoader loader;

    ClasspathSchemaLoader(String prefix, ClassLoader loader) {
      this.prefix = prefix;
      this.loader = loader;
    }

    @Override
    public InputStreamSource getSchema(AbsoluteIri iri) {
      return () -> {
        String url = iri.toString();
        try {
          checkState(url.startsWith(RelativeDownloader.FILE_URL_PREFIX),
              "Expected path to start with " + RelativeDownloader.FILE_URL_PREFIX);
          String targetPath = prefix + "/"
              + url.substring(RelativeDownloader.FILE_URL_PREFIX.length());
          InputStream stream = loader.getResourceAsStream(targetPath);
          checkState(stream != null, "Missing classpath schema ref " + targetPath);
          return stream;
        } catch (Exception e) {
          throw new RuntimeException("While loading classpath URL " + url, e);
        }
      };
    }
  }
}
