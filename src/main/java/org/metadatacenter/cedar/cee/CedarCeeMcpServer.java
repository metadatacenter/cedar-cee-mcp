package org.metadatacenter.cedar.cee;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP server that displays CEDAR templates and instances in the user's browser via the CEDAR
 * Embeddable Editor (CEE), and collects user-populated instances back into the conversation. The
 * form-presentation counterpart to {@code cedar-artifact-mcp} (authoring) and
 * {@code cedar-artifact-rest-mcp} (persistence).
 *
 * <p>The display surface is a loopback-only web server ({@link CeeWebServer}) hosting a single
 * page that loads the CEE web-component bundle; tools ({@link CeeTools}) create sessions, open
 * browser tabs, and wait for / collect submitted instances. See {@code DESIGN.md} and
 * {@code README.md}.
 */
public final class CedarCeeMcpServer
{
  private static final String SERVER_NAME = "cedar-cee-mcp";
  private static final String SERVER_VERSION = loadVersion();

  private CedarCeeMcpServer() {}

  /**
   * Reads the build-stamped version from the filtered {@code <name>.version} resource. Falls back
   * to "unknown" when the resource is missing or was copied without filtering (e.g. an IDE run
   * that skips Maven resource filtering), so the server still starts.
   */
  private static String loadVersion()
  {
    try (java.io.InputStream in =
             CedarCeeMcpServer.class.getResourceAsStream("/" + SERVER_NAME + ".version")) {
      if (in != null) {
        java.util.Properties props = new java.util.Properties();
        props.load(in);
        String version = props.getProperty("version");
        if (version != null && !version.isBlank() && !version.startsWith("${"))
          return version;
      }
    } catch (java.io.IOException | IllegalArgumentException ignored) {
      // Properties.load also rejects malformed Unicode escapes.
    }
    return "unknown";
  }

  public static void main(String[] args) throws InterruptedException
  {
    SessionStore sessions = new SessionStore();
    CeeWebServer web = new CeeWebServer(sessions);
    CeeTools tools = new CeeTools(sessions, web, new BrowserOpener());

    var spec = McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper()))
        .serverInfo(SERVER_NAME, SERVER_VERSION)
        .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
        .toolCall(pingTool(), CedarCeeMcpServer::pingHandler);

    for (CeeTools.RegisteredTool registered : tools.all())
      spec.toolCall(registered.tool(), registered.handler());

    McpSyncServer server = spec.build();

    // Stdio transport reads from System.in on a background thread; keep main alive until the JVM
    // is interrupted (typically when the parent process closes stdin).
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      web.stop();
      server.close();
    }));
    Thread.currentThread().join();
  }

  // ---------------------------------------------------------------- ping

  private static McpSchema.Tool pingTool()
  {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("message", Map.of("type", "string", "description", "Arbitrary string to echo back."));

    Map<String, Object> schema = ToolSchemas.object(properties, List.of("message"));

    return McpSchema.Tool.builder("ping", schema)
        .title("ping")
        .description("Echoes the message with the running MCP server name and build version. "
            + "Reports the embedded CEE version and SHA-256 of cedar-embeddable-editor.js, "
            + "or says the identity is unavailable if verification fails. "
            + "Opens no browser, starts no web server and makes no network requests.")
        .build();
  }

  private static McpSchema.CallToolResult pingHandler(
      McpSyncServerExchange exchange, McpSchema.CallToolRequest request)
  {
    Object raw = request.arguments() == null ? null : request.arguments().get("message");
    String message = raw == null ? "" : raw.toString();

    return McpSchema.CallToolResult.builder()
        .content(List.of(McpSchema.TextContent.builder(
            "pong: " + message + " (" + SERVER_NAME + " " + SERVER_VERSION + ") "
                + CeeBundleIdentity.DESCRIPTION).build()))
        .isError(false)
        .build();
  }
}
