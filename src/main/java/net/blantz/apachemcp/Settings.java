// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * What the operator sets, through the environment the server is started with.
 *
 * @param bin the httpd or apachectl program ({@code APACHE_BIN})
 * @param configRoot the main configuration file, blank to ask the program ({@code APACHE_CONFIG})
 * @param statusUrl mod_status' machine-readable page ({@code APACHE_STATUS_URL})
 * @param probeUrl an address of the site to fetch to see that it answers, blank for none ({@code
 *     APACHE_PROBE_URL})
 * @param extraLogs log files that may be read besides the ones the configuration names ({@code
 *     APACHE_LOGS}, separated by the path separator)
 * @param unmasked whether visitors' addresses and query strings are returned whole ({@code
 *     APACHE_UNMASKED=true})
 * @param reload the command of the reload tool, empty when there is none ({@code
 *     APACHE_ALLOW_RELOAD=true}, {@code APACHE_RELOAD_COMMAND})
 */
record Settings(
    String bin,
    String configRoot,
    String statusUrl,
    String probeUrl,
    List<Path> extraLogs,
    boolean unmasked,
    List<String> reload) {

  /** Where the programs are looked for when {@code APACHE_BIN} is not set, in this order. */
  static final List<String> CANDIDATES =
      List.of(
          "/usr/sbin/httpd",
          "/usr/local/apache2/bin/httpd",
          "/usr/sbin/apache2ctl",
          "/usr/sbin/apachectl",
          "/usr/local/bin/httpd",
          "/opt/homebrew/bin/httpd");

  static Settings from(final Map<String, String> env) {
    return from(env, path -> Files.isExecutable(Path.of(path)));
  }

  static Settings from(final Map<String, String> env, final Predicate<String> executable) {
    final String bin =
        text(env, "APACHE_BIN")
            .transform(
                set ->
                    set.isEmpty()
                        ? CANDIDATES.stream().filter(executable).findFirst().orElse("httpd")
                        : set);
    final String logs = text(env, "APACHE_LOGS");
    final List<Path> extra =
        logs.isEmpty()
            ? List.of()
            : Arrays.stream(logs.split(java.io.File.pathSeparator))
                .filter(s -> !s.isBlank())
                .map(s -> Path.of(s.trim()).toAbsolutePath().normalize())
                .toList();
    final String command = text(env, "APACHE_RELOAD_COMMAND");
    final String config = text(env, "APACHE_CONFIG");
    // The reload must reach the server the other tools look at, not the one httpd finds by default.
    final List<String> graceful =
        config.isEmpty() ? List.of(bin, "-k", "graceful") : List.of(bin, "-k", "graceful", "-f", config);
    final List<String> reload =
        !Boolean.parseBoolean(text(env, "APACHE_ALLOW_RELOAD"))
            ? List.of()
            : command.isEmpty() ? graceful : List.of(command.split("\\s+"));
    return new Settings(
        bin,
        config,
        text(env, "APACHE_STATUS_URL")
            .transform(u -> u.isEmpty() ? "http://127.0.0.1/server-status?auto" : u),
        text(env, "APACHE_PROBE_URL"),
        extra,
        Boolean.parseBoolean(text(env, "APACHE_UNMASKED")),
        reload);
  }

  private static String text(final Map<String, String> env, final String name) {
    final String value = env.get(name);
    return value == null ? "" : value.trim();
  }
}
