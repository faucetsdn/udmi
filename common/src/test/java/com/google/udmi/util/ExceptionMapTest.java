package com.google.udmi.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.udmi.util.ExceptionMap.ErrorTree;
import com.google.udmi.util.ExceptionMap.ExceptionCategory;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Unit tests for {@link ExceptionMap} aggregation and formatting.
 */
public class ExceptionMapTest {

  @Test
  public void putFlattensUnmodifiableAndNestedExceptionLists() {
    ExceptionMap map = new ExceptionMap("Warnings");
    List<Exception> unmodifiable = Stream.of("first", "second")
        .map(msg -> (Exception) new IllegalArgumentException(msg))
        .toList();
    map.put(ExceptionCategory.validation, new ExceptionList(unmodifiable));
    map.put(ExceptionCategory.validation, new ExceptionList(List.of(
        new RuntimeException("third"), new RuntimeException("fourth"))));
    map.put(ExceptionCategory.validation, new RuntimeException("fifth"));

    ErrorTree validation = ExceptionMap.format(map).children.get("validation");
    assertNotNull(validation);
    assertEquals("List of 5 exceptions", validation.message);
    String rendered = validation.asString();
    for (String expected : List.of("first", "second", "third", "fourth", "fifth")) {
      assertTrue("Missing " + expected + " in:\n" + rendered, rendered.contains(expected));
    }
    assertFalse("Nested ExceptionList should be flattened",
        rendered.contains("List of 2 exceptions"));
  }

  @Test
  public void putAndFormatHandleNullAndDuplicateMessages() {
    ExceptionMap map = new ExceptionMap("Errors");
    map.put(ExceptionCategory.schema, new RuntimeException());
    map.put(ExceptionCategory.schema, new RuntimeException());

    ExceptionMap firstFiles = new ExceptionMap("expected files mismatch");
    firstFiles.put(ExceptionCategory.missing, new RuntimeException("Missing files: [a.pem]"));
    ExceptionMap secondFiles = new ExceptionMap("expected files mismatch");
    secondFiles.put(ExceptionCategory.extra, new RuntimeException("Extra files: [b.txt]"));
    map.put(ExceptionCategory.files, firstFiles);
    map.put(ExceptionCategory.files, secondFiles);

    ErrorTree root = ExceptionMap.format(map);
    ErrorTree schema = root.children.get("schema");
    assertEquals(2, schema.children.size());
    String schemaRendered = schema.asString();
    assertEquals("Expected two plain class-name lines:\n" + schemaRendered, 2,
        schemaRendered.lines().filter(l -> l.trim().equals("java.lang.RuntimeException")).count());
    assertFalse(schemaRendered.contains(": "));
    String filesRendered = root.children.get("files").asString();
    assertTrue(filesRendered.contains("Missing files: [a.pem]"));
    assertTrue(filesRendered.contains("Extra files: [b.txt]"));
  }

  @Test
  public void formatHandlesValidationExceptionBlankAndDuplicateMessages() {
    ValidationException nullFirst = new ValidationException(null);
    ValidationException nullSecond = new ValidationException(null);
    ValidationException empty = new ValidationException("");
    ValidationException whitespace = new ValidationException("  \n  ");
    ValidationException dupFirst = new ValidationException("  duplicate  ");
    ValidationException dupSecond = new ValidationException("duplicate");
    ValidationException parent = new ValidationException("6 schema violations found",
        ImmutableList.of(nullFirst, nullSecond, empty, whitespace, dupFirst, dupSecond));

    ErrorTree tree = ExceptionMap.format(parent);
    String className = ValidationException.class.getName();
    assertEquals(6, tree.children.size());
    assertTrue(tree.children.containsKey(className));
    assertTrue(tree.children.containsKey(className + " (2)"));
    assertTrue(tree.children.containsKey(className + " (3)"));
    assertTrue(tree.children.containsKey(className + " (4)"));
    assertTrue(tree.children.containsKey("duplicate"));
    assertTrue(tree.children.containsKey("duplicate (2)"));

    String rendered = tree.asString();
    assertEquals("Expected four plain class-name lines:\n" + rendered, 4,
        rendered.lines().filter(l -> l.equals("  " + className)).count());
    assertEquals("Expected two duplicate lines:\n" + rendered, 2,
        rendered.lines().filter(l -> l.equals("  duplicate")).count());
    assertFalse("No trailing colon-space or raw blank lines:\n" + rendered,
        rendered.contains(className + ":") || rendered.lines().anyMatch(String::isBlank));
  }

  @Test
  public void exceptionListTrimsKeysAndPutIgnoresNull() {
    ExceptionMap map = new ExceptionMap("Warnings");
    map.put(ExceptionCategory.validation, null);
    assertTrue(map.isEmpty());

    map.put(ExceptionCategory.validation, new RuntimeException("  dup  "));
    map.put(ExceptionCategory.validation, null);
    ErrorTree single = ExceptionMap.format(map).children.get("validation");
    assertEquals("dup", single.message);

    map.put(ExceptionCategory.validation, new RuntimeException("dup\n"));
    map.put(ExceptionCategory.validation, new RuntimeException("  \n  "));
    ErrorTree list = ExceptionMap.format(map).children.get("validation");
    assertEquals(List.of("dup", "dup (2)", RuntimeException.class.getName()),
        List.copyOf(list.children.keySet()));
  }

  @Test
  public void purgePreservesSortedTreeMapOrder() {
    ExceptionList nested = new ExceptionList(List.of(
        new RuntimeException("zeta"),
        new RuntimeException("alpha"),
        new RuntimeException("skip-me"),
        new RuntimeException("middle")));
    ExceptionMap map = new ExceptionMap("Errors");
    map.put(ExceptionCategory.validation, nested);
    map.put(ExceptionCategory.credentials, new RuntimeException("bad key"));
    map.put(ExceptionCategory.files, new RuntimeException("skip-me"));

    ErrorTree tree = ExceptionMap.format(map);
    assertFalse(tree.purge(List.of(Pattern.compile("skip-me"))));
    assertTrue(tree.children instanceof TreeMap);
    assertEquals(List.of("credentials", "validation"), List.copyOf(tree.children.keySet()));

    ErrorTree validation = tree.children.get("validation");
    assertTrue(validation.children instanceof TreeMap);
    assertEquals(List.of("alpha", "middle", "zeta"), List.copyOf(validation.children.keySet()));

    assertTrue(tree.purge(List.of(Pattern.compile("alpha|middle|zeta|bad key"))));
    assertTrue(tree.children instanceof TreeMap);
    assertTrue(tree.children.isEmpty());
  }
}
