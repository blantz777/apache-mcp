// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/** Reads the end of a log file and keeps visitors' addresses out of what is returned. */
final class Logs {

  /** The most of a file's end that is read. */
  static final int MAX_BYTES = 4 << 20;

  /** The most lines one call returns. */
  static final int MAX_LINES = 500;

  /** The longest line returned; a longer one is cut. */
  static final int MAX_LINE = 800;

  /** The most files read for one question: the log and its rotated copies. */
  static final int MAX_FILES = 10;

  /** The longest time a question may look back. */
  static final Duration MAX_WINDOW = Duration.ofDays(30);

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

  private static final Pattern WINDOW = Pattern.compile("(\\d{1,5})\\s*([mhd])");
  private static final Pattern ERROR_STAMP =
      Pattern.compile("^\\[\\w{3} (\\w{3})\\s+(\\d{1,2}) (\\d{2}:\\d{2}:\\d{2})(?:\\.\\d+)? (\\d{4})\\]");
  private static final Pattern CODE = Pattern.compile("\\bAH\\d{5}\\b");
  private static final Pattern STAMPS = Pattern.compile("^(\\[[^\\]]*\\] ?)+");
  private static final DateTimeFormatter ACCESS_TIME =
      DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH);
  private static final DateTimeFormatter ERROR_TIME =
      DateTimeFormatter.ofPattern("MMM d HH:mm:ss yyyy", Locale.ENGLISH);

  private Logs() {}

  /**
   * How far back to look.
   *
   * @param since a number and a unit, such as 30m, 2h or 7d; blank for no limit
   * @return the time span, or null for no limit
   */
  static Duration window(final String since) {
    if (since.isBlank()) {
      return null;
    }
    final Matcher m = WINDOW.matcher(since.strip().toLowerCase(Locale.ROOT));
    if (!m.matches()) {
      throw new IllegalArgumentException("since is a number and m, h or d, such as 30m, 2h or 7d, not '" + since + "'.");
    }
    final long n = Long.parseLong(m.group(1));
    final Duration span =
        switch (m.group(2)) {
          case "m" -> Duration.ofMinutes(n);
          case "h" -> Duration.ofHours(n);
          default -> Duration.ofDays(n);
        };
    return span.compareTo(MAX_WINDOW) > 0 ? MAX_WINDOW : span;
  }

  /** When an access-log line's request was made, or null when the line is in another format. */
  static Instant accessTime(final String line) {
    final Hit hit = Hit.parse(line);
    try {
      return hit == null ? null : OffsetDateTime.parse(hit.time(), ACCESS_TIME).toInstant();
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /** When an error-log line was written, in the server's time zone; null when it has no stamp. */
  static Instant errorTime(final String line, final ZoneId zone) {
    final Matcher m = ERROR_STAMP.matcher(line);
    try {
      return !m.find()
          ? null
          : LocalDateTime.parse(m.group(1) + " " + m.group(2) + " " + m.group(3) + " " + m.group(4), ERROR_TIME)
              .atZone(zone)
              .toInstant();
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /**
   * The lines from a moment on. A line without a time of its own goes with the line before it.
   *
   * @param lines oldest first
   * @param cutoff the moment, or null to keep everything
   * @param time reads a line's time
   */
  static List<String> since(
      final List<String> lines, final Instant cutoff, final Function<String, Instant> time) {
    if (cutoff == null) {
      return lines;
    }
    final List<String> kept = new ArrayList<>();
    boolean in = false;
    for (final String line : lines) {
      final Instant at = time.apply(line);
      if (at != null) {
        in = !at.isBefore(cutoff);
      }
      if (in) {
        kept.add(line);
      }
    }
    return kept;
  }

  /** A log's rotated copies in its own folder (access_log-20261220, error.log.1, error.log.2.gz), newest first. */
  static List<Path> rotated(final Path log) {
    final String name = log.getFileName().toString();
    try (Stream<Path> siblings = Files.list(log.getParent())) {
      return siblings
          .filter(p -> p.getFileName().toString().startsWith(name + ".") || p.getFileName().toString().startsWith(name + "-"))
          .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
          .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed().thenComparing(Comparator.naturalOrder()))
          .limit(MAX_FILES - 1)
          .toList();
    } catch (IOException e) {
      return List.of();
    }
  }

  /**
   * What was read for a question.
   *
   * @param lines the lines in the time span, oldest first
   * @param files the files they came from, newest first
   */
  record Read(List<String> lines, List<Path> files) {

    String header() {
      return String.join(" + ", files.stream().map(Path::toString).toList());
    }
  }

  /**
   * Reads a log, and for a time span that starts before the log does, its rotated copies too.
   *
   * @param log the log file
   * @param cutoff where the time span starts; null reads only the log itself
   * @param time reads a line's time
   * @throws IOException when the log itself can't be read (a rotated copy that can't is left out)
   */
  static Read gather(final Path log, final Instant cutoff, final Function<String, Instant> time)
      throws IOException {
    List<String> newest = tail(log, MAX_BYTES);
    final List<String> all = new ArrayList<>(since(newest, cutoff, time));
    final List<Path> files = new ArrayList<>(List.of(log));
    for (final Path older : cutoff == null ? List.<Path>of() : rotated(log)) {
      if (newest.stream().map(time).filter(java.util.Objects::nonNull).findFirst().filter(at -> at.isBefore(cutoff)).isPresent()) {
        break;
      }
      try {
        newest = tail(older, MAX_BYTES);
      } catch (IOException e) {
        continue;
      }
      all.addAll(0, since(newest, cutoff, time));
      files.add(older);
    }
    return new Read(all, files);
  }

  /** A line no longer than {@link #MAX_LINE}. */
  static String clip(final String line) {
    return line.length() > MAX_LINE ? line.substring(0, MAX_LINE) + "…" : line;
  }

  /**
   * The last lines of a file.
   *
   * @param file the file
   * @param maxBytes how much of its end to read
   * @return whole lines only, oldest first
   * @throws IOException when it can't be read
   */
  static List<String> tail(final Path file, final int maxBytes) throws IOException {
    if (Files.isSymbolicLink(file)) {
      throw new IOException(file + " is a symbolic link, which is not followed. Name the file it points to in APACHE_LOGS.");
    }
    final byte[] bytes;
    final boolean cut;
    if (file.getFileName().toString().endsWith(".gz")) {
      try (InputStream in = new GZIPInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
        final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        final byte[] buffer = new byte[65536];
        boolean dropped = false;
        for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
          kept.write(buffer, 0, n);
          if (kept.size() > 2 * maxBytes) {
            final byte[] whole = kept.toByteArray();
            kept.reset();
            kept.write(whole, whole.length - maxBytes, maxBytes);
            dropped = true;
          }
        }
        final byte[] whole = kept.toByteArray();
        cut = dropped || whole.length > maxBytes;
        bytes = cut ? Arrays.copyOfRange(whole, whole.length - maxBytes, whole.length) : whole;
      }
    } else {
      try (SeekableByteChannel in = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
        final long start = Math.max(0, in.size() - maxBytes);
        final ByteBuffer buffer = ByteBuffer.allocate((int) (in.size() - start));
        in.position(start);
        while (buffer.hasRemaining() && in.read(buffer) >= 0) {
          // Keep reading until the end of what was there when we looked.
        }
        bytes = Arrays.copyOf(buffer.array(), buffer.position());
        cut = start > 0;
      }
    }
    final List<String> lines =
        new ArrayList<>(Arrays.asList(new String(bytes, StandardCharsets.UTF_8).split("\\R")));
    if (cut && !lines.isEmpty()) {
      lines.remove(0);
    }
    lines.removeIf(String::isBlank);
    return lines;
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
      kept.add(clip(unmasked ? line : maskClients(line)));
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
   * Counts instead of lines: the error log's messages grouped by their AH code, or where they have
   * none by level and the start of the message, the most frequent first.
   */
  static String errorSummary(final List<String> lines, final boolean unmasked) {
    final Map<String, Integer> counts = new HashMap<>();
    final Map<String, String> latest = new HashMap<>();
    for (final String line : lines) {
      final Matcher code = CODE.matcher(line);
      final Matcher level = LEVEL.matcher(line);
      final String message = STAMPS.matcher(line).replaceFirst("");
      final String key =
          code.find()
              ? code.group()
              : (level.find() ? level.group() + " " : "") + message.substring(0, Math.min(60, message.length()));
      counts.merge(key, 1, Integer::sum);
      latest.put(key, line);
    }
    if (counts.isEmpty()) {
      return "No line in the part of the log that was read passes the filter.";
    }
    final StringBuilder out = new StringBuilder(lines.size() + " lines in " + counts.size() + " kinds, the most frequent first; under each, its newest line:\n");
    counts.entrySet().stream()
        .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()))
        .limit(15)
        .forEach(e -> {
          final String line = latest.get(e.getKey());
          final String shown = unmasked ? line : maskClients(line);
          out.append("\n").append(e.getValue()).append(" × ").append(e.getKey()).append("\n    ")
              .append(shown.length() > 300 ? shown.substring(0, 300) + "…" : shown).append('\n');
        });
    return out.toString();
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
        kept.add(clip(hit != null ? hit.shown(unmasked) : unmasked ? line : mask(line)));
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
