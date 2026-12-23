// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * The real network. Every address it is given comes from the operator's settings or from the
 * configuration files, never from a tool's arguments.
 */
final class Network implements ApacheService.Fetcher {

  /** How long a backend gets to accept a connection. */
  static final int CONNECT_MILLIS = 2000;

  private <T> HttpResponse<T> send(final String url, final HttpResponse.BodyHandler<T> body)
      throws IOException {
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    try {
      return client.send(
          HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build(), body);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted", e);
    }
  }

  @Override
  public String get(final String url) throws IOException {
    final HttpResponse<String> response = send(url, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      throw new IOException("status " + response.statusCode());
    }
    return response.body();
  }

  @Override
  public int status(final String url) throws IOException {
    return send(url, HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  @Override
  public void connect(final String host, final int port) throws IOException {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(host, port), CONNECT_MILLIS);
    }
  }
}
