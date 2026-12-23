// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the tools do: each method is one tool and answers in text. */
final class ApacheService {

  /** The largest proposed configuration that is checked. */
  static final int MAX_PROPOSED = 256 * 1024;

  /**
   * Directives a proposed configuration may not hold: at a syntax check httpd loads the modules
   * and reads the files they name, and mod_perl runs code.
   */
  static final Set<String> REFUSED = Set.of("loadmodule", "loadfile", "include", "includeoptional");

  private static final Pattern BUILD = Pattern.compile("-D (\\w+)=\"([^\"]*)\"");
  private static final Map<Character, String> STATES = states();

  /** Fetches a web address's text. */
  @FunctionalInterface
  interface Fetcher {
    String get(String url) throws IOException;
  }

  private final Settings settings;
  private final Runner runner;
  private final Fetcher fetcher;

  ApacheService(final Settings settings, final Runner runner, final Fetcher fetcher) {
    this.settings = settings;
    this.runner = runner;
    this.fetcher = fetcher;
  }

  private static Map<Character, String> states() {
    final Map<Character, String> states = new LinkedHashMap<>();
    states.put('_', "waiting for a connection");
    states.put('S', "starting up");
    states.put('R', "reading a request");
    states.put('W', "sending a reply");
    states.put('K', "keepalive");
    states.put('D', "DNS lookup");
    states.put('C', "closing a connection");
    states.put('L', "logging");
    states.put('G', "finishing gracefully");
    states.put('I', "idle cleanup");
    states.put('.', "open slot, no process");
    return states;
  }

  private Runner.Result httpd(final String... args) throws IOException {
    final List<String> command = new ArrayList<>(List.of(settings.bin()));
    command.addAll(List.of(args));
    if (!settings.configRoot().isEmpty() && !command.contains("-f")) {
      command.addAll(List.of("-f", settings.configRoot()));
    }
    return runner.run(command);
  }

  /** What httpd printed, or an error that carries it when httpd refused. */
  private String asked(final String... args) throws IOException {
    final Runner.Result result = httpd(args);
    if (!result.ok()) {
      throw new IOException(
          settings.bin() + " " + String.join(" ", args) + " failed (exit " + result.exit() + "):\n" + result.output().strip());
    }
    return result.output().strip();
  }

  /** The build settings {@code httpd -V} names, such as HTTPD_ROOT and SERVER_CONFIG_FILE. */
  Map<String, String> build() throws IOException {
    final Map<String, String> build = new LinkedHashMap<>();
    final Matcher matcher = BUILD.matcher(asked("-V"));
    while (matcher.find()) {
      build.put(matcher.group(1), matcher.group(2));
    }
    return build;
  }

  /** Reads the configuration from its files, the main one from the settings or from httpd itself. */
  Config config() throws IOException {
    final Map<String, String> build = build();
    final Path serverRoot = Path.of(build.getOrDefault("HTTPD_ROOT", "/etc/httpd"));
    return ConfigParser.parse(main(build, serverRoot), serverRoot);
  }

  private Path main(final Map<String, String> build, final Path serverRoot) {
    final String main =
        settings.configRoot().isEmpty()
            ? build.getOrDefault("SERVER_CONFIG_FILE", "conf/httpd.conf")
            : settings.configRoot();
    return serverRoot.resolve(main).normalize();
  }

  String info() throws IOException {
    return asked("-V");
  }

  String modules(final String filter) throws IOException {
    final String wanted = filter.toLowerCase(Locale.ROOT);
    final List<String> lines =
        asked("-M").lines().filter(line -> line.toLowerCase(Locale.ROOT).contains(wanted)).toList();
    return lines.isEmpty() ? "No loaded module's name contains '" + filter + "'." : String.join("\n", lines);
  }

  String vhosts() throws IOException {
    final Config config = config();
    final StringBuilder out = new StringBuilder();
    for (final Config.Vhost vhost : config.vhosts()) {
      out.append(vhost.label()).append("  ").append(vhost.node().written()).append("  ").append(vhost.node().where()).append('\n');
      if (!vhost.aliases().isEmpty()) {
        out.append("  also answers to: ").append(String.join(" ", vhost.aliases())).append('\n');
      }
      for (final Node node : Config.flat(vhost.node().children())) {
        if (node.is("DocumentRoot") || node.is("ProxyPass") || node.is("ProxyPassMatch") || node.is("Redirect")) {
          out.append("  ").append(Config.discreet(node)).append('\n');
        }
      }
    }
    if (out.length() == 0) {
      out.append("The configuration has no <VirtualHost>: the server itself answers every request.\n");
    }
    final Runner.Result dump = httpd("-S");
    out.append("\nAs httpd itself resolves them (").append(settings.bin()).append(" -S):\n").append(dump.output().strip());
    return out.append(problems(config)).toString();
  }

  private static String problems(final Config config) {
    return config.problems().isEmpty() ? "" : "\n\nNot read, so possibly incomplete:\n  " + String.join("\n  ", config.problems());
  }

