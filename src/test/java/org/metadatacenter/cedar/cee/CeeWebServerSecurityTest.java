package org.metadatacenter.cedar.cee;

import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The browser-facing defences of the session web server, exercised over real HTTP: the headers on
 * every response, the host page's Content-Security-Policy, the loopback {@code Host} rule, the
 * cross-origin write and WebSocket rules, the cap on a submission's size, and the refusal of every
 * path outside the fixed routes.
 *
 * <p>Requests the JDK's HTTP client will not send as written (a foreign {@code Host}, an
 * {@code Upgrade}, an unnormalized path) go over a plain socket.
 */
final class CeeWebServerSecurityTest
{
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  private static final String TEMPLATE_JSON =
      "{\"@type\": \"https://schema.metadatacenter.org/core/Template\", \"schema:name\": \"Security\"}";
  private static final String INSTANCE_JSON =
      "{\"schema:isBasedOn\": \"https://repo.metadatacenter.org/templates/123\", \"Notes\": {\"@value\": \"x\"}}";
  private static final String UNKNOWN_SESSION = "/s/00000000-0000-4000-8000-000000000000";

  /** The submission cap of {@link #capped}, small enough to exceed without allocating megabytes. */
  private static final int SMALL_LIMIT = 1024;

  private final SessionStore sessions = new SessionStore();
  private final CeeWebServer web = new CeeWebServer(sessions);
  private final CeeWebServer capped = new CeeWebServer(sessions, SMALL_LIMIT);

  @AfterEach void stopServer()
  {
    web.stop();
    capped.stop();
  }

  // ---------------------------------------------------------------- headers

  @Test void every_response_carries_the_security_headers_and_names_no_server() throws Exception
  {
    String base = web.ensureStarted();
    Session filling = fillSession();
    String session = web.sessionUrl(filling);
    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
    responses.put("health", get(base + "/health"));
    responses.put("page", get(session));
    responses.put("data", get(session + "/data"));
    responses.put("bundle", get(base + CeeWebServer.CEE_BUNDLE_PATH));
    responses.put("tokens", get(base + CeeWebServer.TOKENS_PATH + "base.css"));
    responses.put("unknown route", get(base + "/nope"));
    responses.put("unknown session", get(base + UNKNOWN_SESSION));
    responses.put("malformed submit", post(session + "/submit", "not json", Map.of()));
    responses.put("submit", post(session + "/submit", INSTANCE_JSON, Map.of()));
    responses.put("cross-origin submit", post(session + "/submit", INSTANCE_JSON, Map.of("Origin", "https://evil.example")));

    for (Map.Entry<String, HttpResponse<String>> entry : responses.entrySet()) {
      HttpResponse<String> response = entry.getValue();
      String name = entry.getKey() + " (HTTP " + response.statusCode() + ")";
      assertEquals("nosniff", header(response, "X-Content-Type-Options"), name);
      assertEquals("DENY", header(response, "X-Frame-Options"), name);
      assertEquals("no-referrer", header(response, "Referrer-Policy"), name);
      assertTrue(header(response, "Permissions-Policy").contains("camera=()"), name);
      assertTrue(header(response, "Permissions-Policy").contains("microphone=()"), name);
      assertEquals("same-origin", header(response, "Cross-Origin-Resource-Policy"), name);
      assertEquals("same-origin", header(response, "Cross-Origin-Opener-Policy"), name);
      assertEquals(List.of("'none'"), directives(header(response, "Content-Security-Policy")).get("frame-ancestors"), name);
      assertTrue(response.headers().firstValue("Server").isEmpty(), name + " names its server");
      assertTrue(response.headers().firstValue("X-Powered-By").isEmpty(), name + " names its framework");
    }
    assertEquals(200, responses.get("bundle").statusCode());
    assertEquals(400, responses.get("malformed submit").statusCode());
    assertEquals(204, responses.get("submit").statusCode());
    assertEquals(403, responses.get("cross-origin submit").statusCode());
  }

