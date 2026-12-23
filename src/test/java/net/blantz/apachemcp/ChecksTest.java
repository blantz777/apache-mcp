// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Certificates, backends, the probe, the safer reload, the diagnosis and overlapping paths. */
class ChecksTest {

  private static final Instant NOW = Instant.parse("2026-12-23T15:00:00Z");

  @TempDir static Path certs;
  @TempDir Path root;

  private final List<List<String>> ran = new ArrayList<>();
  private final List<String> dialled = new ArrayList<>();
  private final List<Integer> statuses = new ArrayList<>(List.of(200));
  private int testExit;
  private String status = "BusyWorkers: 2\nIdleWorkers: 8\nReqPerSec: 1.5\nScoreboard: __\n";

  /** A self-signed certificate that runs out so many days after {@link #NOW}. */
  private static void certificate(final String name, final int daysLeft, final String extension)
      throws IOException, InterruptedException {
    final Path store = certs.resolve(name + ".p12");
    final String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
    final List<String> make =
        new ArrayList<>(
            List.of(
                keytool, "-J-Duser.timezone=UTC", "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=" + name + ".example.test,O=Test",
                "-startdate", "2026/11/01 15:00:00", "-validity", String.valueOf(52 + daysLeft),
                "-keystore", store.toString(), "-storepass", "changeit", "-storetype", "PKCS12"));
    if (!extension.isEmpty()) {
      make.addAll(List.of("-ext", extension));
    }
    assertThat(new ProcessBuilder(make).inheritIO().start().waitFor()).isZero();
    assertThat(
            new ProcessBuilder(
                    keytool, "-exportcert", "-rfc", "-alias", "a", "-keystore", store.toString(),
                    "-storepass", "changeit", "-file", certs.resolve(name + ".pem").toString())
                .inheritIO()
                .start()
                .waitFor())
        .isZero();
  }

  @BeforeAll
  static void certificates() throws IOException, InterruptedException {
    certificate("good", 80, "SAN=dns:good.example.test,dns:www.example.test,dns:a.test,dns:b.test,dns:c.test,ip:10.0.0.1");
    certificate("soon", 5, "");
    certificate("gone", -3, "");
    Files.writeString(certs.resolve("junk.pem"), "not a certificate\n");
  }

  @BeforeEach
  void files() throws IOException {
    Files.createDirectories(root.resolve("conf"));
    Files.createDirectories(root.resolve("logs"));
    Files.writeString(
        root.resolve("conf/httpd.conf"),
        """
        ErrorLog logs/error_log
        SSLCertificateFile %1$s/soon.pem
        SSLCertificateFile
        ProxyPass /status/ unix:/run/app.sock|http://localhost/
        <VirtualHost *:443>
            ServerName www.example.test
            SSLCertificateFile "%1$s/good.pem"
            SSLCertificateFile "%1$s/good.pem"
            SSLCertificateKeyFile "%1$s/good.key"
            ProxyPass /music/ http://192.0.2.10:8085/
            ProxyPassReverse /music/ http://192.0.2.10:8085/
            ProxyPass /posters/ http://user:pw@192.0.2.10:8085/x
            ProxyPass /plain http://backend.test/
            ProxyPass /tls https://backend.test
            ProxyPass /six "ws://[::1]:9000/"
            ProxyPass /ajp ajp://tomcat.test
            ProxyPass /fcgi fcgi://php.test/
            ProxyPass /none !
            ProxyPass /lb balancer://pool/
            <Proxy balancer://pool>
                BalancerMember http://10.0.1.1:8000 retry=5
                BalancerMember http://10.0.1.2:8000
            </Proxy>
            <Location /spock/>
                ProxyPass http://192.0.2.10:8083/
            </Location>
            <Location ~ "^/re/">
                Require all denied
            </Location>
            Alias /icons /usr/share/icons
        </VirtualHost>
        <VirtualHost *:443>
            ServerName old.example.test
            SSLCertificateFile %1$s/gone.pem
            ProxyPass /old/ http://10.0.1.9:1/
        </VirtualHost>
        <VirtualHost *:443>
            ServerName broken.example.test
            SSLCertificateFile %1$s/junk.pem
            SSLCertificateFile %1$s/missing.pem
        </VirtualHost>
        """
            .formatted(certs));
    Files.writeString(
        root.resolve("logs/error_log"),
        """
        [Wed Dec 23 08:00:00.1 2026] [proxy:error] [pid 2] [client 203.0.113.7:51000] AH00898: old
        [Wed Dec 23 14:30:00.1 2026] [proxy:error] [pid 2] [client 203.0.113.7:51000] AH00898: Error reading from remote server
        [Wed Dec 23 14:31:00.1 2026] [proxy_http:error] [pid 2] [client 203.0.113.9:51000] AH01102: error reading status line
        [Wed Dec 23 14:32:00.1 2026] [core:notice] [pid 1] AH00094: Command line
        """);
  }

