// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The setup check: whether this program, as the user it runs as, can do its job on this host, and
 * for each thing it can't, the command that puts it right.
 */
final class Doctor {

  private Doctor() {}

  /**
   * What the check found.
   *
   * @param text the report
   * @param usable whether the server can be used at all: httpd runs and its configuration is read
   */
  record Report(String text, boolean usable) {}

  private static final class Lines {
    private final List<String> lines = new ArrayList<>();
    private int toFix;

    void ok(final String what) {
      lines.add("ok        " + what);
    }

    void fix(final String what, final String... commands) {
      toFix++;
      lines.add("FIX       " + what);
      for (final String command : commands) {
        lines.add("              " + command);
      }
    }

    void optional(final String what, final String... hints) {
      lines.add("optional  " + what);
      for (final String hint : hints) {
        lines.add("              " + hint);
      }
    }
  }

  /**
   * Runs the check.
   *
   * @param settings the operator's settings
   * @param service the tools, used as a caller would
   * @param user the account this program runs as
   * @param java this JVM's version
   * @param version this program's version
   */
  static Report check(
      final Settings settings,
      final ApacheService service,
      final String user,
      final String java,
      final String version) {
    final Lines out = new Lines();
    out.ok("Java " + java);
    final Config config;
    try {
      out.ok(service.info().lines().findFirst().orElse("httpd") + ", asked through " + settings.bin());
      config = service.config();
    } catch (IOException e) {
      out.fix(
          "httpd could not be asked: " + String.valueOf(e.getMessage()).lines().findFirst().orElse(""),
          "Set APACHE_BIN to the httpd program (on Debian and Ubuntu: /usr/sbin/apache2ctl).");
      return report(out, user, version, false);
    }
    final boolean read = !config.files().isEmpty();
    if (read) {
      out.ok("Configuration read: " + config.files().size() + " file(s), " + config.vhosts().size() + " virtual host(s), from " + config.files().get(0));
    }
    for (final String problem : config.problems()) {
      out.fix("Configuration: " + problem, "Give " + user + " read access to it, or set APACHE_CONFIG if the main file is elsewhere.");
    }
    try {
      final String test = service.configtest("", "", "");
      if (test.startsWith("PASSED")) {
        out.ok("The syntax check passes as " + user);
      } else {
        out.fix(
            "The syntax check fails as " + user + ": " + test.lines().reduce((a, b) -> b).orElse(""),
            "If the site itself runs, httpd checks a file " + user + " cannot reach, often a certificate's folder (see below).");
      }
    } catch (IOException e) {
      out.fix("The syntax check could not run: " + e.getMessage());
    }
    logs(out, config, settings, user);
    certificates(out, config, user);
    try {
      service.status();
      out.ok("The status page answers at " + settings.statusUrl());
    } catch (IOException e) {
      out.optional(
          "No status page at " + settings.statusUrl() + ", so apache_status has no figures.",
          "Load mod_status and add: <Location \"/server-status\"> SetHandler server-status / Require local </Location>",
          "or set APACHE_STATUS_URL to where it is.");
    }
    if (settings.probeUrl().isEmpty()) {
      out.optional("No probe address, so the site itself is not fetched.", "Set APACHE_PROBE_URL, for example https://www.example.org/.");
    } else {
      out.ok("Probe: " + service.probe());
    }
    out.lines.add(
        settings.reload().isEmpty()
            ? "off       Reload tool (APACHE_ALLOW_RELOAD=true switches it on)"
            : "ON        Reload tool: " + String.join(" ", settings.reload()));
    return report(out, user, version, read);
  }

  private static void logs(final Lines out, final Config config, final Settings settings, final String user) {
    final Set<Path> files = new LinkedHashSet<>();
    config.logs().forEach(log -> files.add(log.file()));
    files.addAll(settings.extraLogs());
    final Set<Path> closed = new LinkedHashSet<>();
    int readable = 0;
    int absent = 0;
    for (final Path file : files) {
      if (Files.isReadable(file)) {
        readable++;
      } else if (Files.exists(file) || !Files.isReadable(file.getParent())) {
        closed.add(file.getParent());
      } else {
        absent++;
      }
    }
    if (files.isEmpty()) {
      out.optional("The configuration names no log file.", "Set APACHE_LOGS to the log files to read.");
    } else if (closed.isEmpty()) {
      out.ok(readable + " log file(s) readable" + (absent == 0 ? "" : ", " + absent + " not written yet"));
    }
    for (final Path dir : closed) {
      if (dir.startsWith("/var/log/apache2")) {
        out.fix("Logs in " + dir + " cannot be read by " + user, "sudo usermod -aG adm " + user + "   (then start a new session)");
      } else {
        out.fix(
            "Logs in " + dir + " cannot be read by " + user,
            "sudo setfacl -m u:" + user + ":rx " + dir,
            "sudo setfacl -m u:" + user + ":r " + dir + "/*",
            "sudo setfacl -d -m u:" + user + ":r " + dir + "   (for the files logrotate makes later)");
      }
    }
  }

  private static void certificates(final Lines out, final Config config, final String user) {
    final List<Checks.Cert> certs = Checks.certificates(config, "");
    final List<Checks.Cert> closed = certs.stream().filter(c -> c.cert() == null).toList();
    if (!certs.isEmpty() && closed.isEmpty()) {
      out.ok(certs.size() + " certificate file(s) readable");
    }
    final Set<String> said = new LinkedHashSet<>();
    for (final Checks.Cert cert : closed) {
      final String path = cert.file().toString();
      final int le = path.indexOf("/letsencrypt/");
      final String command =
          le >= 0
              ? "sudo setfacl -m u:" + user + ":x " + path.substring(0, le) + "/letsencrypt/live " + path.substring(0, le) + "/letsencrypt/archive"
              : "sudo setfacl -m u:" + user + ":x " + cert.file().getParent();
      if (said.add(command)) {
        out.fix("Certificate " + cert.file() + " cannot be read (" + cert.problem() + ")", command + "   (passing through the folder; the keys stay closed)");
      }
    }
  }

  private static Report report(final Lines out, final String user, final String version, final boolean usable) {
    final String verdict =
        !usable
            ? "NOT USABLE yet: fix the lines marked FIX."
            : out.toFix == 0
                ? "Ready to use."
                : "Usable, with " + out.toFix + " thing(s) to fix for the tools that need them.";
    return new Report(
        "apache-mcp " + version + " setup check, running as " + user + "\n\n" + String.join("\n", out.lines) + "\n\n" + verdict,
        usable);
  }
}
