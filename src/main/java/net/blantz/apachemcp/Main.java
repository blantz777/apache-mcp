// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.io.PrintStream;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The apache-mcp server: Apache httpd's configuration, status and logs over MCP, on stdio or (port
 * mode) over HTTP on a port of this host itself.
 */
public final class Main {

  /** The version the jar was built as, from its manifest; "dev" when run from class files. */
  static final String VERSION = version(Main.class.getPackage().getImplementationVersion());

  static String version(final String built) {
    return built == null || built.isBlank() ? "dev" : built;
  }

  private static final String INSTRUCTIONS =
      """
      Apache HTTP Server on the host this server runs on: its configuration, live status and logs. \
      Everything is read-only unless the operator switched the reload tool on. For "is anything \
      wrong?" start with apache_diagnose. To see what a request meets, call apache_directives \
      with its host and path. Before a configuration change is installed, call apache_configtest \
      with the proposed text and the host it is for. Log lines come with visitors' addresses \
      masked and query strings cut, unless the operator chose otherwise.""";

  private Main() {}

  private static final String USAGE =
      """
      apache-mcp: an MCP server for the Apache HTTP Server, over stdin and stdout.

        java -jar apache-mcp.jar            serve on stdin and stdout (what an MCP client starts)
        java -jar apache-mcp.jar serve      port mode: serve over HTTP on 127.0.0.1, for a web
                                            server in front to pass on; every request needs the token
        java -jar apache-mcp.jar token      print a new token for port mode
        java -jar apache-mcp.jar doctor     check that this host and this user are set up for it
        java -jar apache-mcp.jar version    print the version

      Settings are environment variables (APACHE_BIN, APACHE_CONFIG, APACHE_STATUS_URL,
      APACHE_PROBE_URL, APACHE_LOGS, APACHE_UNMASKED, APACHE_ALLOW_RELOAD, APACHE_RELOAD_COMMAND;
      for port mode APACHE_MCP_PORT, APACHE_MCP_TOKEN_FILE, APACHE_MCP_HOSTS, APACHE_MCP_ORIGINS);
      the README describes them.""";

  /**
   * Serves, or with a command does that and ends.
   *
   * @param args none to serve on stdio; {@code serve}, {@code token}, {@code doctor}, {@code
   *     version} or {@code help}
   */
  public static void main(final String[] args) {
    final Settings settings = Settings.from(System.getenv());
    final ApacheService service =
        new ApacheService(settings, new Exec(Duration.ofSeconds(30)), new Network(), java.time.Clock.systemDefaultZone());
    final McpJsonMapper json = McpJsonDefaults.getMapper();
    if (args.length > 0 && "serve".equals(args[0])) {
      final HttpTransport port = serve(System.getenv(), service, !settings.reload().isEmpty(), json, System.err);
      if (port == null) {
        System.exit(1);
      }
      Runtime.getRuntime().addShutdownHook(new Thread(port::close));
      return;
    }
    final int code = command(args, service, System.out);
    if (code >= 0) {
      System.exit(code);
    }
    final McpSyncServer server =
        McpServer.sync(new StdioServerTransportProvider(json))
            .serverInfo("apache-mcp", VERSION)
            .instructions(INSTRUCTIONS)
            .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
            .tools(tools(service, json, !settings.reload().isEmpty()))
            .build();
    Runtime.getRuntime().addShutdownHook(new Thread(server::close));
  }

  /**
   * Starts port mode.
   *
   * @return the open port's transport, or null when it could not start; why is on {@code err}
   */
  static HttpTransport serve(
      final Map<String, String> env,
      final ApacheService service,
      final boolean reload,
      final McpJsonMapper json,
      final PrintStream err) {
    final CallLog log = new CallLog(err, Clock.systemUTC());
    try {
      final Listen listen = Listen.from(env);
      final HttpTransport transport = new HttpTransport(listen, listen.token(), json, log);
      McpServer.sync(transport)
          .serverInfo("apache-mcp", VERSION)
          .instructions(INSTRUCTIONS)
          .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
          .tools(catalog(service, json, reload).stream().map(entry -> logged(entry, log)).toList())
          .build();
      final int port = transport.start();
      log.note(
          "listening on http://127.0.0.1:" + port + HttpTransport.PATH + ", version " + VERSION
              + (reload ? ", the reload tool is on" : ", read-only"));
      return transport;
    } catch (IOException | IllegalArgumentException e) {
      err.println("apache-mcp serve: " + e.getMessage());
      return null;
    }
  }