  @Test void session_data_and_errors_are_never_stored_and_shared_assets_are_revalidated() throws Exception
  {
    String base = web.ensureStarted();
    String session = web.sessionUrl(fillSession());

    for (String url : List.of(base + "/health", session, session + "/data", base + "/nope", base + UNKNOWN_SESSION))
      assertEquals("no-store", header(get(url), "Cache-Control"), url);
    assertEquals("no-store", header(post(session + "/submit", INSTANCE_JSON, Map.of()), "Cache-Control"));

    assertEquals("no-cache", header(get(base + CeeWebServer.CEE_BUNDLE_PATH), "Cache-Control"));
    for (String name : CeeWebServer.TOKEN_STYLESHEETS)
      assertEquals("no-cache", header(get(base + CeeWebServer.TOKENS_PATH + name), "Cache-Control"), name);
  }

  // ---------------------------------------------------------------- Content-Security-Policy

  /**
   * The policy must admit the page's own inline script, or the page shows nothing, and must admit
   * nothing else inline. The digest is computed here from the page as served, independently of the
   * server's own extraction.
   */
  @Test void host_page_policy_admits_exactly_its_inline_script_and_the_editor_services() throws Exception
  {
    HttpResponse<String> page = get(web.sessionUrl(fillSession()));
    assertEquals(200, page.statusCode());
    Map<String, List<String>> policy = directives(header(page, "Content-Security-Policy"));

    String body = page.body();
    int open = body.indexOf("<script>");
    int close = body.indexOf("</script>", open);
    assertTrue(open > 0 && close > open, "the host page has one inline script");
    assertEquals(-1, body.indexOf("<script>", close), "the host page has one inline script");
    String digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
        .digest(body.substring(open + "<script>".length(), close).getBytes(StandardCharsets.UTF_8)));

    assertEquals(List.of("'self'", "'sha256-" + digest + "'"), policy.get("script-src"));
    assertEquals(List.of("'none'"), policy.get("default-src"));
    assertEquals(List.of("'none'"), policy.get("object-src"));
    assertEquals(List.of("'none'"), policy.get("base-uri"));
    assertEquals(List.of("'self'"), policy.get("form-action"));
    assertEquals(List.of("'none'"), policy.get("frame-ancestors"));
    assertEquals(List.of("blob:"), policy.get("worker-src"));
    assertEquals(List.of("'self'", "https://terminology.metadatacenter.org", "https://bridge.metadatacenter.org"),
        policy.get("connect-src"));
    assertEquals(List.of(WebSecurity.VIDEO_FRAME_SOURCE), policy.get("frame-src"));
    assertTrue(CeeWebServer.TERMINOLOGY_BASE_URL.startsWith(policy.get("connect-src").get(1) + "/"));
    assertTrue(CeeWebServer.BRIDGE_BASE_URL.startsWith(policy.get("connect-src").get(2) + "/"));