  private Runner.Result run(final List<String> command) {
    ran.add(command);
    return switch (command.get(1)) {
      case "-V" -> new Runner.Result(0, "Server version: Apache/2.4.67 (Unix)\n -D HTTPD_ROOT=\"" + root + "\"\n -D SERVER_CONFIG_FILE=\"conf/httpd.conf\"\n");
      case "-t" -> new Runner.Result(testExit, testExit == 0 ? "Syntax OK\n" : "AH00526: Syntax error on line 3 of x:\nInvalid command 'Foo'\n");
      default -> new Runner.Result(0, "");
    };
  }

  private final ApacheService.Fetcher net =
      new ApacheService.Fetcher() {
        @Override
        public String get(final String url) throws IOException {
          if (status.isEmpty()) {
            throw new IOException("status 403");
          }
          return status;
        }

        @Override
        public int status(final String url) throws IOException {
          final int next = statuses.size() > 1 ? statuses.remove(0) : statuses.get(0);
          if (next == 0) {
            throw new IOException("Connection refused");
          }
          return next;
        }

        @Override
        public void connect(final String host, final int port) throws IOException {
          dialled.add(host + ":" + port);
          if (host.startsWith("10.0.1.9") || host.equals("php.test")) {
            throw new IOException("Connection refused");
          }
        }
      };

  private ApacheService service(final Map<String, String> more) {
    final Map<String, String> env = new HashMap<>(Map.of("APACHE_BIN", "httpd"));
    env.putAll(more);
    return new ApacheService(Settings.from(env), this::run, net, Clock.fixed(NOW, ZoneOffset.ofHours(-5)));
  }

  private ApacheService service() {
    return service(Map.of());
  }

  @Test
  void listsCertificatesByTheDaysTheyHaveLeft() throws IOException {
    assertThat(service().certificates(""))
        .isEqualTo(
            "CANNOT READ  broken.example.test  " + certs.resolve("junk.pem") + " (not a certificate)\n"
                + "CANNOT READ  broken.example.test  " + certs.resolve("missing.pem") + " (NoSuchFileException)\n"
                + "EXPIRED 3 day(s) ago  2026-12-20  old.example.test  " + certs.resolve("gone.pem") + "  gone.example.test\n"
                + "expires in 5 day(s) (SOON)  2026-12-28  (server)  " + certs.resolve("soon.pem") + "  soon.example.test\n"
                + "expires in 80 day(s)  2027-03-13  www.example.test  " + certs.resolve("good.pem") + "  good.example.test www.example.test a.test b.test");
    assertThat(service().certificates(" www.example.test ")).doesNotContain("old.example.test", "broken").contains("(server)", "good.pem");
  }

  @Test
  void saysWhenNoCertificateApplies() throws IOException {
    Files.writeString(root.resolve("conf/httpd.conf"), "Listen 80\n");
    assertThat(service().certificates("")).isEqualTo("No SSLCertificateFile applies.");
    assertThat(service().certificates("a.test")).isEqualTo("No SSLCertificateFile applies to a.test.");
    assertThat(service().backends("")).isEqualTo("No ProxyPass or BalancerMember names a backend.");
    assertThat(service().backends(" a.test")).isEqualTo("No ProxyPass or BalancerMember names a backend for a.test.");
  }

