// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ListenTest {

  @TempDir Path dir;

  private Listen with(final Path tokenFile) {
    return new Listen(0, tokenFile, Set.of("www.example.org"), Set.of("https://app.example.org"));
  }

  private Path token(final String content, final String permissions) throws IOException {
    final Path file = dir.resolve("token");
    Files.writeString(file, content);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
    return file;
  }

  @Test
  void everySettingHasADefault() {
    final Listen listen = Listen.from(Map.of());
    assertThat(listen.port()).isEqualTo(8642);
    assertThat(listen.tokenFile()).isEqualTo(Path.of("/etc/apache-mcp/token"));
    assertThat(listen.hosts()).isEmpty();
    assertThat(listen.origins()).isEmpty();
  }

  @Test
  void readsThePortTheFileAndTheLists() {
    final Listen listen =
        Listen.from(
            Map.of(
                "APACHE_MCP_PORT", " 9001 ",
                "APACHE_MCP_TOKEN_FILE", "/run/t",
                "APACHE_MCP_HOSTS", "WWW.Example.org, , b.test",
                "APACHE_MCP_ORIGINS", "https://App.example.org"));
    assertThat(listen.port()).isEqualTo(9001);
    assertThat(listen.tokenFile()).isEqualTo(Path.of("/run/t"));
    assertThat(listen.hosts()).containsExactlyInAnyOrder("www.example.org", "b.test");
    assertThat(listen.origins()).containsExactly("https://app.example.org");
    assertThat(Listen.from(Map.of("APACHE_MCP_PORT", "0")).port()).isZero();
    assertThat(Listen.from(Map.of("APACHE_MCP_PORT", "65535")).port()).isEqualTo(65_535);
  }

  @Test
  void aPortThatIsNotAPortIsRefused() {
    assertThatThrownBy(() -> Listen.from(Map.of("APACHE_MCP_PORT", "http")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("APACHE_MCP_PORT is a port number, not 'http'.");
    assertThatThrownBy(() -> Listen.from(Map.of("APACHE_MCP_PORT", "-1")))
        .hasMessage("APACHE_MCP_PORT is a port number from 1 to 65535, not -1.");
    assertThatThrownBy(() -> Listen.from(Map.of("APACHE_MCP_PORT", "65536")))
        .hasMessageContaining("not 65536.");
  }

  @Test
  void theTokenIsReadFromItsFile() throws IOException {
    final String token = Listen.fresh(new SecureRandom());
    assertThat(with(token(token + "\n", "rw-------")).token()).isEqualTo(token);
    assertThat(with(token("a".repeat(32), "rw-r-----")).token()).hasSize(32);
  }

  @Test
  void aMissingOpenOrWeakTokenIsRefusedWithWhatToDo() throws IOException {
    final Path missing = dir.resolve("none");
    assertThatThrownBy(() -> with(missing).token())
        .isInstanceOf(IOException.class)
        .hasMessage("No token: " + missing + " cannot be read. Make one, readable by this account only:\n  apache-mcp token > " + missing + " && chmod 600 " + missing);
    final Path open = token("a".repeat(40), "rw-r--r--");
    assertThatThrownBy(() -> with(open).token())
        .hasMessage("The token file " + open + " can be read by every account on this host. Close it:\n  chmod 600 " + open);
    final Path file = token("a".repeat(31), "rw-------");
    assertThatThrownBy(() -> with(file).token())
        .hasMessage("The token in " + file + " must be one line of at least 32 letters and digits. Make a new one:\n  apache-mcp token > " + file);
    token("a".repeat(20) + " " + "b".repeat(20), "rw-------");
    assertThatThrownBy(() -> with(file).token()).hasMessageContaining("must be one line");
    token("a".repeat(40) + "\u00e9", "rw-------");
    assertThatThrownBy(() -> with(file).token()).hasMessageContaining("must be one line");
    token("a".repeat(20) + "~" + "b".repeat(20), "rw-------");
    assertThat(with(file).token()).hasSize(41);
  }

  @Test
  void answersOnlyToItsOwnNames() {
    final Listen listen = with(dir);
    assertThat(listen.serves("localhost")).isTrue();
    assertThat(listen.serves("LocalHost:8642")).isTrue();
    assertThat(listen.serves(" 127.0.0.1:8642 ")).isTrue();
    assertThat(listen.serves("[::1]")).isTrue();
    assertThat(listen.serves("[::1]:8642")).isTrue();
    assertThat(listen.serves("www.example.org")).isTrue();
    assertThat(listen.serves("WWW.example.org:443")).isTrue();
    assertThat(listen.serves("evil.example")).isFalse();
    assertThat(listen.serves("evil.example:8642")).isFalse();
    assertThat(listen.serves("localhost.evil.example")).isFalse();
    assertThat(listen.serves(null)).isFalse();
    assertThat(listen.serves("  ")).isFalse();
  }

  @Test
  void aBrowsersRequestIsLetInOnlyFromAnAllowedOrigin() {
    final Listen listen = with(dir);
    assertThat(listen.admits(null)).isTrue();
    assertThat(listen.admits("https://APP.example.org ")).isTrue();
    assertThat(listen.admits("https://evil.example")).isFalse();
    assertThat(listen.admits("null")).isFalse();
    assertThat(Listen.from(Map.of()).admits("https://app.example.org")).isFalse();
  }

  @Test
  void aFreshTokenIsLongEnoughAndNewEachTime() {
    final String one = Listen.fresh(new SecureRandom());
    assertThat(one).hasSize(43).matches("[A-Za-z0-9_-]+");
    assertThat(Listen.fresh(new SecureRandom())).isNotEqualTo(one);
  }
}
