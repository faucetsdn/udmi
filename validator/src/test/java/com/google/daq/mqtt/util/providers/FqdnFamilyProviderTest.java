package com.google.daq.mqtt.util.providers;

import static com.google.udmi.util.GeneralUtils.CSV_JOINER;
import static com.google.udmi.util.GeneralUtils.catchToMessage;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.common.collect.ImmutableSet;
import com.google.udmi.util.GeneralUtils;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/**
 * Basic tests for the fqdn family provider.
 */
public class FqdnFamilyProviderTest {

  public static final Set<String> GOOD_ADDRS = ImmutableSet.of(
      "example.com",
      "sub.domain.co.uk",
      "a.b.c.d.e.f.g.org",
      "test-ing.com",
      "zz-tri-fecta-bms-7.lon.bosiot.in.goog",
      "sensor-1.local",
      "plc-01.bms.lan",
      "xn--fsqu00a.com", // Punycode for internationalized domain
      "example.xn--fiqs8s" // Punycode TLD
  );
  public static final Set<String> BAD_ADDRS = ImmutableSet.of(
      "",
      "Example.com",         // Uppercase
      "-example.com",        // Starts with hyphen
      "example-.com",        // Ends with hyphen
      "example.-sub.com",    // Label starts with hyphen
      "example.com-",        // TLD ends with hyphen
      "example.xn--ab-",     // Punycode TLD ends with hyphen
      "example..com",        // Double dot
      "example.c",           // TLD too short
      "example.com.",        // Trailing dot not allowed
      "zz-tri-fecta-bms-7.lon.bosiot.in.goog.", // Trailing dot not allowed
      ".example.com",        // Leading dot is a network suffix, not an addr
      "localhost",           // Single label without TLD
      "1.2.3.4"              // Looks like an IP
  );

  public static final Set<String> GOOD_NETWORKS = ImmutableSet.of(
      ".example.com",
      ".google.com",
      ".local",
      ".bms.lan",
      ".sub.domain.co.uk",
      ".xn--fsqu00a.com",
      ".xn--fiqs8s"
  );
  public static final Set<String> BAD_NETWORKS = ImmutableSet.of(
      "",
      ".",
      "example.com",         // Missing leading dot
      "*.example.com",       // Wildcard asterisk not allowed
      ".example.com.",       // Trailing dot not allowed
      ".Example.com",        // Uppercase
      ".-example.com",       // Label starts with hyphen
      ".c",                  // TLD too short
      ".123",                // Numeric TLD
      ".xn--ab-"             // Punycode TLD ends with hyphen
  );

  public static final Set<String> GOOD_REFERENCES = ImmutableSet.of(
      "fqdn://example.com",
      "fqdn://example.com:80",
      "fqdn://sub.domain.co.uk:443"
  );
  public static final Set<String> BAD_REFERENCES = ImmutableSet.of(
      "fqdn://-example.com:80",            // Invalid FQDN
      "fqdn://example.com:99999",          // Invalid port
      "fqdn:/network/example.com:99999",   // Networks not supported
      "http://example.com:80"              // Wrong scheme
  );

  private final FqdnFamilyProvider provider = new FqdnFamilyProvider();

  private String validate(Runnable validator) {
    return catchToMessage(validator);
  }

  @Test
  public void fqdn_addr_validation() {
    List<String> goodErrors = GOOD_ADDRS.stream()
        .map(addr -> validate(() -> provider.validateAddr(addr)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected addr errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());

    List<String> badErrors = BAD_ADDRS.stream()
        .map(addr -> validate(() -> provider.validateAddr(addr)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Not enough validation errors for addrs", BAD_ADDRS.size(), badErrors.size());
  }

  @Test
  public void fqdn_network_validation() {
    List<String> goodErrors = GOOD_NETWORKS.stream()
        .map(net -> validate(() -> provider.validateNetwork(net)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected network errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());

    List<String> badErrors = BAD_NETWORKS.stream()
        .map(net -> validate(() -> provider.validateNetwork(net)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Not enough validation errors for networks",
        BAD_NETWORKS.size(), badErrors.size());
  }

  @Test
  public void fqdn_ref_validation() {
    List<String> goodErrors = GOOD_REFERENCES.stream()
        .map(ref -> validate(() -> provider.validateUrl(ref)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertTrue("Unexpected ref errors: " + CSV_JOINER.join(goodErrors), goodErrors.isEmpty());

    List<String> badErrors = BAD_REFERENCES.stream()
        .map(ref -> validate(() -> provider.validateUrl(ref)))
        .filter(GeneralUtils::isNotEmpty).toList();
    assertEquals("Not enough validation errors for refs", BAD_REFERENCES.size(), badErrors.size());
  }
}