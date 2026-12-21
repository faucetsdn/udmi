package com.google.bos.udmi.service.core;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.Strings;
import com.google.udmi.util.JsonUtil;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * Verifies short-lived, client-signed compact RS256 JWTs for inbound UUFI messages and enforces
 * canonical UUFI principal and transport-slug mapping.
 *
 * <p>UDMIS never mints tokens and never holds signing keys. Public keys are resolved strictly from
 * a single source determined by the canonical principal format (Google's public JWKS endpoint for
 * {@code *.gserviceaccount.com} service accounts, or admin-provisioned
 * {@code <principal>.jwks.json} files in {@link #JWKS_DIR_ENV} for local/offline MQTT
 * {@code snake_case} principals) with no fallback between sources.
 */
public final class UufiAuthenticator {

  public static final String AUDIENCE_ENV = "UUFI_AUTH_AUDIENCE";
  public static final String MAX_TTL_ENV = "UUFI_AUTH_MAX_TTL_SEC";
  public static final String ALLOWED_PRINCIPALS_ENV = "UUFI_ALLOWED_PRINCIPALS";
  public static final String JWKS_DIR_ENV = "UUFI_JWKS_DIR";

  public static final int MAX_TOKEN_LENGTH = 1024;
  public static final int MAX_PRINCIPAL_LENGTH = 128;
  public static final int MIN_RSA_KEY_BITS = 2048;
  public static final long MAX_TTL_LIMIT_SEC = 3600;
  public static final Duration DEFAULT_MAX_TTL = Duration.ofSeconds(900);
  public static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
  public static final String GOOGLE_JWKS_URL_PREFIX =
      "https://www.googleapis.com/service_accounts/v1/metadata/jwk/";

  static final Duration DEFAULT_GOOGLE_CACHE_TTL = Duration.ofSeconds(300);
  static final Duration MIN_GOOGLE_CACHE_TTL = Duration.ofSeconds(30);
  static final Duration MAX_GOOGLE_CACHE_TTL = Duration.ofSeconds(3600);
  static final Duration UNKNOWN_KID_COOLDOWN = Duration.ofSeconds(60);
  static final Duration LOCAL_CACHE_TTL = Duration.ofSeconds(5);
  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);

  private static final String ALGORITHM = "RS256";
  private static final String TOKEN_TYPE = "JWT";
  private static final String SIGNATURE_ALGORITHM = "SHA256withRSA";
  private static final String JWKS_FILE_SUFFIX = ".jwks.json";
  private static final Set<String> PRIVATE_JWK_FIELDS =
      Set.of("d", "p", "q", "dp", "dq", "qi", "oth");

  private static final Pattern SNAKE_CASE_PRINCIPAL =
      Pattern.compile("^[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  private static final Pattern SERVICE_ACCOUNT_PRINCIPAL = Pattern.compile(
      "^[a-z0-9][a-z0-9._-]*@[a-z0-9]([a-z0-9-]*[a-z0-9])?"
          + "(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*\\.gserviceaccount\\.com$");
  private static final Pattern MAX_AGE_PATTERN =
      Pattern.compile("(?:^|,\\s*)max-age\\s*=\\s*(\\d+)(?:\\s*,|$)", Pattern.CASE_INSENSITIVE);

  private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

  private final String expectedAudience;
  private final Duration maxTtl;
  private final boolean pubSubProtocol;
  private final Set<String> allowedServiceAccounts;
  private final @Nullable Path jwksDir;
  private final Clock clock;
  private final JwksFetcher jwksFetcher;

  private final ConcurrentHashMap<String, CachedGoogleJwks> googleCache = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Object> googleLocks = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, CachedLocalJwks> localCache = new ConcurrentHashMap<>();

  private UufiAuthenticator(String expectedAudience, Duration maxTtl, boolean pubSubProtocol,
      Set<String> allowedServiceAccounts, @Nullable Path jwksDir, Clock clock,
      JwksFetcher jwksFetcher) {
    this.expectedAudience = expectedAudience;
    this.maxTtl = maxTtl;
    this.pubSubProtocol = pubSubProtocol;
    this.allowedServiceAccounts = Collections.unmodifiableSet(
        new LinkedHashSet<>(allowedServiceAccounts));
    this.jwksDir = jwksDir;
    this.clock = requireNonNull(clock, "clock must not be null");
    this.jwksFetcher = requireNonNull(jwksFetcher, "jwksFetcher must not be null");
  }

  /**
   * Load the authenticator from process environment variables, failing fast on missing or invalid
   * configuration.
   *
   * @param pubSubProtocol whether the UUFI ingress transport is GCP Pub/Sub (restricts principals
   *     to {@code *.gserviceaccount.com} and requires {@link #ALLOWED_PRINCIPALS_ENV})
   * @throws IllegalStateException if required configuration is missing or invalid
   */
  public static UufiAuthenticator fromEnvironment(boolean pubSubProtocol) {
    return fromConfig(System.getenv(), pubSubProtocol, Clock.systemUTC(), defaultHttpFetcher());
  }

  /**
   * Create an authenticator from an explicit configuration map (for tests and controlled callers).
   */
  static UufiAuthenticator fromConfig(Map<String, String> env, boolean pubSubProtocol,
      Clock clock, JwksFetcher jwksFetcher) {
    requireNonNull(env, "env must not be null");
    String audience = trimmedOrNull(env.get(AUDIENCE_ENV));
    if (audience == null) {
      throw new IllegalStateException(
          AUDIENCE_ENV + " environment variable is required when UUFI is enabled");
    }

    final Duration maxTtl = parseMaxTtl(trimmedOrNull(env.get(MAX_TTL_ENV)));
    Set<String> allowedSas = parseAllowedPrincipals(
        trimmedOrNull(env.get(ALLOWED_PRINCIPALS_ENV)));

    String jwksDirRaw = trimmedOrNull(env.get(JWKS_DIR_ENV));
    Path jwksDir = null;
    if (jwksDirRaw != null) {
      jwksDir = Path.of(jwksDirRaw);
      if (!Files.isDirectory(jwksDir)) {
        throw new IllegalStateException(
            JWKS_DIR_ENV + " does not point to an existing directory: " + jwksDirRaw);
      }
    }

    if (pubSubProtocol && allowedSas.isEmpty()) {
      throw new IllegalStateException(
          ALLOWED_PRINCIPALS_ENV + " is required when UUFI is enabled on Pub/Sub");
    }
    if (allowedSas.isEmpty() && jwksDir == null) {
      throw new IllegalStateException(
          "At least one of " + ALLOWED_PRINCIPALS_ENV + " or " + JWKS_DIR_ENV
              + " is required when UUFI is enabled");
    }
    return new UufiAuthenticator(
        audience, maxTtl, pubSubProtocol, allowedSas, jwksDir, clock, jwksFetcher);
  }

  private static Duration parseMaxTtl(@Nullable String raw) {
    if (raw == null) {
      return DEFAULT_MAX_TTL;
    }
    final long seconds;
    try {
      seconds = Long.parseLong(raw);
    } catch (NumberFormatException e) {
      throw new IllegalStateException(
          "Invalid " + MAX_TTL_ENV + ": must be an integer in [1, " + (MAX_TTL_LIMIT_SEC - 1)
              + "]", e);
    }
    if (seconds < 1 || seconds >= MAX_TTL_LIMIT_SEC) {
      throw new IllegalStateException(
          "Invalid " + MAX_TTL_ENV + ": must be in [1, " + (MAX_TTL_LIMIT_SEC - 1)
              + "] (got " + seconds + ")");
    }
    return Duration.ofSeconds(seconds);
  }

  private static Set<String> parseAllowedPrincipals(@Nullable String raw) {
    if (raw == null) {
      return Set.of();
    }
    Set<String> result = new LinkedHashSet<>();
    for (String part : raw.split(",", -1)) {
      String entry = part.trim();
      if (!isServiceAccountPrincipal(entry)) {
        throw new IllegalStateException(
            "Invalid entry in " + ALLOWED_PRINCIPALS_ENV
                + ": expected canonical *.gserviceaccount.com email, got '" + entry + "'");
      }
      result.add(entry);
    }
    return result;
  }

  private static @Nullable String trimmedOrNull(@Nullable String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  /**
   * Return whether {@code principal} is a canonical lowercase GCP service account email ending in
   * {@code .gserviceaccount.com}, at most {@link #MAX_PRINCIPAL_LENGTH} characters.
   */
  public static boolean isServiceAccountPrincipal(@Nullable String principal) {
    if (Strings.isNullOrEmpty(principal) || principal.length() > MAX_PRINCIPAL_LENGTH) {
      return false;
    }
    return SERVICE_ACCOUNT_PRINCIPAL.matcher(principal).matches();
  }

  /**
   * Return whether {@code principal} is a canonical lowercase {@code snake_case} identifier, at
   * most {@link #MAX_PRINCIPAL_LENGTH} characters.
   */
  public static boolean isSnakeCasePrincipal(@Nullable String principal) {
    if (Strings.isNullOrEmpty(principal) || principal.length() > MAX_PRINCIPAL_LENGTH) {
      return false;
    }
    return SNAKE_CASE_PRINCIPAL.matcher(principal).matches();
  }

  /**
   * Return whether {@code principal} matches the canonical UUFI principal format (lowercase GCP
   * service account email or lowercase {@code snake_case} identifier, at most 128 characters).
   */
  public static boolean isCanonicalPrincipal(@Nullable String principal) {
    return isSnakeCasePrincipal(principal) || isServiceAccountPrincipal(principal);
  }

  /**
   * Convert a canonical UUFI {@code principal} into its path-safe transport slug ({@code @} mapped
   * to {@code ~}).
   */
  public static String toSlug(String principal) {
    if (!isCanonicalPrincipal(principal)) {
      throw new IllegalArgumentException("Invalid canonical UUFI principal: " + principal);
    }
    return principal.replace('@', '~');
  }

  /**
   * Convert a transport slug back into its canonical UUFI {@code principal} ({@code ~} mapped to
   * {@code @}), rejecting invalid slugs.
   */
  public static String fromSlug(@Nullable String slug) {
    if (Strings.isNullOrEmpty(slug) || slug.indexOf('@') >= 0) {
      throw new IllegalArgumentException("Invalid UUFI principal slug: " + slug);
    }
    String principal = slug.replace('~', '@');
    if (!isCanonicalPrincipal(principal)) {
      throw new IllegalArgumentException("Invalid UUFI principal slug: " + slug);
    }
    return principal;
  }

  /**
   * Verify an inbound compact RS256 JWT against {@code expectedPrincipal}. Returned reasons never
   * include the raw token value.
   */
  public VerificationOutcome verify(@Nullable String token, String expectedPrincipal) {
    boolean isServiceAccount = isServiceAccountPrincipal(expectedPrincipal);
    boolean isSnakeCase = !isServiceAccount && isSnakeCasePrincipal(expectedPrincipal);
    if (!isServiceAccount && !isSnakeCase) {
      return VerificationOutcome.invalid("invalid expected principal");
    }
    if (pubSubProtocol && !isServiceAccount) {
      return VerificationOutcome.invalid("non-service-account principal disallowed on Pub/Sub");
    }
    if (isServiceAccount && !allowedServiceAccounts.contains(expectedPrincipal)) {
      return VerificationOutcome.invalid("principal not in allowed set");
    }
    if (isSnakeCase && jwksDir == null) {
      return VerificationOutcome.invalid("principal not in allowed set");
    }

    if (Strings.isNullOrEmpty(token)) {
      return VerificationOutcome.invalid("missing authToken");
    }
    if (token.length() > MAX_TOKEN_LENGTH) {
      return VerificationOutcome.invalid("authToken exceeds max length");
    }
    if (!isPrintableAscii(token)) {
      return VerificationOutcome.invalid("authToken contains non-ASCII characters");
    }

    String[] parts = token.split("\\.", -1);
    if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
      return VerificationOutcome.invalid("malformed authToken");
    }

    final byte[] headerBytes;
    final byte[] payloadBytes;
    final byte[] providedSig;
    try {
      headerBytes = URL_DECODER.decode(parts[0]);
      payloadBytes = URL_DECODER.decode(parts[1]);
      providedSig = URL_DECODER.decode(parts[2]);
    } catch (IllegalArgumentException e) {
      return VerificationOutcome.invalid("malformed authToken encoding");
    }

    final JsonNode header;
    try {
      header = JsonUtil.OBJECT_MAPPER.readTree(headerBytes);
    } catch (Exception e) {
      return VerificationOutcome.invalid("malformed authToken header");
    }
    if (header == null || !header.isObject()) {
      return VerificationOutcome.invalid("malformed authToken header");
    }
    if (!ALGORITHM.equals(textClaim(header, "alg"))) {
      return VerificationOutcome.invalid("unsupported authToken algorithm");
    }
    if (header.has("typ") && !TOKEN_TYPE.equals(textClaim(header, "typ"))) {
      return VerificationOutcome.invalid("unsupported authToken type");
    }
    String kid = textClaim(header, "kid");
    if (Strings.isNullOrEmpty(kid) || kid.isBlank()) {
      return VerificationOutcome.invalid("missing authToken kid");
    }

    KeyLookup lookup = isServiceAccount
        ? resolveGoogleKey(expectedPrincipal, kid)
        : resolveLocalKey(expectedPrincipal, kid);
    if (lookup.key() == null) {
      return VerificationOutcome.invalid(lookup.reason());
    }

    if (!verifyRsaSignature(lookup.key(), (parts[0] + "." + parts[1]).getBytes(US_ASCII),
        providedSig)) {
      return VerificationOutcome.invalid("invalid authToken signature");
    }

    final JsonNode claims;
    try {
      claims = JsonUtil.OBJECT_MAPPER.readTree(payloadBytes);
    } catch (Exception e) {
      return VerificationOutcome.invalid("malformed authToken claims");
    }
    if (claims == null || !claims.isObject()) {
      return VerificationOutcome.invalid("malformed authToken structure");
    }
    if (!expectedPrincipal.equals(textClaim(claims, "iss"))) {
      return VerificationOutcome.invalid("authToken issuer mismatch");
    }
    if (!expectedAudience.equals(textClaim(claims, "aud"))) {
      return VerificationOutcome.invalid("authToken audience mismatch");
    }

    Long iat = longClaim(claims, "iat");
    Long exp = longClaim(claims, "exp");
    if (iat == null || exp == null || iat < 0 || exp <= iat) {
      return VerificationOutcome.invalid("invalid authToken timestamps");
    }
    if (exp - iat > maxTtl.getSeconds()) {
      return VerificationOutcome.invalid("authToken lifetime exceeds max_ttl");
    }

    long now = clock.instant().getEpochSecond();
    long skew = CLOCK_SKEW.getSeconds();
    if (iat > now + skew) {
      return VerificationOutcome.invalid("authToken issued in the future");
    }
    if (now > exp + skew) {
      return new VerificationOutcome(Status.EXPIRED, "authToken expired");
    }
    return new VerificationOutcome(Status.VALID, "ok");
  }

  private KeyLookup resolveGoogleKey(String principal, String kid) {
    Instant now = clock.instant();
    CachedGoogleJwks cached = googleCache.get(principal);
    if (cached != null && now.isBefore(cached.expiresAt())) {
      RSAPublicKey key = cached.keys().get(kid);
      if (key != null) {
        return KeyLookup.found(key);
      }
      if (Duration.between(cached.lastRefreshAttempt(), now).compareTo(UNKNOWN_KID_COOLDOWN) < 0) {
        return KeyLookup.missing("unknown authToken kid");
      }
    }

    Object lock = googleLocks.computeIfAbsent(principal, ignored -> new Object());
    synchronized (lock) {
      now = clock.instant();
      cached = googleCache.get(principal);
      boolean unexpired = cached != null && now.isBefore(cached.expiresAt());
      if (unexpired) {
        RSAPublicKey key = cached.keys().get(kid);
        if (key != null) {
          return KeyLookup.found(key);
        }
        if (Duration.between(cached.lastRefreshAttempt(), now)
            .compareTo(UNKNOWN_KID_COOLDOWN) < 0) {
          return KeyLookup.missing("unknown authToken kid");
        }
      }

      URI uri = URI.create(GOOGLE_JWKS_URL_PREFIX + principal);
      try {
        JwksResponse response = jwksFetcher.fetch(uri);
        Map<String, RSAPublicKey> keys = parseJwks(response.body());
        Duration ttl = parseCacheControlMaxAge(response.cacheControl());
        googleCache.put(principal, new CachedGoogleJwks(keys, now.plus(ttl), now));
        RSAPublicKey key = keys.get(kid);
        return key != null ? KeyLookup.found(key) : KeyLookup.missing("unknown authToken kid");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        if (unexpired) {
          googleCache.put(principal,
              new CachedGoogleJwks(cached.keys(), cached.expiresAt(), now));
        }
        return KeyLookup.missing("failed to fetch principal JWKS");
      } catch (Exception e) {
        if (unexpired) {
          googleCache.put(principal,
              new CachedGoogleJwks(cached.keys(), cached.expiresAt(), now));
        }
        return KeyLookup.missing("failed to fetch principal JWKS");
      }
    }
  }

  private KeyLookup resolveLocalKey(String principal, String kid) {
    if (jwksDir == null) {
      return KeyLookup.missing("principal not in allowed set");
    }
    Path file = jwksDir.resolve(principal + JWKS_FILE_SUFFIX);
    if (!Files.isRegularFile(file)) {
      localCache.remove(principal);
      return KeyLookup.missing("principal not in allowed set");
    }
    Instant now = clock.instant();
    final FileTime mtime;
    try {
      mtime = Files.getLastModifiedTime(file);
    } catch (IOException e) {
      localCache.remove(principal);
      return KeyLookup.missing("principal not in allowed set");
    }
    CachedLocalJwks cached = localCache.get(principal);
    if (cached != null && cached.mtime().equals(mtime) && now.isBefore(cached.expiresAt())) {
      RSAPublicKey key = cached.keys().get(kid);
      return key != null ? KeyLookup.found(key) : KeyLookup.missing("unknown authToken kid");
    }
    try {
      String json = Files.readString(file, UTF_8);
      Map<String, RSAPublicKey> keys = parseJwks(json);
      localCache.put(principal, new CachedLocalJwks(keys, mtime, now.plus(LOCAL_CACHE_TTL)));
      RSAPublicKey key = keys.get(kid);
      return key != null ? KeyLookup.found(key) : KeyLookup.missing("unknown authToken kid");
    } catch (Exception e) {
      localCache.remove(principal);
      return KeyLookup.missing("failed to load principal JWKS");
    }
  }

  /**
   * Parse a JWKS JSON document containing public RSA keys (at least {@link #MIN_RSA_KEY_BITS}
   * bits), rejecting any private-key fields or non-RSA entries.
   */
  static Map<String, RSAPublicKey> parseJwks(String json) {
    final JsonNode root;
    try {
      root = JsonUtil.OBJECT_MAPPER.readTree(json);
    } catch (Exception e) {
      throw new IllegalArgumentException("Invalid JWKS JSON", e);
    }
    if (root == null || !root.isObject()) {
      throw new IllegalArgumentException("JWKS must be a JSON object");
    }
    JsonNode keysNode = root.get("keys");
    if (keysNode == null || !keysNode.isArray()) {
      throw new IllegalArgumentException("JWKS missing 'keys' array");
    }

    final KeyFactory keyFactory;
    try {
      keyFactory = KeyFactory.getInstance("RSA");
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("RSA KeyFactory unavailable", e);
    }

    Map<String, RSAPublicKey> keys = new LinkedHashMap<>();
    for (JsonNode entry : keysNode) {
      if (entry == null || !entry.isObject()) {
        throw new IllegalArgumentException("JWKS entry must be a JSON object");
      }
      for (String privateField : PRIVATE_JWK_FIELDS) {
        if (entry.has(privateField)) {
          throw new IllegalArgumentException(
              "JWKS entry contains forbidden private-key field: " + privateField);
        }
      }
      if (!"RSA".equals(textClaim(entry, "kty"))) {
        throw new IllegalArgumentException("JWKS entry must have kty=RSA");
      }
      if (entry.has("alg") && !ALGORITHM.equals(textClaim(entry, "alg"))) {
        throw new IllegalArgumentException("JWKS entry has unsupported alg");
      }
      if (entry.has("use") && !"sig".equals(textClaim(entry, "use"))) {
        throw new IllegalArgumentException("JWKS entry has unsupported use");
      }
      String kid = textClaim(entry, "kid");
      String n = textClaim(entry, "n");
      String e = textClaim(entry, "e");
      if (Strings.isNullOrEmpty(kid) || kid.isBlank()
          || Strings.isNullOrEmpty(n) || n.isBlank()
          || Strings.isNullOrEmpty(e) || e.isBlank()) {
        throw new IllegalArgumentException("JWKS entry requires non-empty kid, n, and e");
      }
      final BigInteger modulus;
      final BigInteger exponent;
      try {
        modulus = new BigInteger(1, URL_DECODER.decode(n));
        exponent = new BigInteger(1, URL_DECODER.decode(e));
      } catch (IllegalArgumentException ex) {
        throw new IllegalArgumentException("JWKS entry has invalid base64url n/e", ex);
      }
      if (modulus.bitLength() < MIN_RSA_KEY_BITS) {
        throw new IllegalArgumentException(
            "JWKS RSA modulus must be at least " + MIN_RSA_KEY_BITS + " bits (got "
                + modulus.bitLength() + ")");
      }
      if (exponent.signum() <= 0) {
        throw new IllegalArgumentException("JWKS RSA exponent must be positive");
      }
      try {
        RSAPublicKey pubKey = (RSAPublicKey) keyFactory.generatePublic(
            new RSAPublicKeySpec(modulus, exponent));
        keys.put(kid, pubKey);
      } catch (GeneralSecurityException ex) {
        throw new IllegalArgumentException("Invalid RSA public key in JWKS", ex);
      }
    }
    return Collections.unmodifiableMap(keys);
  }

  static Duration parseCacheControlMaxAge(@Nullable String cacheControl) {
    if (Strings.isNullOrEmpty(cacheControl)) {
      return DEFAULT_GOOGLE_CACHE_TTL;
    }
    Matcher matcher = MAX_AGE_PATTERN.matcher(cacheControl.trim());
    if (!matcher.find()) {
      return DEFAULT_GOOGLE_CACHE_TTL;
    }
    try {
      long seconds = Long.parseLong(matcher.group(1));
      long clamped = Math.max(MIN_GOOGLE_CACHE_TTL.getSeconds(),
          Math.min(MAX_GOOGLE_CACHE_TTL.getSeconds(), seconds));
      return Duration.ofSeconds(clamped);
    } catch (NumberFormatException e) {
      return MAX_GOOGLE_CACHE_TTL;
    }
  }

  private static boolean verifyRsaSignature(RSAPublicKey key, byte[] signingInput,
      byte[] signatureBytes) {
    try {
      Signature verifier = Signature.getInstance(SIGNATURE_ALGORITHM);
      verifier.initVerify(key);
      verifier.update(signingInput);
      return verifier.verify(signatureBytes);
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  private static boolean isPrintableAscii(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < 0x20 || c > 0x7e) {
        return false;
      }
    }
    return true;
  }

  private static @Nullable String textClaim(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return (value != null && value.isTextual()) ? value.asText() : null;
  }

  private static @Nullable Long longClaim(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return (value != null && value.isIntegralNumber() && value.canConvertToLong())
        ? value.longValue() : null;
  }

  private static JwksFetcher defaultHttpFetcher() {
    HttpClient client = HttpClient.newBuilder()
        .connectTimeout(HTTP_TIMEOUT)
        .followRedirects(Redirect.NEVER)
        .build();
    return uri -> {
      if (!"https".equalsIgnoreCase(uri.getScheme())) {
        throw new IOException("JWKS fetch requires HTTPS: " + uri);
      }
      HttpRequest request = HttpRequest.newBuilder(uri)
          .timeout(HTTP_TIMEOUT)
          .GET()
          .build();
      HttpResponse<String> response = client.send(
          request, HttpResponse.BodyHandlers.ofString(UTF_8));
      if (response.statusCode() != 200) {
        throw new IOException("JWKS fetch returned HTTP " + response.statusCode());
      }
      String cacheControl = response.headers().firstValue("Cache-Control").orElse(null);
      return new JwksResponse(response.body(), cacheControl);
    };
  }

  private record CachedGoogleJwks(Map<String, RSAPublicKey> keys, Instant expiresAt,
      Instant lastRefreshAttempt) {
  }

  private record CachedLocalJwks(Map<String, RSAPublicKey> keys, FileTime mtime,
      Instant expiresAt) {
  }

  private record KeyLookup(@Nullable RSAPublicKey key, String reason) {

    static KeyLookup found(RSAPublicKey key) {
      return new KeyLookup(key, "ok");
    }

    static KeyLookup missing(String reason) {
      return new KeyLookup(null, reason);
    }
  }

  /**
   * HTTP response payload and optional {@code Cache-Control} header from a JWKS fetch.
   */
  public record JwksResponse(String body, @Nullable String cacheControl) {
  }

  /**
   * Fetches a remote JWKS document over HTTPS.
   */
  @FunctionalInterface
  public interface JwksFetcher {
    JwksResponse fetch(URI uri) throws IOException, InterruptedException;
  }

  /**
   * Outcome status of verifying an inbound UUFI auth token.
   */
  public enum Status {
    VALID,
    EXPIRED,
    INVALID
  }

  /**
   * Verification status and non-sensitive diagnostic reason.
   */
  public record VerificationOutcome(Status status, String reason) {

    static VerificationOutcome invalid(String reason) {
      return new VerificationOutcome(Status.INVALID, reason);
    }
  }
}