  String files() throws IOException {
    final Config config = config();
    final StringBuilder out = new StringBuilder("Server root: " + config.serverRoot() + "\nFiles, in the order httpd reads them:\n");
    config.files().forEach(file -> out.append("  ").append(file).append('\n'));
    return out.append(problems(config)).toString().strip();
  }

  /**
   * The directives that apply to a host and path.
   *
   * @param host a host name, blank for all virtual hosts
   * @param path a request path, blank for all
   * @param kind one of {@link Config#KINDS}, blank for all
   */
  String directives(final String host, final String path, final String kind) throws IOException {
    final String wanted = kind.isBlank() ? "all" : kind.strip().toLowerCase(Locale.ROOT);
    if (!Config.KINDS.containsKey(wanted)) {
      throw new IllegalArgumentException("kind is one of " + String.join(", ", Config.KINDS.keySet()) + ", not '" + kind + "'.");
    }
    final Config config = config();
    final StringBuilder out = new StringBuilder();
    if (!host.isBlank() && config.vhosts().stream().noneMatch(v -> v.answers(host.strip()))) {
      out.append("No virtual host is named ").append(host.strip()).append(" (they are: ")
          .append(String.join(", ", config.vhosts().stream().map(Config.Vhost::label).toList()))
          .append("). httpd would give such a request to the first virtual host on its address; only the server-level directives are listed.\n\n");
    }
    final List<Config.Found> found = config.applying(host.strip(), path.strip(), wanted);
    if (found.isEmpty()) {
      out.append("No ").append("all".equals(wanted) ? "" : wanted + " ").append("directive applies.");
    }
    found.forEach(f -> out.append(f.line()).append('\n'));
    if (!path.isBlank() && !found.isEmpty()) {
      out.append("\n<Directory>, <Files> and <If> sections are listed whatever the path: which file a path leads to is not worked out here.");
    }
    return out.append(problems(config)).toString().strip();
  }

