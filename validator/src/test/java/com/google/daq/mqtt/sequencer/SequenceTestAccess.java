package com.google.daq.mqtt.sequencer;

import java.util.AbstractMap.SimpleEntry;
import udmi.schema.Envelope.SubFolder;

/**
 * Package-private test accessor for {@link SequenceBase} static state.
 */
public final class SequenceTestAccess {

  private SequenceTestAccess() {
  }

  /**
   * Set the active sequencer facet for unit tests.
   */
  public static void setActiveFacet(SubFolder facetKey, String value) {
    SequenceBase.activeFacet = facetKey == null ? null : new SimpleEntry<>(facetKey, value);
  }
}
