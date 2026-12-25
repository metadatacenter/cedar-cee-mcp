package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the session web server and the tools end-to-end in process — the browser is stubbed
 * out and the CEE bundle is never fetched (these tests cover everything up to the component
 * boundary; rendering inside a real browser is the manual smoke test in the README).
 *
 * <p>Artifacts are arbitrary JSON here — this server passes artifact JSON through byte-for-byte
 * and never interprets it, so the fixtures only need to be JSON objects, not valid CEDAR.
 */
final class CeeMcpTest
{
  private static final ObjectMapper JACKSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  private static final String TEMPLATE_JSON = """
      {
        "@type": "https://schema.metadatacenter.org/core/Template",
        "schema:name": "Patient Study"
      }
      """;

  private static final String INSTANCE_JSON = """
      {
        "schema:name": "Patient Study metadata",
        "schema:isBasedOn": "https://repo.metadatacenter.org/templates/123",
        "Patient Name": {"@value": "Alice"}
      }
      """;

  private static final String TEMPLATE_YAML = """
      type: template
      name: Patient Study
      """;

  /** Never opens a real browser. */
  private static final class NoBrowser extends BrowserOpener
  {
    @Override boolean open(String url) { return false; }
  }

  private final SessionStore sessions = new SessionStore();
  private final CeeWebServer web = new CeeWebServer(sessions);
  private final CeeTools tools = new CeeTools(sessions, web, new NoBrowser());

  @AfterEach void stopServer()
  {
    web.stop();
  }

  // ---------------------------------------------------------------- JSON boundary

  @Test void template_json_passes_through_untouched() throws Exception
  {
    call("show_template", Map.of("template", TEMPLATE_JSON));

    Session session = sessions.all().get(0);
    HttpResponse<String> data = get(web.sessionUrl(session) + "/data");
    ObjectNode served = (ObjectNode) JACKSON.readTree(data.body()).get("templateObject");
    assertEquals(JACKSON.readTree(TEMPLATE_JSON), served,
        "artifact JSON must reach the page byte-for-byte (no conversion, no additions)");
  }

  @Test void yaml_input_is_converted_to_canonical_json() throws Exception
  {
    McpSchema.CallToolResult result = call("show_template", Map.of("template", TEMPLATE_YAML));
    assertTrue(!result.isError(), text(result));

    Session session = sessions.all().get(0);
    HttpResponse<String> data = get(web.sessionUrl(session) + "/data");
    ObjectNode served = (ObjectNode) JACKSON.readTree(data.body()).get("templateObject");
    assertEquals("https://schema.metadatacenter.org/core/Template", served.get("@type").asText(),
        "YAML must be converted to CEDAR JSON before reaching the page");
    assertEquals("Patient Study", served.get("schema:name").asText());
  }

  @Test void bound_field_reaches_the_editor_with_its_reference_and_snapshot() throws Exception
  {
    ObjectNode template = Json.asObject(TEMPLATE_JSON);
    template.put("schema:schemaVersion", "1.7.0");
    ObjectNode field = template.putObject("properties").putObject("Specimen ID at collection");
    field.put("@type", "https://schema.metadatacenter.org/core/TemplateField");
    field.put("schema:schemaVersion", "1.7.0");
    field.putObject("_valueConstraintRef")
        .put("id", "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001")
        .put("version", "1.2.2");
    field.putObject("_valueConstraints").put("requiredValue", false)
        .put("minLength", 6).put("maxLength", 16).put("regex", "^SP-[A-Z0-9]+$");

    McpSchema.CallToolResult result = call("show_template", Map.of("template", template.toString()));
    assertFalse(result.isError(), text(result));
    HttpResponse<String> data = get(web.sessionUrl(sessions.all().get(0)) + "/data");
    assertEquals(template, JACKSON.readTree(data.body()).get("templateObject"));
  }

