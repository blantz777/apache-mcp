// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;
import reactor.core.publisher.Mono;

/**
 * Port mode: MCP's Streamable HTTP on a port of this host's loopback address, on the JDK's own
 * HTTP server. Every tool here answers in one piece, so every answer is one JSON body: there is no
 * stream to open and no session to keep.
 *
 * <p>The port is never open to the network: it is bound to 127.0.0.1, for a web server on the same
 * host to pass requests on to over TLS. Each request must be addressed to a name this server goes
 * by (so a web page cannot reach it through a name of its own that points here), must come without
 * an {@code Origin} unless that origin was allowed, and must carry the token.
 */
final class HttpTransport implements McpStatelessServerTransport {

  static final String PATH = "/mcp";

  /** The key under which a tool finds who called, in its transport context. */
  static final String FROM = "from";

  /** The largest request read: a proposed configuration text fits many times over. */
  static final int LARGEST_REQUEST = 1 << 20;

  private static final int WORKERS = 4;

  /**
   * What goes back to the caller.
   *
   * @param status the HTTP status
   * @param body the JSON body, empty for none
   * @param header one more header as {@code Name: value}, empty for none
   */
  record Reply(int status, String body, String header) {}

  private final Listen listen;
  private final byte[] token;
  private final McpJsonMapper json;
  private final CallLog log;
  private volatile McpStatelessServerHandler handler;
  private HttpServer server;
  private ExecutorService workers;
  private volatile int port;

  HttpTransport(final Listen listen, final String token, final McpJsonMapper json, final CallLog log) {
    this.listen = listen;
    this.token = token.getBytes(StandardCharsets.UTF_8);
    this.json = json;
    this.log = log;
  }

  @Override
  public void setMcpHandler(final McpStatelessServerHandler mcpHandler) {
    this.handler = mcpHandler;
  }

  /**
   * Opens the port.
   *
   * @return the port listened on
   */
  synchronized int start() throws IOException {
    final InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    server = HttpServer.create(new InetSocketAddress(loopback, listen.port()), 16);
    workers = Executors.newFixedThreadPool(WORKERS);
    server.setExecutor(workers);
    server.createContext("/", this::exchange);
    server.start();
    port = server.getAddress().getPort();
    return port;
  }

  /** The port listened on, 0 before {@link #start()}. */
  int port() {
    return port;
  }

  @Override
  public Mono<Void> closeGracefully() {
    return Mono.fromRunnable(this::stop);
  }

  private synchronized void stop() {
    if (server != null) {
      server.stop(1);
      workers.shutdown();
      server = null;
    }
  }

  private void exchange(final HttpExchange exchange) throws IOException {
    try {
      final String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
      final String peer = exchange.getRemoteAddress().getAddress().getHostAddress();
      final Reply reply =
          reply(
              exchange.getRequestMethod(),
              exchange.getRequestURI().getPath(),
              exchange.getRequestHeaders()::getFirst,
              exchange.getRequestBody(),
              from(forwarded, peer));
      final byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
      if (body.length > 0) {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
      }
      final int colon = reply.header().indexOf(':');
      if (colon > 0) {
        exchange.getResponseHeaders().set(reply.header().substring(0, colon), reply.header().substring(colon + 1).trim());
      }
      exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
      if (body.length > 0) {
        try (OutputStream out = exchange.getResponseBody()) {
          out.write(body);
        }
      }
    } finally {
      exchange.close();
    }
  }

  /**
   * Who a request is from: the web server in front adds the visitor's address as the last entry of
   * {@code X-Forwarded-For}; without one, the peer itself.
   */
  static String from(final String forwarded, final String peer) {
    if (forwarded == null || forwarded.isBlank()) {
      return peer;
    }
    return forwarded.substring(forwarded.lastIndexOf(',') + 1).trim();
  }

  /** Answers one request. */
  Reply reply(
      final String method,
      final String path,
      final UnaryOperator<String> header,
      final InputStream body,
      final String from) {
    if (!PATH.equals(path)) {
      return new Reply(404, "", "");
    }
    if (!listen.serves(header.apply("Host"))) {
      return refuse(from, 403, "host", "This server does not answer to that host name.");
    }
    if (!listen.admits(header.apply("Origin"))) {
      return refuse(from, 403, "origin", "Requests from that origin are not allowed.");
    }
    if (!authorized(header.apply("Authorization"))) {
      log.refused(from, 401, "token");
      return new Reply(401, error(McpSchema.ErrorCodes.INVALID_REQUEST, "A valid token is required."), "WWW-Authenticate: Bearer");
    }
    if (!"POST".equals(method)) {
      // No stream to open (GET) and no session to end (DELETE).
      return new Reply(405, "", "Allow: POST");
    }
    final String type = header.apply("Content-Type");
    if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("application/json")) {
      return new Reply(415, error(McpSchema.ErrorCodes.INVALID_REQUEST, "Content-Type must be application/json."), "");
    }
    final McpSchema.JSONRPCMessage message;
    try {
      final byte[] read = body.readNBytes(LARGEST_REQUEST + 1);
      if (read.length > LARGEST_REQUEST) {
        return refuse(from, 413, "size", "The request is larger than " + LARGEST_REQUEST + " bytes.");
      }
      message = McpSchema.deserializeJsonRpcMessage(json, new String(read, StandardCharsets.UTF_8));
    } catch (IOException | RuntimeException e) {
      return new Reply(400, error(McpSchema.ErrorCodes.PARSE_ERROR, "Not a JSON-RPC message."), "");
    }
    final McpStatelessServerHandler mcp = handler;
    if (mcp == null) {
      return new Reply(503, error(McpSchema.ErrorCodes.INTERNAL_ERROR, "The server is still starting."), "");
    }
    final McpTransportContext context = McpTransportContext.create(Map.of(FROM, from));
    try {
      if (message instanceof McpSchema.JSONRPCRequest request) {
        final McpSchema.JSONRPCResponse response =
            mcp.handleRequest(context, request).contextWrite(c -> c.put(McpTransportContext.KEY, context)).block();
        return new Reply(200, json.writeValueAsString(response), "");
      }
      if (message instanceof McpSchema.JSONRPCNotification notification) {
        mcp.handleNotification(context, notification).contextWrite(c -> c.put(McpTransportContext.KEY, context)).block();
      }
      return new Reply(202, "", "");
    } catch (IOException | RuntimeException e) {
      return new Reply(500, error(McpSchema.ErrorCodes.INTERNAL_ERROR, "The request failed: " + e.getMessage()), "");
    }
  }

  private Reply refuse(final String from, final int status, final String why, final String message) {
    log.refused(from, status, why);
    return new Reply(status, error(McpSchema.ErrorCodes.INVALID_REQUEST, message), "");
  }

  private boolean authorized(final String authorization) {
    if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return false;
    }
    // Compared in a time that does not tell how much of a guess was right.
    return MessageDigest.isEqual(authorization.substring(7).trim().getBytes(StandardCharsets.UTF_8), token);
  }

  private static String error(final int code, final String message) {
    return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":" + code + ",\"message\":\"" + message.replace("\\", "\\\\").replace("\"", "\\\"").replaceAll("\\p{Cntrl}", " ") + "\"}}";
  }
}
