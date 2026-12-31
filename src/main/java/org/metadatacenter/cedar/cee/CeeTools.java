package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

/**
 * The CEE display / population tools. The view and fill tools store a session, return the
 * session's localhost URL, and (best-effort) open it in the user's browser:
 *
 * <ul>
 *   <li>{@code show_template} — read-only rendering of a template;</li>
 *   <li>{@code show_instance} — read-only rendering of an instance against its template;</li>
 *   <li>{@code fill_instance} — editable form; waits for the user to press Done (bounded), then
 *       returns the populated instance as JSON-LD, exactly as the CEE produced it;</li>
 *   <li>{@code collect_instance} — fetches a submitted instance after the fact (the non-blocking
 *       half of the fill story);</li>
 *   <li>{@code list_sessions} — what is currently showing.</li>
 * </ul>
 *
 * <p>Artifacts may be supplied as compact or full YAML, or as CEDAR JSON.
 * YAML is converted to JSON via {@code cedar-artifact-library} before it reaches the CEE, which
 * consumes JSON internally. The populated instance comes back from the CEE as JSON-LD, exactly as
 * the editor produced it.
 */
final class CeeTools
{
  /** A built tool paired with its handler, ready to hand to {@code McpServer...toolCall}. */
  record RegisteredTool(
      McpSchema.Tool tool,
      BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler) {}

  static final int DEFAULT_FILL_TIMEOUT_SECONDS = 120;
  static final int MAX_FILL_TIMEOUT_SECONDS = 3600;

  private final SessionStore sessions;
  private final CeeWebServer web;
  private final BrowserOpener browser;

  CeeTools(SessionStore sessions, CeeWebServer web, BrowserOpener browser)
  {
    this.sessions = sessions;
    this.web = web;
    this.browser = browser;
  }

  List<RegisteredTool> all()
  {
    return List.of(showTemplateTool(), showInstanceTool(), fillInstanceTool(),
        collectInstanceTool(), listSessionsTool());
  }

  // ---------------------------------------------------------------- show_template