  @Test void fill_keeps_the_local_field_and_exact_snapshot_and_collects_only_the_answer() throws Exception
  {
    ObjectNode template = Json.asObject(TEMPLATE_JSON);
    template.put("@id", "https://repo.metadatacenter.org/templates/123").put("schema:schemaVersion", "1.7.0");
    ObjectNode field = template.putObject("properties").putObject("Tube");
    field.put("@type", "https://schema.metadatacenter.org/core/TemplateField")
        .put("schema:schemaVersion", "1.7.0").put("schema:name", "ID at receipt")
        .put("schema:description", "Read the receiving label");
    field.putObject("_valueConstraintRef")
        .put("id", "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001")
        .put("version", "1.2.2");
    field.putObject("_valueConstraints").put("requiredValue", false).put("defaultValue", "SP-A12")
        .put("minLength", 6).put("maxLength", 16).put("regex", "^SP-[A-Z0-9]+$");
    // Exercise the in-process session boundary without simulating an editor's validation decision.
    ObjectNode supplied = Json.toObject(template.toString());
    assertTrue(Json.checkBindings(supplied));
    Session session = sessions.create(Session.Mode.FILL, supplied, null);
    assertEquals(template, JACKSON.readTree(web.sessionData(session)).get("templateObject"));
    ObjectNode answer = JACKSON.createObjectNode().put("schema:isBasedOn", template.path("@id").asText());
    answer.putObject("Tube").put("@value", "SP-B34");
    session.submit(answer);
    var collected = call("collect_instance", Map.of("session_id", session.id));
    assertFalse(collected.isError(), text(collected));
    assertEquals(answer, JACKSON.readTree(text(collected).substring(text(collected).indexOf('{'))));
  }

  @Test void a_stale_parent_or_inexact_revision_cannot_start_a_fill_session()
  {
    ObjectNode template = Json.asObject(TEMPLATE_JSON);
    ObjectNode field = template.putObject("properties").putObject("Samples").putObject("items");
    field.put("schema:schemaVersion", "1.7.0");
    field.putObject("_valueConstraints").put("requiredValue", false);
    ObjectNode ref = field.putObject("_valueConstraintRef")
        .put("id", "https://example.org/value-constraints/revision").put("version", "1.2.2");
    template.put("schema:schemaVersion", "1.6.0");
    assertTrue(call("fill_instance", Map.of("template", template.toString(), "timeout_seconds", 1)).isError());
    template.put("schema:schemaVersion", "1.7.0");
    ref.put("version", "latest");
    assertTrue(call("fill_instance", Map.of("template", template.toString(), "timeout_seconds", 1)).isError());
    ref.put("version", "1.2.2").put("id", "https://example.org/template-fields/field");
    assertTrue(call("fill_instance", Map.of("template", template.toString(), "timeout_seconds", 1)).isError());
    ref.put("id", "https://example.org/value-constraints/revision");
    field.remove("_valueConstraints");
    assertTrue(call("fill_instance", Map.of("template", template.toString(), "timeout_seconds", 1)).isError());
    assertTrue(sessions.all().isEmpty());
  }

  @Test void inline_template_needs_no_binding_or_revision()
  {
    ObjectNode template = Json.toObject(TEMPLATE_YAML + """
        children:
          - key: Tube
            type: text-field
            name: Tube
            minLength: 6
        """);
    assertFalse(Json.checkBindings(template));
    assertEquals("1.6.0", template.path("schema:schemaVersion").asText());
    assertEquals(6, template.at("/properties/Tube/_valueConstraints/minLength").asInt());
  }

  @Test void unsupported_yaml_binding_fails_before_opening_a_session()
  {
    String yaml = TEMPLATE_YAML + """
        children:
          - key: Specimen ID at collection
            type: text-field
            name: Specimen ID at collection
            constraint:
              id: https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001
              version: 1.2.2
        """;
    McpSchema.CallToolResult result = call("show_template", Map.of("template", yaml));
    assertTrue(result.isError(), text(result));
    assertTrue(text(result).contains("constraint"), text(result));
    assertTrue(sessions.all().isEmpty());
  }

  // ---------------------------------------------------------------- web server

  @Test void serves_host_page_and_session_data() throws Exception
  {
    Session session = sessions.create(Session.Mode.VIEW_TEMPLATE, Json.asObject(TEMPLATE_JSON), null);
    String url = web.sessionUrl(session);

    HttpResponse<String> page = get(url);
    assertEquals(200, page.statusCode());
    assertTrue(page.body().contains("cedar-embeddable-editor"), "host page hosts the CEE tag");

    HttpResponse<String> data = get(url + "/data");
    assertEquals(200, data.statusCode());
    ObjectNode dataJson = (ObjectNode) JACKSON.readTree(data.body());
    assertEquals("VIEW_TEMPLATE", dataJson.get("mode").asText());
    assertTrue(dataJson.get("config").get("readOnlyMode").asBoolean(), "view modes are read-only");
    assertEquals("Patient Study", dataJson.get("templateObject").get("schema:name").asText());
    assertFalse(dataJson.has("instanceObject"));
  }

