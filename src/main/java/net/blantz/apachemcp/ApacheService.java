// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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

  /**
   * The network as the tools use it. Only fetching a page must be given; the rest says "not
   * available" until it is.
   */
  @FunctionalInterface
  interface Fetcher {

    /** A page's text; anything but a 200 is an error. */
    String get(String url) throws IOException;

    /** The status an address answers with, redirects not followed and the body not read. */
    default int status(final String url) throws IOException {
      throw new IOException("not available");
    }

    /** Opens and closes a connection, to see that something listens there. */
    default void connect(final String host, final int port) throws IOException {
      throw new IOException("not available");
    }
  }

  private final Settings settings;
  private final Runner runner;
  private final Fetcher fetcher;
  private final Clock clock;

  ApacheService(final Settings settings, final Runner runner, final Fetcher fetcher) {
    this(settings, runner, fetcher, Clock.systemDefaultZone());
  }

  ApacheService(final Settings settings, final Runner runner, final Fetcher fetcher, final Clock clock) {
    this.settings = settings;
    this.runner = runner;
    this.fetcher = fetcher;
    this.clock = clock;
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
   * @param host the site the piece is meant for, to compare its paths with that site's; blank
   *     compares with every site
   */
  String configtest(final String proposed, final String context, final String host) throws IOException {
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
      final Config parsed = ConfigParser.alone(piece);
      for (final Node node : walk(parsed.top())) {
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
          + overlaps(parsed, host.strip())
          + "\n\nThis checks syntax, that each directive is allowed where it stands and that its module is loaded. It does not show how the piece behaves beside the directives of a particular virtual host.";
    } finally {
      try (var left = Files.walk(dir)) {
        left.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  /** The paths of a proposed piece that the configuration on disk already lays claim to. */
  private String overlaps(final Config proposed, final String host) throws IOException {
    final List<Config.Claim> live = config().claims(host);
    final List<String> lines = new ArrayList<>();
    for (final Config.Claim mine : proposed.claims("")) {
      for (final Config.Claim theirs : live) {
        final String how = mine.meets(theirs);
        if (how != null) {
          lines.add("  line " + mine.node().line() + ", " + mine.path() + ": " + how + " " + Config.discreet(theirs.node())
              + " at " + theirs.node().where() + (theirs.site().isEmpty() ? " (server level)" : " (" + theirs.site() + ")"));
        }
      }
    }
    if (lines.isEmpty()) {
      return "\n\nNo path in the proposed piece is already in the configuration" + (host.isEmpty() ? "." : " for " + host + ".");
    }
    return "\n\nPaths the configuration already has" + (host.isEmpty() ? "" : " for " + host)
        + " (if the piece is not installed yet, these would be set twice or overlap; the later or more specific one wins):\n"
        + String.join("\n", lines.subList(0, Math.min(lines.size(), 20)))
        + (lines.size() > 20 ? "\n  and " + (lines.size() - 20) + " more" : "");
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

  private Instant cutoff(final String since) {
    final Duration window = Logs.window(since);
    return window == null ? null : clock.instant().minus(window);
  }

  String errorLog(
      final String file,
      final String host,
      final String level,
      final String contains,
      final int limit,
      final String since,
      final boolean summary)
      throws IOException {
    if (!level.isBlank() && !Logs.LEVELS.contains(level.strip().toLowerCase(Locale.ROOT))) {
      throw new IllegalArgumentException("level is one of " + String.join(", ", Logs.LEVELS) + ", not '" + level + "'.");
    }
    final Instant cutoff = cutoff(since);
    final Path log = pick(config(), true, file, host);
    final Logs.Read read = Logs.gather(log, cutoff, line -> Logs.errorTime(line, clock.getZone()));
    if (summary) {
      return read.header() + "\n" + Logs.errorSummary(Logs.errors(read.lines(), level.strip(), contains, Integer.MAX_VALUE, true), settings.unmasked());
    }
    final List<String> lines = Logs.errors(read.lines(), level.strip(), contains, limit, settings.unmasked());
    return read.header() + ", newest last:\n" + (lines.isEmpty() ? "(no line passes the filter)" : String.join("\n", lines));
  }

  String accessLog(
      final String file,
      final String host,
      final Logs.Filter filter,
      final int limit,
      final boolean summary,
      final String since)
      throws IOException {
    final Instant cutoff = cutoff(since);
    final Path log = pick(config(), false, file, host);
    final Logs.Read read = Logs.gather(log, cutoff, Logs::accessTime);
    if (summary) {
      return read.header() + "\n" + Logs.summary(read.lines(), filter, settings.unmasked());
    }
    final List<String> lines = Logs.hits(read.lines(), filter, limit, settings.unmasked());
    return read.header() + ", newest last:\n" + (lines.isEmpty() ? "(no line passes the filter)" : String.join("\n", lines));
  }

  /** Each site's certificate with the days it has left, the nearest expiry first. */
  String certificates(final String host) throws IOException {
    final List<Checks.Cert> certs = Checks.certificates(config(), host.strip());
    if (certs.isEmpty()) {
      return "No SSLCertificateFile applies" + (host.isBlank() ? "." : " to " + host.strip() + ".");
    }
    final Instant now = clock.instant();
    return String.join("\n", certs.stream().map(c -> c.line(now)).toList());
  }

  /** Whether a backend accepts a connection, in words. */
  private String answer(final Checks.Backend backend) {
    try {
      fetcher.connect(backend.host(), backend.port());
      return "answers    ";
    } catch (IOException e) {
      return "NO ANSWER  ";
    }
  }

  /** Whether each proxied backend accepts a connection. */
  String backends(final String host) throws IOException {
    final List<Checks.Backend> backends = Checks.backends(config(), host.strip());
    if (backends.isEmpty()) {
      return "No ProxyPass or BalancerMember names a backend" + (host.isBlank() ? "." : " for " + host.strip() + ".");
    }
    final StringBuilder out = new StringBuilder();
    for (final Checks.Backend backend : backends) {
      out.append(answer(backend)).append(backend.address()).append("  used by ").append(String.join(", ", backend.users().subList(0, Math.min(3, backend.users().size()))))
          .append(backend.users().size() > 3 ? " and " + (backend.users().size() - 3) + " more" : "").append('\n');
    }
    return out.append("\nA backend that answers accepts connections on its port; whether it serves the right thing is not checked.").toString();
  }

  private String probed() {
    try {
      final int status = fetcher.status(settings.probeUrl());
      return (status < 400 ? "ANSWERS: " : "ANSWERS BADLY: ") + settings.probeUrl() + " gave " + status;
    } catch (IOException e) {
      return "NO ANSWER: " + settings.probeUrl() + " (" + e.getMessage() + ")";
    }
  }

  /** Fetches the site's probe address and says what it answered. */
  String probe() {
    if (settings.probeUrl().isEmpty()) {
      throw new IllegalStateException("No probe address is set. Start the server with APACHE_PROBE_URL, for example https://www.example.org/.");
    }
    return probed();
  }

  /**
   * Reloads httpd gracefully, only after the configuration on disk passes its check; with a probe
   * address set, the site is fetched before and after.
   *
   * @param dryRun do everything but the reload itself
   */
  String reload(final boolean dryRun) throws IOException {
    if (settings.reload().isEmpty()) {
      throw new IllegalStateException("Reloading is off. Start the server with APACHE_ALLOW_RELOAD=true to allow it.");
    }
    final Runner.Result check = httpd("-t");
    if (!check.ok()) {
      return "NOT RELOADED: the configuration on disk fails its check.\n" + check.output().strip();
    }
    final boolean probing = !settings.probeUrl().isEmpty();
    final String before = probing ? probed() : "";
    if (dryRun) {
      return "DRY RUN: nothing was reloaded.\nConfiguration check: passed"
          + (probing ? "\nSite now: " + before : "")
          + "\nWould run: " + String.join(" ", settings.reload());
    }
    final Runner.Result result = runner.run(settings.reload());
    final StringBuilder out =
        new StringBuilder(result.ok() ? "RELOADED gracefully: requests in progress finish on the old configuration." : "RELOAD FAILED (exit " + result.exit() + "); httpd keeps running on the configuration it had.");
    if (!result.output().isBlank()) {
      out.append('\n').append(result.output().strip());
    }
    if (probing) {
      final String after = probed();
      out.append("\nSite before: ").append(before).append("\nSite after:  ").append(after);
      if (before.startsWith("ANSWERS:") && !after.startsWith("ANSWERS:")) {
        out.append("\nWARNING: the site answered before the reload and does not answer well after it.");
      }
    }
    return out.toString();
  }

  /** The setup check, as the user this program runs as. */
  Doctor.Report doctor() {
    return Doctor.check(settings, this, System.getProperty("user.name"), Runtime.version().toString(), Main.VERSION);
  }

  /** One check that must not stop the others. */
  @FunctionalInterface
  private interface Check {
    String run() throws Exception;
  }

  private static String tried(final Check check) {
    try {
      return check.run();
    } catch (Exception e) {
      return "not checked: " + String.valueOf(e.getMessage()).lines().findFirst().orElse("");
    }
  }

  /** Everything at once: what needs attention first, then each check's own line. */
  String diagnose() {
    final List<String> attention = new ArrayList<>();
    final List<String> lines = new ArrayList<>();
    final Instant now = clock.instant();
    lines.add("Server: " + tried(() -> info().lines().findFirst().orElse("")));
    lines.add("Configuration: " + tried(() -> {
      final Runner.Result check = httpd("-t");
      if (!check.ok()) {
        attention.add("The configuration on disk fails its check: " + check.output().strip().lines().reduce((a, b) -> b).orElse(""));
      }
      return check.ok() ? "passes its check" : "FAILS its check";
    }));
    lines.add("Files: " + tried(() -> {
      final Config config = config();
      config.problems().forEach(problem -> attention.add("Configuration not fully read: " + problem));
      return config.files().size() + " read, " + config.vhosts().size() + " virtual host(s)"
          + (config.vhosts().isEmpty() ? "" : ": " + String.join(", ", config.vhosts().stream().map(Config.Vhost::label).toList()));
    }));
    lines.add("Workers: " + tried(() -> String.join(", ", status().lines().filter(l -> l.startsWith("BusyWorkers") || l.startsWith("IdleWorkers") || l.startsWith("ReqPerSec")).toList())));
    if (!settings.probeUrl().isEmpty()) {
      final String probed = probed();
      if (!probed.startsWith("ANSWERS:")) {
        attention.add("The site: " + probed);
      }
      lines.add("Site: " + probed);
    }
    lines.add("Certificates: " + tried(() -> {
      final List<Checks.Cert> certs = Checks.certificates(config(), "");
      certs.stream().filter(c -> c.needsAttention(now)).forEach(c -> attention.add("Certificate: " + c.line(now)));
      return certs.isEmpty() ? "none" : certs.size() + ", nearest: " + certs.get(0).line(now);
    }));
    lines.add("Backends: " + tried(() -> {
      final List<Checks.Backend> backends = Checks.backends(config(), "");
      int silent = 0;
      for (final Checks.Backend backend : backends) {
        if (answer(backend).startsWith("NO")) {
          silent++;
          attention.add("Backend " + backend.address() + " does not answer (used by " + backend.users().get(0) + ")");
        }
      }
      return backends.isEmpty() ? "none" : backends.size() + ", " + (backends.size() - silent) + " answer";
    }));
    lines.add("Errors in the last hour: " + tried(() -> {
      final Logs.Read read = Logs.gather(pick(config(), true, "", ""), now.minus(Duration.ofHours(1)), line -> Logs.errorTime(line, clock.getZone()));
      final List<String> grave = Logs.errors(read.lines(), "error", "", Integer.MAX_VALUE, true);
      if (!grave.isEmpty()) {
        attention.add(grave.size() + " error-log line(s) at level error or graver in the last hour; apache_error_log with summary groups them");
      }
      return String.valueOf(grave.size());
    }));
    return (attention.isEmpty() ? "Nothing needs attention." : attention.size() + " thing(s) need attention:\n  " + String.join("\n  ", attention))
        + "\n\n" + String.join("\n", lines);
  }
}
