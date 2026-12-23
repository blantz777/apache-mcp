// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SettingsAndExecTest {

  @Test
  void defaultsAreReadOnlyAndMasked() {
    final Settings settings = Settings.from(Map.of(), "/usr/sbin/apache2ctl"::equals);
    assertThat(settings.bin()).isEqualTo("/usr/sbin/apache2ctl");
    assertThat(settings.configRoot()).isEmpty();
    assertThat(settings.statusUrl()).isEqualTo("http://127.0.0.1/server-status?auto");
    assertThat(settings.probeUrl()).isEmpty();
    assertThat(settings.extraLogs()).isEmpty();
    assertThat(settings.unmasked()).isFalse();
    assertThat(settings.reload()).isEmpty();
  }

  @Test
  void fallsBackToThePathWhenNoProgramIsFound() {
    assertThat(Settings.from(Map.of(), path -> false).bin()).isEqualTo("httpd");
    assertThat(Settings.from(Map.of()).bin()).isNotBlank();
  }

  @Test
  void readsWhatTheOperatorSet() {
    final Settings settings =
        Settings.from(
            Map.of(
                "APACHE_BIN", " /opt/httpd/bin/httpd ",
                "APACHE_CONFIG", "/opt/httpd/conf/httpd.conf",
                "APACHE_STATUS_URL", "http://127.0.0.1:8080/status?auto",
                "APACHE_LOGS", "/var/log/a.log" + File.pathSeparator + " " + File.pathSeparator + "/var/log/x/../b.log",
                "APACHE_PROBE_URL", " https://www.example.test/ ",
                "APACHE_UNMASKED", "TRUE",
                "APACHE_ALLOW_RELOAD", "true"),
            path -> true);
    assertThat(settings.bin()).isEqualTo("/opt/httpd/bin/httpd");
    assertThat(settings.configRoot()).isEqualTo("/opt/httpd/conf/httpd.conf");
    assertThat(settings.statusUrl()).isEqualTo("http://127.0.0.1:8080/status?auto");
    assertThat(settings.extraLogs()).containsExactly(Path.of("/var/log/a.log"), Path.of("/var/log/b.log"));
    assertThat(settings.probeUrl()).isEqualTo("https://www.example.test/");
    assertThat(settings.unmasked()).isTrue();
    assertThat(settings.reload()).containsExactly("/opt/httpd/bin/httpd", "-k", "graceful", "-f", "/opt/httpd/conf/httpd.conf");
    assertThat(Settings.from(Map.of("APACHE_BIN", "httpd", "APACHE_ALLOW_RELOAD", "true")).reload()).containsExactly("httpd", "-k", "graceful");
  }

  @Test
  void aReloadCommandCountsOnlyWhenReloadingIsAllowed() {
    final Map<String, String> command = Map.of("APACHE_RELOAD_COMMAND", "sudo  systemctl reload httpd");
    assertThat(Settings.from(command, path -> true).reload()).isEmpty();
    final Map<String, String> both = new java.util.HashMap<>(command);
    both.put("APACHE_ALLOW_RELOAD", "true");
    assertThat(Settings.from(both, path -> true).reload()).containsExactly("sudo", "systemctl", "reload", "httpd");
  }

  @Test
  void runsACommandAndKeepsItsOutputAndExitCode() throws IOException {
    final Runner.Result result = new Exec(Duration.ofSeconds(20)).run(List.of("sh", "-c", "echo out; echo err >&2; exit 3"));
    assertThat(result.exit()).isEqualTo(3);
    assertThat(result.ok()).isFalse();
    assertThat(result.output()).contains("out").contains("err");
    assertThat(new Exec(Duration.ofSeconds(20)).run(List.of("true")).ok()).isTrue();
  }

  @Test
  void keepsNoMoreOutputThanTheCap() throws IOException {
    final Runner.Result result =
        new Exec(Duration.ofSeconds(30)).run(List.of("sh", "-c", "head -c 1200000 /dev/zero"));
    assertThat(result.output()).hasSize(Exec.MAX_OUTPUT);
  }

  @Test
  void stopsACommandThatTakesTooLong() {
    assertThatThrownBy(() -> new Exec(Duration.ofMillis(300)).run(List.of("sleep", "30")))
        .isInstanceOf(IOException.class)
        .hasMessage("Timed out after 0 s: sleep");
  }

  @Test
  void saysHowToNameTheProgramWhenItCannotStart() {
    assertThatThrownBy(() -> new Exec(Duration.ofSeconds(5)).run(List.of("/no/such/httpd", "-V")))
        .isInstanceOf(IOException.class)
        .hasMessage("Could not start '/no/such/httpd': set APACHE_BIN to the httpd or apachectl to use.");
  }

  @Test
  void anInterruptedWaitStopsTheCommand() {
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> new Exec(Duration.ofSeconds(30)).run(List.of("sleep", "30")))
          .isInstanceOf(IOException.class)
          .hasMessage("Interrupted: sleep");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
