// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CallLogTest {

  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  private final CallLog log =
      new CallLog(
          new PrintStream(bytes, true, StandardCharsets.UTF_8),
          Clock.fixed(Instant.parse("2026-12-23T10:15:30.987Z"), ZoneOffset.UTC));

  @Test
  void aCallIsOneLineThatNamesItsArgumentsButNotTheirValues() {
    log.call("203.0.113.9", "apache_configtest", Map.of("proposed", "Secret pw", "host", "a.test"), 12, false);
    log.call("127.0.0.1", "apache_probe", Map.of(), 3, true);
    assertThat(bytes.toString(StandardCharsets.UTF_8))
        .isEqualTo(
            "2026-12-23T10:15:30Z apache-mcp call apache_configtest (host,proposed) from 203.0.113.9 12ms ok\n"
                + "2026-12-23T10:15:30Z apache-mcp call apache_probe () from 127.0.0.1 3ms error\n");
  }

  @Test
  void aRefusalAndANoteAreLinesToo() {
    log.refused("198.51.100.7", 401, "token");
    log.note("listening");
    assertThat(bytes.toString(StandardCharsets.UTF_8))
        .isEqualTo(
            "2026-12-23T10:15:30Z apache-mcp refused 401 token from 198.51.100.7\n"
                + "2026-12-23T10:15:30Z apache-mcp listening\n");
  }

  @Test
  void whatACallerSentCannotAddLinesOrRunOn() {
    assertThat(CallLog.clean("a b\nrefused 200\u001b[0m")).isEqualTo("a?b?refused?200?[0m");
    assertThat(CallLog.clean("[2001:db8::1]")).isEqualTo("[2001:db8::1]");
    assertThat(CallLog.clean(null)).isEqualTo("null");
    assertThat(CallLog.clean("x".repeat(64))).hasSize(64);
    assertThat(CallLog.clean("x".repeat(65))).hasSize(64);
  }
}
