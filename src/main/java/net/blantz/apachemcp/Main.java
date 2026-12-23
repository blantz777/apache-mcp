// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The apache-mcp server: Apache httpd's configuration, status and logs over MCP on stdio. */
public final class Main {

  /** The version the jar was built as, from its manifest; "dev" when run from class files. */
  static final String VERSION = version(Main.class.getPackage().getImplementationVersion());

  static String version(final String built) {
    return built == null || built.isBlank() ? "dev" : built;
  }

  private static final String INSTRUCTIONS =
      """
      Apache HTTP Server on the host this server runs on: its configuration, live status and logs. \
      Everything is read-only unless the operator switched the reload tool on. To see what a \
      request meets, call apache_directives with its host and path. Before a configuration change \
      is installed, call apache_configtest with the proposed text. Log lines come with visitors' \
      addresses masked and query strings cut, unless the operator chose otherwise.""";

  private Main() {}

  /**
   * Starts the server and serves until stdin closes.
   *
   * @param args unused
   */
  public static void main(final String[] args) {
    final McpJsonMapper json = McpJsonDefaults.getMapper();
    final Settings settings = Settings.from(System.getenv());
    final ApacheService service =
        new ApacheService(settings, new Exec(Duration.ofSeconds(30)), Main::fetch);
    final McpSyncServer server =
        McpServer.sync(new StdioServerTransportProvider(json))
            .serverInfo("apache-mcp", VERSION)
            .instructions(INSTRUCTIONS)
            .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
            .tools(tools(service, json, !settings.reload().isEmpty()))
            .build();
    Runtime.getRuntime().addShutdownHook(new Thread(server::close));
  }

  /** Fetches the status page; the address comes from the operator's settings, never from a tool. */
  static String fetch(final String url) throws IOException {
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    try {
      final HttpResponse<String> response =
          client.send(
              HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        throw new IOException("status " + response.statusCode());
      }
      return response.body();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted", e);
    }
  }

  /** How a tool turns its arguments into text. */
  @FunctionalInterface
  interface Handler {
    String handle(Map<String, Object> arguments) throws Exception;
  }

  private static final String NONE = "{\"type\":\"object\",\"properties\":{}}";
  private static final String LOG_PICK =
      """
      "host":{"type":"string","description":"Read this virtual host's own log. Default: the server's."},
      "file":{"type":"string","description":"Read this file instead; it must be one apache_logs lists."},
      "lines":{"type":"integer","description":"How many lines, newest last. Default 50, at most 500."},
      "contains":{"type":"string","description":"Only lines that hold this text."}""";

