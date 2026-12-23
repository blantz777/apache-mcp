// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogsTest {

  private static final List<String> ACCESS =
      List.of(
          "203.0.113.7 - - [23/Dec/2026:10:00:00 -0500] \"GET /music/?name=Ann HTTP/1.1\" 200 512 \"https://ref/\" \"Mozilla/5.0\"",
          "203.0.113.9 - brian [23/Dec/2026:10:00:01 -0500] \"POST /spock/api HTTP/1.1\" 401 12",
          "www.example.test:443 2001:db8:1:2:3:4:5:6 - - [23/Dec/2026:10:00:02 -0500] \"GET /music/a.mp3 HTTP/2.0\" 404 0 \"-\" \"curl/8\"",
          "198.51.100.4 - - [23/Dec/2026:10:00:03 -0500] \"\\x16\\x03\" 400 226",
          "something else from 192.0.2.44 entirely",
          "203.0.113.7 - - [23/Dec/2026:10:00:04 -0500] \"GET /music/ HTTP/1.1\" 503 0");

  private static final Logs.Filter ALL = new Logs.Filter("", "", "");

  @Test
  void readsOnlyWholeLinesFromTheEnd(@TempDir final Path dir) throws IOException {
    final Path log = dir.resolve("log");
    Files.writeString(log, "first line\nsecond line\n\nthird line\n");
    assertThat(Logs.tail(log, 1000)).containsExactly("first line", "second line", "third line");
    assertThat(Logs.tail(log, 20)).containsExactly("third line");
    assertThat(Logs.tail(log, 35)).containsExactly("first line", "second line", "third line");
    Files.writeString(log, "");
    assertThat(Logs.tail(log, 5)).isEmpty();
  }

  @Test
  void masksTheLastPartOfAnAddress() {
    assertThat(Logs.mask("203.0.113.7")).isEqualTo("203.0.113.x");
    assertThat(Logs.mask("2001:db8:1:2:3:4:5:6")).isEqualTo("2001:db8:1::x");
    assertThat(Logs.mask("::1")).isEqualTo("::1");
    assertThat(Logs.mask("host.example.org")).isEqualTo("host.example.org");
  }

  @Test
  void capsHowManyLinesAreGiven() {
    assertThat(Logs.capped(0)).isEqualTo(1);
    assertThat(Logs.capped(50)).isEqualTo(50);
    assertThat(Logs.capped(9999)).isEqualTo(Logs.MAX_LINES);
  }

  @Test
  void showsRequestsWithAddressesMaskedAndQueriesCut() {
    assertThat(Logs.hits(ACCESS, ALL, 50, false))
        .containsExactly(
            "203.0.113.x - [23/Dec/2026:10:00:00 -0500] GET /music/?… 200 512 \"Mozilla/5.0\"",
            "203.0.113.x - [23/Dec/2026:10:00:01 -0500] POST /spock/api 401 12",
            "www.example.test:443 2001:db8:1::x - [23/Dec/2026:10:00:02 -0500] GET /music/a.mp3 404 0 \"curl/8\"",
            "198.51.100.x - [23/Dec/2026:10:00:03 -0500]  \\x16\\x03 400 226",
            "something else from 192.0.2.x entirely",
            "203.0.113.x - [23/Dec/2026:10:00:04 -0500] GET /music/ 503 0");
  }

  @Test
  void showsRequestsWholeWhenTheOperatorChoseTo() {
    assertThat(Logs.hits(ACCESS, ALL, 2, true))
        .containsExactly(
            "something else from 192.0.2.44 entirely",
            "203.0.113.7 - [23/Dec/2026:10:00:04 -0500] GET /music/ 503 0");
    assertThat(Logs.hits(ACCESS, new Logs.Filter("", "", "NAME=ann"), 5, true))
        .containsExactly("203.0.113.7 - [23/Dec/2026:10:00:00 -0500] GET /music/?name=Ann 200 512 \"Mozilla/5.0\"");
    assertThat(Logs.hits(ACCESS, new Logs.Filter("401", "", ""), 5, true).get(0)).contains(" brian ");
  }

  @Test
  void filtersByStatusClassAndPath() {
    assertThat(Logs.hits(ACCESS, new Logs.Filter("4XX", "", ""), 50, false)).hasSize(3);
    assertThat(Logs.hits(ACCESS, new Logs.Filter(" 404 ", "", ""), 50, false)).hasSize(1);
    assertThat(Logs.hits(ACCESS, new Logs.Filter("", "/music/", ""), 50, false)).hasSize(3);
    assertThat(Logs.hits(ACCESS, new Logs.Filter("5xx", "/music/", ""), 50, false)).hasSize(1);
    assertThat(Logs.hits(ACCESS, new Logs.Filter("5xx", "/spock/", ""), 50, false)).isEmpty();
    assertThat(Logs.hits(ACCESS, new Logs.Filter("", "", "entirely"), 50, false)).hasSize(1);
    assertThat(ALL.structured()).isFalse();
  }

  @Test
  void summarisesByStatusPathAndVisitor() {
    assertThat(Logs.summary(ACCESS, ALL, false))
        .isEqualTo(
            """
            5 requests from 23/Dec/2026:10:00:00 -0500 to 23/Dec/2026:10:00:04 -0500

            By status:
              200  1
              400  1
              401  1
              404  1
              503  1

            Paths asked for most:
              2  /music/
              1  /music/a.mp3
              1  /spock/api
              1  \\x16\\x03

            Visitors seen most (addresses masked, so neighbours count as one):
              3  203.0.113.x
              1  198.51.100.x
              1  2001:db8:1::x
            """);
    assertThat(Logs.summary(ACCESS, new Logs.Filter("", "/music/", ""), true))
        .contains("3 requests", "Visitors seen most:\n  2  203.0.113.7\n");
    assertThat(Logs.summary(ACCESS, new Logs.Filter("302", "", ""), false))
        .isEqualTo("No request in the part of the log that was read passes the filter.");
  }

  @Test
  void keepsTheTenBusiest() {
    final List<String> many =
        java.util.stream.IntStream.range(0, 12)
            .mapToObj(i -> "203.0.113.7 - - [t] \"GET /p" + i + " HTTP/1.1\" 200 1")
            .toList();
    assertThat(Logs.summary(many, ALL, false)).contains("/p0\n", "/p7\n").doesNotContain("/p8", "/p9");
  }

  @Test
  void filtersTheErrorLogByLevelAndText() {
    final List<String> lines =
        List.of(
            "[Wed Dec 23 10:00:00.1 2026] [core:notice] [pid 1] AH00094: Command line: 'httpd'",
            "[Wed Dec 23 10:00:01.1 2026] [proxy:error] [pid 2] [client 203.0.113.7:51000] AH00898: Error reading from remote server, referer: x [client 2001:db8:1:2:3:4:5:6]",
            "[Wed Dec 23 10:00:02.1 2026] [ssl:warn] [pid 3] AH01909: no match",
            "[Wed Dec 23 10:00:03.1 2026] [ssl:trace3] [pid 3] chatter",
            "a line with no level",
            "[Wed Dec 23 10:00:04.1 2026] [crit] [pid 4] Old style");
    assertThat(Logs.errors(lines, "", "", 50, true)).isEqualTo(lines);
    assertThat(Logs.errors(lines, "ERROR", "", 50, false))
        .containsExactly(
            "[Wed Dec 23 10:00:01.1 2026] [proxy:error] [pid 2] [client 203.0.113.x] AH00898: Error reading from remote server, referer: x [client 2001:db8:1::x]",
            "[Wed Dec 23 10:00:04.1 2026] [crit] [pid 4] Old style");
    assertThat(Logs.errors(lines, "warn", "ah0", 50, false)).hasSize(2);
    assertThat(Logs.errors(lines, "", "", 1, false)).containsExactly(lines.get(5));
  }
}
