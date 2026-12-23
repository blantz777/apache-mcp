// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * A configuration as read from its files, and the questions asked of it.
 *
 * @param top the lines outside every section, in the order httpd reads them
 * @param files every file read, the main one first
 * @param problems what could not be read or did not add up
 * @param serverRoot what relative paths start from
 */
record Config(List<Node> top, List<Path> files, List<String> problems, Path serverRoot) {

  /** The kinds of directive that can be asked for, with the starts of their names. */
  static final Map<String, List<String>> KINDS = kinds();

  private static final Set<String> PATH_FIRST =
      Set.of("proxypass", "proxypassreverse", "alias", "scriptalias");
  private static final Set<String> CLAIMING = Set.of("proxypass", "alias", "scriptalias");
  private static final Set<String> PATTERN_FIRST =
      Set.of("proxypassmatch", "aliasmatch", "scriptaliasmatch");
  private static final Set<String> LOGS = Set.of("errorlog", "customlog", "transferlog");
  private static final Pattern BASIC =
      Pattern.compile("(?i)\\b(Basic|Bearer)\\s+[A-Za-z0-9+/._~-]{8,}=*");
  private static final Pattern USERINFO = Pattern.compile("://[^/@\\s\"]+:[^/@\\s\"]+@");

  private static Map<String, List<String>> kinds() {
    final Map<String, List<String>> kinds = new LinkedHashMap<>();
    kinds.put("proxy", List.of("proxy", "sslproxy", "balancermember"));
    kinds.put("auth", List.of("auth", "require", "satisfy", "allow", "deny", "order"));
    kinds.put("headers", List.of("header", "requestheader"));
    kinds.put("rewrite", List.of("rewrite", "redirect", "alias", "scriptalias"));
    kinds.put("tls", List.of("ssl"));
    kinds.put("logs", List.of("errorlog", "customlog", "transferlog", "logformat", "loglevel"));
    kinds.put("all", List.of(""));
    return kinds;
  }

  /** A path as httpd reads it: as is when absolute, else under the server root. */
  Path resolve(final String path) {
    final Path given = Path.of(path);
    return (given.isAbsolute() ? given : serverRoot.resolve(given)).normalize();
  }

  /**
   * A virtual host.
   *
   * @param node its section
   * @param name its {@code ServerName}, blank when it has none
   * @param aliases its {@code ServerAlias} names
   */
  record Vhost(Node node, String name, List<String> aliases) {

    /** Whether a request for this host name would be this virtual host's by name. */
    boolean answers(final String host) {
      final String wanted = host.toLowerCase(Locale.ROOT);
      if (bare(name).equals(wanted)) {
        return true;
      }
      return aliases.stream().anyMatch(alias -> glob(alias.toLowerCase(Locale.ROOT)).matcher(wanted).matches());
    }

    String label() {
      return name.isEmpty() ? node.written() : name;
    }
  }

  /** A ServerName without the scheme and port it may carry. */
  static String bare(final String serverName) {
    return serverName.replaceFirst("^[a-zA-Z]+://", "").replaceFirst(":\\d+$", "").toLowerCase(Locale.ROOT);
  }

  private static Pattern glob(final String alias) {
    final StringBuilder regex = new StringBuilder();
    for (final char c : alias.toCharArray()) {
      regex.append(c == '*' ? ".*" : c == '?' ? "." : Pattern.quote(String.valueOf(c)));
    }
    return Pattern.compile(regex.toString());
  }

  /** Every virtual host, in the order httpd reads them. */
  List<Vhost> vhosts() {
    final List<Vhost> found = new ArrayList<>();
    vhosts(top, found);
    return found;
  }

  private static void vhosts(final List<Node> nodes, final List<Vhost> found) {
    for (final Node node : nodes) {
      if (node.section() && node.is("VirtualHost")) {
        String name = "";
        final List<String> aliases = new ArrayList<>();
        for (final Node inner : flat(node.children())) {
          if (inner.is("ServerName")) {
            name = inner.first();
          } else if (inner.is("ServerAlias")) {
            aliases.addAll(inner.words());
          }
        }
        found.add(new Vhost(node, name, aliases));
      } else if (node.section()) {
        vhosts(node.children(), found);
      }
    }
  }

  /** The directives of some lines and of the sections in them, sections themselves left out. */
  static List<Node> flat(final List<Node> nodes) {
    final List<Node> all = new ArrayList<>();
    for (final Node node : nodes) {
      if (node.section()) {
        all.addAll(flat(node.children()));
      } else {
        all.add(node);
      }
    }
    return all;
  }

  /**
   * A directive that applies, with the sections it sits in.
   *
   * @param node the directive
   * @param context the sections around it, outermost first; empty at server level
   */
  record Found(Node node, List<Node> context) {

    /** One line for a reader: where it is, what surrounds it, and the directive with secrets hidden. */
    String line() {
      final StringBuilder out = new StringBuilder(node.where()).append("  ");
      for (final Node section : context) {
        out.append(section.written()).append(" › ");
      }
      return out.append(discreet(node)).toString();
    }
  }

  /** A directive as written, with a password or credential in it replaced by stars. */
  static String discreet(final Node node) {
    final String lower = node.lower();
    if (lower.contains("password") || lower.contains("secret") || lower.contains("passphrase")) {
      return node.name() + " ***";
    }
    final String hidden = BASIC.matcher(node.written()).replaceAll("$1 ***");
    return USERINFO.matcher(hidden).replaceAll("://***@");
  }

