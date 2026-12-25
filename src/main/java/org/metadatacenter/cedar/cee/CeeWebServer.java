package org.metadatacenter.cedar.cee;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * The localhost web surface for CEE sessions. An MCP server is headless; this is how it conjures a
 * browser UI: a tiny HTTP server bound to the loopback interface on an ephemeral port, serving
 * one static host page that loads the CEE web-component bundle and drives it with per-session
 * data.
 *
 * <p>The bundle is served from here too, out of the jar. The build fetches the pinned stable npm
 * package and stages its self-contained bundle as a resource, so the editor's own availability
 * does not depend on a CDN at runtime. A session needs no network beyond the terminology and bridge
 * services used by its fields.
 *
 * <p>Routes:
 * <ul>
 *   <li>{@code GET /s/{id}} — the host page (same page for every mode; it fetches its data);</li>
 *   <li>{@code GET /cee/cedar-embeddable-editor.js} — the CEE bundle, shared by every session;</li>
 *   <li>{@code GET /vendor/cedar-design-tokens/{file}.css} — the shared design tokens the host
 *       page's own styles read, likewise shared;</li>
 *   <li>{@code GET /s/{id}/data} — the session's mode, CEE config, template, and optional
 *       instance as one JSON object;</li>
 *   <li>{@code POST /s/{id}/submit} — the populated JSON-LD instance from the browser's Done
 *       button, answered with a 422 and the reason when what arrives names no template, and with a
 *       413 when the body exceeds {@link #MAX_SUBMISSION_BYTES};</li>
 *   <li>{@code GET /health} — liveness probe.</li>
 * </ul>
 *
 * <p>Every {@code GET} route also answers {@code HEAD}, without the body.
 *
 * <p>The server starts lazily on the first tool call that needs it and is loopback-only; session
 * ids are unguessable UUIDs. That is the access-control story, by design (see DESIGN.md). What a
 * page in the same browser can do to the server is limited further by {@link WebSecurity}: a
 * request naming a host other than loopback is refused, as is a write or WebSocket upgrade from
 * another origin, and every response carries the security headers and a Content-Security-Policy.
 */
final class CeeWebServer
{
  /** Where the host page loads the CEE bundle from; served by {@link #route} out of the jar. */
  static final String CEE_BUNDLE_PATH = "/cee/cedar-embeddable-editor.js";

  private static final String CEE_BUNDLE_RESOURCE = "/web/cedar-embeddable-editor.js";

  /**
   * Where the host page links the shared design tokens from. The compiled stylesheets are vendored
   * under the same path in the jar, with a manifest naming the token version and each file's digest,
   * which the design-token adoption check verifies.
   */
  static final String TOKENS_PATH = "/vendor/cedar-design-tokens/";

  static final Set<String> TOKEN_STYLESHEETS = Set.of("custom-properties.css", "base.css", "focus.css", "secondary-action.css");

  /**
   * CEDAR's public terminology server, backing the CEE's controlled-term autocomplete. A base URL,
   * not an endpoint: CEE appends the integrated-search route itself, and refuses a base that does
   * not end in a slash.
   */
  static final String TERMINOLOGY_BASE_URL = "https://terminology.metadatacenter.org/";

  /**
   * CEDAR's public bridge server, which resolves the external-authority fields — ORCID, ROR, DOI,
   * PubMed, RRID, NIH grant, PFAS. A base URL on the same terms as the terminology one: unset,
   * those fields offer nothing and CEE names the key it wanted.
   */
  static final String BRIDGE_BASE_URL = "https://bridge.metadatacenter.org/";

  /**
   * The largest submission body accepted, in bytes. An instance a person fills in by hand is a few
   * kilobytes, and one with every field repeated many times stays far below this. The cap stops a
   * page in the same browser, or any local process, from making the server hold an unbounded body
   * in memory.
   */
  static final int MAX_SUBMISSION_BYTES = 16 * 1024 * 1024;

  private static final ObjectMapper JACKSON = new ObjectMapper();

  private final SessionStore sessions;
  private final int maxSubmissionBytes;
  private @Nullable HttpServer server; // guarded by this

  CeeWebServer(SessionStore sessions)
  {
    this(sessions, MAX_SUBMISSION_BYTES);
  }

  /**
   * @param maxSubmissionBytes the largest submission body accepted. Production uses
   *                           {@link #MAX_SUBMISSION_BYTES}; a test passes a small cap so it can
   *                           exceed the limit without allocating megabytes.
   */
  CeeWebServer(SessionStore sessions, int maxSubmissionBytes)
  {
    if (maxSubmissionBytes < 1 || maxSubmissionBytes == Integer.MAX_VALUE)
      throw new IllegalArgumentException("submission limit out of range: " + maxSubmissionBytes);
    this.sessions = sessions;
    this.maxSubmissionBytes = maxSubmissionBytes;
  }

  /** Start the server if it isn't running and return its base URL, e.g. {@code http://127.0.0.1:49213}. */
  synchronized String ensureStarted()
  {
    if (server == null) {
      try {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      } catch (IOException e) {
        throw new RuntimeException("could not start the local CEE web server: " + e.getMessage(), e);
      }
      server.createContext("/", this::route);
      server.setExecutor(Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "cee-web");
        thread.setDaemon(true);
        return thread;
      }));
      server.start();
    }
    return baseUrl();
  }

  synchronized void stop()
  {
    if (server != null) {
      server.stop(0);
      server = null;
    }
  }

  private synchronized String baseUrl()
  {
    HttpServer running = server;
    if (running == null)
      throw new IllegalStateException("the local CEE web server is not running");
    return "http://127.0.0.1:" + running.getAddress().getPort();
  }

  String sessionUrl(Session session)
  {
    return ensureStarted() + "/s/" + session.id;
  }

  // ---------------------------------------------------------------- routing

  private void route(HttpExchange exchange) throws IOException
  {
    try {
      String path = exchange.getRequestURI().getPath();
      String method = exchange.getRequestMethod();
      boolean read = "GET".equals(method) || "HEAD".equals(method);
      Headers request = exchange.getRequestHeaders();

      if (!WebSecurity.isLoopbackHost(request.getFirst("Host"))) {
        respond(exchange, 403, "text/plain",
            "this server answers only to a loopback host name".getBytes(StandardCharsets.UTF_8));
      } else if (WebSecurity.isCrossOrigin(method, request, exchange.getLocalAddress().getPort())) {
        respond(exchange, 403, "text/plain", "cross-origin request refused".getBytes(StandardCharsets.UTF_8));
      } else if (read && "/health".equals(path)) {
        respond(exchange, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
      } else if (read && CEE_BUNDLE_PATH.equals(path)) {
        // Not session-scoped: one bundle serves every session. The browser may keep it, and asks
        // again before using it, so a page served by a rebuilt jar never runs a stale bundle.
        respond(exchange, 200, "text/javascript; charset=utf-8", resource(CEE_BUNDLE_RESOURCE),
            WebSecurity.REVALIDATE, WebSecurity.RESOURCE_POLICY);
      } else if (read && path.startsWith(TOKENS_PATH)
          && TOKEN_STYLESHEETS.contains(path.substring(TOKENS_PATH.length()))) {
        respond(exchange, 200, "text/css; charset=utf-8", resource("/web" + path),
            WebSecurity.REVALIDATE, WebSecurity.RESOURCE_POLICY);
      } else if (path.startsWith("/s/")) {
        routeSession(exchange, read, method, path);
      } else {
        respond(exchange, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
      }
    } catch (Exception e) {
      respond(exchange, 500, "text/plain",
          ("internal error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8));
    } finally {
      exchange.close();
    }
  }

  private void routeSession(HttpExchange exchange, boolean read, String method, String path) throws IOException
  {
    String[] parts = path.split("/"); // "", "s", "{id}", ("data" | "submit")?
    Optional<Session> found = parts.length >= 3 ? sessions.get(parts[2]) : Optional.empty();
    if (found.isEmpty()) {
      respond(exchange, 404, "text/plain", "unknown session".getBytes(StandardCharsets.UTF_8));
      return;
    }
    Session session = found.get();

    if (read && parts.length == 3) {
      byte[] page = hostPage();
      respond(exchange, 200, "text/html; charset=utf-8", page, WebSecurity.NO_STORE, hostPagePolicy(page));
    } else if (read && parts.length == 4 && "data".equals(parts[3])) {
      respond(exchange, 200, "application/json", sessionData(session));
    } else if ("POST".equals(method) && parts.length == 4 && "submit".equals(parts[3])) {
      handleSubmit(exchange, session);
    } else {
      respond(exchange, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
    }
  }

  private void handleSubmit(HttpExchange exchange, Session session) throws IOException
  {
    if (session.mode != Session.Mode.FILL) {
      respond(exchange, 409, "text/plain",
          "session is read-only; nothing to submit".getBytes(StandardCharsets.UTF_8));
      return;
    }
    // A declared length over the cap is refused before a byte of the body is read. A chunked body
    // declares none, so the read itself stops one byte past the cap.
    Optional<byte[]> bounded = declaresMoreThan(exchange.getRequestHeaders().getFirst("Content-Length"), maxSubmissionBytes)
        ? Optional.empty()
        : readBounded(exchange.getRequestBody(), maxSubmissionBytes);
    if (bounded.isEmpty()) {
      // The rest of the body is never read, so the connection cannot carry another request.
      exchange.getResponseHeaders().set("Connection", "close");
      respond(exchange, 413, "text/plain; charset=utf-8",
          ("submitted metadata exceeds the limit of " + maxSubmissionBytes + " bytes").getBytes(StandardCharsets.UTF_8));
      return;
    }
    String body = new String(bounded.get(), StandardCharsets.UTF_8);
    ObjectNode instance;
    try {
      instance = Json.asObject(body);
    } catch (RuntimeException e) {
      respond(exchange, 400, "text/plain",
          ("submitted metadata is not a JSON object: " + e.getMessage()).getBytes(StandardCharsets.UTF_8));
      return;
    }
    // A submission that is not an instance is still recorded, so a tool waiting on the session answers
    // with the reason at once, and the page is told the same reason.
    session.submit(instance);
    Optional<String> refusal = session.refusal(instance);
    if (refusal.isPresent()) {
      respond(exchange, 422, "text/plain; charset=utf-8",
          ("No instance can be sent back to the chat. " + refusal.get()).getBytes(StandardCharsets.UTF_8));
      return;
    }
    respond(exchange, 204, null, new byte[0]);
  }

  /**
   * Whether a {@code Content-Length} header declares more than {@code limit} bytes. An absent
   * header declares nothing. The JDK server refuses a malformed one before any handler runs, so a
   * value that does not parse here is left to the bounded read.
   */
  static boolean declaresMoreThan(@Nullable String contentLength, long limit)
  {
    if (contentLength == null)
      return false;
    try {
      return Long.parseLong(contentLength.trim()) > limit;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  /**
   * A request body of at most {@code limit} bytes, or empty when it is longer. No more than
   * {@code limit + 1} bytes are read, so an oversized body costs no more memory than an accepted
   * one, and the server never waits for the rest of it.
   */
  static Optional<byte[]> readBounded(InputStream in, int limit) throws IOException
  {
    byte[] body = in.readNBytes(limit + 1);
    return body.length > limit ? Optional.empty() : Optional.of(body);
  }

  // ---------------------------------------------------------------- payloads

  /**
   * The one JSON object the host page needs: display mode, the CEE config for that mode, the
   * template, and (when present) the instance.
   */
  byte[] sessionData(Session session)
  {
    ObjectNode data = JACKSON.createObjectNode();
    data.put("mode", session.mode.name());
    data.set("config", ceeConfig(session));
    data.set("templateObject", session.templateJson);
    if (session.instanceJson != null)
      data.set("instanceObject", session.instanceJson);
    return Json.compact(data).getBytes(StandardCharsets.UTF_8);
  }

  /**
   * The CEE configuration per session. A read-only mode sets {@code readOnlyMode}; the fill mode
   * leaves the editor live. Controlled-term autocomplete is pointed at CEDAR's terminology server
   * and the external-authority fields at its bridge server, so a template using either kind works
   * without the caller configuring anything. The download menu is on, so a viewer can take the
   * artifact away as JSON-LD, JSON Schema or YAML — the panels that used to print those beneath the
   * form are gone. The UI language follows the session's, falling back to English for untranslated
   * strings.
   *
   * <p>CEE reads only the keys its {@code CeeConfig} declares, and says so in the browser console
   * when it is handed something else. Its configuration surface narrowed sharply in 2.0: the panels this MCP used to
   * switch on — instance data, template source, rendering representation, multi-instance info, the
   * data-quality report — and the header, footer and sample-template chrome it switched off are all
   * gone, along with {@code hideEmptyFields}. Sending them would cost nothing but a console full of
   * complaints about keys that have no effect.
   */
  private ObjectNode ceeConfig(Session session)
  {
    ObjectNode config = JACKSON.createObjectNode();
    config.put("showDownloadMenu", true);
    config.put("defaultLanguage", session.language);
    config.put("fallbackLanguage", "en");
    config.put("terminologyBaseUrl", TERMINOLOGY_BASE_URL);
    config.put("bridgeBaseUrl", BRIDGE_BASE_URL);
    if (session.mode != Session.Mode.FILL)
      config.put("readOnlyMode", true);
    return config;
  }

  private byte[] hostPage() throws IOException
  {
    return resource("/web/session.html");
  }

  /** The host page's Content-Security-Policy, which admits the inline script of exactly this page. */
  static String hostPagePolicy(byte[] page)
  {
    return WebSecurity.hostPagePolicy(new String(page, StandardCharsets.UTF_8),
        List.of(TERMINOLOGY_BASE_URL, BRIDGE_BASE_URL));
  }

  /**
   * A static resource from the jar. The CEE bundle is staged there by the build, so a jar that was
   * assembled without it would fail here rather than in the browser, where the symptom would be a
   * page that loads and then does nothing.
   */
  private static byte[] resource(String path) throws IOException
  {
    try (InputStream in = CeeWebServer.class.getResourceAsStream(path)) {
      if (in == null)
        throw new IllegalStateException("resource " + path + " missing from jar");
      return in.readAllBytes();
    }
  }

  /** A response that is never cached and may load nothing: session data, submissions and errors. */
  private static void respond(HttpExchange exchange, int status, @Nullable String contentType, byte[] body)
      throws IOException
  {
    respond(exchange, status, contentType, body, WebSecurity.NO_STORE, WebSecurity.RESOURCE_POLICY);
  }

  private static void respond(HttpExchange exchange, int status, @Nullable String contentType, byte[] body,
      String cacheControl, String contentSecurityPolicy) throws IOException
  {
    Headers headers = exchange.getResponseHeaders();
    if (contentType != null)
      headers.set("Content-Type", contentType);
    WebSecurity.apply(headers, cacheControl, contentSecurityPolicy);
    boolean bodiless = status == 204 || "HEAD".equals(exchange.getRequestMethod());
    exchange.sendResponseHeaders(status, bodiless ? -1 : body.length);
    if (!bodiless)
      exchange.getResponseBody().write(body);
  }
}
