package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An artifact supplied as YAML is read into the model and rendered as the CEDAR JSON the CEE
 * consumes. A parser's rules decide what an unquoted scalar means, so these cases pin which rules
 * apply.
 */
final class JsonTest
{
  @Test void compact_and_full_yaml_preserve_the_vocabulary_pin_and_term_kinds()
  {
    for (String metadata : List.of("", "modelVersion: 1.6.0\nversion: 0.0.1\nstatus: draft\n")) {
      String yaml = """
          type: template
          name: Visit
          %schildren:
            - key: Diagnosis
              name: Diagnosis
              type: controlled-term-field
              configuration: {propertyIri: "https://example.org/diagnosis"}
              datatype: iri
              values:
                - type: ontology
                  vocabulary:
                    acronym: DOID
                    system: bioportal
                    name: Human Disease Ontology
                    iri: http://purl.obolibrary.org/obo/doid
                    serviceUri: https://example.org/service/DOID
                    version: {id: abc123, declaredVersion: "1.2"}
                - type: term
                  vocabulary:
                    acronym: DOID
                    system: bioportal
                  termIri: http://purl.obolibrary.org/obo/DOID_4
                  termLabel: disease
                - type: term
                  source: Study protocol
                  termIri: https://example.org/other
                  termLabel: Other
              actions:
                - action: delete
                  vocabulary:
                    acronym: DOID
                    system: bioportal
                    serviceUri: https://example.org/service/DOID
                  termIri: http://purl.obolibrary.org/obo/DOID_162
          """.formatted(metadata);
      var rules = Json.toObject(yaml).at("/properties/Diagnosis/_valueConstraints");
      assertEquals("http://purl.obolibrary.org/obo/doid", rules.at("/ontologies/0/iri").asText());
      assertEquals("https://example.org/service/DOID", rules.at("/ontologies/0/uri").asText());
      assertEquals("abc123", rules.at("/ontologies/0/version/id").asText());
      assertEquals("1.2", rules.at("/ontologies/0/version/declaredVersion").asText());
      assertEquals("OntologyClass", rules.at("/classes/0/type").asText());
      assertEquals("Value", rules.at("/classes/1/type").asText());
      assertEquals("https://example.org/service/DOID", rules.at("/actions/0/sourceUri").asText());
    }
  }

  @Test void typed_boolean_yaml_preserves_native_answers_and_blank()
  {
    for (String value : List.of("false", "true", "null")) {
      String yaml = instanceWithValue(value).replace("    value:", "    datatype: xsd:boolean\n    value:");
      assertEquals(value, Json.toObject(yaml).path("Answer").path("@value").toString());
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

  @Test void yaml_templates_keep_child_property_iris_and_never_gain_any()
  {
    String expanded = """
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
        """;
    assertEquals("https://schema.org/name",
        Json.toObject(expanded).at("/properties/@context/properties/title/enum/0").asText());

    // The expanded form states every child's property IRI. The compact form leaves them out, and
    // displaying it must not invent one.
    String unmapped = expanded.replace("    configuration:\n      propertyIri: \"https://schema.org/name\"\n", "");
    String refusal = assertThrows(RuntimeException.class, () -> Json.toObject(unmapped)).getMessage();
    assertTrue(refusal.contains("title"), refusal);
    String compact = unmapped.replace("modelVersion: 1.6.0\nversion: 0.0.1\nstatus: draft\n", "");
    assertTrue(Json.toObject(compact).at("/properties/@context/properties/title").isMissingNode());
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
        attributeGroups:
          Custom:
            color:
              value: "blue"
              propertyIri: "https://example.org/color"
            size:
              propertyIri: "https://example.org/size"
        """;
    ObjectNode templateJson = Json.toObject(templateYaml);
    ObjectNode instanceJson = Json.instanceToObject(instanceYaml, templateJson);

    assertEquals("Alpha", instanceJson.path("title").path("@value").asText());
    assertEquals("https://schema.org/name", instanceJson.path("@context").path("title").asText());
    assertEquals("https://schema.metadatacenter.org/properties/11111111-1111-4111-8111-111111111111",
        instanceJson.path("@context").path("empty_field").asText());
    assertEquals("https://example.org/color", instanceJson.path("@context").path("color").asText());
    assertEquals("blue", instanceJson.path("color").path("@value").asText());
    assertEquals("https://example.org/size", instanceJson.at("/@context/size").asText());
    assertEquals("size", instanceJson.at("/Custom/1").asText());
    org.junit.jupiter.api.Assertions.assertTrue(instanceJson.at("/size/@value").isNull());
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
