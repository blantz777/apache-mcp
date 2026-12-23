// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the end of a log file and keeps visitors' addresses out of what is returned. */
final class Logs {

  /** The most of a file's end that is read. */
  static final int MAX_BYTES = 4 << 20;

  /** The most lines one call returns. */
  static final int MAX_LINES = 500;

  /** The error log's levels, the gravest first. */
  static final List<String> LEVELS =
      List.of("emerg", "alert", "crit", "error", "warn", "notice", "info", "debug");

  // An optional virtual host, then the common log format's start; what follows is kept as "rest".
  private static final Pattern ACCESS =
      Pattern.compile(
          "^(?:(\\S+) )??(\\S+) \\S+ (\\S+) \\[([^\\]]+)\\] \"([^\"]*)\" (\\d{3}) (\\S+)(.*)$");
  private static final Pattern AGENT = Pattern.compile("\"[^\"]*\" \"([^\"]*)\"");
  private static final Pattern CLIENT = Pattern.compile("\\[client ([^\\]]+?)(:\\d+)?\\]");
  private static final Pattern LEVEL = Pattern.compile("\\[(?:[\\w-]*:)?([a-z]+)\\d?\\]");
  private static final Pattern IPV4 = Pattern.compile("\\b(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})\\.\\d{1,3}\\b");

  private Logs() {}

