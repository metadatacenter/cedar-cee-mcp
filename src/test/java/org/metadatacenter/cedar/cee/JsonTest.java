package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An artifact supplied as YAML is read into the model and rendered as the CEDAR JSON the CEE
 * consumes. A parser's rules decide what an unquoted scalar means, so these cases pin which rules
 * apply.
 */
final class JsonTest
{
  @Test void typed_boolean_yaml_is_native_or_refused_before_conversion()
  {
    for (String value : List.of("false", "true", "null")) {
      String yaml = instanceWithValue(value).replace("    value:", "    datatype: xsd:boolean\n    value:");
      if (org.metadatacenter.artifacts.model.yaml.YamlConstants.FIELD_TYPES.contains("boolean-field"))
        assertEquals(value, Json.toObject(yaml).path("Answer").path("@value").toString());
      else org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Json.toObject(yaml));
    }
  }

  @Test void typed_boolean_json_keeps_native_answers_and_blank()
  {
    for (String value : List.of("false", "true", "null")) {
      String json = "{\"Answer\":{\"@type\":\"xsd:boolean\",\"@value\":" + value + "}}";
      assertEquals(json, Json.compact(Json.toObject(json)));
    }
  }

  private static String instanceWithValue(String spelling)
  {
    return "type: instance\nname: X\nisBasedOn: \"https://repo.metadatacenter.org/templates/abc\"\n"
        + "children:\n  Answer:\n    value: " + spelling + "\n";
  }

  /**
   * An unquoted instance value reaches the CEE as CEDAR's parser reads it. SnakeYAML's YAML 1.1
   * resolver took yes, on, no and off for booleans, 1_000 and 0b1010 for integers and 1:20 for the
   * sexagesimal 80. Under the YAML 1.2 core schema none of them is a number or a boolean.
   */
  @Test void an_unquoted_instance_value_is_resolved_as_yaml_1_2_core()
  {
    for (String spelling : List.of("yes", "on", "no", "off", "1_000", "0b1010", "1:20")) {
      ObjectNode json = Json.toObject(instanceWithValue(spelling));
      assertEquals(spelling, json.path("Answer").path("@value").asText(), spelling);
    }
  }

  /**
   * An unquoted instance value reaches the CEE as the string it was written as. The YAML 1.2 core
   * schema reads 007 and 010 as integers, 1e3 as a float and True as a boolean, but a field's value
   * is a string, so the CEE receives the source text of each. A ZIP code of 007 is not 7.
   */
  @Test void an_unquoted_instance_value_keeps_the_text_it_was_written_as()
  {
    for (String spelling : List.of("007", "010", "0x1F", "0o17", "1e3", "+1", ".5", "-0", "True", "FALSE",
        "2026-01-02")) {
      ObjectNode json = Json.toObject(instanceWithValue(spelling));
      assertEquals(TextNode.valueOf(spelling), json.path("Answer").path("@value"), spelling);
    }
  }

  @Test void expanded_yaml_template_preserves_child_property_iris_without_minting()
  {
    String yaml = """
        type: template
        name: Study
        modelVersion: 1.6.0
        version: 0.0.1
        status: draft
        children:
          - key: title
            type: text-field
            name: Title
            configuration:
              propertyIri: "https://schema.org/name"
          - key: notes
            type: text-field
            name: Notes
        """;
    ObjectNode json = Json.toObject(yaml);
    assertEquals("https://schema.org/name",
        json.path("properties").path("@context").path("properties").path("title").path("enum").get(0).asText());
    org.junit.jupiter.api.Assertions.assertTrue(
        json.path("properties").path("@context").path("properties").path("notes").isMissingNode(),
        "CEE view/fill must not mint missing property IRIs during read/render");
  }

  @Test void sparse_yaml_instance_carries_template_property_iris_and_dynamic_attributes()
  {
    String templateYaml = """
        type: template
        name: Study
        id: "https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001"
        modelVersion: 1.6.0
        version: 0.0.1
        status: draft
        children:
          - key: title
            type: text-field
            name: Title
            configuration:
              propertyIri: "https://schema.org/name"
          - key: empty_field
            type: text-field
            name: Empty
            configuration:
              propertyIri: "https://schema.metadatacenter.org/properties/11111111-1111-4111-8111-111111111111"
          - key: Custom
            type: attribute-value-field
            name: Custom
        """;
    String instanceYaml = """
        type: instance
        name: Study 1
        isBasedOn: "https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001"
        children:
          title:
            value: "Alpha"
        Custom:
          color:
            value: "blue"
            propertyIri: "https://example.org/color"
        """;
    ObjectNode templateJson = Json.toObject(templateYaml);
    ObjectNode instanceJson = Json.instanceToObject(instanceYaml, templateJson);

    assertEquals("Alpha", instanceJson.path("title").path("@value").asText());
    assertEquals("https://schema.org/name", instanceJson.path("@context").path("title").asText());
    assertEquals("https://schema.metadatacenter.org/properties/11111111-1111-4111-8111-111111111111",
        instanceJson.path("@context").path("empty_field").asText());
    assertEquals("https://example.org/color", instanceJson.path("@context").path("color").asText());
    assertEquals("blue", instanceJson.path("color").path("@value").asText());
  }

  @Test void conflicting_instance_property_iri_is_rejected()
  {
    String templateYaml = """
        type: template
        name: Study
        id: "https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001"
        modelVersion: 1.6.0
        version: 0.0.1
        status: draft
        children:
          - key: title
            type: text-field
            name: Title
            configuration:
              propertyIri: "https://schema.org/name"
        """;
    ObjectNode templateJson = Json.toObject(templateYaml);
    String conflictingInstanceJson = """
        {
          "@context": {
            "title": "https://example.org/different-title"
          },
          "schema:isBasedOn": "https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001",
          "schema:name": "Study 1",
          "title": { "@value": "Alpha" }
        }
        """;
    IllegalArgumentException err = org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> Json.instanceToObject(conflictingInstanceJson, templateJson));
    org.junit.jupiter.api.Assertions.assertTrue(err.getMessage().contains("conflicting property IRI"),
        err.getMessage());
  }
}