  @Test void serves_the_vendored_token_stylesheets_the_host_page_links() throws Exception
  {
    String base = web.sessionUrl(sessions.create(Session.Mode.VIEW_TEMPLATE, Json.asObject(TEMPLATE_JSON), null));
    String page = get(base).body();
    String root = base.substring(0, base.indexOf("/s/"));
    JsonNode manifest = JACKSON.readTree(
        CeeWebServer.class.getResourceAsStream("/web" + CeeWebServer.TOKENS_PATH + "manifest.json"));
    List<String> vendored = new ArrayList<>();
    manifest.get("files").fieldNames().forEachRemaining(vendored::add);
    assertEquals(CeeWebServer.TOKEN_STYLESHEETS, Set.copyOf(vendored), "every vendored file is served");
    for (String name : vendored) {
      assertTrue(page.contains("href=\"" + CeeWebServer.TOKENS_PATH + name + "\""), "the page links " + name);
      HttpResponse<String> css = get(root + CeeWebServer.TOKENS_PATH + name);
      assertEquals(200, css.statusCode());
      assertEquals("text/css; charset=utf-8", css.headers().firstValue("Content-Type").orElseThrow());
      assertTrue(css.body().contains("--cedar-") || css.body().contains(".cedar-"), name + " is a token stylesheet");
    }
    assertEquals(404, get(root + CeeWebServer.TOKENS_PATH + "manifest.json").statusCode());
    assertEquals(404, get(root + CeeWebServer.TOKENS_PATH + "../session.html").statusCode());
  }

  /**
   * The configuration surface the pinned CEE declares: the keys of {@code CeeConfig}, and of every
   * interface it extends, in the type declarations of the package the build fetched, so a CEE
   * release that renames or drops a key fails here rather than in a form that quietly loses a
   * feature.
   */
  private static List<String> declaredConfigKeys()
  {
    java.nio.file.Path declarations = java.nio.file.Path.of("target", "cee", "cedar-embeddable-editor.d.ts");
    try {
      String text = java.nio.file.Files.readString(declarations);
      List<String> keys = new java.util.ArrayList<>();
      collectInterfaceKeys(text, "CeeConfig", declarations, keys);
      if (keys.isEmpty())
        throw new IllegalStateException(declarations + " declares CeeConfig without keys");
      return List.copyOf(keys);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("the build stages the pinned CEE's type declarations at " + declarations, e);
    }
  }

  /** Adds the keys of the named interface and of the interfaces it extends, which the file must declare. */
  private static void collectInterfaceKeys(String text, String name, java.nio.file.Path declarations,
      List<String> keys)
  {
    java.util.regex.Matcher header = java.util.regex.Pattern
        .compile("(?m)^export interface " + name + "(?: extends ([A-Za-z0-9_, ]+))? \\{$")
        .matcher(text);
    if (!header.find())
      throw new IllegalStateException(declarations + " declares no " + name);
    if (header.group(1) != null)
      for (String base : header.group(1).split(","))
        collectInterfaceKeys(text, base.trim(), declarations, keys);
    int end = text.indexOf("\n}", header.end());
    java.util.regex.Matcher key = java.util.regex.Pattern.compile("(?m)^    ([A-Za-z][A-Za-z0-9]*)\\??:")
        .matcher(text.substring(header.end(), end));
    while (key.find())
      keys.add(key.group(1));
  }

  @Test void fill_session_data_is_editable_and_carries_the_terminology_base_url() throws Exception
  {
    Session session = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);