  /**
   * The last lines of a file.
   *
   * @param file the file
   * @param maxBytes how much of its end to read
   * @return whole lines only, oldest first
   * @throws IOException when it can't be read
   */
  static List<String> tail(final Path file, final int maxBytes) throws IOException {
    try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
      final long start = Math.max(0, in.length() - maxBytes);
      final byte[] bytes = new byte[(int) (in.length() - start)];
      in.seek(start);
      in.readFully(bytes);
      final List<String> lines =
          new ArrayList<>(Arrays.asList(new String(bytes, StandardCharsets.UTF_8).split("\\R")));
      if (start > 0 && !lines.isEmpty()) {
        lines.remove(0);
      }
      lines.removeIf(String::isBlank);
      return lines;
    }
  }

  /** An address with its last part hidden: enough to tell visitors apart, not to find one. */
  static String mask(final String address) {
    if (address.contains(":")) {
      final String[] groups = address.split(":");
      return groups.length < 4 ? address : groups[0] + ":" + groups[1] + ":" + groups[2] + "::x";
    }
    return IPV4.matcher(address).replaceAll("$1.x");
  }

  /** How many lines to give for what was asked: at least 1, at most {@link #MAX_LINES}. */
  static int capped(final int asked) {
    return Math.max(1, Math.min(asked, MAX_LINES));
  }

  private static List<String> last(final List<String> lines, final int limit) {
    return lines.subList(Math.max(0, lines.size() - capped(limit)), lines.size());
  }

  /**
   * The newest error-log lines that pass the filters.
   *
   * @param lines the file's lines, oldest first
   * @param level the least grave level wanted, blank for all
   * @param contains text a line must hold, blank for none
   * @param limit how many to give
   * @param unmasked whether client addresses stay whole
   */
  static List<String> errors(
      final List<String> lines,
      final String level,
      final String contains,
      final int limit,
      final boolean unmasked) {
    final int worst = LEVELS.indexOf(level.toLowerCase(Locale.ROOT));
    final String wanted = contains.toLowerCase(Locale.ROOT);
    final List<String> kept = new ArrayList<>();
    for (final String line : lines) {
      if (!line.toLowerCase(Locale.ROOT).contains(wanted)) {
        continue;
      }
      if (worst >= 0) {
        final Matcher found = LEVEL.matcher(line);
        final int at = found.find() ? LEVELS.indexOf(found.group(1)) : -1;
        if (at < 0 || at > worst) {
          continue;
        }
      }
      kept.add(unmasked ? line : maskClients(line));
    }
    return last(kept, limit);
  }

  private static String maskClients(final String line) {
    final Matcher matcher = CLIENT.matcher(line);
    final StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      matcher.appendReplacement(out, Matcher.quoteReplacement("[client " + mask(matcher.group(1)) + "]"));
    }
    return matcher.appendTail(out).toString();
  }

  /**
   * One request of an access log.
   *
   * @param vhost the virtual host, when the log's format starts with one; else blank
   * @param client the visitor's address
   * @param user the signed-in name, or "-"
   * @param time when, as logged
   * @param method GET, POST and so on; blank when the request line was not a request
   * @param path the path asked for, query string included
   * @param status the answer's status
   * @param bytes the answer's size as logged
   * @param agent the visitor's program, when the format has it; else blank
   */
  record Hit(
      String vhost,
      String client,
      String user,
      String time,
      String method,
      String path,
      int status,
      String bytes,
      String agent) {

    static Hit parse(final String line) {
      final Matcher m = ACCESS.matcher(line);
      if (!m.matches()) {
        return null;
      }
      final String[] request = m.group(5).split(" ");
      final Matcher agent = AGENT.matcher(m.group(8));
      return new Hit(
          m.group(1) == null ? "" : m.group(1),
          m.group(2),
          m.group(3),
          m.group(4),
          request.length > 1 ? request[0] : "",
          request.length > 1 ? request[1] : m.group(5),
          Integer.parseInt(m.group(6)),
          m.group(7),
          agent.find() ? agent.group(1) : "");
    }

    /** The path without its query string, which can carry what a visitor typed. */
    String barePath() {
      final int query = path.indexOf('?');
      return query < 0 ? path : path.substring(0, query);
    }

    String shown(final boolean unmasked) {
      final String where = unmasked || barePath().equals(path) ? path : barePath() + "?…";
      return String.join(
              " ",
              vhost,
              unmasked ? client : mask(client),
              unmasked ? user : "-",
              "[" + time + "]",
              method,
              where,
              String.valueOf(status),
              bytes,
              agent.isEmpty() ? "" : "\"" + agent + "\"")
          .strip();
    }
  }

  /**
   * Which requests are wanted.
   *
   * @param status a status such as 404, or a class such as 5xx; blank for all
   * @param path the start of the path; blank for all
   * @param contains text the line must hold; blank for none
   */
  record Filter(String status, String path, String contains) {

    boolean structured() {
      return !status.isBlank() || !path.isBlank();
    }

    boolean passes(final String line, final Hit hit) {
      if (!line.toLowerCase(Locale.ROOT).contains(contains.toLowerCase(Locale.ROOT))) {
        return false;
      }
      if (hit == null) {
        return !structured();
      }
      final String code = String.valueOf(hit.status());
      final String wanted = status.strip().toLowerCase(Locale.ROOT);
      final boolean statusFits =
          wanted.isEmpty()
              || (wanted.endsWith("xx") ? code.charAt(0) == wanted.charAt(0) : code.equals(wanted));
      return statusFits && hit.path().startsWith(path.strip());
    }
  }

  /** The newest access-log lines that pass the filter, addresses masked unless told otherwise. */
  static List<String> hits(
      final List<String> lines, final Filter filter, final int limit, final boolean unmasked) {
    final List<String> kept = new ArrayList<>();
    for (final String line : lines) {
      final Hit hit = Hit.parse(line);
      if (filter.passes(line, hit)) {
        kept.add(hit != null ? hit.shown(unmasked) : unmasked ? line : mask(line));
      }
    }
    return last(kept, limit);
  }

  /** Counts instead of lines: requests by status, and the paths and visitors seen most. */
  static String summary(final List<String> lines, final Filter filter, final boolean unmasked) {
    final Map<Integer, Integer> statuses = new TreeMap<>();
    final Map<String, Integer> paths = new HashMap<>();
    final Map<String, Integer> clients = new HashMap<>();
    int total = 0;
    String first = "";
    String last = "";
    for (final String line : lines) {
      final Hit hit = Hit.parse(line);
      if (hit == null || !filter.passes(line, hit)) {
        continue;
      }
      total++;
      first = first.isEmpty() ? hit.time() : first;
      last = hit.time();
      statuses.merge(hit.status(), 1, Integer::sum);
      paths.merge(hit.barePath(), 1, Integer::sum);
      clients.merge(unmasked ? hit.client() : mask(hit.client()), 1, Integer::sum);
    }
    if (total == 0) {
      return "No request in the part of the log that was read passes the filter.";
    }
    final StringBuilder out =
        new StringBuilder(total + " requests from " + first + " to " + last + "\n\nBy status:\n");
    statuses.forEach((status, count) -> out.append("  ").append(status).append("  ").append(count).append('\n'));
    out.append("\nPaths asked for most:\n").append(top(paths));
    out.append("\nVisitors seen most").append(unmasked ? "" : " (addresses masked, so neighbours count as one)").append(":\n").append(top(clients));
    return out.toString();
  }

  private static String top(final Map<String, Integer> counts) {
    final StringBuilder out = new StringBuilder();
    counts.entrySet().stream()
        .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()))
        .limit(10)
        .forEach(e -> out.append("  ").append(e.getValue()).append("  ").append(e.getKey()).append('\n'));
    return out.toString();
  }
}