    for (Map.Entry<String, List<String>> directive : policy.entrySet()) {
      assertFalse(directive.getValue().contains("*"), directive.getKey() + " admits every origin");
      assertFalse(directive.getValue().contains("'unsafe-eval'"), directive.getKey() + " admits eval");
      if (!directive.getKey().equals("style-src"))
        assertFalse(directive.getValue().contains("'unsafe-inline'"), directive.getKey() + " admits inline code");
    }
  }

  @Test void responses_other_than_the_host_page_may_load_nothing() throws Exception
  {
    String base = web.ensureStarted();
    String session = web.sessionUrl(fillSession());
    for (String url : List.of(session + "/data", base + "/health", base + CeeWebServer.CEE_BUNDLE_PATH, base + "/nope"))
      assertEquals(WebSecurity.RESOURCE_POLICY, header(get(url), "Content-Security-Policy"), url);
  }

  @Test void inline_script_digests_follow_the_html_parser() throws Exception
  {
    String page = "<script src=\"/cee/cedar-embeddable-editor.js\"></script>\n"
        + "<SCRIPT type=\"module\">one();\r\ntwo();</SCRIPT>\n<script>\rthree();</script >";
    assertEquals(List.of("one();\ntwo();", "\nthree();"), WebSecurity.inlineScripts(page));

    Map<String, List<String>> policy = directives(WebSecurity.hostPagePolicy(page, List.of("https://example.org:8443/base/")));
    String expected = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest("one();\ntwo();".getBytes(StandardCharsets.UTF_8)));
    assertEquals(3, policy.get("script-src").size(), "'self' and one digest per inline script");
    assertEquals("'sha256-" + expected + "'", policy.get("script-src").get(1));
    assertEquals(List.of("'self'", "https://example.org:8443"), policy.get("connect-src"));
  }

  // ---------------------------------------------------------------- DNS rebinding

  @Test void a_host_name_other_than_loopback_is_refused() throws Exception
  {
    String base = web.ensureStarted();
    int port = URI.create(base).getPort();
    String session = URI.create(web.sessionUrl(fillSession())).getPath();

    for (String host : List.of("rebind.example:" + port, "rebind.example", "127.0.0.1.rebind.example:" + port,
        "localhost.example:" + port, "[::2]:" + port)) {
      RawResponse refused = raw(base, "GET " + session + "/data HTTP/1.1\r\nHost: " + host + "\r\n");
      assertEquals(403, refused.status(), host);
      assertFalse(refused.body().contains("templateObject"), host + " read the session");
      assertEquals("nosniff", refused.header("X-Content-Type-Options").orElse(""), host);
    }
    for (String host : List.of("127.0.0.1:" + port, "localhost:" + port, "LOCALHOST", "[::1]:" + port, "[::1]"))
      assertEquals(200, raw(base, "GET " + session + "/data HTTP/1.1\r\nHost: " + host + "\r\n").status(), host);
  }

  @Test void loopback_host_names_are_recognised_with_and_without_a_port()
  {
    for (String host : List.of("127.0.0.1", "127.0.0.1:8080", "localhost", "Localhost:1", "[::1]", "[::1]:443", " localhost "))
      assertTrue(WebSecurity.isLoopbackHost(host), host);
    for (String host : List.of("", "evil.example", "evil.example:80", "127.0.0.2", "[::1", "localhost.", "::1", "0.0.0.0:80"))
      assertFalse(WebSecurity.isLoopbackHost(host), host);
    assertTrue(WebSecurity.isLoopbackHost(null), "a client that names no host is no browser");
  }

  // ---------------------------------------------------------------- cross-origin writes

  @Test void a_cross_origin_submission_is_refused_and_not_recorded() throws Exception
  {
    String base = web.ensureStarted();
    int port = URI.create(base).getPort();
    Session session = fillSession();
    String submit = web.sessionUrl(session) + "/submit";

    List<Map<String, String>> foreign = List.of(
        Map.of("Origin", "https://evil.example"),
        Map.of("Origin", "http://127.0.0.1:" + (port == 1 ? 2 : port - 1)),
        Map.of("Origin", "https://127.0.0.1:" + port),
        Map.of("Origin", "null"),
        Map.of("Sec-Fetch-Site", "cross-site"),
        Map.of("Sec-Fetch-Site", "same-site", "Origin", "http://localhost:" + (port == 1 ? 2 : port - 1)),
        Map.of("Sec-Fetch-Site", "cross-site", "Origin", "http://127.0.0.1:" + port));
    for (Map<String, String> headers : foreign)
      assertEquals(403, post(submit, INSTANCE_JSON, headers).statusCode(), headers.toString());
    assertTrue(session.submittedInstance().isEmpty(), "a refused submission is not recorded");
    assertFalse(session.firstSubmission().isDone());

    List<Map<String, String>> own = List.of(
        Map.of(),
        Map.of("Origin", "http://127.0.0.1:" + port),
        Map.of("Origin", "http://localhost:" + port),
        Map.of("Sec-Fetch-Site", "same-origin", "Origin", "http://127.0.0.1:" + port),
        Map.of("Sec-Fetch-Site", "same-origin", "Origin", "null"));
    for (Map<String, String> headers : own)
      assertEquals(204, post(submit, INSTANCE_JSON, headers).statusCode(), headers.toString());
    assertTrue(session.submittedInstance().isPresent());
  }

  @Test void a_cross_origin_request_is_refused_before_the_session_is_looked_up() throws Exception
  {
    String base = web.ensureStarted();
    int port = URI.create(base).getPort();
    String submit = base + UNKNOWN_SESSION + "/submit";
    assertEquals(403, post(submit, "{}", Map.of("Origin", "https://evil.example")).statusCode());
    assertEquals(404, post(submit, "{}", Map.of("Origin", "http://127.0.0.1:" + port)).statusCode());
  }

  @Test void a_read_from_any_page_is_answered()
  {
    Headers navigation = new Headers();
    navigation.add("Sec-Fetch-Site", "cross-site");
    navigation.add("Origin", "https://chat.example");
    assertFalse(WebSecurity.isCrossOrigin("GET", navigation, 8080), "a session link may be opened from any page");
    assertFalse(WebSecurity.isCrossOrigin("HEAD", navigation, 8080));
    assertTrue(WebSecurity.isCrossOrigin("POST", navigation, 8080));
    assertTrue(WebSecurity.isCrossOrigin("OPTIONS", navigation, 8080));
    assertFalse(WebSecurity.isCrossOrigin("POST", new Headers(), 8080), "a client that is no browser");
  }

  // ---------------------------------------------------------------- WebSocket hijacking

  @Test void a_cross_site_websocket_handshake_is_refused() throws Exception
  {
    String base = web.ensureStarted();
    int port = URI.create(base).getPort();
    String session = URI.create(web.sessionUrl(fillSession())).getPath();
    String handshake = "GET " + session + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n"
        + "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n";

    for (String from : List.of("Origin: https://evil.example\r\n", "Origin: http://localhost:" + (port + 1) + "\r\n",
        "Origin: null\r\n", "Sec-Fetch-Mode: websocket\r\nSec-Fetch-Site: cross-site\r\nOrigin: https://evil.example\r\n")) {
      RawResponse refused = raw(base, handshake + from);
      assertEquals(403, refused.status(), from);
      assertTrue(refused.header("Sec-WebSocket-Accept").isEmpty(), from);
    }

    // This server has no socket endpoint: a same-origin handshake is answered as plain HTTP.
    RawResponse own = raw(base, handshake + "Origin: http://127.0.0.1:" + port + "\r\n");
    assertNotEquals(101, own.status());
    assertEquals(200, own.status());
    assertTrue(own.header("Sec-WebSocket-Accept").isEmpty());
  }

  // ---------------------------------------------------------------- submission size

  /**
   * The head declares one byte more than the cap and no body follows it. A server that waited for
   * the body would never answer, and the socket's read timeout would fail the test.
   */
  @Test void a_declared_length_over_the_limit_is_refused_before_the_body_is_read() throws Exception
  {
    String base = capped.ensureStarted();
    Session session = fillSession();
    String submit = capped.sessionUrl(session) + "/submit";

    RawResponse declared = raw(base, submitHead(base, URI.create(submit).getPath())
        + "Content-Length: " + (SMALL_LIMIT + 1) + "\r\n");
    assertTooLarge(declared.status(), declared::header, "declared length, no body");
    assertEquals("close", declared.header("Connection").orElse(""), "the unread body ends the connection");

    HttpResponse<String> sent = post(submit, paddedInstance(2 * SMALL_LIMIT), Map.of());
    assertTooLarge(sent.statusCode(), sent.headers()::firstValue, "declared length, body sent");
    assertNotSubmitted(session);

    // The production cap is refused the same way. No body is sent, so nothing of that size is allocated.
    String defaultBase = web.ensureStarted();
    Session other = fillSession();
    RawResponse overDefault = raw(defaultBase, submitHead(defaultBase, URI.create(web.sessionUrl(other)).getPath() + "/submit")
        + "Content-Length: " + (CeeWebServer.MAX_SUBMISSION_BYTES + 1L) + "\r\n");
    assertTooLarge(overDefault.status(), overDefault::header, "over the 16 MiB default");
    assertNotSubmitted(other);
  }

  /**
   * A chunked body declares no length, so the cap is enforced by the read. The raw request never
   * sends its final chunk: a server that read to the end of the body would never answer.
   */
  @Test void a_streamed_body_over_the_limit_is_refused_once_the_limit_is_passed() throws Exception
  {
    String base = capped.ensureStarted();
    Session session = fillSession();
    String submit = capped.sessionUrl(session) + "/submit";

    String body = paddedInstance(2 * SMALL_LIMIT);
    String chunks = chunk(body.substring(0, 700)) + chunk(body.substring(700, 1400));
    RawResponse unterminated = raw(base, submitHead(base, URI.create(submit).getPath())
        + "Transfer-Encoding: chunked\r\n", chunks.getBytes(StandardCharsets.UTF_8));
    assertTooLarge(unterminated.status(), unterminated::header, "chunked, final chunk never sent");

    HttpResponse<String> streamed = HTTP.send(HttpRequest.newBuilder(URI.create(submit))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofInputStream(
            () -> new ByteArrayInputStream(paddedInstance(4 * SMALL_LIMIT).getBytes(StandardCharsets.UTF_8))))
        .build(), HttpResponse.BodyHandlers.ofString());
    assertTooLarge(streamed.statusCode(), streamed.headers()::firstValue, "streamed with no declared length");
    assertNotSubmitted(session);
  }

  @Test void a_body_exactly_at_the_limit_is_accepted() throws Exception
  {
    capped.ensureStarted();
    Session declared = fillSession();
    assertEquals(204, post(capped.sessionUrl(declared) + "/submit", paddedInstance(SMALL_LIMIT), Map.of()).statusCode());
    assertTrue(declared.submittedInstance().isPresent());

    Session streamed = fillSession();
    HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(capped.sessionUrl(streamed) + "/submit"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofInputStream(
            () -> new ByteArrayInputStream(paddedInstance(SMALL_LIMIT).getBytes(StandardCharsets.UTF_8))))
        .build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(204, response.statusCode());
    assertTrue(streamed.submittedInstance().isPresent());
  }

  @Test void the_bounded_read_stops_one_byte_past_the_limit() throws Exception
  {
    long[] served = {0};
    InputStream endless = new InputStream()
    {
      @Override public int read()
      {
        served[0]++;
        return 'x';
      }

      @Override public int read(byte[] buffer, int offset, int length)
      {
        Arrays.fill(buffer, offset, offset + length, (byte) 'x');
        served[0] += length;
        return length;
      }
    };
    assertTrue(CeeWebServer.readBounded(endless, SMALL_LIMIT).isEmpty());
    assertEquals(SMALL_LIMIT + 1, served[0], "bytes read from an endless body");

    assertEquals(SMALL_LIMIT, CeeWebServer.readBounded(new ByteArrayInputStream(new byte[SMALL_LIMIT]), SMALL_LIMIT)
        .orElseThrow().length);
    assertEquals(0, CeeWebServer.readBounded(new ByteArrayInputStream(new byte[0]), SMALL_LIMIT).orElseThrow().length);
  }

  @Test void only_a_parsable_declared_length_over_the_limit_counts()
  {
    assertFalse(CeeWebServer.declaresMoreThan(null, SMALL_LIMIT));
    assertFalse(CeeWebServer.declaresMoreThan(String.valueOf(SMALL_LIMIT), SMALL_LIMIT));
    assertTrue(CeeWebServer.declaresMoreThan(String.valueOf(SMALL_LIMIT + 1), SMALL_LIMIT));
    assertTrue(CeeWebServer.declaresMoreThan(" 1025 ", SMALL_LIMIT));
    assertTrue(CeeWebServer.declaresMoreThan(String.valueOf(Long.MAX_VALUE), SMALL_LIMIT));
    for (String unparsable : List.of("", "-", "abc", "1e9", "99999999999999999999"))
      assertFalse(CeeWebServer.declaresMoreThan(unparsable, SMALL_LIMIT), unparsable);

    assertThrows(IllegalArgumentException.class, () -> new CeeWebServer(sessions, 0));
    assertThrows(IllegalArgumentException.class, () -> new CeeWebServer(sessions, Integer.MAX_VALUE));
  }

  // ---------------------------------------------------------------- paths

  @Test void paths_outside_the_fixed_routes_serve_nothing() throws Exception
  {
    String base = web.ensureStarted();
    String session = URI.create(web.sessionUrl(fillSession())).getPath();
    List<String> probes = List.of(
        "/", "/.git/HEAD", "/.git/config", "/.env", "/.DS_Store",
        "/%2e%2e/%2e%2e/etc/passwd", "/..;/etc/passwd", "/..%2f..%2fetc%2fpasswd", "/%2e%2e%5c%2e%2e%5cetc%5cpasswd",
        "/web/session.html", "/web/cedar-embeddable-editor.js", "/cedar-cee-mcp.version",
        "/org/metadatacenter/cedar/cee/CeeWebServer.class", "/META-INF/MANIFEST.MF",
        "/cee/", "/cee/../web/session.html", "/cee/cedar-embeddable-editor.js/..;/", "/cee/cedar-embeddable-editor.js.map",
        CeeWebServer.TOKENS_PATH, CeeWebServer.TOKENS_PATH + "manifest.json", CeeWebServer.TOKENS_PATH + ".hidden.css",
        CeeWebServer.TOKENS_PATH + "../session.html", CeeWebServer.TOKENS_PATH + "%2e%2e/session.html",
        CeeWebServer.TOKENS_PATH + "..%2fsession.html", CeeWebServer.TOKENS_PATH + "base.css/..;/manifest.json",
        CeeWebServer.TOKENS_PATH + "BASE.CSS", "/s/", "/s/../health", "/s/%2e%2e/health", "/s/.git/HEAD",
        session + "/../data", session + "/data/..", session + "/%2e%2e/data", session + "/.git/HEAD",
        session + "/data;.css", UNKNOWN_SESSION + "/data");

    for (String path : probes) {
      RawResponse response = raw(base, "GET " + path + " HTTP/1.1\r\nHost: " + URI.create(base).getAuthority() + "\r\n");
      assertTrue(response.status() == 400 || response.status() == 404,
          path + " answered HTTP " + response.status());
      assertFalse(response.body().contains("<!doctype"), path + " served the host page");
      assertFalse(response.body().contains("templateObject"), path + " served session data");
      assertFalse(response.body().contains("ref:"), path + " served git metadata");
      assertEquals("nosniff", response.header("X-Content-Type-Options").orElse(""), path);
      assertEquals("no-store", response.header("Cache-Control").orElse(""), path);
    }
  }

  @Test void head_is_answered_like_get_without_a_body() throws Exception
  {
    String base = web.ensureStarted();
    String session = web.sessionUrl(fillSession());
    for (String url : List.of(base + "/health", session, session + "/data", base + CeeWebServer.CEE_BUNDLE_PATH)) {
      HttpResponse<String> head = HTTP.send(HttpRequest.newBuilder(URI.create(url))
          .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, head.statusCode(), url);
      assertEquals("", head.body(), url);
      assertEquals("nosniff", header(head, "X-Content-Type-Options"), url);
    }
    HttpResponse<String> missing = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/nope"))
        .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(404, missing.statusCode());
  }

  // ---------------------------------------------------------------- helpers

  private Session fillSession()
  {
    return sessions.create(Session.Mode.FILL, Json.asObject(TEMPLATE_JSON), null);
  }

  private static void assertNotSubmitted(Session session)
  {
    assertTrue(session.submittedInstance().isEmpty(), "an oversized submission is not recorded");
    assertFalse(session.firstSubmission().isDone(), "an oversized submission completes no waiting tool");
  }

  /** A 413 that carries the headers every response carries and may load nothing. */
  private static void assertTooLarge(int status, Function<String, Optional<String>> header, String name)
  {
    assertEquals(413, status, name);
    assertEquals("nosniff", header.apply("X-Content-Type-Options").orElse(""), name);
    assertEquals("DENY", header.apply("X-Frame-Options").orElse(""), name);
    assertEquals("no-referrer", header.apply("Referrer-Policy").orElse(""), name);
    assertEquals("same-origin", header.apply("Cross-Origin-Resource-Policy").orElse(""), name);
    assertEquals("same-origin", header.apply("Cross-Origin-Opener-Policy").orElse(""), name);
    assertEquals(WebSecurity.RESOURCE_POLICY, header.apply("Content-Security-Policy").orElse(""), name);
    assertEquals("no-store", header.apply("Cache-Control").orElse(""), name);
  }

  /** A submission that names a template, padded with a note to exactly {@code size} bytes of UTF-8. */
  private static String paddedInstance(int size)
  {
    String prefix = "{\"schema:isBasedOn\": \"https://repo.metadatacenter.org/templates/123\", \"Notes\": {\"@value\": \"";
    String suffix = "\"}}";
    int padding = size - prefix.length() - suffix.length();
    assertTrue(padding >= 0, "no instance is as small as " + size + " bytes");
    String padded = prefix + "x".repeat(padding) + suffix;
    assertEquals(size, padded.getBytes(StandardCharsets.UTF_8).length);
    return padded;
  }

  private static String submitHead(String base, String path)
  {
    return "POST " + path + " HTTP/1.1\r\nHost: " + URI.create(base).getAuthority() + "\r\n"
        + "Content-Type: application/json\r\n";
  }

  private static String chunk(String data)
  {
    return Integer.toHexString(data.getBytes(StandardCharsets.UTF_8).length) + "\r\n" + data + "\r\n";
  }

  private static String header(HttpResponse<?> response, String name)
  {
    return response.headers().firstValue(name).orElseThrow(() -> new AssertionError(
        "no " + name + " on " + response.request().method() + " " + response.uri() + " (HTTP " + response.statusCode() + ")"));
  }

  /** A policy as a map from directive name to its source list, in order. */
  private static Map<String, List<String>> directives(String policy)
  {
    Map<String, List<String>> directives = new LinkedHashMap<>();
    for (String directive : policy.split(";")) {
      String[] tokens = directive.trim().split("\\s+");
      if (tokens.length == 0 || tokens[0].isEmpty())
        continue;
      String name = tokens[0].toLowerCase(Locale.ROOT);
      assertFalse(directives.containsKey(name), "the policy repeats " + name);
      directives.put(name, List.of(tokens).subList(1, tokens.length));
    }
    return directives;
  }

  private static HttpResponse<String> get(String url) throws Exception
  {
    return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(String url, String body, Map<String, String> headers) throws Exception
  {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body));
    headers.forEach(request::header);
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private record RawResponse(int status, Map<String, String> headers, String body)
  {
    Optional<String> header(String name)
    {
      return Optional.ofNullable(headers.get(name.toLowerCase(Locale.ROOT)));
    }
  }

  /**
   * Sends a request head exactly as written, ending it, and reads one response. The body is read by
   * its {@code Content-Length}, so a connection the server keeps open does not stall the read.
   */
  private static RawResponse raw(String base, String head) throws IOException
  {
    return raw(base, head, new byte[0]);
  }

  /** As {@link #raw(String, String)}, with request body bytes sent after the head, exactly as given. */
  private static RawResponse raw(String base, String head, byte[] requestBody) throws IOException
  {
    URI uri = URI.create(base);
    try (Socket socket = new Socket(uri.getHost(), uri.getPort())) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write((head + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
      out.write(requestBody);
      out.flush();
      InputStream in = new BufferedInputStream(socket.getInputStream());
      String statusLine = line(in);
      Map<String, String> headers = new LinkedHashMap<>();
      for (String line = line(in); !line.isEmpty(); line = line(in)) {
        int colon = line.indexOf(':');
        headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
      }
      int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
      byte[] body = in.readNBytes(length);
      return new RawResponse(Integer.parseInt(statusLine.split(" ")[1]), headers,
          new String(body, StandardCharsets.UTF_8));
    }
  }

  private static String line(InputStream in) throws IOException
  {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    for (int b = in.read(); b != '\n'; b = in.read()) {
      if (b == -1)
        throw new IOException("connection closed mid-line after " + bytes);
      if (b != '\r')
        bytes.write(b);
    }
    return bytes.toString(StandardCharsets.ISO_8859_1);
  }
}
