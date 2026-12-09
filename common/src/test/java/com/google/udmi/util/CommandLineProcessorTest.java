package com.google.udmi.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * Unit tests for {@link CommandLineProcessor}.
 */
public class CommandLineProcessorTest {

  private static class SampleTarget {

    private String reflectTopic;
    private String suffix;
    private boolean flag;

    @CommandLineOption(long_form = "--reflect_topic", arg_name = "topic",
        description = "Set PubSub reflect topic")
    private void setReflectTopic(String topic) {
      this.reflectTopic = topic;
    }

    @CommandLineOption(short_form = "-e", arg_name = "suffix", description = "Set suffix")
    private void setSuffix(String suffix) {
      this.suffix = suffix;
    }

    @CommandLineOption(long_form = "--verbose", description = "Enable verbose logging")
    private void setFlag() {
      this.flag = true;
    }
  }

  @Test
  public void testLongFormOptionWithValueAndPositionalArgs() {
    SampleTarget target = new SampleTarget();
    CommandLineProcessor processor = new CommandLineProcessor(target);
    List<String> args = new ArrayList<>(List.of(
        "--reflect_topic=udmi_reflect+zz-tri-fecta", "-e", "_0", "--verbose", "AHU-1", "AHU-2"));

    List<String> remaining = processor.processArgs(args);

    assertEquals("reflect_topic value", "udmi_reflect+zz-tri-fecta", target.reflectTopic);
    assertEquals("short option value", "_0", target.suffix);
    assertTrue("boolean long option", target.flag);
    assertEquals("positional args", List.of("AHU-1", "AHU-2"), remaining);
  }

  @Test
  public void testLongFormOptionMissingValueDoesNotInvoke() {
    SampleTarget target = new SampleTarget();
    CommandLineProcessor processor = new CommandLineProcessor(target);

    processor.processArgs(new ArrayList<>(List.of("--reflect_topic")));
    assertNull("missing value should not set reflect_topic", target.reflectTopic);

    processor.processArgs(new ArrayList<>(List.of("--reflect_topic=")));
    assertNull("empty value should not set reflect_topic", target.reflectTopic);
  }

  @Test
  public void testLongFormPrefixDoesNotMatchOtherOption() {
    SampleTarget target = new SampleTarget();
    CommandLineProcessor processor = new CommandLineProcessor(target);

    processor.processArgs(new ArrayList<>(List.of("--reflect_topic_extra=foo")));
    assertNull("unrecognized option prefix should not match", target.reflectTopic);
  }
}