  static List<SyncToolSpecification> tools(
      final ApacheService service, final McpJsonMapper json, final boolean reload) {
    final List<SyncToolSpecification> tools = new ArrayList<>();
    tools.add(
        tool(json, true, "apache_info",
            "The server's version, how it was built, its MPM and where its files are (httpd -V).",
            NONE, a -> service.info()));
    tools.add(
        tool(json, true, "apache_vhosts",
            "The virtual hosts: each one's name, other names, address, file and line, and what it"
                + " serves (document root, proxied paths, redirects), then httpd's own view of"
                + " which host answers on which address (httpd -S).",
            NONE, a -> service.vhosts()));
    tools.add(
        tool(json, true, "apache_modules",
            "The loaded modules (httpd -M).",
            """
            {"type":"object","properties":{
              "filter":{"type":"string","description":"Only modules whose name contains this, e.g. proxy."}}}
            """,
            a -> service.modules(string(a, "filter"))));
    tools.add(
        tool(json, true, "apache_config_files",
            "The configuration files in the order httpd reads them, includes followed, and any"
                + " that could not be read.",
            NONE, a -> service.files()));
    tools.add(
        tool(json, true, "apache_directives",
            "The directives that apply to a request, each with its file, line and the sections"
                + " around it: the proxy rules, access rules, headers, rewrites, TLS or log"
                + " settings for a host and path. Passwords and credentials are replaced by stars.",
            """
            {"type":"object","properties":{
              "host":{"type":"string","description":"A host name, e.g. www.example.org: the server level and the virtual hosts that answer to it. Default: every virtual host."},
              "path":{"type":"string","description":"A request path, e.g. /music/x: sections and rules for other paths are left out. Default: every path."},
              "kind":{"type":"string","enum":["proxy","auth","headers","rewrite","tls","logs","all"],"description":"Which directives. Default all."}}}
            """,
            a -> service.directives(string(a, "host"), string(a, "path"), string(a, "kind"))));
    tools.add(
        tool(json, true, "apache_configtest",
            "Check the configuration's syntax (httpd -t). With proposed, check the configuration"
                + " on disk with that text added, without installing it: use it before a change"
                + " goes in. Nothing on the server is changed. A proposed text may not hold"
                + " LoadModule, LoadFile, Include or Perl lines.",
            """
            {"type":"object","properties":{
              "proposed":{"type":"string","description":"Configuration text to check together with what is on disk. Default: check only what is on disk."},
              "context":{"type":"string","enum":["server","vhost"],"description":"Where the text would go: at server level (default), or inside a virtual host."}}}
            """,
            a -> service.configtest(string(a, "proposed"), string(a, "context"))));
    tools.add(
        tool(json, true, "apache_status",
            "Live figures from mod_status: uptime, requests and bytes per second, busy and idle"
                + " workers, and what the workers are doing.",
            NONE, a -> service.status()));
    tools.add(
        tool(json, true, "apache_logs",
            "The log files that can be read: the ones the configuration names, each with its"
                + " virtual host, and whether this server may read them.",
            NONE, a -> service.logs()));
    tools.add(
        tool(json, true, "apache_error_log",
            "Recent lines of an error log. Visitors' addresses are masked.",
            "{\"type\":\"object\",\"properties\":{" + LOG_PICK
                + ",\"level\":{\"type\":\"string\",\"description\":\"Only lines at least this grave: emerg, alert, crit, error, warn, notice, info or debug.\"}}}",
            a -> service.errorLog(string(a, "file"), string(a, "host"), string(a, "level"), string(a, "contains"), integer(a, "lines", 50))));
    tools.add(
        tool(json, true, "apache_access_log",
            "Recent requests from an access log, or with summary=true counts by status and the"
                + " paths and visitors seen most. Visitors' addresses are masked and query"
                + " strings cut.",
            "{\"type\":\"object\",\"properties\":{" + LOG_PICK
                + """
                ,"status":{"type":"string","description":"Only this status (404) or class (5xx)."},
                "path":{"type":"string","description":"Only paths that start with this."},
                "summary":{"type":"boolean","description":"Counts instead of lines."}}}
                """,
            a -> service.accessLog(string(a, "file"), string(a, "host"),
                new Logs.Filter(string(a, "status"), string(a, "path"), string(a, "contains")),
                integer(a, "lines", 50), Boolean.parseBoolean(string(a, "summary")))));
    if (reload) {
      tools.add(
          tool(json, false, "apache_reload",
              "Reload httpd gracefully so it takes up the configuration on disk. The"
                  + " configuration is checked first, and nothing is reloaded if the check fails.",
              NONE, a -> service.reload()));
    }
    return tools;
  }

  private static SyncToolSpecification tool(
      final McpJsonMapper json,
      final boolean readOnly,
      final String name,
      final String description,
      final String schema,
      final Handler handler) {
    final McpSchema.Tool tool =
        McpSchema.Tool.builder(name, json, schema)
            .description(description)
            .annotations(new McpSchema.ToolAnnotations(null, readOnly, false, readOnly, false, null))
            .build();
    return SyncToolSpecification.builder()
        .tool(tool)
        .callHandler((exchange, request) -> call(handler, request.arguments()))
        .build();
  }

  static McpSchema.CallToolResult call(final Handler handler, final Map<String, Object> arguments) {
    try {
      return McpSchema.CallToolResult.builder()
          .addTextContent(handler.handle(arguments == null ? Map.of() : arguments))
          .isError(false)
          .build();
    } catch (Exception e) {
      return McpSchema.CallToolResult.builder()
          .addTextContent(String.valueOf(e.getMessage()))
          .isError(true)
          .build();
    }
  }

  static String string(final Map<String, Object> a, final String name) {
    final Object value = a.get(name);
    return value == null ? "" : value.toString();
  }

  static int integer(final Map<String, Object> a, final String name, final int fallback) {
    final Object value = a.get(name);
    if (value instanceof Number n) {
      return n.intValue();
    }
    try {
      return value == null ? fallback : Integer.parseInt(value.toString().trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
