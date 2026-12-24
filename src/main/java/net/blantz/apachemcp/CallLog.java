// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.PrintStream;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.TreeSet;

/**
 * Port mode's record of who asked for what: one line per tool call and per refused request, on
 * standard error, which a service manager keeps (journalctl -u apache-mcp). Arguments are named,
 * never written out: a proposed configuration text is not for a log.
 */
final class CallLog {

  private final PrintStream out;
  private final Clock clock;

  CallLog(final PrintStream out, final Clock clock) {
    this.out = out;
    this.clock = clock;
  }

  /** A tool was called. */
  void call(final String from, final String tool, final Map<String, Object> arguments, final long millis, final boolean failed) {
    line("call " + clean(tool) + " (" + String.join(",", new TreeSet<>(arguments.keySet()).stream().map(CallLog::clean).toList()) + ") from " + clean(from) + " " + millis + "ms " + (failed ? "error" : "ok"));
  }

  /** A request was turned away before it reached a tool. */
  void refused(final String from, final int status, final String why) {
    line("refused " + status + " " + why + " from " + clean(from));
  }

  /** Something about the server itself. */
  void note(final String what) {
    line(what);
  }

  private synchronized void line(final String text) {
    out.println(clock.instant().truncatedTo(ChronoUnit.SECONDS) + " apache-mcp " + text);
  }

  /** What a caller sent, made safe for one line of a log. */
  static String clean(final String value) {
    final String kept = String.valueOf(value).replaceAll("[^A-Za-z0-9_.:\\[\\]-]", "?");
    return kept.length() > 64 ? kept.substring(0, 64) : kept;
  }
}
