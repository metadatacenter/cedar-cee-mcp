package org.metadatacenter.cedar.cee;

import com.sun.net.httpserver.Headers;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The browser-facing defences of the session web server. The loopback bind keeps other machines
 * out, but any page open in the user's browser can still send requests to a loopback port. These
 * rules limit what such a page can do:
 *
 * <ul>
 *   <li>A request whose {@code Host} is not a loopback name is refused. A page whose own host name
 *       has been re-pointed at 127.0.0.1 (DNS rebinding) therefore cannot read a session.</li>
 *   <li>A request that writes, or that asks to upgrade the connection to a WebSocket, is refused
 *       when it comes from another origin. A foreign page can neither submit an instance nor
 *       hold a socket open to this server.</li>
 *   <li>Every response carries headers that stop content sniffing, framing, referrer leaks and
 *       cross-origin reads, and a Content-Security-Policy. The host page's policy admits its own
 *       inline script by hash, the bundle served here, and the terminology and bridge servers the
 *       editor calls.</li>
 * </ul>
 */
final class WebSecurity
{
  /** Session pages, session data and every error: never written to a cache. */
  static final String NO_STORE = "no-store";

  /** The bundle and the token stylesheets: cacheable, but revalidated, so a rebuilt jar is seen. */
  static final String REVALIDATE = "no-cache";

  /** The policy for every response that is not the host page: it may load nothing and be framed by nothing. */
  static final String RESOURCE_POLICY = "default-src 'none'; frame-ancestors 'none'";

  static final String PERMISSIONS_POLICY =
      "camera=(), microphone=(), geolocation=(), payment=(), usb=(), display-capture=()";

  /**
   * CEE renders a static video field with YouTube's embedded player, the one frame it creates.
   */
  static final String VIDEO_FRAME_SOURCE = "https://www.youtube.com";

  private static final Set<String> LOOPBACK_NAMES = Set.of("127.0.0.1", "localhost", "[::1]");