  @Test
  void aCertificateWithTwentyOneDaysLeftIsNotYetSoon() throws IOException {
    final Checks.Cert soon = Checks.certificates(service().config(), "").stream().filter(c -> c.file().endsWith("soon.pem")).findFirst().orElseThrow();
    assertThat(soon.daysLeft(NOW)).isEqualTo(5);
    assertThat(soon.needsAttention(NOW)).isTrue();
    final Instant earlier = NOW.minusSeconds(16 * 86_400L);
    assertThat(soon.daysLeft(earlier)).isEqualTo(21);
    assertThat(soon.needsAttention(earlier)).isFalse();
    assertThat(soon.line(earlier)).startsWith("expires in 21 day(s)  2026-12-28");
    assertThat(soon.line(earlier.plusSeconds(1))).startsWith("expires in 20 day(s) (SOON)");
    assertThat(soon.line(NOW.plusSeconds(5 * 86_400L + 1))).startsWith("EXPIRED 1 day(s) ago");
    assertThat(soon.line(NOW.plusSeconds(5 * 86_400L))).startsWith("expires in 0 day(s) (SOON)");
    assertThat(soon.line(NOW.plusSeconds(5 * 86_400L - 3_600))).startsWith("expires in 0 day(s) (SOON)");
  }

  @Test
  void findsEachBackendOnceWithItsPort() throws IOException {
    final Path conf = root.resolve("conf/httpd.conf");
    assertThat(Checks.backends(service().config(), "")).extracting(Checks.Backend::address)
        .containsExactly(
            "192.0.2.10:8085", "backend.test:80", "backend.test:443", "::1:9000", "tomcat.test:8009",
            "10.0.1.1:8000", "10.0.1.2:8000", "192.0.2.10:8083", "10.0.1.9:1");
    assertThat(Checks.backends(service().config(), "").get(0).users())
        .containsExactly("www.example.test " + conf + ":10", "www.example.test " + conf + ":12");
    assertThat(Checks.backends(service().config(), "old.example.test")).extracting(Checks.Backend::address).containsExactly("10.0.1.9:1");
  }

  @Test
  void looksAtNoMoreBackendsThanTheCap() throws IOException {
    final StringBuilder many = new StringBuilder();
    for (int i = 0; i < Checks.MAX_BACKENDS + 5; i++) {
      many.append("ProxyPass /p").append(i).append(" http://10.9.9.9:").append(9000 + i).append("/\n");
    }
    Files.writeString(root.resolve("conf/httpd.conf"), many);
    assertThat(Checks.backends(service().config(), "")).hasSize(Checks.MAX_BACKENDS);
  }

  @Test
  void saysWhichBackendsAnswer() throws IOException {
    final Path conf = root.resolve("conf/httpd.conf");
    final String said = service().backends("");
    assertThat(said)
        .startsWith("answers    192.0.2.10:8085  used by www.example.test " + conf + ":10, www.example.test " + conf + ":12\n")
        .contains("NO ANSWER  10.0.1.9:1  used by old.example.test " + conf + ":35\n")
        .endsWith("\n\nA backend that answers accepts connections on its port; whether it serves the right thing is not checked.");
    assertThat(dialled).hasSize(9).contains("::1:9000", "tomcat.test:8009");
  }

  @Test
  void aBackendUsedInManyPlacesNamesThreeOfThem() throws IOException {
    Files.writeString(root.resolve("conf/httpd.conf"), "ProxyPass /a http://b.test/\n".repeat(5));
    assertThat(service().backends("")).contains(":3 and 2 more\n");
  }

  @Test
  void probesTheSite() {
    final Map<String, String> probing = Map.of("APACHE_PROBE_URL", "https://www.example.test/");
    assertThat(service(probing).probe()).isEqualTo("ANSWERS: https://www.example.test/ gave 200");
    statuses.set(0, 399);
    assertThat(service(probing).probe()).startsWith("ANSWERS: ");
    statuses.set(0, 400);
    assertThat(service(probing).probe()).isEqualTo("ANSWERS BADLY: https://www.example.test/ gave 400");
    statuses.set(0, 0);
    assertThat(service(probing).probe()).isEqualTo("NO ANSWER: https://www.example.test/ (Connection refused)");
    assertThatThrownBy(() -> service().probe())
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("No probe address is set. Start the server with APACHE_PROBE_URL, for example https://www.example.org/.");
  }