  /** A tool for port mode: the same handler, with each call written to the call log. */
  static McpStatelessServerFeatures.SyncToolSpecification logged(final Entry entry, final CallLog log) {
    return McpStatelessServerFeatures.SyncToolSpecification.builder()
        .tool(entry.tool())
        .callHandler(
            (context, request) -> {
              final Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
              final long start = System.nanoTime();
              final McpSchema.CallToolResult result = call(entry.handler(), arguments);
              log.call(
                  String.valueOf(context.get(HttpTransport.FROM)),
                  entry.tool().name(),
                  arguments,
                  (System.nanoTime() - start) / 1_000_000,
                  Boolean.TRUE.equals(result.isError()));
              return result;
            })
        .build();
  }

  /**
   * Runs a command given on the command line.
   *
   * @return the exit code, or -1 when there is no command and the server should serve
   */
  static int command(final String[] args, final ApacheService service, final java.io.PrintStream out) {
    if (args.length == 0) {
      return -1;
    }
    switch (args[0]) {
      case "doctor":
        final Doctor.Report report = service.doctor();
        out.println(report.text());
        return report.usable() ? 0 : 1;
      case "token":
        out.println(Listen.fresh(new SecureRandom()));
        return 0;
      case "version", "--version":
        out.println("apache-mcp " + VERSION);
        return 0;
      case "help", "--help", "-h":
        out.println(USAGE);
        return 0;
      default:
        out.println("Unknown command '" + args[0] + "'.\n\n" + USAGE);
        return 2;
    }
  }

  /** How a tool turns its arguments into text. */
  @FunctionalInterface
  interface Handler {
    String handle(Map<String, Object> arguments) throws Exception;
  }

  private static final String NONE = "{\"type\":\"object\",\"properties\":{}}";
  private static final String HOST =
      "{\"type\":\"object\",\"properties\":{\"host\":{\"type\":\"string\",\"description\":\"Only the sites that answer to this host name. Default: every site.\"}}}";
  private static final String LOG_PICK =
      """
      "host":{"type":"string","description":"Read this virtual host's own log. Default: the server's."},
      "file":{"type":"string","description":"Read this file instead; it must be one apache_logs lists."},
      "lines":{"type":"integer","description":"How many lines, newest last. Default 50, at most 500."},
      "contains":{"type":"string","description":"Only lines that hold this text."},
      "since":{"type":"string","description":"Only the last so long: a number and m, h or d, e.g. 30m, 2h, 7d. Rotated copies of the log are read too when it reaches that far back."},
      "summary":{"type":"boolean","description":"Counts instead of lines."}""";

  /**
   * A tool and what answers it.
   *
   * @param tool its name, description and arguments
   * @param handler what turns its arguments into text
   */
  record Entry(McpSchema.Tool tool, Handler handler) {}

  /** The tools as stdio serves them. */
  static List<SyncToolSpecification> tools(
      final ApacheService service, final McpJsonMapper json, final boolean reload) {
    return catalog(service, json, reload).stream()
        .map(
            entry ->
                SyncToolSpecification.builder()
                    .tool(entry.tool())
                    .callHandler((exchange, request) -> call(entry.handler(), request.arguments()))
                    .build())
        .toList();
  }

