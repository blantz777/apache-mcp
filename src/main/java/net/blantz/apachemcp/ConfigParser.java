// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reads httpd's configuration files into a tree, following {@code Include} and {@code
 * IncludeOptional} as httpd does. It only reads: nothing is checked for meaning (that is {@code
 * httpd -t}'s job), and a file that can't be read is noted, not fatal.
 */
final class ConfigParser {

  /** Includes nested deeper than this are taken for a loop. */
  static final int MAX_DEPTH = 20;

  private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]+)}");

  private final List<Path> files = new ArrayList<>();
  private final List<String> problems = new ArrayList<>();
  private final Map<String, String> defines = new HashMap<>();
  private final boolean follow;
  private Path serverRoot;

  private ConfigParser(final Path serverRoot, final boolean follow) {
    this.serverRoot = serverRoot;
    this.follow = follow;
  }

  /**
   * Reads a configuration.
   *
   * @param root the main configuration file
   * @param serverRoot what relative paths start from until a {@code ServerRoot} line says otherwise
   * @return the tree with the files it came from
   */
  static Config parse(final Path root, final Path serverRoot) {
    return parse(root, serverRoot, true);
  }

  /**
   * Reads one file as it stands, its {@code Include} lines kept as lines and not followed: for
   * text that is not trusted to name files.
   *
   * @param file the file
   * @return its tree
   */
  static Config alone(final Path file) {
    return parse(file, file.getParent(), false);
  }

  private static Config parse(final Path root, final Path serverRoot, final boolean follow) {
    final ConfigParser parser = new ConfigParser(serverRoot, follow);
    final List<Node> top = new ArrayList<>();
    parser.file(root, top, 0);
    return new Config(top, parser.files, parser.problems, parser.serverRoot);
  }

  private void file(final Path file, final List<Node> into, final int depth) {
    final List<String> lines;
    try {
      lines = Files.readAllLines(file, StandardCharsets.ISO_8859_1);
    } catch (IOException e) {
      problems.add("Cannot read " + file + " (" + e.getClass().getSimpleName() + ")");
      return;
    }
    files.add(file);
    final List<List<Node>> open = new ArrayList<>();
    open.add(into);
    final StringBuilder joined = new StringBuilder();
    int start = 0;
    for (int i = 0; i < lines.size(); i++) {
      final String raw = lines.get(i);
      if (joined.length() == 0) {
        start = i + 1;
      }
      if (raw.endsWith("\\")) {
        joined.append(raw, 0, raw.length() - 1);
        continue;
      }
      final String text = joined.append(raw).toString().strip();
      joined.setLength(0);
      if (!text.isEmpty() && text.charAt(0) != '#') {
        line(text, file, start, open, depth);
      }
    }
    if (open.size() > 1) {
      problems.add(file + ": " + (open.size() - 1) + " section(s) never closed");
    }
  }

  private void line(
      final String text,
      final Path file,
      final int number,
      final List<List<Node>> open,
      final int depth) {
    final List<Node> current = open.get(open.size() - 1);
    if (text.startsWith("</")) {
      if (open.size() > 1) {
        open.remove(open.size() - 1);
      } else {
        problems.add(file + ":" + number + ": " + text + " closes nothing");
      }
      return;
    }
    final boolean section = text.charAt(0) == '<';
    final String body =
        section ? text.substring(1, text.endsWith(">") ? text.length() - 1 : text.length()) : text;
    final String[] parts = body.strip().split("\\s+", 2);
    final String args = substitute(parts.length > 1 ? parts[1].strip() : "");
    final Node node =
        new Node(parts[0], args, file, number, section ? new ArrayList<>() : null);
    current.add(node);
    if (section) {
      open.add(node.children());
    } else if (follow && (node.is("Include") || node.is("IncludeOptional"))) {
      include(node, current, depth);
    } else if (node.is("Define")) {
      final List<String> words = node.words();
      if (!words.isEmpty()) {
        defines.put(words.get(0), words.size() > 1 ? words.get(1) : "");
      }
    } else if (node.is("ServerRoot") && open.size() == 1) {
      serverRoot = Path.of(node.first());
    }
  }

  private void include(final Node node, final List<Node> into, final int depth) {
    if (depth >= MAX_DEPTH) {
      problems.add(node.where() + ": includes nested more than " + MAX_DEPTH + " deep, not followed");
      return;
    }
    final String pattern = node.first();
    final List<Path> found = expand(resolve(pattern));
    if (found.isEmpty() && node.is("Include") && !wild(pattern)) {
      problems.add(node.where() + ": Include " + pattern + " matches no file");
    }
    for (final Path file : found) {
      file(file, into, depth + 1);
    }
  }

  /** A path as httpd reads it: as is when absolute, else under the server root. */
  Path resolve(final String path) {
    final Path given = Path.of(path);
    return (given.isAbsolute() ? given : serverRoot.resolve(given)).normalize();
  }

  private String substitute(final String args) {
    final Matcher matcher = VARIABLE.matcher(args);
    final StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      final String value = defines.get(matcher.group(1));
      matcher.appendReplacement(out, Matcher.quoteReplacement(value == null ? matcher.group() : value));
    }
    return matcher.appendTail(out).toString();
  }

  private static boolean wild(final String text) {
    return text.contains("*") || text.contains("?") || text.contains("[");
  }

  /** The files a path names: itself, every file under a directory, or what a wildcard matches. */
  static List<Path> expand(final Path pattern) {
    List<Path> matches = List.of(pattern.getRoot());
    for (final Path segment : pattern) {
      final String name = segment.toString();
      final List<Path> next = new ArrayList<>();
      for (final Path base : matches) {
        if (!wild(name)) {
          next.add(base.resolve(name));
        } else {
          final PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + name);
          try (DirectoryStream<Path> entries = Files.newDirectoryStream(base)) {
            final List<Path> sorted = new ArrayList<>();
            for (final Path entry : entries) {
              if (matcher.matches(entry.getFileName())) {
                sorted.add(entry);
              }
            }
            sorted.sort(null);
            next.addAll(sorted);
          } catch (IOException e) {
            // Not a directory, or one we may not list: the pattern matches nothing there.
          }
        }
      }
      matches = next;
    }
    final List<Path> files = new ArrayList<>();
    for (final Path match : matches) {
      if (Files.isDirectory(match)) {
        try (Stream<Path> under = Files.walk(match)) {
          under.filter(Files::isRegularFile).sorted().forEach(files::add);
        } catch (IOException | java.io.UncheckedIOException e) {
          // As above.
        }
      } else if (Files.exists(match)) {
        files.add(match);
      }
    }
    return files;
  }
}