  @Test
  void aDryRunChecksEverythingAndReloadsNothing() throws IOException {
    final Map<String, String> allowed = Map.of("APACHE_ALLOW_RELOAD", "true", "APACHE_PROBE_URL", "https://x/");
    assertThat(service(allowed).reload(true))
        .isEqualTo("DRY RUN: nothing was reloaded.\nConfiguration check: passed\nSite now: ANSWERS: https://x/ gave 200\nWould run: httpd -k graceful");
    assertThat(ran).containsExactly(List.of("httpd", "-t"));
    assertThat(service(Map.of("APACHE_ALLOW_RELOAD", "true")).reload(true))
        .isEqualTo("DRY RUN: nothing was reloaded.\nConfiguration check: passed\nWould run: httpd -k graceful");
    testExit = 1;
    assertThat(service(allowed).reload(true)).startsWith("NOT RELOADED");
  }

  @Test
  void aReloadFetchesTheSiteBeforeAndAfter() throws IOException {
    final Map<String, String> allowed = Map.of("APACHE_ALLOW_RELOAD", "true", "APACHE_PROBE_URL", "https://x/");
    assertThat(service(allowed).reload(false))
        .isEqualTo(
            "RELOADED gracefully: requests in progress finish on the old configuration.\n"
                + "Site before: ANSWERS: https://x/ gave 200\nSite after:  ANSWERS: https://x/ gave 200");
    statuses.clear();
    statuses.addAll(List.of(200, 503));
    assertThat(service(allowed).reload(false))
        .endsWith("Site after:  ANSWERS BADLY: https://x/ gave 503\nWARNING: the site answered before the reload and does not answer well after it.");
    statuses.clear();
    statuses.addAll(List.of(503, 503));
    assertThat(service(allowed).reload(false)).doesNotContain("WARNING");
  }

  @Test
  void diagnosesEverythingAtOnce() {
    final Path conf = root.resolve("conf/httpd.conf");
    final String said = service(Map.of("APACHE_PROBE_URL", "https://x/")).diagnose();
    assertThat(said)
        .startsWith(
            "6 thing(s) need attention:\n"
                + "  Certificate: CANNOT READ  broken.example.test  " + certs.resolve("junk.pem") + " (not a certificate)\n"
                + "  Certificate: CANNOT READ  broken.example.test  " + certs.resolve("missing.pem") + " (NoSuchFileException)\n"
                + "  Certificate: EXPIRED 3 day(s) ago  2026-12-20  old.example.test  " + certs.resolve("gone.pem") + "  gone.example.test\n"
                + "  Certificate: expires in 5 day(s) (SOON)  2026-12-28  (server)  " + certs.resolve("soon.pem") + "  soon.example.test\n"
                + "  Backend 10.0.1.9:1 does not answer (used by old.example.test " + conf + ":35)\n"
                + "  2 error-log line(s) at level error or graver in the last hour; apache_error_log with summary groups them\n\n"
                + "Server: Server version: Apache/2.4.67 (Unix)\n"
                + "Configuration: passes its check\n"
                + "Files: 1 read, 3 virtual host(s): www.example.test, old.example.test, broken.example.test\n"
                + "Workers: BusyWorkers: 2, IdleWorkers: 8, ReqPerSec: 1.5\n"
                + "Site: ANSWERS: https://x/ gave 200\n"
                + "Certificates: 5, nearest: CANNOT READ")
        .endsWith("\nBackends: 9, 8 answer\nErrors in the last hour: 2");
  }

  @Test
  void aDiagnosisCarriesOnPastWhatItCannotCheck() throws IOException {
    Files.writeString(root.resolve("conf/httpd.conf"), "Include conf/absent.conf\n");
    testExit = 1;
    status = "";
    statuses.set(0, 0);
    assertThat(service(Map.of("APACHE_PROBE_URL", "https://x/")).diagnose())
        .isEqualTo(
            "3 thing(s) need attention:\n"
                + "  The configuration on disk fails its check: Invalid command 'Foo'\n"
                + "  Configuration not fully read: " + root.resolve("conf/httpd.conf") + ":1: Include conf/absent.conf matches no file\n"
                + "  The site: NO ANSWER: https://x/ (Connection refused)\n\n"
                + "Server: Server version: Apache/2.4.67 (Unix)\n"
                + "Configuration: FAILS its check\n"
                + "Files: 1 read, 0 virtual host(s)\n"
                + "Workers: not checked: No answer from http://127.0.0.1/server-status?auto (status 403). mod_status must be loaded and a <Location /server-status> with SetHandler server-status must allow this host; set APACHE_STATUS_URL if it is elsewhere.\n"
                + "Site: NO ANSWER: https://x/ (Connection refused)\n"
                + "Certificates: none\n"
                + "Backends: none\n"
                + "Errors in the last hour: not checked: The configuration names no error log file. Name one with file (apache_logs lists them).");
  }