    HttpResponse<String> data = get(web.sessionUrl(session) + "/data");
    ObjectNode config = (ObjectNode) JACKSON.readTree(data.body()).get("config");
    assertFalse(config.has("readOnlyMode"), "fill mode leaves the editor live");
    assertEquals(CeeWebServer.TERMINOLOGY_BASE_URL, config.get("terminologyBaseUrl").asText());
    assertTrue(CeeWebServer.TERMINOLOGY_BASE_URL.endsWith("/"),
        "CEE appends the search route to this and drops a base that does not end in a slash");
  }

  /**
   * CEE reads only the keys its {@code CeeConfig} declares and reports anything else in the browser
   * console, where a host does not see it. This is that check moved somewhere it fails a build
   * instead.
   */
  @Test void every_configuration_key_is_one_cee_reads() throws Exception
  {
    List<String> configKeys = declaredConfigKeys();
    Session viewing = sessions.create(Session.Mode.VIEW_TEMPLATE, Json.asObject(TEMPLATE_JSON), null);
    Session filling = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);

    for (Session session : List.of(viewing, filling)) {
      ObjectNode config = (ObjectNode) JACKSON.readTree(
          get(web.sessionUrl(session) + "/data").body()).get("config");
      config.fieldNames().forEachRemaining(key ->
          assertTrue(configKeys.contains(key),
              "CEE does not read \"" + key + "\"; it would report the key and ignore it"));
    }
  }

  @Test void unknown_session_is_404() throws Exception
  {
    String base = web.ensureStarted();
    assertEquals(404, get(base + "/s/nope").statusCode());
  }

  @Test void submit_stores_the_instance_and_completes_the_future() throws Exception
  {
    Session session = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);

    HttpResponse<String> response = post(web.sessionUrl(session) + "/submit", INSTANCE_JSON);
    assertEquals(204, response.statusCode());
    assertTrue(session.submittedInstance().isPresent());
    assertTrue(session.firstSubmission().isDone());
  }

  @Test void submit_to_a_read_only_session_is_rejected() throws Exception
  {
    Session session = sessions.create(Session.Mode.VIEW_TEMPLATE, Json.asObject(TEMPLATE_JSON), null);
    HttpResponse<String> response = post(web.sessionUrl(session) + "/submit", "{}");
    assertEquals(409, response.statusCode());
  }

  @Test void malformed_submission_is_a_400_and_does_not_poison_the_session() throws Exception
  {
    // A page bug or hand-crafted request must not crash the session or count as a submission.
    Session session = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);
    String submitUrl = web.sessionUrl(session) + "/submit";

    assertEquals(400, post(submitUrl, "not json {{{").statusCode());
    assertEquals(400, post(submitUrl, "[1, 2, 3]").statusCode(), "non-object JSON is rejected");
    assertTrue(session.submittedInstance().isEmpty(), "rejected submissions must not be stored");

    // The session still works after the bad submissions.
    assertEquals(204, post(submitUrl, INSTANCE_JSON).statusCode());
    assertTrue(session.submittedInstance().isPresent());
  }

  @Test void concurrent_fill_sessions_keep_their_submissions_apart() throws Exception
  {
    Session first = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);
    Session second = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);

    post(web.sessionUrl(first) + "/submit", "{\"Patient Name\": {\"@value\": \"Alice\"}}");
    post(web.sessionUrl(second) + "/submit", "{\"Patient Name\": {\"@value\": \"Bob\"}}");

    assertEquals("Alice",
        first.submittedInstance().orElseThrow().get("Patient Name").get("@value").asText());
    assertEquals("Bob",
        second.submittedInstance().orElseThrow().get("Patient Name").get("@value").asText());
  }

  // ---------------------------------------------------------------- tools

  @Test void show_template_returns_the_session_url()
  {
    McpSchema.CallToolResult result = call("show_template", Map.of("template", TEMPLATE_JSON));
    assertFalse(result.isError(), text(result));
    assertTrue(text(result).contains("http://127.0.0.1:"), text(result));
  }

  @Test void language_parameter_reaches_the_cee_config() throws Exception
  {
    call("show_template", Map.of("template", TEMPLATE_JSON, "language", "de"));
    call("fill_instance", Map.of("template", TEMPLATE_JSON, "timeout_seconds", 1));

    List<Session> created = sessions.all();
    assertEquals("de", created.get(0).language);
    assertEquals("en", created.get(1).language, "language defaults to English");

    ObjectNode config = (ObjectNode) JACKSON
        .readTree(get(web.sessionUrl(created.get(0)) + "/data").body()).get("config");
    assertEquals("de", config.get("defaultLanguage").asText());
    assertEquals("en", config.get("fallbackLanguage").asText());
  }

  @Test void show_instance_requires_both_artifacts()
  {
    McpSchema.CallToolResult result = call("show_instance", Map.of("template", TEMPLATE_JSON));
    assertTrue(result.isError());
    assertTrue(text(result).contains("instance"), text(result));
  }

  @Test void fill_instance_times_out_with_a_collect_hint()
  {
    McpSchema.CallToolResult result = call("fill_instance",
        Map.of("template", TEMPLATE_JSON, "timeout_seconds", 1));
    assertFalse(result.isError(), text(result));
    assertTrue(text(result).contains("collect_instance"), text(result));
    assertNotNull(sessionIdIn(text(result)));
  }

  @Test void fill_instance_returns_the_instance_once_the_user_submits()
  {
    // Simulate the user: submit the instance over HTTP shortly after the blocking call starts.
    CompletableFuture<McpSchema.CallToolResult> pending = CompletableFuture.supplyAsync(
        () -> call("fill_instance", Map.of("template", TEMPLATE_JSON, "timeout_seconds", 30)));

    Session session = awaitSingleSession();
    try {
      assertEquals(204, post(web.sessionUrl(session) + "/submit", INSTANCE_JSON).statusCode());
      McpSchema.CallToolResult result = pending.get();
      assertFalse(result.isError(), text(result));
      assertTrue(text(result).contains("Alice"), text(result));
      assertTrue(text(result).contains("JSON-LD"), text(result));
      assertTrue(text(result).contains("render_instance_artifact"), text(result));
      assertFalse(text(result).contains("instance_artifact_to_yaml"), text(result));
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  @Test void collect_instance_reports_pending_then_returns_the_submission() throws Exception
  {
    Session session = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);

    McpSchema.CallToolResult before = call("collect_instance", Map.of("session_id", session.id));
    assertFalse(before.isError(), text(before));
    assertTrue(text(before).contains("not pressed Done"), text(before));

    post(web.sessionUrl(session) + "/submit", INSTANCE_JSON);

    McpSchema.CallToolResult after = call("collect_instance", Map.of("session_id", session.id));
    assertFalse(after.isError(), text(after));
    assertTrue(text(after).contains("Alice"), text(after));
  }

  @Test void fill_prefill_instance_reaches_the_session_data() throws Exception
  {
    call("fill_instance",
        Map.of("template", TEMPLATE_JSON, "instance", INSTANCE_JSON, "timeout_seconds", 1));

    Session session = sessions.all().get(0);
    ObjectNode data = (ObjectNode) JACKSON.readTree(get(web.sessionUrl(session) + "/data").body());
    assertEquals("Alice", data.get("instanceObject").get("Patient Name").get("@value").asText(),
        "the pre-fill instance must reach the page for the editor to render");
  }

  @Test void timed_out_fill_degrades_into_collect()
  {
    // The documented degraded path, end to end: the wait elapses, the user submits later, and
    // collect_instance still returns the submission.
    McpSchema.CallToolResult timedOut = call("fill_instance",
        Map.of("template", TEMPLATE_JSON, "timeout_seconds", 1));
    String sessionId = sessionIdIn(text(timedOut));
    assertNotNull(sessionId, text(timedOut));

    try {
      Session session = sessions.get(sessionId).orElseThrow();
      assertEquals(204, post(web.sessionUrl(session) + "/submit", INSTANCE_JSON).statusCode());
    } catch (Exception e) {
      throw new AssertionError(e);
    }

    McpSchema.CallToolResult collected = call("collect_instance", Map.of("session_id", sessionId));
    assertFalse(collected.isError(), text(collected));
    assertTrue(text(collected).contains("Alice"), text(collected));
  }

  /**
   * An instance names the template it is based on, and a template without an @id gives it none. The
   * editor then sends an empty object, or, before it refused to write one, an instance that names no
   * template. Neither comes back as the populated instance: both tools answer with an error saying why,
   * and the page is told the same reason.
   */
  @Test void a_template_without_an_id_answers_why_no_instance_comes_back() throws Exception
  {
    CompletableFuture<McpSchema.CallToolResult> pending = CompletableFuture.supplyAsync(
        () -> call("fill_instance", Map.of("template", TEMPLATE_JSON, "timeout_seconds", 30)));
    Session session = awaitSingleSession();

    HttpResponse<String> response = post(web.sessionUrl(session) + "/submit", "{}");
    assertEquals(422, response.statusCode());
    assertTrue(response.body().startsWith("No instance can be sent back to the chat. The template has no @id"),
        response.body());

    McpSchema.CallToolResult filled = pending.get();
    assertTrue(filled.isError(), text(filled));
    assertTrue(text(filled).contains("no instance can be returned"), text(filled));
    assertTrue(text(filled).contains("The template has no @id"), text(filled));
    assertTrue(text(filled).contains("schema:isBasedOn"), text(filled));
    McpSchema.CallToolResult collected = call("collect_instance", Map.of("session_id", session.id));
    assertTrue(collected.isError(), text(collected));
    assertEquals(text(filled), text(collected));

    Session unnamed = sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);
    String instance = "{\"schema:name\": \"Draft\", \"Patient Name\": {\"@value\": \"Alice\"}}";
    assertEquals(422, post(web.sessionUrl(unnamed) + "/submit", instance).statusCode());
    McpSchema.CallToolResult refused = call("collect_instance", Map.of("session_id", unnamed.id));
    assertTrue(refused.isError(), text(refused));
    assertTrue(text(refused).contains("The template has no @id"), text(refused));
    assertFalse(text(refused).contains("Alice"), text(refused));
  }

  /** A template with an @id gives the instance its template, so an empty submission is a refusal. */
  @Test void an_empty_submission_for_a_template_with_an_id_is_an_error() throws Exception
  {
    ObjectNode saved = Json.asObject(TEMPLATE_JSON);
    saved.put("@id", "https://repo.metadatacenter.org/templates/123");
    Session session = sessions.create(Session.Mode.FILL, saved, null);

    HttpResponse<String> response = post(web.sessionUrl(session) + "/submit", "{}");
    assertEquals(422, response.statusCode());
    assertTrue(response.body().contains("names no template"), response.body());

    McpSchema.CallToolResult collected = call("collect_instance", Map.of("session_id", session.id));
    assertTrue(collected.isError(), text(collected));
    assertTrue(text(collected).contains("refused the template or instance"), text(collected));

    assertEquals(204, post(web.sessionUrl(session) + "/submit", INSTANCE_JSON).statusCode());
    McpSchema.CallToolResult corrected = call("collect_instance", Map.of("session_id", session.id));
    assertFalse(corrected.isError(), text(corrected));
    assertTrue(text(corrected).contains("Alice"), text(corrected));
  }

  @Test void collect_instance_rejects_unknown_sessions()
  {
    McpSchema.CallToolResult result = call("collect_instance", Map.of("session_id", "nope"));
    assertTrue(result.isError());
  }

  @Test void list_sessions_shows_mode_and_submission_state()
  {
    call("show_template", Map.of("template", TEMPLATE_JSON));
    McpSchema.CallToolResult result = call("list_sessions", Map.of());
    assertFalse(result.isError(), text(result));
    assertTrue(text(result).contains("VIEW_TEMPLATE"), text(result));
  }

  // ---------------------------------------------------------------- helpers

  private McpSchema.CallToolResult call(String toolName, Map<String, Object> args)
  {
    for (CeeTools.RegisteredTool registered : tools.all())
      if (registered.tool().name().equals(toolName))
        return registered.handler().apply(null, ToolCalls.request(toolName, args));
    throw new AssertionError("no tool " + toolName);
  }

  private static String text(McpSchema.CallToolResult result)
  {
    return ((McpSchema.TextContent) result.content().get(0)).text();
  }

  private static String sessionIdIn(String text)
  {
    Matcher matcher = Pattern.compile("session ([0-9a-f-]{36})").matcher(text);
    return matcher.find() ? matcher.group(1) : null;
  }

  private Session awaitSingleSession()
  {
    long deadline = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < deadline) {
      var all = sessions.all();
      if (!all.isEmpty())
        return all.get(0);
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
    throw new AssertionError("fill_instance never created its session");
  }

  private static HttpResponse<String> get(String url) throws Exception
  {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(String url, String body) throws Exception
  {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