  private RegisteredTool showTemplateTool()
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("template", templateProperty());
    properties.put("language", languageProperty());

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("template"));

    McpSchema.Tool tool = McpSchema.Tool.builder("show_template", schema)
        .title("Display a CEDAR template in the browser (read-only)")
        .description("Renders a CEDAR template as a read-only form in the user's browser via the "
            + "CEDAR Embeddable Editor, so a human can inspect its structure, fields, and "
            + "constraints. Supply the template as YAML (compact read-only form accepted); CEDAR JSON "
            + "is also accepted. Returns the page URL; nothing is collected "
            + "back. Always show the user the URL in case the browser tab did not open "
            + "automatically.")
        .build();

    return new RegisteredTool(tool, (exchange, request) -> {
      Map<String, Object> args = args(request);
      ObjectNode templateJson;
      try {
        templateJson = artifactJson(args, "template");
      } catch (RuntimeException e) {
        return error("could not read the template: " + e.getMessage());
      }
      Session session = sessions.create(Session.Mode.VIEW_TEMPLATE, templateJson, null,
          languageArg(args));
      return opened(session, "read-only template view");
    });
  }

  // ---------------------------------------------------------------- show_instance

  private RegisteredTool showInstanceTool()
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("template", templateProperty());
    properties.put("instance", Map.of("type", "string", "description",
        "The CEDAR template instance to display, as YAML (compact read-only form accepted); CEDAR "
            + "JSON-LD is also accepted."));
    properties.put("language", languageProperty());

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("template", "instance"));

    McpSchema.Tool tool = McpSchema.Tool.builder("show_instance", schema)
        .title("Display a populated CEDAR instance in the browser (read-only)")
        .description("Renders a CEDAR template instance against its template as a read-only form "
            + "in the user's browser via the CEDAR Embeddable Editor. Takes both artifacts as "
            + "YAML (compact read-only form accepted); CEDAR JSON is also accepted. The full template "
            + "structure shows, with unpopulated fields blank. Returns the page URL; nothing is "
            + "collected back. Always show the user the URL in case the browser tab did not open "
            + "automatically.")
        .build();

    return new RegisteredTool(tool, (exchange, request) -> {
      Map<String, Object> args = args(request);
      ObjectNode templateJson;
      ObjectNode instanceJson;
      try {
        templateJson = artifactJson(args, "template");
        instanceJson = Json.instanceToObject(required(args, "instance"), templateJson);
      } catch (RuntimeException e) {
        return error("could not read the artifacts: " + e.getMessage());
      }
      Session session = sessions.create(Session.Mode.VIEW_INSTANCE, templateJson, instanceJson,
          languageArg(args));
      return opened(session, "read-only instance view");
    });
  }

  // ---------------------------------------------------------------- fill_instance

  private RegisteredTool fillInstanceTool()
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("template", templateProperty());
    properties.put("instance", Map.of("type", "string", "description",
        "Optional instance for the form. Supply sparse YAML or complete CEDAR JSON-LD. "
            + "YAML is completed against the template. Keep typed Boolean nulls and each named "
            + "attribute's propertyIri, including unanswered attributes. Conflicting property "
            + "IRIs are rejected. To prepare complete JSON-LD separately, use render_instance_artifact "
            + "with the template and format: json. Omit the instance to start from an empty form."));
    properties.put("timeout_seconds", Map.of("type", "integer", "description",
        "How long this call waits for the user to press Done before returning control to the "
            + "conversation (default " + DEFAULT_FILL_TIMEOUT_SECONDS + ", max "
            + MAX_FILL_TIMEOUT_SECONDS + "). Not a deadline on the user — the form stays open "
            + "indefinitely; collect the result later with collect_instance."));
    properties.put("language", languageProperty());

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("template"));

    McpSchema.Tool tool = McpSchema.Tool.builder("fill_instance", schema)
        .title("Open an editable metadata form and wait for the user to fill it")
        .description("Opens an editable CEDAR metadata form in the user's browser via the CEDAR "
            + "Embeddable Editor — with ontology-backed autocomplete for controlled-term fields — "
            + "and waits up to timeout_seconds for the user to press the form's Done button. If "
            + "they do, the populated instance comes back immediately as JSON-LD, exactly as the "
            + "editor produced it. If they are still working, the call returns control with the "
            + "session id — the form stays open indefinitely and nothing the user typed is lost; "
            + "call collect_instance with that id once the user says they are done. Tell the "
            + "user a form has been opened and that they should press Done when finished. Takes "
            + "the template as YAML (compact read-only form accepted); CEDAR JSON is also accepted.")
        .build();

    return new RegisteredTool(tool, (exchange, request) -> {
      Map<String, Object> args = args(request);
      ObjectNode templateJson;
      ObjectNode instanceJson = null;
      try {
        templateJson = artifactJson(args, "template");
        String instanceText = str(args, "instance");
        if (instanceText != null && !instanceText.isBlank())
          instanceJson = Json.instanceToObject(instanceText, templateJson);
      } catch (RuntimeException e) {
        return error("could not read the artifacts: " + e.getMessage());
      }

      Session session = sessions.create(Session.Mode.FILL, templateJson, instanceJson,
          languageArg(args));
      String url = web.sessionUrl(session);
      boolean openedInBrowser = browser.open(url);

      int timeoutSeconds = intArg(args, "timeout_seconds", DEFAULT_FILL_TIMEOUT_SECONDS);
      timeoutSeconds = Math.max(1, Math.min(timeoutSeconds, MAX_FILL_TIMEOUT_SECONDS));

      try {
        ObjectNode submitted = session.firstSubmission().get(timeoutSeconds, TimeUnit.SECONDS);
        return instanceResult(session, submitted);
      } catch (TimeoutException e) {
        return text("The form is open at " + url + " (session " + session.id + ") but the user "
            + "has not pressed Done yet"
            + (openedInBrowser ? "" : " — and the browser could not be opened automatically, so "
                + "share the URL with the user") + ". The form stays open indefinitely and "
            + "nothing is lost: when the user says they have finished, call collect_instance "
            + "with session_id " + session.id + ".");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return error("interrupted while waiting for the form submission");
      } catch (ExecutionException e) {
        Throwable cause = e.getCause();
        return error("waiting for the form submission failed: "
            + (cause == null ? e : cause).getMessage());
      }
    });
  }

  // ---------------------------------------------------------------- collect_instance

  private RegisteredTool collectInstanceTool()
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("session_id", Map.of("type", "string", "description",
        "The session id returned by fill_instance."));

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("session_id"));

    McpSchema.Tool tool = McpSchema.Tool.builder("collect_instance", schema)
        .title("Collect the instance the user submitted from an open form")
        .description("Fetches the populated instance from a fill_instance session after the fact "
            + "— the non-blocking half of the fill story. Returns the instance as JSON-LD, "
            + "exactly as the editor produced it, if the user has pressed Done, or a "
            + "not-yet-submitted notice otherwise. If the user pressed Done more than once, the "
            + "latest submission wins.")
        .build();

    return new RegisteredTool(tool, (exchange, request) -> {
      Map<String, Object> args = args(request);
      String sessionId = str(args, "session_id");
      if (sessionId == null || sessionId.isBlank())
        return error("session_id is required");
      Optional<Session> found = sessions.get(sessionId.trim());
      if (found.isEmpty())
        return error("unknown session " + sessionId + " — sessions do not survive a server "
            + "restart; open a new form with fill_instance");
      Session session = found.get();
      if (session.mode != Session.Mode.FILL)
        return error("session " + sessionId + " is a read-only view; nothing to collect");
      Optional<ObjectNode> submitted = session.submittedInstance();
      if (submitted.isEmpty())
        return text("The user has not pressed Done yet (session " + sessionId + ", open at "
            + web.sessionUrl(session) + "). Ask them to finish the form, then collect again.");
      return instanceResult(session, submitted.get());
    });
  }

  // ---------------------------------------------------------------- list_sessions

  private RegisteredTool listSessionsTool()
  {
    Map<String, Object> schema = ToolSchemas.object(new LinkedHashMap<>(), List.of());

    McpSchema.Tool tool = McpSchema.Tool.builder("list_sessions", schema)
        .title("List the CEE sessions this server is showing")
        .description("Lists the browser sessions this server has opened: id, mode, page URL, age, "
            + "and — for fill sessions — whether the user has submitted yet.")
        .build();

    return new RegisteredTool(tool, (exchange, request) -> {
      List<Session> all = sessions.all();
      if (all.isEmpty())
        return text("No sessions yet.");
      StringBuilder out = new StringBuilder();
      for (Session session : all) {
        out.append(session.id)
            .append("  ").append(session.mode.name())
            .append("  ").append(web.sessionUrl(session))
            .append("  age=").append(Duration.between(session.createdAt, Instant.now()).toSeconds())
            .append("s");
        if (session.mode == Session.Mode.FILL)
          out.append("  submitted=").append(session.submittedInstance().isPresent());
        out.append('\n');
      }
      return text(out.toString().stripTrailing());
    });
  }

  // ---------------------------------------------------------------- shared

  private McpSchema.CallToolResult opened(Session session, String what)
  {
    String url = web.sessionUrl(session);
    boolean openedInBrowser = browser.open(url);
    return text("Opened a " + what + " at " + url + " (session " + session.id + ")."
        + (openedInBrowser ? "" : " The browser could not be opened automatically — give the user "
            + "the URL to open themselves."));
  }

  /**
   * The fill/collect answer to a submission: the populated instance, or an error saying why the
   * submission is not one. A submission that names no template is not returned as an instance.
   */
  private static McpSchema.CallToolResult instanceResult(Session session, ObjectNode submitted)
  {
    Optional<String> refusal = session.refusal(submitted);
    if (refusal.isPresent())
      return error("the user pressed Done (session " + session.id + "), but no instance can be returned. "
          + refusal.get());
    return text(instanceResultText(session, submitted));
  }

  /**
   * The fill/collect success payload: the populated instance as JSON-LD, byte-for-byte as the CEE
   * produced it. This server does no conversion — translation to YAML, if wanted, is
   * cedar-artifact-mcp's job.
   */
  private static String instanceResultText(Session session, ObjectNode submitted)
  {
    return "The user submitted the form (session " + session.id + "). Populated instance, as "
        + "JSON-LD exactly as the editor produced it (cedar-artifact-mcp's "
        + "render_instance_artifact with format: yaml converts it to compact YAML if desired):\n\n"
        + Json.pretty(submitted);
  }

  private static Map<String, Object> templateProperty()
  {
    return Map.of("type", "string", "description",
        "CEDAR template in compact or full YAML or CEDAR JSON Schema. In YAML use type: term "
            + "for individual choices, optional source for list provenance, vocabulary.acronym and vocabulary.system together for lookup, vocabulary.version for "
            + "a vocabulary release, and vocabulary.serviceUri for a service address. Use fractional-second "
            + "for subsecond precision and timezoneEnabled for clock values. For bound fields supply "
            + "stored template JSON with the exact reference and effective rules. Requires a model 1.7 editor.");
  }

  /** Parse a required artifact argument — YAML, or CEDAR JSON — into the JSON
   *  object the CEE renders (YAML is converted via cedar-artifact-library). */
  private static ObjectNode artifactJson(Map<String, Object> args, String key)
  {
    ObjectNode artifact = Json.toObject(required(args, key));
    if ("template".equals(key))
      Json.checkBindings(artifact);
    return artifact;
  }

  private static Map<String, Object> languageProperty()
  {
    return Map.of("type", "string", "description",
        "UI language for the editor, as an ISO language code (e.g. \"en\", \"de\", \"hu\"). "
            + "Defaults to English; untranslated strings fall back to English.");
  }

  private static String languageArg(Map<String, Object> args)
  {
    String language = str(args, "language");
    return (language == null || language.isBlank()) ? "en" : language.trim();
  }

  private static Map<String, Object> args(McpSchema.CallToolRequest request)
  {
    return request.arguments() == null ? Map.of() : request.arguments();
  }

  private static @Nullable String str(Map<String, Object> args, String key)
  {
    Object raw = args.get(key);
    return raw == null ? null : raw.toString();
  }

  private static String required(Map<String, Object> args, String key)
  {
    String value = str(args, key);
    if (value == null || value.isBlank())
      throw new IllegalArgumentException(key + " is required");
    return value;
  }


  private static int intArg(Map<String, Object> args, String key, int defaultValue)
  {
    Object raw = args.get(key);
    if (raw == null)
      return defaultValue;
    if (raw instanceof Number number)
      return number.intValue();
    try {
      return Integer.parseInt(raw.toString().trim());
    } catch (NumberFormatException e) {
      return defaultValue;
    }
  }

  private static McpSchema.CallToolResult text(String message)
  {
    return McpSchema.CallToolResult.builder()
        .content(List.of(McpSchema.TextContent.builder(message).build()))
        .isError(false)
        .build();
  }

  private static McpSchema.CallToolResult error(String message)
  {
    return McpSchema.CallToolResult.builder()
        .content(List.of(McpSchema.TextContent.builder(message).build()))
        .isError(true)
        .build();
  }
}