  @Test
  void aHealthyServerNeedsNoAttention() throws IOException {
    Files.writeString(root.resolve("conf/httpd.conf"), "ErrorLog logs/error_log\nSSLCertificateFile " + certs.resolve("good.pem") + "\nProxyPass / http://10.0.0.1:80/\n");
    Files.writeString(root.resolve("logs/error_log"), "[Wed Dec 23 09:59:00.1 2026] [core:notice] [pid 1] AH00094: fine\n");
    final String said = service().diagnose();
    assertThat(said).startsWith("Nothing needs attention.\n\nServer: ").contains("Backends: 1, 1 answer\n").doesNotContain("Site:");
    final ApacheService silent = new ApacheService(Settings.from(Map.of("APACHE_BIN", "httpd")), command -> { throw new IOException(); }, net, Clock.fixed(NOW, ZoneOffset.UTC));
    assertThat(silent.diagnose()).contains("Server: not checked: null\n");
  }

  @Test
  void warnsWhenAProposedPathIsAlreadyThere() throws IOException {
    final Path conf = root.resolve("conf/httpd.conf");
    final String proposed =
        """
        <Location "/music">
            ProxyPass http://10.0.0.1/
        </Location>
        ProxyPass /posters/new/ http://10.0.0.2/
        Alias / /var/www
        <Location ~ "^/re/">
        </Location>
        ProxyPass /brand-new/ http://10.0.0.3/
        <IfModule x>
            Alias /icons/small /srv/icons
        </IfModule>
        """;
    assertThat(service().configtest(proposed, "vhost", "www.example.test"))
        .contains(
            "\n\nPaths the configuration already has for www.example.test (if the piece is not installed yet, these would be set twice or overlap; the later or more specific one wins):\n"
                + "  line 1, /music: the same path as ProxyPass /music/ http://192.0.2.10:8085/ at " + conf + ":10 (www.example.test)\n"
                + "  line 4, /posters/new/: under ProxyPass /posters/ http://***@192.0.2.10:8085/x at " + conf + ":12 (www.example.test)\n"
                + "  line 5, /: over ProxyPass /status/ unix:/run/app.sock|http://localhost/ at " + conf + ":4 (server level)\n")
        .contains("  line 5, /: over <Location /spock/> at " + conf + ":24 (www.example.test)\n")
        .contains("  line 10, /icons/small: under Alias /icons /usr/share/icons at " + conf + ":30 (www.example.test)\n\nThis checks")
        .doesNotContain("brand-new", "/old/", "^/re/", "user:pw");
    assertThat(service().configtest("ProxyPass /old/x http://10.0.0.3/", "", "")).contains("Paths the configuration already has (if", "(old.example.test)");
    assertThat(service().configtest("ProxyPass /brand-new/ http://10.0.0.3/", "", "www.example.test"))
        .contains("\n\nNo path in the proposed piece is already in the configuration for www.example.test.\n\n");
  }

  @Test
  void listsNoMoreThanTwentyOverlaps() throws IOException {
    Files.writeString(root.resolve("conf/httpd.conf"), "ProxyPass /a/ http://b.test/\n".repeat(23));
    assertThat(service().configtest("ProxyPass /a/ http://c.test/", "", "")).contains(":20 (server level)\n  and 3 more\n\nThis checks").doesNotContain(":21 (");
    Files.writeString(root.resolve("conf/httpd.conf"), "ProxyPass /a/ http://b.test/\n".repeat(20));
    assertThat(service().configtest("ProxyPass /a/ http://c.test/", "", "")).contains(":20 (server level)\n\nThis checks");
  }

  @Test
  void theNetworkIsNotAvailableUntilGiven() {
    final ApacheService.Fetcher bare = url -> "";
    assertThatThrownBy(() -> bare.status("http://x/")).isInstanceOf(IOException.class).hasMessage("not available");
    assertThatThrownBy(() -> bare.connect("x", 1)).isInstanceOf(IOException.class).hasMessage("not available");
  }
}
