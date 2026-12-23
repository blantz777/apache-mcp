// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs a program without a shell and keeps what it printed. */
final class Exec implements Runner {

  /** The most output kept from one run. */
  static final int MAX_OUTPUT = 1 << 20;

  private final Duration timeout;

  Exec(final Duration timeout) {
    this.timeout = timeout;
  }

  @Override
  public Result run(final List<String> command) throws IOException {
    final Process process;
    try {
      process = new ProcessBuilder(command).redirectErrorStream(true).start();
    } catch (IOException e) {
      throw new IOException(
          "Could not start '" + command.get(0) + "': set APACHE_BIN to the httpd or apachectl to use.",
          e);
    }
    final ByteArrayOutputStream kept = new ByteArrayOutputStream();
    final Thread reader = new Thread(() -> drain(process.getInputStream(), kept), "apache-mcp-exec");
    reader.setDaemon(true);
    reader.start();
    try {
      process.getOutputStream().close();
      if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        throw new IOException("Timed out after " + timeout.toSeconds() + " s: " + command.get(0));
      }
      reader.join(2000);
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted: " + command.get(0), e);
    }
    synchronized (kept) {
      return new Result(process.exitValue(), kept.toString(StandardCharsets.UTF_8));
    }
  }

  private static void drain(final InputStream in, final ByteArrayOutputStream kept) {
    final byte[] buffer = new byte[8192];
    try (in) {
      for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
        synchronized (kept) {
          kept.write(buffer, 0, Math.min(n, MAX_OUTPUT - kept.size()));
        }
      }
    } catch (IOException e) {
      // The process ended or was killed: what was read so far is the output.
    }
  }
}