  private static final Pattern INLINE_SCRIPT = Pattern.compile(
      "<script(?![^>]*\\bsrc\\s*=)[^>]*>(.*?)</script\\s*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  private WebSecurity()
  {
  }

  /** Sets the headers every response carries. */
  static void apply(Headers headers, String cacheControl, String contentSecurityPolicy)
  {
    headers.set("X-Content-Type-Options", "nosniff");
    headers.set("X-Frame-Options", "DENY");
    headers.set("Referrer-Policy", "no-referrer");
    headers.set("Permissions-Policy", PERMISSIONS_POLICY);
    headers.set("Cross-Origin-Resource-Policy", "same-origin");
    headers.set("Cross-Origin-Opener-Policy", "same-origin");
    headers.set("Content-Security-Policy", contentSecurityPolicy);
    headers.set("Cache-Control", cacheControl);
  }

  /**
   * The Content-Security-Policy of the host page. Each source it allows answers a need of the page
   * or of the CEE bundle:
   *
   * <ul>
   *   <li>{@code script-src}: the bundle from this server, and the page's inline scripts by their
   *       SHA-256 digests. Nothing is evaluated from a string.</li>
   *   <li>{@code style-src 'unsafe-inline'}: the page's own style block, and the component styles
   *       the editor injects at runtime.</li>
   *   <li>{@code img-src http: https: data: blob:}: a static image field may name any image, by
   *       URL or inline.</li>
   *   <li>{@code font-src data:}: the editor embeds its fonts.</li>
   *   <li>{@code connect-src}: this server, and the services the editor calls.</li>
   *   <li>{@code worker-src blob:}: the editor tests a value against a field's pattern in a worker
   *       it builds from a blob, so a runaway expression can be stopped.</li>
   *   <li>{@code frame-src}: a static video field embeds YouTube's player.</li>
   * </ul>
   *
   * @param page     the host page, whose inline scripts are admitted by digest
   * @param services base URLs of the services the editor calls; their origins are admitted
   */
  static String hostPagePolicy(String page, List<String> services)
  {
    StringBuilder scripts = new StringBuilder("'self'");
    for (String script : inlineScripts(page))
      scripts.append(" 'sha256-").append(sha256(script)).append('\'');
    StringBuilder connect = new StringBuilder("'self'");
    for (String service : services)
      connect.append(' ').append(origin(service));
    return String.join("; ",
        "default-src 'none'",
        "script-src " + scripts,
        "style-src 'self' 'unsafe-inline'",
        "img-src 'self' data: blob: http: https:",
        "font-src 'self' data:",
        "connect-src " + connect,
        "worker-src blob:",
        "frame-src " + VIDEO_FRAME_SOURCE,
        "object-src 'none'",
        "base-uri 'none'",
        "form-action 'self'",
        "frame-ancestors 'none'");
  }

  /**
   * The text of every inline script in a page, as a browser hashes it. The HTML parser turns each
   * CR LF and lone CR into LF before a script's text is hashed, so the same is done here.
   */
  static List<String> inlineScripts(String page)
  {
    List<String> scripts = new ArrayList<>();
    Matcher matcher = INLINE_SCRIPT.matcher(page);
    while (matcher.find()) {
      String text = matcher.group(1);
      if (text != null)
        scripts.add(text.replace("\r\n", "\n").replace('\r', '\n'));
    }
    return scripts;
  }

  /**
   * Whether a {@code Host} header names this machine's loopback interface. A request with no
   * {@code Host} comes from no browser, so it is not the rebinding case and is let through.
   */
  static boolean isLoopbackHost(@Nullable String hostHeader)
  {
    if (hostHeader == null)
      return true;
    String host = hostHeader.trim().toLowerCase(Locale.ROOT);
    int portSeparator = host.startsWith("[") ? host.indexOf("]:") + 1 : host.lastIndexOf(':');
    if (portSeparator > 0)
      host = host.substring(0, portSeparator);
    return LOOPBACK_NAMES.contains(host);
  }

  /**
   * Whether a request that writes, or asks for a protocol upgrade, comes from another origin.
   * Reads ({@code GET} and {@code HEAD} without an upgrade) are never refused here: a session link
   * may be opened from any page, and the browser's same-origin rules already keep a foreign page
   * from reading the answer.
   *
   * <p>A browser states the relation in {@code Sec-Fetch-Site}; only {@code same-origin} and
   * {@code none} (the user's own navigation) pass. A browser too old to send it still sends
   * {@code Origin} with a write, which must then be this server's own. A request with neither
   * header comes from no browser and passes. An {@code Origin} of {@code null} passes only beside
   * a {@code Sec-Fetch-Site} that vouches for it, because a page whose referrer policy is
   * {@code no-referrer} sends {@code null} for its own writes too.
   *
   * @param port the port this server is listening on, which its own origin carries
   */
  static boolean isCrossOrigin(String method, Headers headers, int port)
  {
    boolean upgrade = headers.containsKey("Upgrade") || headers.containsKey("Sec-WebSocket-Key")
        || "websocket".equalsIgnoreCase(headers.getFirst("Sec-Fetch-Mode"));
    if (("GET".equals(method) || "HEAD".equals(method)) && !upgrade)
      return false;
    String site = headers.getFirst("Sec-Fetch-Site");
    if (site != null && !"same-origin".equals(site) && !"none".equals(site))
      return true;
    String origin = headers.getFirst("Origin");
    if (origin == null)
      return false;
    if ("null".equals(origin))
      return site == null;
    return !isOwnOrigin(origin, port);
  }

  private static boolean isOwnOrigin(String origin, int port)
  {
    try {
      URI uri = new URI(origin);
      String host = uri.getHost();
      return "http".equals(uri.getScheme()) && host != null
          && LOOPBACK_NAMES.contains(host.toLowerCase(Locale.ROOT)) && uri.getPort() == port;
    } catch (java.net.URISyntaxException e) {
      return false;
    }
  }

  private static String origin(String url)
  {
    URI uri = URI.create(url);
    return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
  }

  private static String sha256(String text)
  {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("every Java platform provides SHA-256", e);
    }
  }
}
