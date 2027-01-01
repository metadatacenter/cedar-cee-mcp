package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end deployment test: spawns the <em>shaded jar</em> as a subprocess, speaks real
 * newline-delimited JSON-RPC over its stdio, and exercises the session web server over real HTTP
 * from outside the process. This is the tier that catches what in-process tests cannot: shading
 * and classpath problems, resources missing from the jar (the host page), stdio framing, and tool
 * registration.
 *
 * <p>No browser opens during the run — the subprocess is started with a {@code PATH} containing
 * only no-op {@code open} / {@code xdg-open} shims, which is the environment the JVM's
 * {@code ProcessBuilder} resolves those commands against.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class EndToEndStdioIT
{
  private static final ObjectMapper JACKSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final long READ_DEADLINE_MILLIS = 30_000;
  private static final String MCP_VERSION = System.getProperty("expected.mcp.version");
  private static final String CEE_VERSION = System.getProperty("expected.cee.version");
  private static final String CEE_SHA256 = System.getProperty("expected.cee.sha256");

  private static final String TEMPLATE_JSON =
      "{\"@type\": \"https://schema.metadatacenter.org/core/Template\", \"schema:name\": \"IT Template\"}";
  private static final String INSTANCE_JSON =
      "{\"schema:isBasedOn\": \"https://repo.metadatacenter.org/templates/123\", "
          + "\"Patient Name\": {\"@value\": \"Alice\"}}";

  private static Process server;
  private static BufferedWriter toServer;
  private static BufferedReader fromServer;
  private static int nextId = 1;

  @BeforeAll static void startShadedJar() throws IOException
  {
    Path jar = Path.of("target", "cedar-cee-mcp-" + MCP_VERSION + "-all.jar");
    assertTrue(Files.isRegularFile(jar), "missing " + jar + " — the IT runs after package (mvn verify)");

    // A PATH with only no-op browser-opener shims, so BrowserOpener cannot open anything.
    Path shims = Files.createTempDirectory("cee-it-shims");
    for (String name : new String[] {"open", "xdg-open"}) {
      Path shim = shims.resolve(name);
      Files.writeString(shim, "#!/bin/sh\nexit 0\n");
      Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    ProcessBuilder builder = new ProcessBuilder(javaBin, "-jar", jar.toAbsolutePath().toString());
    builder.environment().put("PATH", shims.toAbsolutePath().toString());
    builder.redirectErrorStream(false);
    builder.redirectError(ProcessBuilder.Redirect.DISCARD);
    server = builder.start();
    toServer = new BufferedWriter(new OutputStreamWriter(server.getOutputStream(), StandardCharsets.UTF_8));
    fromServer = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));

    JsonNode initialized = request("initialize", Map.of(
        "protocolVersion", "2024-11-05",
        "capabilities", Map.of(),
        "clientInfo", Map.of("name", "it", "version", "0")));
    assertEquals("cedar-cee-mcp", initialized.at("/result/serverInfo/name").asText());
    assertEquals(MCP_VERSION, initialized.at("/result/serverInfo/version").asText());
    notify("notifications/initialized");
  }

  @AfterAll static void stopShadedJar()
  {
    if (server != null)
      server.destroyForcibly();
  }

  @Test @Order(1) void lists_all_six_tools() throws IOException
  {
    JsonNode response = request("tools/list", Map.of());
    var names = new java.util.ArrayList<String>();
    response.at("/result/tools").forEach(tool -> names.add(tool.get("name").asText()));
    for (String expected : new String[] {"ping", "show_template", "show_instance", "fill_instance",
        "collect_instance", "list_sessions"})
      assertTrue(names.contains(expected), "missing " + expected + "; got " + names);
    assertEquals(6, names.size(), names.toString());

    String advertisedTools = response.at("/result/tools").toString();
    assertTrue(advertisedTools.contains("render_instance_artifact"), advertisedTools);
    for (String obsolete : new String[] {"schema_artifact_to_json", "instance_artifact_to_json",
        "instance_artifact_to_yaml"})
      assertFalse(advertisedTools.contains(obsolete),
          "shipped tool descriptions must not advertise removed tool " + obsolete);
  }

  /** The cedar-artifact-mcp tools this server's descriptions send a model to. */
  private static final java.util.Set<String> SIBLING_TOOLS = java.util.Set.of("render_instance_artifact");

  /** A word shaped like a tool name, such as show_template or render_instance_artifact. */
  private static final java.util.regex.Pattern TOOL_NAME = java.util.regex.Pattern.compile(
      "\\b(?:get|find|create|set|unset|add|remove|replace|reorder|validate|render|read|write|convert|show|fill"
          + "|collect|list|update|delete)_[a-z_]+\\b");

  /**
   * A tool's description and its parameters' descriptions are the only documentation the calling
   * model reads. Every listed tool must have one, every parameter must be described, every required
   * parameter must be declared, and every tool a description names must exist, here or in the
   * artifact server it sends instances to.
   */
  @Test @Order(1) void every_listed_tool_is_described_and_names_only_tools_that_exist() throws IOException
  {
    JsonNode tools = request("tools/list", Map.of()).at("/result/tools");
    var names = new java.util.TreeSet<String>();
    tools.forEach(tool -> names.add(tool.get("name").asText()));

    var problems = new java.util.ArrayList<String>();
    for (JsonNode tool : tools) {
      String name = tool.path("name").asText();
      if (tool.path("description").asText().isBlank())
        problems.add(name + " has no description");
      JsonNode properties = tool.path("inputSchema").path("properties");
      properties.fieldNames().forEachRemaining(parameter -> {
        if (properties.path(parameter).path("description").asText().isBlank())
          problems.add(name + "." + parameter + " has no description");
      });
      tool.path("inputSchema").path("required").forEach(required -> {
        if (!properties.has(required.asText()))
          problems.add(name + " requires " + required.asText() + ", which it does not declare");
      });
      java.util.regex.Matcher named = TOOL_NAME.matcher(tool.toString());
      while (named.find())
        if (!names.contains(named.group()) && !SIBLING_TOOLS.contains(named.group()))
          problems.add(name + " names " + named.group() + ", which is no tool");
    }
    assertEquals(java.util.List.of(), problems);
  }

  @Test @Order(1) void ping_advertises_the_bundle_diagnostic_with_the_original_schema() throws IOException
  {
    JsonNode ping = request("tools/list", Map.of()).at("/result/tools").valueStream()
        .filter(tool -> "ping".equals(tool.path("name").asText())).findFirst().orElseThrow();
    String description = ping.path("description").asText();
    for (String detail : new String[] {"MCP", "build version", "CEE version", "SHA-256",
        "cedar-embeddable-editor.js", "unavailable", "no browser", "no web server", "no network requests"})
      assertTrue(description.contains(detail), description);
    assertEquals(JACKSON.readTree("""
        {"type":"object","properties":{"message":{"type":"string","description":"Arbitrary string to echo back."}},
         "required":["message"],"additionalProperties":false}
        """), ping.get("inputSchema"));
  }

  @Test @Order(2) void ping_round_trips_before_any_session() throws IOException
  {
    String message = "it (check)\nλ";
    JsonNode reply = call("ping", Map.of("message", message));
    assertFalse(reply.has("error"), reply::toString);
    assertEquals(JACKSON.getNodeFactory().booleanNode(false), reply.at("/result/isError"));
    assertEquals(1, reply.at("/result/content").size());
    assertEquals("text", reply.at("/result/content/0/type").asText());
    assertEquals("pong: " + message + " (cedar-cee-mcp " + MCP_VERSION + ") CEE " + CEE_VERSION
        + " SHA-256 " + CEE_SHA256, toolText(reply));
    assertEquals("No sessions yet.", toolText(call("list_sessions", Map.of())));
  }

  @Test @Order(3) void yaml_session_delivers_the_expected_json_to_the_editor() throws Exception
  {
    String template = """
        type: template
        name: Visit
        id: https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001
        children:
          - key: Time
            type: temporal-field
            name: Time
            datatype: xsd:dateTime
            granularity: fractional-second
            timezoneEnabled: true
          - key: Decision
            type: controlled-term-field
            name: Decision
            datatype: iri
            values:
              - type: term
                source: Study protocol
                termIri: https://example.org/unsure
                termLabel: Unsure
          - key: Consent
            type: boolean-field
            name: Consent
            datatype: xsd:boolean
          - key: Extra
            type: attribute-value-field
            name: Extra
        """;
    String instance = """
        type: instance
        name: Visit 1
        isBasedOn: https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000001
        children:
          Consent: {datatype: xsd:boolean, value: null}
        attributeGroups:
          Extra:
            Colour: {propertyIri: https://example.org/colour}
        """;
    String answer = toolText(call("show_instance", Map.of("template", template, "instance", instance)));
    String url = urlIn(answer);
    assertNotNull(url, answer);
    var data = JACKSON.readTree(get(url + "/data").body());
    var fields = data.at("/templateObject/properties");
    assertEquals("decimalSecond", fields.at("/Time/_valueConstraints/temporalGranularity").asText());
    assertTrue(fields.at("/Time/_valueConstraints/timezoneEnabled").asBoolean());
    assertEquals("Value", fields.at("/Decision/_valueConstraints/classes/0/type").asText());
    var answers = data.path("instanceObject");
    assertEquals("xsd:boolean", answers.at("/Consent/@type").asText());
    assertTrue(answers.at("/Consent/@value").isNull());
    assertEquals("https://example.org/colour", answers.at("/@context/Colour").asText());
    assertEquals("Colour", answers.at("/Extra/0").asText());
  }

  @Test @Order(3) void shaded_jar_serves_the_host_page_and_session_data() throws Exception
  {
    String resultText = toolText(call("show_template", Map.of("template", TEMPLATE_JSON)));
    String url = urlIn(resultText);
    assertNotNull(url, resultText);

    // The host page must have survived shading into the jar, and must carry the CEE machinery.
    HttpResponse<String> page = get(url);
    assertEquals(200, page.statusCode());
    assertTrue(page.body().contains("<cedar-embeddable-editor>"), "host page carries the CEE tag");
    assertTrue(page.body().contains(CeeWebServer.CEE_BUNDLE_PATH),
        "host page loads the bundle from this server");

    // The bundle itself: staged into the jar by the build, and served whole. A jar assembled
    // without it would leave a page that loads and then does nothing.
    String base = url.substring(0, url.indexOf("/s/"));
    HttpResponse<byte[]> bundle = HTTP.send(
        HttpRequest.newBuilder(URI.create(base + CeeWebServer.CEE_BUNDLE_PATH)).GET().build(),
        HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, bundle.statusCode(), "the CEE bundle is served from the jar");
    assertTrue(bundle.body().length > 1_000_000,
        "the whole bundle is served, got " + bundle.body().length + " bytes");
    String servedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bundle.body()));
    assertEquals(CEE_SHA256, servedHash, "the served bytes must match the build pin");
    assertEquals("pong: served (cedar-cee-mcp " + MCP_VERSION + ") CEE " + CEE_VERSION
        + " SHA-256 " + servedHash, toolText(call("ping", Map.of("message", "served"))));

    HttpResponse<String> data = get(url + "/data");
    assertEquals(200, data.statusCode());
    JsonNode dataJson = JACKSON.readTree(data.body());
    assertTrue(dataJson.at("/config/readOnlyMode").asBoolean());
    assertEquals("IT Template", dataJson.at("/templateObject/schema:name").asText());

    assertEquals(200, get(base + "/health").statusCode());
  }

  @Test @Order(4) void fill_submit_collect_works_across_the_process_boundary() throws Exception
  {
    String timedOut = toolText(call("fill_instance",
        Map.of("template", TEMPLATE_JSON, "timeout_seconds", 1)));
    String url = urlIn(timedOut);
    String sessionId = sessionIdIn(timedOut);
    assertNotNull(url, timedOut);
    assertNotNull(sessionId, timedOut);

    HttpResponse<String> submit = HTTP.send(HttpRequest.newBuilder(URI.create(url + "/submit"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(INSTANCE_JSON)).build(),
        HttpResponse.BodyHandlers.ofString());
    assertEquals(204, submit.statusCode());

    String collected = toolText(call("collect_instance", Map.of("session_id", sessionId)));
    assertTrue(collected.contains("Alice"), collected);
  }

  @Test @Order(5) void shaded_jar_serves_its_security_headers_and_refuses_cross_origin_writes() throws Exception
  {
    String timedOut = toolText(call("fill_instance", Map.of("template", TEMPLATE_JSON, "timeout_seconds", 1)));
    String url = urlIn(timedOut);
    assertNotNull(url, timedOut);

    // The policy names the inline script by digest, so it must be computed from the page the jar
    // actually holds; a stale or reshaded page would leave the browser running nothing.
    HttpResponse<String> page = get(url);
    assertEquals(CeeWebServer.hostPagePolicy(page.body().getBytes(StandardCharsets.UTF_8)),
        page.headers().firstValue("Content-Security-Policy").orElse(""));
    assertEquals("nosniff", page.headers().firstValue("X-Content-Type-Options").orElse(""));
    assertEquals("DENY", page.headers().firstValue("X-Frame-Options").orElse(""));
    assertEquals("no-referrer", page.headers().firstValue("Referrer-Policy").orElse(""));
    assertEquals("no-store", page.headers().firstValue("Cache-Control").orElse(""));
    assertTrue(page.headers().firstValue("Server").isEmpty(), "the server names no product or version");

    HttpResponse<String> foreign = HTTP.send(HttpRequest.newBuilder(URI.create(url + "/submit"))
            .header("Content-Type", "application/json")
            .header("Origin", "https://evil.example")
            .POST(HttpRequest.BodyPublishers.ofString(INSTANCE_JSON)).build(),
        HttpResponse.BodyHandlers.ofString());
    assertEquals(403, foreign.statusCode(), "a write from another origin is refused");
    assertEquals(404, get(url.substring(0, url.indexOf("/s/")) + "/.git/HEAD").statusCode());
  }

  // ---------------------------------------------------------------- JSON-RPC plumbing

  private static JsonNode call(String toolName, Map<String, Object> arguments) throws IOException
  {
    return request("tools/call", Map.of("name", toolName, "arguments", arguments));
  }

  private static String toolText(JsonNode response)
  {
    return response.at("/result/content/0/text").asText();
  }

  private static JsonNode request(String method, Map<String, Object> params) throws IOException
  {
    int id = nextId++;
    send(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
    long deadline = System.currentTimeMillis() + READ_DEADLINE_MILLIS;
    while (System.currentTimeMillis() < deadline) {
      String line = fromServer.readLine();
      if (line == null)
        throw new IllegalStateException("server closed stdout before answering " + method);
      if (line.isBlank())
        continue;
      JsonNode message = JACKSON.readTree(line);
      if (message.path("id").asInt(-1) == id)
        return message;
      // Skip notifications and responses to other requests.
    }
    throw new IllegalStateException("no response to " + method + " within " + READ_DEADLINE_MILLIS + " ms");
  }

  private static void notify(String method) throws IOException
  {
    send(Map.of("jsonrpc", "2.0", "method", method));
  }

  private static void send(Map<String, Object> message) throws IOException
  {
    toServer.write(JACKSON.writeValueAsString(message));
    toServer.write("\n");
    toServer.flush();
  }

  private static String urlIn(String text)
  {
    Matcher matcher = Pattern.compile("http://127\\.0\\.0\\.1:\\d+/s/[0-9a-f-]{36}").matcher(text);
    return matcher.find() ? matcher.group() : null;
  }

  private static String sessionIdIn(String text)
  {
    Matcher matcher = Pattern.compile("session ([0-9a-f-]{36})").matcher(text);
    return matcher.find() ? matcher.group(1) : null;
  }

  private static HttpResponse<String> get(String url) throws Exception
  {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