  /**
   * Checks the live configuration, or the live configuration with a proposed piece added.
   *
   * @param proposed the piece's text, blank to check what is on disk
   * @param context where the piece would go: {@code server} or {@code vhost}
   */
  String configtest(final String proposed, final String context) throws IOException {
    if (proposed.isBlank()) {
      final Runner.Result result = httpd("-t");
      return (result.ok() ? "PASSED" : "FAILED") + ": the configuration on disk\n" + result.output().strip();
    }
    final boolean inVhost = "vhost".equalsIgnoreCase(context.strip());
    if (!inVhost && !context.isBlank() && !"server".equalsIgnoreCase(context.strip())) {
      throw new IllegalArgumentException("context is server or vhost, not '" + context + "'.");
    }
    if (proposed.length() > MAX_PROPOSED) {
      throw new IllegalArgumentException("The proposed configuration is larger than " + MAX_PROPOSED / 1024 + " KB.");
    }
    final Path dir = Files.createTempDirectory("apache-mcp-check");
    try {
      final Path piece = dir.resolve("proposed.conf");
      Files.writeString(piece, proposed.endsWith("\n") ? proposed : proposed + "\n", StandardCharsets.UTF_8);
      for (final Node node : walk(ConfigParser.alone(piece).top())) {
        if (REFUSED.contains(node.lower()) || node.lower().startsWith("perl")) {
          throw new IllegalArgumentException(
              "Line " + node.line() + ": " + node.name() + " is not checked here, because a syntax check would load or run what it names. Take the line out and check the rest.");
        }
      }
      final Map<String, String> build = build();
      final Path live = main(build, Path.of(build.getOrDefault("HTTPD_ROOT", "/etc/httpd")));
      final Path wrapper = dir.resolve("check.conf");
      final String include = "Include \"" + piece + "\"\n";
      Files.writeString(
          wrapper,
          "Include \"" + live + "\"\n"
              + (inVhost ? "<VirtualHost 127.0.0.1:65535>\nServerName apache-mcp-check.invalid\n" + include + "</VirtualHost>\n" : include),
          StandardCharsets.UTF_8);
      final Runner.Result result = httpd("-t", "-f", wrapper.toString());
      final String said = result.output().strip().replace(piece.toString(), "the proposed configuration").replace(wrapper.toString(), "the check's wrapper");
      return (result.ok() ? "PASSED" : "FAILED") + ": the configuration on disk with the proposed piece added at "
          + (inVhost ? "virtual-host" : "server") + " level\n" + said
          + "\n\nThis checks syntax, that each directive is allowed where it stands and that its module is loaded. It does not show how the piece behaves beside the directives of a particular virtual host.";
    } finally {
      try (var left = Files.walk(dir)) {
        left.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  /** Every line of a tree, without recursion: a proposed text may nest as deep as it likes. */
  private static List<Node> walk(final List<Node> top) {
    final List<Node> all = new ArrayList<>(top);
    for (int i = 0; i < all.size(); i++) {
      if (all.get(i).section()) {
        all.addAll(all.get(i).children());
      }
    }
    return all;
  }

  /** mod_status' figures, with the scoreboard counted. */
  String status() throws IOException {
    final String page;
    try {
      page = fetcher.get(settings.statusUrl());
    } catch (IOException e) {
      throw new IOException(
          "No answer from " + settings.statusUrl() + " (" + e.getMessage() + "). mod_status must be loaded and a <Location /server-status> with SetHandler server-status must allow this host; set APACHE_STATUS_URL if it is elsewhere.",
          e);
    }
    final StringBuilder out = new StringBuilder();
    for (final String line : page.lines().toList()) {
      if (line.startsWith("Scoreboard: ")) {
        final Map<Character, Integer> counts = new LinkedHashMap<>();
        line.substring(12).chars().forEach(c -> counts.merge((char) c, 1, Integer::sum));
        out.append("Workers by state:\n");
        counts.forEach((state, count) -> out.append("  ").append(count).append("  ").append(STATES.getOrDefault(state, String.valueOf(state))).append('\n'));
      } else if (!line.startsWith("TLSSessionCache") && !line.isBlank()) {
        out.append(line).append('\n');
      }
    }
    return out.toString().strip();
  }

  /** The log files that may be read: the configuration's own and the operator's extra ones. */
  String logs() throws IOException {
    final Config config = config();
    final StringBuilder out = new StringBuilder();
    for (final Config.LogFile log : config.logs()) {
      out.append(log.error() ? "error   " : "access  ").append(log.file())
          .append(log.vhost().isEmpty() ? "  (server)" : "  (" + log.vhost() + ")")
          .append(Files.isReadable(log.file()) ? "" : Files.exists(log.file()) ? "  NOT READABLE by this server's user" : "  not there (yet)").append('\n');
    }
    settings.extraLogs().forEach(file -> out.append("extra   ").append(file).append('\n'));
    return out.length() == 0 ? "The configuration names no log file. Set APACHE_LOGS to the ones to read." : out.toString().strip();
  }

  /**
   * Picks the log to read: the named file when it is one that may be read, else the host's own
   * log, else the server's.
   */
  Path pick(final Config config, final boolean error, final String file, final String host) {
    final List<Config.LogFile> logs = config.logs().stream().filter(log -> log.error() == error).toList();
    if (!file.isBlank()) {
      final Path asked = Path.of(file.strip()).toAbsolutePath().normalize();
      if (settings.extraLogs().contains(asked) || config.logs().stream().anyMatch(log -> log.file().equals(asked))) {
        return asked;
      }
      throw new IllegalArgumentException(asked + " is not a log file the configuration names. apache_logs lists the ones that can be read.");
    }
    final String wanted = host.strip();
    return logs.stream()
        .filter(log -> !wanted.isEmpty() && config.vhosts().stream().anyMatch(v -> v.label().equals(log.vhost()) && v.answers(wanted)))
        .findFirst()
        .or(() -> logs.stream().filter(log -> log.vhost().isEmpty()).findFirst())
        .or(() -> logs.stream().findFirst())
        .map(Config.LogFile::file)
        .orElseThrow(() -> new IllegalArgumentException("The configuration names no " + (error ? "error" : "access") + " log file. Name one with file (apache_logs lists them)."));
  }

  String errorLog(final String file, final String host, final String level, final String contains, final int limit) throws IOException {
    if (!level.isBlank() && !Logs.LEVELS.contains(level.strip().toLowerCase(Locale.ROOT))) {
      throw new IllegalArgumentException("level is one of " + String.join(", ", Logs.LEVELS) + ", not '" + level + "'.");
    }
    final Path log = pick(config(), true, file, host);
    final List<String> lines = Logs.errors(Logs.tail(log, Logs.MAX_BYTES), level.strip(), contains, limit, settings.unmasked());
    return log + ", newest last:\n" + (lines.isEmpty() ? "(no line passes the filter)" : String.join("\n", lines));
  }

  String accessLog(final String file, final String host, final Logs.Filter filter, final int limit, final boolean summary) throws IOException {
    final Path log = pick(config(), false, file, host);
    final List<String> all = Logs.tail(log, Logs.MAX_BYTES);
    if (summary) {
      return log + "\n" + Logs.summary(all, filter, settings.unmasked());
    }
    final List<String> lines = Logs.hits(all, filter, limit, settings.unmasked());
    return log + ", newest last:\n" + (lines.isEmpty() ? "(no line passes the filter)" : String.join("\n", lines));
  }

  /** Reloads httpd gracefully, only after the configuration on disk passes its check. */
  String reload() throws IOException {
    if (settings.reload().isEmpty()) {
      throw new IllegalStateException("Reloading is off. Start the server with APACHE_ALLOW_RELOAD=true to allow it.");
    }
    final Runner.Result check = httpd("-t");
    if (!check.ok()) {
      return "NOT RELOADED: the configuration on disk fails its check.\n" + check.output().strip();
    }
    final Runner.Result result = runner.run(settings.reload());
    return (result.ok() ? "RELOADED gracefully: requests in progress finish on the old configuration." : "RELOAD FAILED (exit " + result.exit() + "); httpd keeps running on the configuration it had.")
        + (result.output().isBlank() ? "" : "\n" + result.output().strip());
  }
}
