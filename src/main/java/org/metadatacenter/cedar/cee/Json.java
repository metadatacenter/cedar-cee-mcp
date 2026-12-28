package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.ElementInstanceArtifact;
import org.metadatacenter.artifacts.model.core.ElementSchemaArtifact;
import org.metadatacenter.artifacts.model.core.ParentInstanceArtifact;
import org.metadatacenter.artifacts.model.core.ParentSchemaArtifact;
import org.metadatacenter.artifacts.model.core.TemplateInstanceArtifact;
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.core.Version;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.artifacts.model.reader.YamlArtifactReader;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.model.ModelNodeNames;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parse/serialize helpers for artifacts crossing into the CEE. The CEE consumes CEDAR JSON, so an
 * artifact ends up as JSON before it is rendered — but a caller may supply its compact, read-only
 * YAML form (the JSON is large enough that handing it to an LLM is impractical), so
 * {@link #toObject} accepts either — YAML is read into the artifact model with
 * {@code cedar-artifact-library} and rendered to JSON. The populated instance still comes back
 * from the CEE as JSON-LD, exactly as the editor produced it.
 */
final class Json
{
  private static final ObjectMapper JACKSON = new ObjectMapper();
  private static final JsonArtifactReader JSON_READER = new JsonArtifactReader();
  private static final YamlArtifactReader COMPACT_YAML_READER = new YamlArtifactReader(true);
  private static final YamlArtifactReader EXPANDED_YAML_READER = new YamlArtifactReader(false);
  private static final JsonArtifactRenderer JSON_RENDERER = new JsonArtifactRenderer();

  private static YamlArtifactReader schemaReaderFor(LinkedHashMap<String, Object> map)
  {
    return map.containsKey("modelVersion") ? EXPANDED_YAML_READER : COMPACT_YAML_READER;
  }

  private Json() {}

  /**
   * Parse an artifact — YAML or JSON — into a CEDAR JSON {@code ObjectNode}. JSON is
   * parsed as-is; YAML is read into the artifact model and re-rendered to JSON, with the kind
   * taken from the YAML {@code type:} discriminator (anything that isn't template / element /
   * instance / element-instance is a field kind).
   */
  static ObjectNode toObject(String text)
  {
    if (looksLikeJson(text))
      return asObject(text);

    LinkedHashMap<String, Object> map = parseYamlMap(text);
    String type = map.get("type") == null ? "" : String.valueOf(map.get("type"));
    if (("instance".equals(type) || "element-instance".equals(type))
        && !org.metadatacenter.artifacts.model.yaml.YamlConstants.FIELD_TYPES.contains("boolean-field")
        && hasBooleanAnswer(map))
      throw new IllegalArgumentException("This reader cannot preserve Boolean answers. Supply CEDAR JSON.");
    if ("template".equals(type) && hasReference(map))
      throw new IllegalArgumentException("A YAML constraint names a revision without its effective rules. "
          + "Fetch the stored template with get_template and format: json.");
    return switch (type) {
      case "template" -> JSON_RENDERER.renderTemplateSchemaArtifact(schemaReaderFor(map).readTemplateSchemaArtifact(map));
      case "element" -> JSON_RENDERER.renderElementSchemaArtifact(schemaReaderFor(map).readElementSchemaArtifact(map));
      case "instance" -> JSON_RENDERER.renderTemplateInstanceArtifact(EXPANDED_YAML_READER.readTemplateInstanceArtifact(map));
      case "element-instance" -> JSON_RENDERER.renderElementInstanceArtifact(EXPANDED_YAML_READER.readElementInstanceArtifact(map));
      default -> JSON_RENDERER.renderFieldSchemaArtifact(schemaReaderFor(map).readFieldSchemaArtifact(map));
    };
  }

  /**
   * Parse an instance artifact against its already-parsed template JSON.
   *
   * <p>JSON instances pass through unchanged (preserving exact user/test bytes) after verifying
   * that none of their {@code @context} property IRIs conflict with the template. Sparse YAML
   * instances are completed against the template via {@code renderTemplateInstanceArtifact(template,
   * instance)} so empty slots and the template's child property IRIs reach the CEE intact, while
   * preserving entered values and dynamic attribute mappings and rejecting conflicting identities.
   */
  static ObjectNode instanceToObject(String instanceText, ObjectNode templateJson)
  {
    if (looksLikeJson(instanceText)) {
      ObjectNode instanceJson = asObject(instanceText);
      checkContextConflicts(templateJson, instanceJson, "");
      return instanceJson;
    }

    LinkedHashMap<String, Object> map = parseYamlMap(instanceText);
    String type = map.get("type") == null ? "" : String.valueOf(map.get("type"));
    if (!"instance".equals(type))
      return toObject(instanceText);
    if (!org.metadatacenter.artifacts.model.yaml.YamlConstants.FIELD_TYPES.contains("boolean-field")
        && hasBooleanAnswer(map))
      throw new IllegalArgumentException("This reader cannot preserve Boolean answers. Supply CEDAR JSON.");

    TemplateInstanceArtifact instance = EXPANDED_YAML_READER.readTemplateInstanceArtifact(map);
    TemplateSchemaArtifact template = tryReadTemplate(templateJson);
    if (template == null)
      return JSON_RENDERER.renderTemplateInstanceArtifact(instance);

    checkModelContextConflicts(template, instance, "");
    return JSON_RENDERER.renderTemplateInstanceArtifact(template, instance);
  }

  private static @Nullable TemplateSchemaArtifact tryReadTemplate(
      ObjectNode templateJson)
  {
    try {
      return JSON_READER.readTemplateSchemaArtifact(templateJson);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  private static void checkModelContextConflicts(
      ParentSchemaArtifact schema, ParentInstanceArtifact instance, String prefix)
  {
    Map<String, URI> schemaUris = schema.getChildPropertyUris();
    Map<String, URI> instanceContext = instance.jsonLdContext();
    for (Map.Entry<String, URI> entry : schemaUris.entrySet()) {
      String childKey = entry.getKey();
      URI expected = entry.getValue();
      if (!instanceContext.containsKey(childKey))
        continue;
      boolean namespaceOnly = ModelNodeNames.INSTANCE_ARTIFACT_CONTEXT_PREFIX_MAPPINGS.containsKey(childKey)
          && !instance.childKeys().contains(childKey);
      if (namespaceOnly)
        continue;
      URI actual = instanceContext.get(childKey);
      if (!expected.equals(actual)) {
        String path = prefix.isEmpty() ? childKey : prefix + "/" + childKey;
        throw new IllegalArgumentException("conflicting property IRI for '" + path
            + "': instance maps it to " + actual + ", but template maps it to " + expected);
      }
    }
    for (Map.Entry<String, ElementSchemaArtifact> elemEntry : schema.elementSchemas().entrySet()) {
      String elemKey = elemEntry.getKey();
      ElementSchemaArtifact childSchema = elemEntry.getValue();
      String childPrefix = prefix.isEmpty() ? elemKey : prefix + "/" + elemKey;
      if (childSchema.isMultiple()) {
        List<ElementInstanceArtifact> list = instance.multiInstanceElementInstances().get(elemKey);
        if (list != null)
          for (int i = 0; i < list.size(); i++)
            checkModelContextConflicts(childSchema, list.get(i), childPrefix + "[" + i + "]");
      } else {
        ElementInstanceArtifact nested = instance.singleInstanceElementInstances().get(elemKey);
        if (nested != null)
          checkModelContextConflicts(childSchema, nested, childPrefix);
      }
    }
  }

  /**
   * Check a raw JSON instance against a JSON Schema template for conflicting child @context IRIs
   * without requiring the template or instance to pass full model parsing (so synthetic JSON test
   * fixtures still pass through untouched).
   */
  private static void checkContextConflicts(JsonNode schemaNode, JsonNode instanceNode, String prefix)
  {
    JsonNode schemaContextProps = schemaNode.path("properties").path("@context").path("properties");
    JsonNode instanceContext = instanceNode.path("@context");
    if (schemaContextProps.isObject() && instanceContext.isObject()) {
      var fields = schemaContextProps.fields();
      while (fields.hasNext()) {
        Map.Entry<String, JsonNode> entry = fields.next();
        String key = entry.getKey();
        JsonNode enumNode = entry.getValue().path("enum");
        if (!enumNode.isArray() || enumNode.size() != 1 || !enumNode.get(0).isTextual())
          continue;
        String expected = enumNode.get(0).asText();
        JsonNode actualNode = instanceContext.get(key);
        if (actualNode == null || !actualNode.isTextual())
          continue;
        boolean namespaceOnly = ModelNodeNames.INSTANCE_ARTIFACT_CONTEXT_PREFIX_MAPPINGS.containsKey(key)
            && !instanceNode.has(key);
        if (namespaceOnly)
          continue;
        String actual = actualNode.asText();
        if (!expected.equals(actual)) {
          String path = prefix.isEmpty() ? key : prefix + "/" + key;
          throw new IllegalArgumentException("conflicting property IRI for '" + path
              + "': instance maps it to " + actual + ", but template maps it to " + expected);
        }
      }
    }

    JsonNode schemaProps = schemaNode.path("properties");
    if (!schemaProps.isObject() || !instanceNode.isObject())
      return;
    var childFields = schemaProps.fields();
    while (childFields.hasNext()) {
      Map.Entry<String, JsonNode> entry = childFields.next();
      String key = entry.getKey();
      if (key.startsWith("@") || key.startsWith("schema:") || key.startsWith("pav:") || key.startsWith("oslc:"))
        continue;
      JsonNode childSchema = entry.getValue();
      JsonNode childInstance = instanceNode.get(key);
      if (childInstance == null || childInstance.isNull())
        continue;
      String childPrefix = prefix.isEmpty() ? key : prefix + "/" + key;
      if (childSchema.has("items") && childInstance.isArray()) {
        JsonNode itemSchema = childSchema.path("items");
        if (ModelNodeNames.ELEMENT_SCHEMA_ARTIFACT_TYPE_IRI.equals(itemSchema.path("@type").asText())) {
          for (int i = 0; i < childInstance.size(); i++)
            checkContextConflicts(itemSchema, childInstance.get(i), childPrefix + "[" + i + "]");
        }
      } else if (ModelNodeNames.ELEMENT_SCHEMA_ARTIFACT_TYPE_IRI.equals(childSchema.path("@type").asText())
          && childInstance.isObject()) {
        checkContextConflicts(childSchema, childInstance, childPrefix);
      }
    }
  }

  private static boolean hasBooleanAnswer(Object node)
  {
    if (node instanceof List<?> list)
      return list.stream().anyMatch(Json::hasBooleanAnswer);
    if (!(node instanceof Map<?, ?> map)) return false;
    if (("xsd:boolean".equals(map.get("datatype"))
        || "http://www.w3.org/2001/XMLSchema#boolean".equals(map.get("datatype")))
        && map.containsKey("value"))
      return true;
    return map.values().stream().anyMatch(Json::hasBooleanAnswer);
  }

  private static boolean hasReference(Map<?, ?> schema)
  {
    if (schema.containsKey("constraint"))
      return true;
    if (schema.get("children") instanceof List<?> children)
      for (Object child : children)
        if (child instanceof Map<?, ?> map && hasReference(map))
          return true;
    return false;
  }

  // A stale version marker must not let a 1.6 editor open a bound field as an ordinary inline field.
  // Leave the supplied JSON intact. The editor checks the template and its effective rules.
  static boolean checkBindings(JsonNode schema)
  {
    boolean bound = schema.has("_valueConstraintRef");
    if (bound) {
      JsonNode ref = schema.path("_valueConstraintRef");
      if (ref.size() != 2 || !ref.path("id").isTextual() || !revisionId(ref.path("id").asText())
          || !ref.path("version").isTextual()
          || !Version.isValidVersion(ref.path("version").asText())
          || !schema.path("_valueConstraints").path("requiredValue").isBoolean())
        throw new IllegalArgumentException("Expected an exact constraint id and version with a rule snapshot.");
    }
    for (JsonNode child : schema.path("properties"))
      bound |= checkBindings(child.has("items") ? child.path("items") : child);
    if (bound && !"1.7.0".equals(schema.path("schema:schemaVersion").asText()))
      throw new IllegalArgumentException("A bound constraint requires model 1.7.0 on the field and its ancestors.");
    return bound;
  }

  private static boolean revisionId(String text)
  {
    URI id = URI.create(text);
    return ("https".equalsIgnoreCase(id.getScheme()) || "http".equalsIgnoreCase(id.getScheme()))
        && id.getRawAuthority() != null && id.getRawQuery() == null && id.getRawFragment() == null
        && id.getRawPath() != null && id.getRawPath().matches(".*/value-constraints/[^/]+");
  }

  /** Whether the text plausibly starts a JSON object (vs YAML); used to pick the parse path. */
  static boolean looksLikeJson(String text)
  {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isWhitespace(c)) continue;
      return c == '{';
    }
    return false;
  }

  static ObjectNode asObject(String text)
  {
    try {
      JsonNode node = JACKSON.readTree(text);
      if (!(node instanceof ObjectNode objectNode))
        throw new IllegalArgumentException("expected a JSON object, got " + node.getNodeType());
      return objectNode;
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new RuntimeException("JSON parse failed: " + e.getOriginalMessage(), e);
    }
  }

  static String compact(JsonNode node)
  {
    try {
      return JACKSON.writeValueAsString(node);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new RuntimeException("JSON serialize failed: " + e.getMessage(), e);
    }
  }

  static String pretty(JsonNode node)
  {
    try {
      return JACKSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new RuntimeException("JSON serialize failed: " + e.getMessage(), e);
    }
  }

  /**
   * Parse a YAML document with the library's parser, which the CEDAR server also reads YAML with.
   * It resolves YAML 1.2 core scalars, keeps date-like values as strings, and refuses duplicate
   * keys, unknown tags and a top level that is not a mapping. The mapping it returns goes to the
   * reader unchanged, because it also holds the text each unquoted number and boolean was written
   * as, and an instance value keeps that text.
   */
  private static LinkedHashMap<String, Object> parseYamlMap(String yamlText)
  {
    try {
      return ArtifactSourceParser.yaml(yamlText);
    } catch (IOException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
  }
}
