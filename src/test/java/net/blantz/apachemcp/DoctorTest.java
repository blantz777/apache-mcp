// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DoctorTest {

  @TempDir Path root;
  private String info = "Server version: Apache/2.4.67 (Unix)\n";
  private int testExit;
  private boolean testThrows;
  private boolean statusAnswers = true;

  @BeforeEach
  void files() throws IOException {
    Files.createDirectories(root.resolve("logs"));
    Files.writeString(root.resolve("logs/error_log"), "x\n");
    Files.writeString(root.resolve("httpd.conf"), "ErrorLog logs/error_log\nCustomLog logs/access_log combined\n<VirtualHost *:80>\nServerName a.test\n</VirtualHost>\n");
  }

  private Runner.Result run(final List<String> command) throws IOException {
    if (command.get(1).equals("-V")) {
      if (info.isEmpty()) {
        throw new IOException("Could not start 'httpd': set APACHE_BIN to the httpd or apachectl to use.\nmore");
      }
      return new Runner.Result(0, info + " -D HTTPD_ROOT=\"" + root + "\"\n");
    }
    if (testThrows) {
      throw new IOException("Timed out after 30 s: httpd");
    }
    return new Runner.Result(testExit, testExit == 0 ? "Syntax OK\n" : "AH00526: Syntax error on line 3 of ssl.conf:\nSSLCertificateFile: file '/etc/x.pem' does not exist or is empty\n");
  }

  private final ApacheService.Fetcher net =
      new ApacheService.Fetcher() {
        @Override
        public String get(final String url) throws IOException {
          if (!statusAnswers) {
            throw new IOException("status 404");
          }
          return "BusyWorkers: 1\n";
        }

        @Override
        public int status(final String url) {
          return 200;
        }
      };

  private Doctor.Report check(final Map<String, String> more) {
    final Map<String, String> env = new HashMap<>(Map.of("APACHE_BIN", "httpd", "APACHE_CONFIG", root.resolve("httpd.conf").toString()));
    env.putAll(more);
    final Settings settings = Settings.from(env);
    return Doctor.check(settings, new ApacheService(settings, this::run, net), "apachemcp", "17.0.9", "0.1.0");
  }

  @Test
  void aCompleteSetupIsReady() {
    final Doctor.Report report =
        check(Map.of("APACHE_PROBE_URL", "https://a.test/", "APACHE_ALLOW_RELOAD", "true", "APACHE_RELOAD_COMMAND", "sudo systemctl reload httpd"));
    assertThat(report.usable()).isTrue();
    assertThat(report.text())
        .isEqualTo(
            "apache-mcp 0.1.0 setup check, running as apachemcp\n\n"
                + "ok        Java 17.0.9\n"
                + "ok        Server version: Apache/2.4.67 (Unix), asked through httpd\n"
                + "ok        Configuration read: 1 file(s), 1 virtual host(s), from " + root.resolve("httpd.conf") + "\n"
                + "ok        The syntax check passes as apachemcp\n"
                + "ok        1 log file(s) readable, 1 not written yet\n"
                + "ok        The status page answers at http://127.0.0.1/server-status?auto\n"
                + "ok        Probe: ANSWERS: https://a.test/ gave 200\n"
                + "ON        Reload tool: sudo systemctl reload httpd\n\n"
                + "Ready to use.");
  }

  @Test
  void withoutHttpdNothingElseIsChecked() {
    info = "";
    final Doctor.Report report = check(Map.of());
    assertThat(report.usable()).isFalse();
    assertThat(report.text())
        .isEqualTo(
            "apache-mcp 0.1.0 setup check, running as apachemcp\n\n"
                + "ok        Java 17.0.9\n"
                + "FIX       httpd could not be asked: Could not start 'httpd': set APACHE_BIN to the httpd or apachectl to use.\n"
                + "              Set APACHE_BIN to the httpd program (on Debian and Ubuntu: /usr/sbin/apache2ctl).\n\n"
                + "NOT USABLE yet: fix the lines marked FIX.");
  }

  @Test
  void aConfigurationThatCannotBeReadIsNotUsable() {
    final Doctor.Report report = check(Map.of("APACHE_CONFIG", root.resolve("absent.conf").toString()));
    assertThat(report.usable()).isFalse();
    assertThat(report.text())
        .contains(
            "FIX       Configuration: Cannot read " + root.resolve("absent.conf") + " (NoSuchFileException)\n"
                + "              Give apachemcp read access to it, or set APACHE_CONFIG if the main file is elsewhere.\n")
        .contains("optional  The configuration names no log file.\n              Set APACHE_LOGS to the log files to read.\n")
        .doesNotContain("Configuration read")
        .endsWith("NOT USABLE yet: fix the lines marked FIX.");
  }

  @Test
  void saysWhatIsOutOfReachAndHowToOpenIt() throws IOException {
    testExit = 1;
    statusAnswers = false;
    final Path closed = root.resolve("closed");
    Files.createDirectories(closed);
    Files.writeString(closed.resolve("site_log"), "x\n");
    assertThat(closed.resolve("site_log").toFile().setReadable(false)).isTrue();
    Files.writeString(
        root.resolve("httpd.conf"),
        "ErrorLog logs/error_log\nCustomLog " + closed + "/site_log combined\nCustomLog " + closed + "/other_log combined\n"
            + "CustomLog /var/log/apache2/zz-not-there/access.log combined\n"
            + "SSLCertificateFile " + root + "/etc/letsencrypt/live/a.test/fullchain.pem\n"
            + "<VirtualHost *:443>\nSSLCertificateFile " + root + "/etc/letsencrypt/live/b.test/fullchain.pem\nSSLCertificateFile " + root + "/pki/c.pem\n</VirtualHost>\n");
    final Doctor.Report report = check(Map.of());
    assertThat(report.usable()).isTrue();
    assertThat(report.text())
        .contains(
            "FIX       The syntax check fails as apachemcp: SSLCertificateFile: file '/etc/x.pem' does not exist or is empty\n"
                + "              If the site itself runs, httpd checks a file apachemcp cannot reach, often a certificate's folder (see below).\n"
                + "FIX       Logs in " + closed + " cannot be read by apachemcp\n"
                + "              sudo setfacl -m u:apachemcp:rx " + closed + "\n"
                + "              sudo setfacl -m u:apachemcp:r " + closed + "/*\n"
                + "              sudo setfacl -d -m u:apachemcp:r " + closed + "   (for the files logrotate makes later)\n"
                + "FIX       Logs in /var/log/apache2/zz-not-there cannot be read by apachemcp\n"
                + "              sudo usermod -aG adm apachemcp   (then start a new session)\n"
                + "FIX       Certificate " + root + "/etc/letsencrypt/live/a.test/fullchain.pem cannot be read (NoSuchFileException)\n"
                + "              sudo setfacl -m u:apachemcp:x " + root + "/etc/letsencrypt/live " + root + "/etc/letsencrypt/archive   (passing through the folder; the keys stay closed)\n"
                + "FIX       Certificate " + root + "/pki/c.pem cannot be read (NoSuchFileException)\n"
                + "              sudo setfacl -m u:apachemcp:x " + root + "/pki   (passing through the folder; the keys stay closed)\n"
                + "optional  No status page at http://127.0.0.1/server-status?auto, so apache_status has no figures.\n")
        .contains("optional  No probe address, so the site itself is not fetched.\n              Set APACHE_PROBE_URL, for example https://www.example.org/.\n"
            + "off       Reload tool (APACHE_ALLOW_RELOAD=true switches it on)\n\n"
            + "Usable, with 5 thing(s) to fix for the tools that need them.")
        .doesNotContain("b.test", "log file(s) readable");
    closed.resolve("site_log").toFile().setReadable(true);
  }

  @Test
  void readableCertificatesAndExtraLogsCount() throws IOException {
    final Path extra = root.resolve("logs/extra.log");
    Files.writeString(extra, "x\n");
    Files.writeString(root.resolve("httpd.conf"), "SSLCertificateFile " + root + "/junk.pem\n");
    Files.writeString(root.resolve("junk.pem"), "junk\n");
    final String text = check(Map.of("APACHE_LOGS", extra.toString())).text();
    assertThat(text).contains("ok        1 log file(s) readable\n").contains("FIX       Certificate " + root + "/junk.pem cannot be read (not a certificate)\n");
    testThrows = true;
    assertThat(check(Map.of()).text()).contains("FIX       The syntax check could not run: Timed out after 30 s: httpd\n");
  }

  @Test
  void theCommandLineRunsDoctorVersionAndHelp() {
    final Settings settings = Settings.from(Map.of("APACHE_BIN", "httpd", "APACHE_CONFIG", root.resolve("httpd.conf").toString()));
    final ApacheService service = new ApacheService(settings, this::run, net);
    assertThat(Main.command(new String[0], service, null)).isEqualTo(-1);
    assertThat(said(service, "doctor")).startsWith("0 apache-mcp dev setup check, running as " + System.getProperty("user.name") + "\n\nok        Java " + Runtime.version());
    assertThat(said(service, "version")).isEqualTo("0 apache-mcp dev\n");
    assertThat(said(service, "--version")).isEqualTo("0 apache-mcp dev\n");
    for (final String help : List.of("help", "--help", "-h")) {
      assertThat(said(service, help)).startsWith("0 apache-mcp: an MCP server for the Apache HTTP Server").contains("java -jar apache-mcp.jar doctor");
    }
    assertThat(said(service, "serve", "now")).startsWith("2 Unknown command 'serve'.\n\napache-mcp: an MCP server");
    info = "";
    assertThat(said(service, "doctor")).startsWith("1 apache-mcp dev setup check").contains("NOT USABLE yet");
  }

  private static String said(final ApacheService service, final String... args) {
    final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    final int code = Main.command(args, service, new PrintStream(bytes, true, StandardCharsets.UTF_8));
    return code + " " + bytes.toString(StandardCharsets.UTF_8);
  }
}
