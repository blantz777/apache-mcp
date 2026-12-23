// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One line of the configuration: a directive, or a section such as {@code <VirtualHost>} with the
 * lines inside it.
 *
 * @param name the directive's name as written, without the angle bracket of a section
 * @param args everything after the name, as written
 * @param file the file it is in
 * @param line its line there, from 1
 * @param children the lines inside a section; null for a plain directive
 */
record Node(String name, String args, Path file, int line, List<Node> children) {

  boolean section() {
    return children != null;
  }

  /** Whether this is the named directive; Apache's names ignore case. */
  boolean is(final String directive) {
    return name.equalsIgnoreCase(directive);
  }

  String lower() {
    return name.toLowerCase(Locale.ROOT);
  }

  /** The arguments as words, quotes removed. */
  List<String> words() {
    return words(args);
  }

  String first() {
    final List<String> words = words();
    return words.isEmpty() ? "" : words.get(0);
  }

  /** As written in a file: {@code Name args} or {@code <Name args>}. */
  String written() {
    final String body = args.isEmpty() ? name : name + " " + args;
    return section() ? "<" + body + ">" : body;
  }

  String where() {
    return file + ":" + line;
  }

  /**
   * Splits arguments the way Apache does: on blanks, with single or double quotes around a word
   * that holds blanks and a backslash before a quote inside one.
   */
  static List<String> words(final String args) {
    final List<String> words = new ArrayList<>();
    final StringBuilder word = new StringBuilder();
    char quote = 0;
    boolean open = false;
    for (int i = 0; i < args.length(); i++) {
      final char c = args.charAt(i);
      if (quote != 0) {
        if (c == '\\' && i + 1 < args.length() && args.charAt(i + 1) == quote) {
          word.append(quote);
          i++;
        } else if (c == quote) {
          quote = 0;
        } else {
          word.append(c);
        }
      } else if (c == '"' || c == '\'') {
        quote = c;
        open = true;
      } else if (Character.isWhitespace(c)) {
        if (open) {
          words.add(word.toString());
          word.setLength(0);
          open = false;
        }
      } else {
        word.append(c);
        open = true;
      }
    }
    if (open) {
      words.add(word.toString());
    }
    return words;
  }
}
