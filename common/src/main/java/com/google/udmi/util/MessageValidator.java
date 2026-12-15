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
import com.networknt.schema.Error;
import com.networknt.schema.ExecutionContext;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.dialect.Dialect;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.format.DateTimeFormat;
import com.networknt.schema.keyword.NonValidationKeyword;
import com.networknt.schema.path.PathType;
import com.networknt.schema.resource.InputStreamSource;
import com.networknt.schema.resource.ResourceLoader;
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
  private static final Dialect V4_DIALECT = Dialect.builder(Dialects.getDraft4())
      .keywords(NON_VALIDATION_KEYWORDS)
      .format(DATE_TIME_FORMAT)
      .build();
  private static final Dialect V7_DIALECT = Dialect.builder(Dialects.getDraft7())
      .keywords(NON_VALIDATION_KEYWORDS)
      .format(DATE_TIME_FORMAT)
      .build();
  private static final Dialect STRICT_V4_DIALECT = Dialect.builder(Dialects.getDraft4())
      .keywords(NON_VALIDATION_KEYWORDS)
      .format(STRICT_UTC_DATE_TIME_FORMAT)
      .build();
  private static final Dialect STRICT_V7_DIALECT = Dialect.builder(Dialects.getDraft7())
      .keywords(NON_VALIDATION_KEYWORDS)
      .format(STRICT_UTC_DATE_TIME_FORMAT)
      .build();
  private static final SchemaRegistryConfig SCHEMA_REGISTRY_CONFIG =
      SchemaRegistryConfig.builder()
          .pathType(PathType.LEGACY)
          .errorMessageKeyword("message")
          .build();

  private final Map<String, Schema> schemaMap = Maps.newConcurrentMap();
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
  public static ValidationException fromProcessingReport(List<Error> report) {
    return fromProcessingReport(report, false);
  }

  private static ValidationException fromProcessingReport(
      List<Error> report, boolean strict) {
    checkArgument(!report.isEmpty(), "Report must not be empty");
    Set<String> failedOneOfPrefixes = report.stream()
        .filter(error -> "oneOf".equals(error.getKeyword()))
        .map(error -> oneOfKey(error) + "[")
        .collect(Collectors.toSet());
    ImmutableList<ValidationException> causingExceptions =
        report.stream()
            .distinct()
            .filter(error -> isNotPrunedByOneOf(error, failedOneOfPrefixes))
            .filter(error -> strict || notOnIgnoreList(error))
            .map(MessageValidator::convertMessage).collect(toImmutableList());
    return causingExceptions.isEmpty() ? null : new ValidationException(
        format("%d schema violations found", causingExceptions.size()), causingExceptions);
  }

  private static String oneOfKey(Error error) {
    return error.getInstanceLocation() + "|" + error.getEvaluationPath();
  }

  private static boolean isNotPrunedByOneOf(Error error, Set<String> failedOneOfPrefixes) {
    String key = oneOfKey(error);
    return failedOneOfPrefixes.stream().noneMatch(key::startsWith);
  }

  private static boolean notOnIgnoreList(Error error) {
    return IGNORE_PATTERNS.stream()
        .noneMatch(p -> p.matcher(formatError(error)).matches());
  }

  private static ValidationException convertMessage(Error error) {
    return new ValidationException(formatError(error));
  }

  private static String formatError(Error error) {
    return error.isCustomMessage() ? error.getMessage() : error.toString();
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
    Schema schema = schemaMap.computeIfAbsent(schemaName, this::getSchema);
    try {
      List<Error> report = schema.validate(node);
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

  private Schema getSchema(String subFolder) {
    if (classpathPrefix != null) {
      return getClasspathSchema(classpathPrefix, subFolder + ".json", strictMode);
    }
    return getSchema(new File(schemaRoot, subFolder + ".json"), strictMode);
  }

  private static Schema getClasspathSchema(
      String prefix, String resourceFile, boolean strict) {
    String path = prefix + "/" + resourceFile;
    ClassLoader loader = MessageValidator.class.getClassLoader();
    try (InputStream schemaStream = loader.getResourceAsStream(path)) {
      checkState(schemaStream != null, "Could not find classpath schema resource " + path);
      JsonNode rawSchema = OBJECT_MAPPER.readTree(schemaStream);
      ClasspathSchemaLoader schemaLoader = new ClasspathSchemaLoader(prefix, loader);
      return getSchemaRegistry(schemaLoader, strict).getSchema(rawSchema);
    } catch (Exception e) {
      throw new RuntimeException("While loading classpath schema " + path, e);
    }
  }

  /**
   * Create a schema registry configured for UDMI Draft-07 schemas and date-time formats.
   *
   * @param resourceLoader loader for relative schema references
   * @return configured SchemaRegistry
   */
  public static SchemaRegistry getSchemaRegistry(ResourceLoader resourceLoader) {
    return getSchemaRegistry(resourceLoader, false);
  }

  private static SchemaRegistry getSchemaRegistry(
      ResourceLoader resourceLoader, boolean strict) {
    List<Dialect> dialects = strict
        ? List.of(STRICT_V7_DIALECT, STRICT_V4_DIALECT)
        : List.of(V7_DIALECT, V4_DIALECT);
    return SchemaRegistry.withDialects(dialects,
        builder -> builder.schemaRegistryConfig(SCHEMA_REGISTRY_CONFIG)
            .resourceLoaders(loaders -> loaders.add(resourceLoader)));
  }

  /**
   * Load and compile a JSON schema file, resolving relative file references from its directory.
   *
   * @param schemaFile schema file to load
   * @return compiled Schema
   */
  public static Schema getSchema(File schemaFile) {
    return getSchema(schemaFile, false);
  }

  private static Schema getSchema(File schemaFile, boolean strict) {
    File baseDir = ofNullable(schemaFile.getParentFile()).orElse(new File("."));
    try (InputStream schemaStream = Files.newInputStream(schemaFile.toPath())) {
      JsonNode rawSchema = OBJECT_MAPPER.readTree(schemaStream);
      return getSchemaRegistry(new RelativeDownloader(baseDir), strict).getSchema(rawSchema);
    } catch (Exception e) {
      throw new RuntimeException("While loading schema " + schemaFile.getAbsolutePath(), e);
    }
  }

  static class RelativeDownloader implements ResourceLoader {

    public static final String FILE_URL_PREFIX = "file:";
    private final File baseDir;

    RelativeDownloader(File baseDir) {
      this.baseDir = baseDir;
    }

    @Override
    public InputStreamSource getResource(AbsoluteIri iri) {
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

  static class ClasspathSchemaLoader implements ResourceLoader {

    private final String prefix;
    private final ClassLoader loader;

    ClasspathSchemaLoader(String prefix, ClassLoader loader) {
      this.prefix = prefix;
      this.loader = loader;
    }

    @Override
    public InputStreamSource getResource(AbsoluteIri iri) {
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