  /**
   * The directives that apply to a request.
   *
   * @param host a host name: only the server level and the virtual hosts that answer to it are
   *     looked at; blank for every virtual host
   * @param path a request path such as {@code /music/x}: sections and directives for other paths
   *     are left out; blank for every path
   * @param kind one of {@link #KINDS}
   * @return them, in the order httpd reads them
   */
  List<Found> applying(final String host, final String path, final String kind) {
    final List<Found> found = new ArrayList<>();
    collect(top, new ArrayList<>(), host, path, KINDS.get(kind), found);
    return found;
  }

  private void collect(
      final List<Node> nodes,
      final List<Node> context,
      final String host,
      final String path,
      final List<String> starts,
      final List<Found> found) {
    for (final Node node : nodes) {
      if (!node.section()) {
        if (starts.stream().anyMatch(node.lower()::startsWith) && forPath(node, path)) {
          found.add(new Found(node, List.copyOf(context)));
        }
        continue;
      }
      if (node.is("VirtualHost") && !host.isEmpty() && !vhostOf(node).answers(host)) {
        continue;
      }
      if (!path.isEmpty() && !sectionCovers(node, path)) {
        continue;
      }
      context.add(node);
      collect(node.children(), context, host, path, starts, found);
      context.remove(context.size() - 1);
    }
  }

  private Vhost vhostOf(final Node section) {
    return vhosts().stream().filter(v -> v.node() == section).findFirst().orElseThrow();
  }

  /** Whether a section can hold directives for a path; only Location sections can rule one out. */
  static boolean sectionCovers(final Node section, final String path) {
    final List<String> words = section.words();
    if (words.isEmpty()) {
      return true;
    }
    if (section.is("LocationMatch")) {
      return finds(words.get(0), path);
    }
    if (section.is("Location")) {
      return "~".equals(words.get(0))
          ? words.size() < 2 || finds(words.get(1), path)
          : under(words.get(0), path);
    }
    return true;
  }

  /** Whether a directive that names a path of its own is for this one. */
  static boolean forPath(final Node node, final String path) {
    final String first = node.first();
    if (path.isEmpty() || !first.startsWith("/") && !first.startsWith("^")) {
      return true;
    }
    if (PATH_FIRST.contains(node.lower())) {
      return under(first, path);
    }
    return !PATTERN_FIRST.contains(node.lower()) || finds(first, path);
  }

  /** Apache's prefix rule: the path is the prefix, or continues it at a slash. */
  static boolean under(final String prefix, final String path) {
    if (path.equals(prefix) || prefix.endsWith("/") && path.startsWith(prefix)) {
      return true;
    }
    return path.startsWith(prefix + "/");
  }

  private static boolean finds(final String regex, final String path) {
    try {
      return Pattern.compile(regex).matcher(path).find();
    } catch (PatternSyntaxException e) {
      // httpd's PCRE reads some patterns Java's doesn't: then we can't rule the section out.
      return true;
    }
  }

  /** The virtual host a directive belongs to, by its label; blank at server level. */
  String site(final List<Node> context) {
    return context.stream()
        .filter(section -> section.is("VirtualHost"))
        .findFirst()
        .map(section -> vhostOf(section).label())
        .orElse("");
  }

  /**
   * A path the configuration lays claim to: a {@code <Location>}, or a directive that names a
   * path of its own, such as ProxyPass or Alias.
   *
   * @param path the path
   * @param node the section or directive
   * @param site its virtual host's label, blank at server level
   */
  record Claim(String path, Node node, String site) {

    /** How this claim meets another: "the same path", "under" or "over" it, or null. */
    String meets(final Claim other) {
      final String mine = path.replaceFirst("(?<=.)/$", "");
      final String theirs = other.path.replaceFirst("(?<=.)/$", "");
      if (mine.equals(theirs)) {
        return "the same path as";
      }
      return under(theirs, mine) ? "under" : under(mine, theirs) ? "over" : null;
    }
  }

  /**
   * The paths claimed at server level and in the virtual hosts that answer to a host.
   *
   * @param host a host name, blank for every virtual host
   */
  List<Claim> claims(final String host) {
    final List<Claim> claims = new ArrayList<>();
    claims(top, "", host, claims);
    return claims;
  }

  private void claims(final List<Node> nodes, final String site, final String host, final List<Claim> claims) {
    for (final Node node : nodes) {
      final String first = node.first();
      if (!node.section()) {
        if (CLAIMING.contains(node.lower()) && first.startsWith("/")) {
          claims.add(new Claim(first, node, site));
        }
      } else if (node.is("VirtualHost")) {
        final Vhost vhost = vhostOf(node);
        if (host.isEmpty() || vhost.answers(host)) {
          claims(node.children(), vhost.label(), host, claims);
        }
      } else if (node.is("Location")) {
        if (first.startsWith("/")) {
          claims.add(new Claim(first, node, site));
        }
      } else {
        claims(node.children(), site, host, claims);
      }
    }
  }

  /**
   * A log file the configuration names.
   *
   * @param file where it is
   * @param error whether it is an error log; else an access log
   * @param vhost the virtual host it belongs to, blank for the server's own
   * @param node the directive that names it
   */
  record LogFile(Path file, boolean error, String vhost, Node node) {}

  /** The log files the configuration writes; logs piped to a program or sent to syslog are left out. */
  List<LogFile> logs() {
    final List<LogFile> logs = new ArrayList<>();
    for (final Found found : applying("", "", "logs")) {
      final Node node = found.node();
      final String target = node.first();
      if (!LOGS.contains(node.lower()) || target.isEmpty() || target.startsWith("|") || target.contains(":") && !target.startsWith("/")) {
        continue;
      }
      logs.add(new LogFile(resolve(target), node.is("ErrorLog"), site(found.context()), node));
    }
    return logs;
  }
}
