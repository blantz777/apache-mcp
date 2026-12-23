// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Time windows, rotated copies, symbolic links, long lines and grouped errors. */
class LogWindowTest {

  private static final Instant NOW = Instant.parse("2026-12-23T15:00:00Z");
  private static final ZoneId ZONE = ZoneOffset.ofHours(-5);

  @TempDir Path dir;

  private static String hit(final String time, final String path) {
    return "203.0.113.7 - - [" + time + " -0500] \"GET " + path + " HTTP/1.1\" 200 5";
  }

  private static void gzip(final Path file, final String text) throws IOException {
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      out.write(text.getBytes(StandardCharsets.UTF_8));
    }
  }

  @Test
  void readsATimeSpan() {
    assertThat(Logs.window("")).isNull();
    assertThat(Logs.window(" ")).isNull();
    assertThat(Logs.window("30m")).isEqualTo(Duration.ofMinutes(30));
    assertThat(Logs.window(" 2 H ")).isEqualTo(Duration.ofHours(2));
    assertThat(Logs.window("7d")).isEqualTo(Duration.ofDays(7));
    assertThat(Logs.window("30d")).isEqualTo(Duration.ofDays(30));
    assertThat(Logs.window("31d")).isEqualTo(Logs.MAX_WINDOW);
    assertThat(Logs.window("99999h")).isEqualTo(Logs.MAX_WINDOW);
    for (final String bad : List.of("soon", "2w", "h", "-1h", "1.5h", "123456m")) {
      assertThatThrownBy(() -> Logs.window(bad))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("since is a number and m, h or d, such as 30m, 2h or 7d, not '" + bad + "'.");
    }
  }

  @Test
  void readsALinesTime() {
    assertThat(Logs.accessTime(hit("23/Dec/2026:10:00:00", "/a"))).isEqualTo(Instant.parse("2026-12-23T15:00:00Z"));
    assertThat(Logs.accessTime("not a request")).isNull();
    assertThat(Logs.accessTime(hit("yesterday", "/a").replace(" -0500", ""))).isNull();
    assertThat(Logs.errorTime("[Wed Dec 23 10:00:00.123456 2026] [core:notice] x", ZONE)).isEqualTo(Instant.parse("2026-12-23T15:00:00Z"));
    assertThat(Logs.errorTime("[Thu Dec  3 10:00:00 2026] [notice] x", ZoneOffset.UTC)).isEqualTo(Instant.parse("2026-12-03T10:00:00Z"));
    assertThat(Logs.errorTime("[Thu Dec 03 10:00:00 2026] x", ZoneOffset.UTC)).isEqualTo(Instant.parse("2026-12-03T10:00:00Z"));
    assertThat(Logs.errorTime("[Thu Xyz 03 10:00:00 2026] x", ZoneOffset.UTC)).isNull();
    assertThat(Logs.errorTime("  a continued line", ZONE)).isNull();
  }

  @Test
  void keepsTheLinesFromAMomentOnWithTheirContinuations() {
    final List<String> lines =
        List.of(
            "untimed start",
            "[Wed Dec 23 08:00:00 2026] [core:error] old",
            "  its continuation",
            "[Wed Dec 23 10:00:00 2026] [core:error] at the cutoff",
            "  kept continuation",
            "[Wed Dec 23 10:30:00 2026] [core:error] new");
    assertThat(Logs.since(lines, null, l -> Logs.errorTime(l, ZONE))).isSameAs(lines);
    assertThat(Logs.since(lines, NOW, l -> Logs.errorTime(l, ZONE))).isEqualTo(lines.subList(3, 6));
    assertThat(Logs.since(lines, NOW.plusSeconds(1), l -> Logs.errorTime(l, ZONE))).containsExactly(lines.get(5));
  }

  @Test
  void findsRotatedCopiesNewestFirst() throws IOException {
    final Path log = dir.resolve("access_log");
    for (final String name : List.of("access_log", "access_log-20261220", "access_log.1", "access_log.2.gz", "access_logs", "other_log-1")) {
      Files.writeString(dir.resolve(name), "x\n");
    }
    Files.createDirectory(dir.resolve("access_log.d"));
    Files.createSymbolicLink(dir.resolve("access_log-link"), log);
    Files.setLastModifiedTime(dir.resolve("access_log.1"), FileTime.from(NOW.minusSeconds(100)));
    Files.setLastModifiedTime(dir.resolve("access_log-20261220"), FileTime.from(NOW.minusSeconds(300)));
    Files.setLastModifiedTime(dir.resolve("access_log.2.gz"), FileTime.from(NOW.minusSeconds(300)));
    assertThat(Logs.rotated(log)).containsExactly(dir.resolve("access_log.1"), dir.resolve("access_log-20261220"), dir.resolve("access_log.2.gz"));
    assertThat(Logs.rotated(dir.resolve("gone/access_log"))).isEmpty();
    for (int i = 0; i < 12; i++) {
      Files.writeString(dir.resolve("error_log." + i), "x\n");
    }
    assertThat(Logs.rotated(dir.resolve("error_log"))).hasSize(Logs.MAX_FILES - 1);
  }

  @Test
  void readsBackIntoRotatedCopiesOnlyAsFarAsTheSpanGoes() throws IOException {
    final Path log = dir.resolve("access_log");
    Files.writeString(log, hit("23/Dec/2026:09:00:00", "/today-1") + "\n" + hit("23/Dec/2026:09:30:00", "/today-2") + "\n");
    final Path one = dir.resolve("access_log.1");
    Files.writeString(one, hit("22/Dec/2026:08:00:00", "/yesterday-1") + "\n" + hit("22/Dec/2026:20:00:00", "/yesterday-2") + "\n");
    Files.setLastModifiedTime(one, FileTime.from(NOW.minus(Duration.ofHours(14))));
    final Path two = dir.resolve("access_log.2.gz");
    gzip(two, hit("21/Dec/2026:08:00:00", "/before") + "\n");
    Files.setLastModifiedTime(two, FileTime.from(NOW.minus(Duration.ofHours(40))));

    final Logs.Read current = Logs.gather(log, null, Logs::accessTime);
    assertThat(current.files()).containsExactly(log);
    assertThat(current.lines()).hasSize(2);
    assertThat(current.header()).isEqualTo(log.toString());

    final Logs.Read day = Logs.gather(log, NOW.minus(Duration.ofHours(24)), Logs::accessTime);
    assertThat(day.files()).containsExactly(log, one);
    assertThat(day.lines()).extracting(l -> Logs.Hit.parse(l).path()).containsExactly("/yesterday-2", "/today-1", "/today-2");
    assertThat(day.header()).isEqualTo(log + " + " + one);

    final Logs.Read week = Logs.gather(log, NOW.minus(Duration.ofDays(7)), Logs::accessTime);
    assertThat(week.files()).containsExactly(log, one, two);
    assertThat(week.lines()).hasSize(5);
    assertThat(Logs.Hit.parse(week.lines().get(0)).path()).isEqualTo("/before");

    final Logs.Read hour = Logs.gather(log, NOW.minus(Duration.ofMinutes(45)), Logs::accessTime);
    assertThat(hour.files()).containsExactly(log);
    assertThat(hour.lines()).hasSize(1);
  }

  @Test
  void aRotatedCopyThatCannotBeReadIsLeftOut() throws IOException {
    final Path log = dir.resolve("error_log");
    Files.writeString(log, "[Wed Dec 23 09:00:00 2026] [core:error] today\n");
    Files.writeString(dir.resolve("error_log.1.gz"), "not gzip at all");
    final Path two = dir.resolve("error_log.2");
    Files.writeString(two, "[Tue Dec 22 09:00:00 2026] [core:error] yesterday\n");
    Files.setLastModifiedTime(two, FileTime.from(NOW.minus(Duration.ofHours(40))));
    final Logs.Read read = Logs.gather(log, NOW.minus(Duration.ofDays(3)), l -> Logs.errorTime(l, ZONE));
    assertThat(read.files()).containsExactly(log, two);
    assertThat(read.lines()).hasSize(2);
  }

  @Test
  void aLogWithNoTimesGoesAllTheWayBack() throws IOException {
    final Path log = dir.resolve("custom_log");
    Files.writeString(log, "no time here\n");
    Files.writeString(dir.resolve("custom_log.1"), "nor here\n");
    final Logs.Read read = Logs.gather(log, NOW.minus(Duration.ofDays(1)), Logs::accessTime);
    assertThat(read.files()).hasSize(2);
    assertThat(read.lines()).isEmpty();
  }

  @Test
  void readsTheEndOfAGzippedCopy() throws IOException {
    final Path small = dir.resolve("log.1.gz");
    gzip(small, "first\nsecond\n");
    assertThat(Logs.tail(small, 1000)).containsExactly("first", "second");
    assertThat(Logs.tail(small, 8)).containsExactly("second");
    final Path big = dir.resolve("log.2.gz");
    gzip(big, "0123456789\n".repeat(30_000) + "the last line\n");
    assertThat(Logs.tail(big, 40)).containsExactly("0123456789", "0123456789", "the last line");
    assertThat(Logs.tail(big, 100_000)).hasSize(9_090).endsWith("the last line");
    assertThat(Logs.tail(big, 400_000)).hasSize(30_001);
  }

  @Test
  void doesNotFollowASymbolicLink() throws IOException {
    final Path secret = dir.resolve("secret");
    Files.writeString(secret, "secret\n");
    final Path link = dir.resolve("access_log");
    Files.createSymbolicLink(link, secret);
    assertThatThrownBy(() -> Logs.tail(link, 100))
        .isInstanceOf(IOException.class)
        .hasMessage(link + " is a symbolic link, which is not followed. Name the file it points to in APACHE_LOGS.");
    final Path linkedCopy = dir.resolve("access_log.1.gz");
    Files.createSymbolicLink(linkedCopy, secret);
    assertThatThrownBy(() -> Logs.tail(linkedCopy, 100)).isInstanceOf(IOException.class).hasMessageContaining("symbolic link");
  }

  @Test
  void cutsAVeryLongLine() {
    assertThat(Logs.clip("x".repeat(Logs.MAX_LINE))).hasSize(Logs.MAX_LINE);
    assertThat(Logs.clip("x".repeat(Logs.MAX_LINE + 1))).hasSize(Logs.MAX_LINE + 1).endsWith("x…");
    final String longError = "[Wed Dec 23 10:00:00 2026] [core:error] " + "y".repeat(2000);
    assertThat(Logs.errors(List.of(longError), "", "", 5, false).get(0)).hasSize(Logs.MAX_LINE + 1);
    final String longHit = hit("23/Dec/2026:10:00:00", "/" + "z".repeat(2000));
    assertThat(Logs.hits(List.of(longHit), new Logs.Filter("", "", ""), 5, true).get(0)).hasSize(Logs.MAX_LINE + 1);
  }

  @Test
  void groupsErrorsByKind() {
    final List<String> lines =
        List.of(
            "[Wed Dec 23 10:00:00.1 2026] [proxy:error] [pid 2] [client 203.0.113.7:51000] AH00898: Error reading from remote server",
            "[Wed Dec 23 10:00:01.1 2026] [ssl:warn] [pid 3] AH01909: no match",
            "[Wed Dec 23 10:00:02.1 2026] [proxy:error] [pid 2] [client 203.0.113.9:51000] AH00898: Error reading from remote server " + "w".repeat(400),
            "[Wed Dec 23 10:00:03.1 2026] [php:error] [pid 4] PHP Fatal error: something long enough to be cut somewhere after sixty characters",
            "[Wed Dec 23 10:00:04.1 2026] [php:error] [pid 5] PHP Fatal error: something long enough to be cut somewhere after sixty characters",
            "[Wed Dec 23 10:00:05.1 2026] [php:error] [pid 5] PHP Fatal error: something long enough to be cut somewhere after sixty characters",
            "no stamps, short");
    final String said = Logs.errorSummary(lines, false);
    assertThat(said)
        .startsWith(
            "7 lines in 4 kinds, the most frequent first; under each, its newest line:\n\n"
                + "3 × [php:error] PHP Fatal error: something long enough to be cut somewhere a\n"
                + "    [Wed Dec 23 10:00:05.1 2026] [php:error] [pid 5] PHP Fatal error: something long enough to be cut somewhere after sixty characters\n\n"
                + "2 × AH00898\n    [Wed Dec 23 10:00:02.1 2026] [proxy:error] [pid 2] [client 203.0.113.x] AH00898: Error reading from remote server ww")
        .contains("w…\n\n1 × AH01909\n")
        .endsWith("\n1 × no stamps, short\n    no stamps, short\n")
        .doesNotContain("203.0.113.9");
    assertThat(Logs.errorSummary(lines, true)).contains("[client 203.0.113.9:51000]");
    assertThat(Logs.errorSummary(List.of(), false)).isEqualTo("No line in the part of the log that was read passes the filter.");
    final List<String> many = java.util.stream.IntStream.range(0, 20).mapToObj(i -> "[t] [core:error] AH0" + (1000 + i) + ": x").toList();
    assertThat(Logs.errorSummary(many, false)).contains("AH01014").doesNotContain("AH01015");
  }

  @Test
  void theServiceReadsATimeSpanAcrossRotatedLogs() throws IOException {
    Files.createDirectories(dir.resolve("logs"));
    Files.writeString(dir.resolve("httpd.conf"), "ErrorLog logs/error_log\nCustomLog logs/access_log combined\n");
    final Path access = dir.resolve("logs/access_log");
    Files.writeString(access, hit("23/Dec/2026:09:30:00", "/today") + "\n");
    final Path old = dir.resolve("logs/access_log-20261222");
    Files.writeString(old, hit("22/Dec/2026:20:00:00", "/yesterday") + "\n");
    Files.setLastModifiedTime(old, FileTime.from(NOW.minus(Duration.ofHours(14))));
    final Path errors = dir.resolve("logs/error_log");
    Files.writeString(errors, "[Wed Dec 23 08:00:00 2026] [core:error] AH00001: early\n[Wed Dec 23 09:50:00 2026] [core:error] AH00002: late\n[Wed Dec 23 09:55:00 2026] [core:warn] AH00003: mild\n");
    final ApacheService service =
        new ApacheService(
            Settings.from(Map.of("APACHE_BIN", "httpd", "APACHE_CONFIG", dir.resolve("httpd.conf").toString())),
            command -> new Runner.Result(0, " -D HTTPD_ROOT=\"" + dir + "\"\n"),
            url -> "",
            Clock.fixed(NOW, ZONE));
    final Logs.Filter all = new Logs.Filter("", "", "");
    assertThat(service.accessLog("", "", all, 50, false, "")).startsWith(access + ", newest last:\n").contains("/today").doesNotContain("/yesterday");
    assertThat(service.accessLog("", "", all, 50, false, "1d")).startsWith(access + " + " + old + ", newest last:\n").contains("/yesterday", "/today");
    assertThat(service.accessLog("", "", all, 50, true, "1d")).startsWith(access + " + " + old + "\n2 requests from");
    assertThat(service.accessLog("", "", all, 50, false, "10m")).endsWith("(no line passes the filter)");
    assertThat(service.errorLog("", "", "", "", 50, "30m", false)).isEqualTo(errors + ", newest last:\n[Wed Dec 23 09:50:00 2026] [core:error] AH00002: late\n[Wed Dec 23 09:55:00 2026] [core:warn] AH00003: mild");
    assertThat(service.errorLog("", "", "error", "", 50, "", true)).startsWith(errors + "\n2 lines in 2 kinds").doesNotContain("AH00003");
    assertThat(service.errorLog("", "", "", "late", 1, "1h", true)).contains("1 lines in 1 kinds").contains("AH00002");
    assertThatThrownBy(() -> service.errorLog("", "", "", "", 5, "later", false)).isInstanceOf(IllegalArgumentException.class);
  }
}
