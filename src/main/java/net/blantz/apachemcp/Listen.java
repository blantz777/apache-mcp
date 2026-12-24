// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What the operator sets for port mode ({@code apache-mcp serve}): MCP over HTTP on a port of this
 * host itself, for a web server in front of it to pass on.
 *
 * @param port the port on 127.0.0.1 ({@code APACHE_MCP_PORT}); 0 lets the system choose
 * @param tokenFile the file that holds the token every request must carry ({@code
 *     APACHE_MCP_TOKEN_FILE})
 * @param hosts host names a request may be addressed to besides this host's own loopback names
 *     ({@code APACHE_MCP_HOSTS}, separated by commas), lower case
 * @param origins the {@code Origin} values a browser's request may carry ({@code
 *     APACHE_MCP_ORIGINS}, separated by commas), lower case; none unless set
 */
record Listen(int port, Path tokenFile, Set<String> hosts, Set<String> origins) {

  static final int DEFAULT_PORT = 8642;
  static final String DEFAULT_TOKEN_FILE = "/etc/apache-mcp/token";

  /** A token shorter than this is refused: it is the only thing between a caller and the tools. */
  static final int SHORTEST_TOKEN = 32;

  private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");

  /**
   * Reads the settings.
   *
   * @throws IllegalArgumentException with what to put right, when the port is not a port
   */
  static Listen from(final Map<String, String> env) {
    final String port = text(env, "APACHE_MCP_PORT");
    final int number;
    try {
      number = port.isEmpty() ? DEFAULT_PORT : Integer.parseInt(port);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("APACHE_MCP_PORT is a port number, not '" + port + "'.", e);
    }
    if (number < 0 || number > 65_535) {
      throw new IllegalArgumentException("APACHE_MCP_PORT is a port number from 1 to 65535, not " + number + ".");
    }
    final String file = text(env, "APACHE_MCP_TOKEN_FILE");
    return new Listen(
        number,
        Path.of(file.isEmpty() ? DEFAULT_TOKEN_FILE : file),
        list(text(env, "APACHE_MCP_HOSTS")),
        list(text(env, "APACHE_MCP_ORIGINS")));
  }

  /**
   * The token, read from its file.
   *
   * @throws IOException with what to put right, when there is no usable token
   */
  String token() throws IOException {
    if (!Files.isReadable(tokenFile)) {
      throw new IOException(
          "No token: "
              + tokenFile
              + " cannot be read. Make one, readable by this account only:\n"
              + "  apache-mcp token > "
              + tokenFile
              + " && chmod 600 "
              + tokenFile);
    }
    if (openToOthers()) {
      throw new IOException(
          "The token file " + tokenFile + " can be read by every account on this host. Close it:\n  chmod 600 " + tokenFile);
    }
    final String token = Files.readString(tokenFile).trim();
    if (token.length() < SHORTEST_TOKEN || token.chars().anyMatch(c -> c <= ' ' || c > '~')) {
      throw new IOException(
          "The token in "
              + tokenFile
              + " must be one line of at least "
              + SHORTEST_TOKEN
              + " letters and digits. Make a new one:\n  apache-mcp token > "
              + tokenFile);
    }
    return token;
  }

  private boolean openToOthers() throws IOException {
    return Files.getPosixFilePermissions(tokenFile).contains(PosixFilePermission.OTHERS_READ);
  }

  /** Whether a request addressed to this {@code Host} header is one for this server. */
  boolean serves(final String hostHeader) {
    if (hostHeader == null || hostHeader.isBlank()) {
      return false;
    }
    final String host = hostHeader.trim().toLowerCase(Locale.ROOT);
    final int colon = host.lastIndexOf(':');
    final String name = colon > host.lastIndexOf(']') ? host.substring(0, colon) : host;
    return LOOPBACK.contains(name) || hosts.contains(name);
  }

  /** Whether a request that carries this {@code Origin} header (null for none) is let in. */
  boolean admits(final String origin) {
    return origin == null || origins.contains(origin.trim().toLowerCase(Locale.ROOT));
  }

  /** A new token: 32 random bytes, written with letters, digits, - and _. */
  static String fresh(final SecureRandom random) {
    final byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static Set<String> list(final String value) {
    return Arrays.stream(value.split(","))
        .map(s -> s.trim().toLowerCase(Locale.ROOT))
        .filter(s -> !s.isEmpty())
        .collect(Collectors.toUnmodifiableSet());
  }

  private static String text(final Map<String, String> env, final String name) {
    final String value = env.get(name);
    return value == null ? "" : value.trim();
  }
}
