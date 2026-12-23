// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApacheServiceTest {

  @TempDir Path root;
  private final List<List<String>> ran = new ArrayList<>();
  private int testExit;
  private String testOutput = "Syntax OK\n";
  private String wrapper = "";
  private String piece = "";

  @BeforeEach
  void files() throws IOException {
    Files.createDirectories(root.resolve("conf"));
    Files.createDirectories(root.resolve("logs"));
    Files.writeString(
        root.resolve("conf/httpd.conf"),
        """
        ErrorLog logs/error_log
        CustomLog logs/access_log combined
        <VirtualHost *:443>
            ServerName www.example.test
            ServerAlias example.test
            DocumentRoot /var/www
            ErrorLog logs/site_error_log
            CustomLog logs/site_access_log combined
            <Location /music/>
                ProxyPass http://u:p@10.0.0.1:8085/
            </Location>
            Redirect /old /new
            ProxyPassMatch ^/img http://10.0.0.2/
        </VirtualHost>
        <VirtualHost *:80>
            ServerName plain.example.test
            CustomLog logs/missing_log combined
        </VirtualHost>
        """);
    Files.writeString(
        root.resolve("logs/error_log"),
        "[Wed Dec 23 10:00:01.1 2026] [proxy:error] [pid 2] [client 203.0.113.7:51000] AH00898: bad\n");
    Files.writeString(
        root.resolve("logs/access_log"),
        "203.0.113.7 - - [23/Dec/2026:10:00:00 -0500] \"GET /a?b=c HTTP/1.1\" 200 5\n");
    Files.writeString(
        root.resolve("logs/site_access_log"),
        "203.0.113.8 - - [23/Dec/2026:10:00:00 -0500] \"GET /site HTTP/1.1\" 404 5\n");
    Files.writeString(root.resolve("logs/site_error_log"), "[t] [core:warn] site\n");
  }

  private Settings settings(final Map<String, String> more) {
    final Map<String, String> env = new java.util.HashMap<>(Map.of("APACHE_BIN", "httpd"));
    env.putAll(more);
    return Settings.from(env);
  }

  private Runner.Result run(final List<String> command) throws IOException {
    ran.add(command);
    final String flag = command.get(1);
    return switch (flag) {
      case "-V" -> new Runner.Result(
          0,
          "Server version: Apache/2.4.67 (Unix)\n -D APR_HAS_MMAP\n -D HTTPD_ROOT=\"" + root + "\"\n -D SERVER_CONFIG_FILE=\"conf/httpd.conf\"\n");
      case "-M" -> new Runner.Result(0, "Loaded Modules:\n proxy_module (shared)\n headers_module (shared)\n");
      case "-S" -> new Runner.Result(0, "VirtualHost configuration:\n*:443 www.example.test\n");
      case "-t" -> {
        if (command.contains("-f") && !command.get(3).endsWith("other.conf")) {
          wrapper = Files.readString(Path.of(command.get(3)));
          piece = Files.readString(Path.of(command.get(3)).resolveSibling("proposed.conf"));
          yield new Runner.Result(
              testExit,
              "AH00526: Syntax error on line 2 of " + Path.of(command.get(3)).resolveSibling("proposed.conf") + ", from " + command.get(3) + "\n");
        }
        yield new Runner.Result(testExit, testOutput);
      }
      default -> new Runner.Result(flag.equals("fail") ? 1 : 0, flag.equals("-k") ? "" : "reloaded\n");
    };
  }

  private ApacheService service(final Map<String, String> more) {
    return new ApacheService(settings(more), this::run, url -> "unused");
  }

  private ApacheService service() {
    return service(Map.of());
  }

  @Test
  void reportsTheBuild() throws IOException {
    assertThat(service().info()).startsWith("Server version: Apache/2.4.67").endsWith("conf/httpd.conf\"");
    assertThat(service().build()).containsEntry("HTTPD_ROOT", root.toString()).hasSize(2);
  }

  @Test
  void aRefusalByHttpdCarriesWhatItSaid() {
    final ApacheService broken =
        new ApacheService(settings(Map.of()), command -> new Runner.Result(1, "httpd: bad user name\n"), url -> "");
    assertThatThrownBy(broken::info)
        .isInstanceOf(IOException.class)
        .hasMessage("httpd -V failed (exit 1):\nhttpd: bad user name");
  }

  @Test
  void withoutBuildSettingsTheUsualPlacesAreAssumed() throws IOException {
    final ApacheService bare =
        new ApacheService(settings(Map.of()), command -> new Runner.Result(0, "Server version: x\n"), url -> "");
    assertThat(bare.config().problems()).containsExactly("Cannot read /etc/httpd/conf/httpd.conf (NoSuchFileException)");
    assertThat(bare.files()).isEqualTo("Server root: /etc/httpd\nFiles, in the order httpd reads them:\n\n\nNot read, so possibly incomplete:\n  Cannot read /etc/httpd/conf/httpd.conf (NoSuchFileException)");
  }

  @Test
  void aNamedConfigurationIsReadAndHandedToHttpd() throws IOException {
    final Path other = root.resolve("other.conf");
    Files.writeString(other, "Listen 8080\n");
    final ApacheService service = service(Map.of("APACHE_CONFIG", other.toString()));
    assertThat(service.files()).isEqualTo("Server root: " + root + "\nFiles, in the order httpd reads them:\n  " + other);
    assertThat(ran.get(0)).containsExactly("httpd", "-V", "-f", other.toString());
    assertThat(service.vhosts()).startsWith("The configuration has no <VirtualHost>: the server itself answers every request.\n");
    assertThat(service.logs()).isEqualTo("The configuration names no log file. Set APACHE_LOGS to the ones to read.");
    assertThat(service.configtest("", "", "")).startsWith("PASSED");
    assertThat(ran.get(ran.size() - 1)).containsExactly("httpd", "-t", "-f", other.toString());
    assertThatThrownBy(() -> service.errorLog("", "", "", "", 5, "", false))
        .hasMessage("The configuration names no error log file. Name one with file (apache_logs lists them).");
    assertThatThrownBy(() -> service.accessLog("", "", new Logs.Filter("", "", ""), 5, false, ""))
        .hasMessage("The configuration names no access log file. Name one with file (apache_logs lists them).");
  }

  @Test
  void listsModulesByName() throws IOException {
    assertThat(service().modules("")).isEqualTo("Loaded Modules:\n proxy_module (shared)\n headers_module (shared)");
    assertThat(service().modules("PROXY")).isEqualTo(" proxy_module (shared)");
    assertThat(service().modules("qos")).isEqualTo("No loaded module's name contains 'qos'.");
  }

  @Test
  void listsVirtualHostsWithWhatTheyServe() throws IOException {
    final Path conf = root.resolve("conf/httpd.conf");
    assertThat(service().vhosts())
        .isEqualTo(
            "www.example.test  <VirtualHost *:443>  " + conf + ":3\n"
                + "  also answers to: example.test\n"
                + "  DocumentRoot /var/www\n"
                + "  ProxyPass http://***@10.0.0.1:8085/\n"
                + "  Redirect /old /new\n"
                + "  ProxyPassMatch ^/img http://10.0.0.2/\n"
                + "plain.example.test  <VirtualHost *:80>  " + conf + ":15\n"
                + "\nAs httpd itself resolves them (httpd -S):\nVirtualHost configuration:\n*:443 www.example.test");
  }

  @Test
  void listsTheDirectivesForARequest() throws IOException {
    final Path conf = root.resolve("conf/httpd.conf");
    assertThat(service().directives(" example.test ", " /music/x ", " Proxy "))
        .isEqualTo(
            conf + ":10  <VirtualHost *:443> › <Location /music/> › ProxyPass http://***@10.0.0.1:8085/\n\n"
                + "<Directory>, <Files> and <If> sections are listed whatever the path: which file a path leads to is not worked out here.");
    assertThat(service().directives("", "", "")).contains("ServerAlias example.test").doesNotContain("<Directory>");
    assertThat(service().directives("", "/zzz", "tls")).isEqualTo("No tls directive applies.");
    assertThat(service().directives("plain.example.test", "", "proxy")).isEqualTo("No proxy directive applies.");
    assertThat(service().directives("nobody.org", "", "all"))
        .startsWith("No virtual host is named nobody.org (they are: www.example.test, plain.example.test). httpd would")
        .contains("ErrorLog logs/error_log")
        .doesNotContain("ServerAlias");
    assertThatThrownBy(() -> service().directives("", "", "cookies"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("kind is one of proxy, auth, headers, rewrite, tls, logs, all, not 'cookies'.");
  }

  @Test
  void saysNothingAppliesWhenAConfigurationIsEmpty() throws IOException {
    final Path other = root.resolve("other.conf");
    Files.writeString(other, "# nothing\n");
    assertThat(service(Map.of("APACHE_CONFIG", other.toString())).directives("", "", "all")).isEqualTo("No directive applies.");
  }

  @Test
  void checksTheConfigurationOnDisk() throws IOException {
    assertThat(service().configtest(" ", "ignored", "")).isEqualTo("PASSED: the configuration on disk\nSyntax OK");
    assertThat(ran).containsExactly(List.of("httpd", "-t"));
    testExit = 1;
    testOutput = "AH00526: Syntax error on line 3\n";
    assertThat(service().configtest("", "", "")).isEqualTo("FAILED: the configuration on disk\nAH00526: Syntax error on line 3");
  }

  @Test
  void checksAProposedPieceTogetherWithWhatIsOnDisk() throws IOException {
    final String said = service().configtest("<Location /demo/>\n  RequestHeader set X-Demo 1\n</Location>", "", "");
    assertThat(said)
        .startsWith("PASSED: the configuration on disk with the proposed piece added at server level\nAH00526: Syntax error on line 2 of the proposed configuration, from the check's wrapper\n\nNo path in the proposed piece is already in the configuration.\n\nThis checks syntax");
    assertThat(piece).isEqualTo("<Location /demo/>\n  RequestHeader set X-Demo 1\n</Location>\n");
    assertThat(wrapper).startsWith("Include \"" + root.resolve("conf/httpd.conf") + "\"\nInclude \"").endsWith("proposed.conf\"\n");
    final List<String> check = ran.stream().filter(c -> c.contains("-t")).findFirst().orElseThrow();
    assertThat(check.subList(0, 3)).containsExactly("httpd", "-t", "-f");
    assertThat(Path.of(check.get(3)).getParent()).doesNotExist();
  }

  @Test
  void checksAProposedPieceInsideAVirtualHost() throws IOException {
    testExit = 1;
    assertThat(service().configtest("Header set X y\n", " VHOST ", ""))
        .startsWith("FAILED: the configuration on disk with the proposed piece added at virtual-host level\n");
    assertThat(piece).isEqualTo("Header set X y\n");
    assertThat(wrapper)
        .contains("\n<VirtualHost 127.0.0.1:65535>\nServerName apache-mcp-check.invalid\nInclude \"")
        .endsWith("\"\n</VirtualHost>\n");
    assertThat(service().configtest("Header set X y", "Server", "")).startsWith("FAILED").contains("server level");
  }

  @Test
  void refusesAPieceThatWouldLoadOrRunSomething() {
    for (final String line : List.of("LoadModule x /tmp/x.so", "loadfile /tmp/x.so", "Include /etc/passwd", "IncludeOptional /etc/*", "PerlRequire /tmp/x.pl")) {
      assertThatThrownBy(() -> service().configtest("Header set X y\n<IfModule a>\n" + line + "\n</IfModule>", "", ""))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageStartingWith("Line 3: " + line.split(" ")[0] + " is not checked here");
    }
    assertThat(ran).isEmpty();
    assertThatThrownBy(() -> service().configtest("<Perl>\n</Perl>", "", "")).hasMessageStartingWith("Line 1: Perl is not");
    assertThatThrownBy(() -> service().configtest("<a>\n".repeat(20_000) + "LoadFile x", "", ""))
        .hasMessageStartingWith("Line 20001: LoadFile is not");
    assertThatThrownBy(() -> service().configtest("Header set X y", "directory", ""))
        .hasMessage("context is server or vhost, not 'directory'.");
    assertThatThrownBy(() -> service().configtest("#".repeat(ApacheService.MAX_PROPOSED + 1), "", ""))
        .hasMessage("The proposed configuration is larger than 256 KB.");
    assertThat(ran).isEmpty();
  }

  @Test
  void reportsLiveStatusWithTheWorkersCounted() throws IOException {
    final ApacheService service =
        new ApacheService(
            settings(Map.of()),
            this::run,
            url -> "localhost\nServerUptime: 1 hour\n\nTLSSessionCacheStatus: x\nBusyWorkers: 2\nScoreboard: __W_K..?\n");
    assertThat(service.status())
        .isEqualTo(
            "localhost\nServerUptime: 1 hour\nBusyWorkers: 2\nWorkers by state:\n  3  waiting for a connection\n  1  sending a reply\n  1  keepalive\n  2  open slot, no process\n  1  ?");
  }

  @Test
  void saysWhatModStatusNeedsWhenItDoesNotAnswer() {
    final ApacheService service =
        new ApacheService(settings(Map.of()), this::run, url -> { throw new IOException("status 403"); });
    assertThatThrownBy(service::status)
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith("No answer from http://127.0.0.1/server-status?auto (status 403). mod_status must be loaded");
  }

  @Test
  void listsTheLogsThatCanBeRead() throws IOException {
    final Path extra = root.resolve("extra.log");
    assertThat(service(Map.of("APACHE_LOGS", extra.toString())).logs())
        .isEqualTo(
            "error   " + root.resolve("logs/error_log") + "  (server)\n"
                + "access  " + root.resolve("logs/access_log") + "  (server)\n"
                + "error   " + root.resolve("logs/site_error_log") + "  (www.example.test)\n"
                + "access  " + root.resolve("logs/site_access_log") + "  (www.example.test)\n"
                + "access  " + root.resolve("logs/missing_log") + "  (plain.example.test)  not there (yet)\n"
                + "extra   " + extra);
  }

  @Test
  void marksALogItMayNotRead() throws IOException {
    final Path log = root.resolve("logs/access_log");
    assertThat(log.toFile().setReadable(false)).isTrue();
    try {
      assertThat(service().logs()).contains("access  " + log + "  (server)  NOT READABLE by this server's user\n");
    } finally {
      log.toFile().setReadable(true);
    }
  }

  @Test
  void readsTheErrorLogOfTheServerOrAHost() throws IOException {
    assertThat(service().errorLog("", "", "", "", 5, "", false))
        .isEqualTo(root.resolve("logs/error_log") + ", newest last:\n[Wed Dec 23 10:00:01.1 2026] [proxy:error] [pid 2] [client 203.0.113.x] AH00898: bad");
    assertThat(service(Map.of("APACHE_UNMASKED", "true")).errorLog("", "", " Error ", "", 5, "", false)).contains("[client 203.0.113.7:51000]");
    assertThat(service().errorLog("", "example.test", "", "", 5, "", false)).isEqualTo(root.resolve("logs/site_error_log") + ", newest last:\n[t] [core:warn] site");
    assertThat(service().errorLog("", "plain.example.test", "", "", 5, "", false)).startsWith(root.resolve("logs/error_log").toString());
    assertThat(service().errorLog("", "", "crit", "", 5, "", false)).endsWith("newest last:\n(no line passes the filter)");
    assertThatThrownBy(() -> service().errorLog("", "", "loud", "", 5, "", false))
        .hasMessage("level is one of emerg, alert, crit, error, warn, notice, info, debug, not 'loud'.");
  }

  @Test
  void readsAnAccessLogOrCountsIt() throws IOException {
    final Logs.Filter all = new Logs.Filter("", "", "");
    assertThat(service().accessLog("", "", all, 5, false, ""))
        .isEqualTo(root.resolve("logs/access_log") + ", newest last:\n203.0.113.x - [23/Dec/2026:10:00:00 -0500] GET /a?… 200 5");
    assertThat(service().accessLog("", "www.example.test", all, 5, false, "")).contains("GET /site 404");
    assertThat(service().accessLog("", "", new Logs.Filter("500", "", ""), 5, false, "")).endsWith("(no line passes the filter)");
    assertThat(service().accessLog("", "", all, 5, true, "")).startsWith(root.resolve("logs/access_log") + "\n1 requests from");
    assertThat(service().accessLog(root.resolve("logs/x/../site_access_log").toString(), "", all, 5, false, "")).contains("GET /site 404");
  }

  @Test
  void readsOnlyLogsTheConfigurationOrTheOperatorNames() throws IOException {
    final Path extra = root.resolve("extra.log");
    Files.writeString(extra, "an extra line from 192.0.2.9\n");
    final Logs.Filter all = new Logs.Filter("", "", "");
    assertThat(service(Map.of("APACHE_LOGS", extra.toString())).accessLog(extra.toString(), "", all, 5, false, ""))
        .isEqualTo(extra + ", newest last:\nan extra line from 192.0.2.x");
    assertThatThrownBy(() -> service().accessLog("/etc/passwd", "", all, 5, false, ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("/etc/passwd is not a log file the configuration names. apache_logs lists the ones that can be read.");
    assertThatThrownBy(() -> service().errorLog(extra.toString(), "", "", "", 5, "", false)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aHostsLogIsTheOnlyOneWhenTheServerHasNone() throws IOException {
    final Path other = root.resolve("other.conf");
    Files.writeString(other, "<VirtualHost *:80>\nServerName a\nCustomLog " + root.resolve("logs/site_access_log") + " combined\n</VirtualHost>\n");
    assertThat(service(Map.of("APACHE_CONFIG", other.toString())).accessLog("", "", new Logs.Filter("", "", ""), 5, false, "")).contains("GET /site 404");
  }

  @Test
  void reloadingIsOffUnlessSwitchedOn() {
    assertThatThrownBy(() -> service().reload(false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Reloading is off. Start the server with APACHE_ALLOW_RELOAD=true to allow it.");
    assertThat(ran).isEmpty();
  }

  @Test
  void reloadsOnlyAfterAPassingCheck() throws IOException {
    final ApacheService service = service(Map.of("APACHE_ALLOW_RELOAD", "true"));
    assertThat(service.reload(false)).isEqualTo("RELOADED gracefully: requests in progress finish on the old configuration.");
    assertThat(ran).containsExactly(List.of("httpd", "-t"), List.of("httpd", "-k", "graceful"));
    ran.clear();
    testExit = 1;
    testOutput = "Syntax error\n";
    assertThat(service.reload(false)).isEqualTo("NOT RELOADED: the configuration on disk fails its check.\nSyntax error");
    assertThat(ran).containsExactly(List.of("httpd", "-t"));
  }

  @Test
  void reportsAReloadThatFailed() throws IOException {
    final Map<String, String> allowed = Map.of("APACHE_ALLOW_RELOAD", "true", "APACHE_RELOAD_COMMAND", "systemctl fail");
    assertThat(service(allowed).reload(false))
        .isEqualTo("RELOAD FAILED (exit 1); httpd keeps running on the configuration it had.\nreloaded");
    assertThat(service(Map.of("APACHE_ALLOW_RELOAD", "true", "APACHE_RELOAD_COMMAND", "systemctl reload")).reload(false))
        .isEqualTo("RELOADED gracefully: requests in progress finish on the old configuration.\nreloaded");
  }
}