  static List<Entry> catalog(
      final ApacheService service, final McpJsonMapper json, final boolean reload) {
    final List<Entry> tools = new ArrayList<>();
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
                + " goes in. The answer also lists the paths of the proposed text that the"
                + " configuration already has. Nothing on the server is changed. A proposed text"
                + " may not hold LoadModule, LoadFile, Include or Perl lines.",
            """
            {"type":"object","properties":{
              "proposed":{"type":"string","description":"Configuration text to check together with what is on disk. Default: check only what is on disk."},
              "context":{"type":"string","enum":["server","vhost"],"description":"Where the text would go: at server level (default), or inside a virtual host."},
              "host":{"type":"string","description":"The site the text is meant for: its paths are compared with that site's and the server's. Default: with every site's."}}}
            """,
            a -> service.configtest(string(a, "proposed"), string(a, "context"), string(a, "host"))));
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
            "Recent lines of an error log, or with summary=true its messages counted by kind"
                + " (AH code), each with its newest line. Visitors' addresses are masked.",
            "{\"type\":\"object\",\"properties\":{" + LOG_PICK
                + ",\"level\":{\"type\":\"string\",\"description\":\"Only lines at least this grave: emerg, alert, crit, error, warn, notice, info or debug.\"}}}",
            a -> service.errorLog(string(a, "file"), string(a, "host"), string(a, "level"), string(a, "contains"), integer(a, "lines", 50), string(a, "since"), bool(a, "summary"))));
    tools.add(
        tool(json, true, "apache_access_log",
            "Recent requests from an access log, or with summary=true counts by status and the"
                + " paths and visitors seen most. Visitors' addresses are masked and query"
                + " strings cut.",
            "{\"type\":\"object\",\"properties\":{" + LOG_PICK
                + """
                ,"status":{"type":"string","description":"Only this status (404) or class (5xx)."},
                "path":{"type":"string","description":"Only paths that start with this."}}}
                """,
            a -> service.accessLog(string(a, "file"), string(a, "host"),
                new Logs.Filter(string(a, "status"), string(a, "path"), string(a, "contains")),
                integer(a, "lines", 50), bool(a, "summary"), string(a, "since"))));
    tools.add(
        tool(json, true, "apache_certificates",
            "Each site's TLS certificate: the days until it expires (the nearest first, marked"
                + " SOON under 21 days and EXPIRED after), its names and its file.",
            HOST, a -> service.certificates(string(a, "host"))));
    tools.add(
        tool(json, true, "apache_backends",
            "Whether each server that httpd passes requests on to (ProxyPass, BalancerMember)"
                + " accepts a connection, with the sites and lines that use it. Use it when a"
                + " proxied path answers 502 or 503.",
            HOST, a -> service.backends(string(a, "host"))));
    tools.add(
        tool(json, true, "apache_probe",
            "Fetch the site's own address as the operator set it and say what it answered:"
                + " whether the site is up, seen from the server itself.",
            NONE, a -> service.probe()));
    tools.add(
        tool(json, true, "apache_diagnose",
            "Everything at once, for 'is anything wrong?': the configuration check, the files"
                + " and virtual hosts, workers, the site's probe, certificates near expiry,"
                + " backends that do not answer and errors in the last hour. What needs"
                + " attention comes first.",
            NONE, a -> service.diagnose()));
    tools.add(
        tool(json, true, "apache_doctor",
            "Whether this server is set up to do its job on this host: can it run httpd, read"
                + " the configuration, the logs and the certificates, reach the status page."
                + " For each thing it cannot do, the command that puts it right. Use it when a"
                + " tool fails or says a file cannot be read.",
            NONE, a -> service.doctor().text()));
    if (reload) {
      tools.add(
          tool(json, false, "apache_reload",
              "Reload httpd gracefully so it takes up the configuration on disk. The"
                  + " configuration is checked first, and nothing is reloaded if the check fails."
                  + " With a probe address set, the site is fetched before and after. Use"
                  + " dry_run first to see what would happen.",
              """
              {"type":"object","properties":{
                "dry_run":{"type":"boolean","description":"Check the configuration and the site, and say what would run, without reloading."}}}
              """,
              a -> service.reload(bool(a, "dry_run"))));
    }
    return tools;
  }

  private static Entry tool(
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
    return new Entry(tool, handler);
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

  static boolean bool(final Map<String, Object> a, final String name) {
    return Boolean.parseBoolean(string(a, name));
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
