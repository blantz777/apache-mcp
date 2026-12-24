// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

class HttpTransportTest {

  private static final String TOKEN = "t".repeat(40);
  private static final String INITIALIZE =
      "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"0\"}}}";

  @TempDir Path dir;
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();
  private HttpTransport transport;

  private static ApacheService service() {
    return new ApacheService(
        Settings.from(Map.of("APACHE_BIN", "httpd")),
        command -> new Runner.Result(0, command.contains("-M") ? "proxy_module\nssl_module\n" : "said " + command.get(1)),
        url -> "BusyWorkers: 1");
  }

  private Map<String, String> env() throws IOException {
    final Path file = dir.resolve("token");
    Files.writeString(file, TOKEN + "\n");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    return Map.of(
        "APACHE_MCP_PORT", "0",
        "APACHE_MCP_TOKEN_FILE", file.toString(),
        "APACHE_MCP_HOSTS", "www.example.org",
        "APACHE_MCP_ORIGINS", "https://app.example.org");
  }

  @BeforeEach
  void start() throws IOException {
    transport = Main.serve(env(), service(), false, McpJsonDefaults.getMapper(), new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  @AfterEach
  void stop() {
    transport.close();
  }

  private String logged() {
    return err.toString(StandardCharsets.UTF_8);
  }

  private static Map<String, String> headers(final String... pairs) {
    final Map<String, String> headers = new HashMap<>();
    headers.put("Host", "127.0.0.1:8642");
    headers.put("Authorization", "Bearer " + TOKEN);
    headers.put("Content-Type", "application/json");
    for (int i = 0; i < pairs.length; i += 2) {
      headers.put(pairs[i], pairs[i + 1]);
    }
    return headers;
  }

  private HttpTransport.Reply post(final String body, final Map<String, String> headers) {
    return transport.reply("POST", "/mcp", headers::get, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), "203.0.113.9");
  }

  @Test
  void anMcpClientInitializesListsAndCallsThroughThePort() {
    final HttpClientStreamableHttpTransport http =
        HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + transport.port())
            .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + TOKEN))
            .build();
    try (McpSyncClient client = McpClient.sync(http).build()) {
      final McpSchema.InitializeResult hello = client.initialize();
      assertThat(hello.serverInfo().name()).isEqualTo("apache-mcp");
      assertThat(hello.instructions()).startsWith("Apache HTTP Server on the host this server runs on");
      assertThat(client.listTools().tools()).hasSize(15).extracting(McpSchema.Tool::name).contains("apache_diagnose").doesNotContain("apache_reload");
      final McpSchema.CallToolResult modules = client.callTool(McpSchema.CallToolRequest.builder("apache_modules").arguments(Map.of("filter", "ssl")).build());
      assertThat(modules.isError()).isFalse();
      assertThat(((McpSchema.TextContent) modules.content().get(0)).text()).isEqualTo("ssl_module");
      final McpSchema.CallToolResult probe = client.callTool(McpSchema.CallToolRequest.builder("apache_probe").build());
      assertThat(probe.isError()).isTrue();
    }
    assertThat(logged())
        .contains("apache-mcp listening on http://127.0.0.1:" + transport.port() + "/mcp, version dev, read-only\n")
        .contains("apache-mcp call apache_modules (filter) from 127.0.0.1 ")
        .containsPattern("call apache_probe \\(\\) from 127\\.0\\.0\\.1 \\d+ms error\n");
  }

  @Test
  void answersARequestInOneJsonBodyAndANotificationWithNone() {
    final HttpTransport.Reply hello = post(INITIALIZE, headers());
    assertThat(hello.status()).isEqualTo(200);
    assertThat(hello.body()).startsWith("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\"");
    assertThat(hello.header()).isEmpty();
    assertThat(post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", headers()))
        .isEqualTo(new HttpTransport.Reply(202, "", ""));
    assertThat(post("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}", headers())).isEqualTo(new HttpTransport.Reply(202, "", ""));
    final HttpTransport.Reply unknown = post("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"nope/x\"}", headers());
    assertThat(unknown.status()).isEqualTo(200);
    assertThat(unknown.body()).contains("\"code\":-32601");
    final HttpTransport.Reply call =
        post("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"apache_info\"}}", headers("Content-Type", "Application/JSON; charset=utf-8"));
    assertThat(call.body()).contains("said -V");
    assertThat(logged()).contains("call apache_info () from 203.0.113.9 ");
  }

  @Test
  void onlyItsOwnPathIsThere() {
    assertThat(transport.reply("POST", "/", headers()::get, InputStream.nullInputStream(), "x")).isEqualTo(new HttpTransport.Reply(404, "", ""));
    assertThat(transport.reply("GET", "/mcp/x", headers()::get, InputStream.nullInputStream(), "x").status()).isEqualTo(404);
    assertThat(logged()).doesNotContain("refused");
  }

  @Test
  void aRequestForAnotherHostNameOrFromAWebPageIsRefused() {
    final HttpTransport.Reply host = post(INITIALIZE, headers("Host", "evil.example"));
    assertThat(host).isEqualTo(new HttpTransport.Reply(403, "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":\"This server does not answer to that host name.\"}}", ""));
    final Map<String, String> none = headers();
    none.remove("Host");
    assertThat(post(INITIALIZE, none).status()).isEqualTo(403);
    assertThat(post(INITIALIZE, headers("Host", "www.example.org")).status()).isEqualTo(200);
    final HttpTransport.Reply origin = post(INITIALIZE, headers("Origin", "https://evil.example"));
    assertThat(origin.status()).isEqualTo(403);
    assertThat(origin.body()).contains("Requests from that origin are not allowed.");
    assertThat(post(INITIALIZE, headers("Origin", "https://app.example.org")).status()).isEqualTo(200);
    assertThat(logged()).contains("refused 403 host from 203.0.113.9\n").contains("refused 403 origin from 203.0.113.9\n");
  }

  @Test
  void aRequestWithoutTheTokenIsRefusedBeforeAnythingIsRead() {
    final Map<String, String> none = headers();
    none.remove("Authorization");
    final HttpTransport.Reply refused = post(INITIALIZE, none);
    assertThat(refused.status()).isEqualTo(401);
    assertThat(refused.header()).isEqualTo("WWW-Authenticate: Bearer");
    assertThat(refused.body()).contains("A valid token is required.");
    assertThat(post(INITIALIZE, headers("Authorization", "Bearer " + "x".repeat(40))).status()).isEqualTo(401);
    assertThat(post(INITIALIZE, headers("Authorization", "Bearer " + TOKEN + "t")).status()).isEqualTo(401);
    assertThat(post(INITIALIZE, headers("Authorization", "Basic " + TOKEN)).status()).isEqualTo(401);
    assertThat(post(INITIALIZE, headers("Authorization", TOKEN)).status()).isEqualTo(401);
    assertThat(post(INITIALIZE, headers("Authorization", "Bearer")).status()).isEqualTo(401);
    assertThat(post(INITIALIZE, headers("Authorization", "bearer  " + TOKEN + " ")).status()).isEqualTo(200);
    // Even a GET is told nothing without the token.
    assertThat(transport.reply("GET", "/mcp", none::get, InputStream.nullInputStream(), "198.51.100.7").status()).isEqualTo(401);
    assertThat(logged()).contains("refused 401 token from 198.51.100.7\n");
  }

  @Test
  void onlyAPostOfJsonOfAReasonableSizeIsTaken() {
    assertThat(transport.reply("GET", "/mcp", headers()::get, InputStream.nullInputStream(), "x")).isEqualTo(new HttpTransport.Reply(405, "", "Allow: POST"));
    assertThat(transport.reply("DELETE", "/mcp", headers()::get, InputStream.nullInputStream(), "x").status()).isEqualTo(405);
    final Map<String, String> untyped = headers();
    untyped.remove("Content-Type");
    assertThat(post(INITIALIZE, untyped).status()).isEqualTo(415);
    assertThat(post(INITIALIZE, headers("Content-Type", "text/plain")).body()).contains("Content-Type must be application/json.");
    assertThat(post("{\"jsonrpc\":\"2.0\",\"method\":\"x\",\"params\":{\"pad\":\"" + "x".repeat(HttpTransport.LARGEST_REQUEST) + "\"}}", headers()).status()).isEqualTo(413);
    assertThat(logged()).contains("refused 413 size from 203.0.113.9\n");
    final HttpTransport.Reply junk = post("not json", headers());
    assertThat(junk.status()).isEqualTo(400);
    assertThat(junk.body()).contains("\"code\":-32700");
    assertThat(post("[]", headers()).status()).isEqualTo(400);
    final InputStream broken =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("gone");
          }
        };
    assertThat(transport.reply("POST", "/mcp", headers()::get, broken, "x").status()).isEqualTo(400);
  }

  @Test
  void aFailureInsideIsAnErrorBodyThatStaysOneLineOfJson() {
    final HttpTransport lone =
        new HttpTransport(new Listen(0, dir, java.util.Set.of(), java.util.Set.of()), TOKEN, McpJsonDefaults.getMapper(), new CallLog(new PrintStream(err), java.time.Clock.systemUTC()));
    final HttpTransport.Reply early = lone.reply("POST", "/mcp", headers()::get, new ByteArrayInputStream(INITIALIZE.getBytes(StandardCharsets.UTF_8)), "x");
    assertThat(early.status()).isEqualTo(503);
    lone.setMcpHandler(
        new McpStatelessServerHandler() {
          @Override
          public Mono<McpSchema.JSONRPCResponse> handleRequest(final McpTransportContext context, final McpSchema.JSONRPCRequest request) {
            return Mono.error(new IllegalStateException("bad \"x\" \\ here\nand more"));
          }

          @Override
          public Mono<Void> handleNotification(final McpTransportContext context, final McpSchema.JSONRPCNotification notification) {
            return Mono.error(new IllegalStateException("no"));
          }
        });
    final HttpTransport.Reply failed = lone.reply("POST", "/mcp", headers()::get, new ByteArrayInputStream(INITIALIZE.getBytes(StandardCharsets.UTF_8)), "x");
    assertThat(failed).isEqualTo(new HttpTransport.Reply(500, "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"The request failed: bad \\\"x\\\" \\\\ here and more\"}}", ""));
    final byte[] note = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}".getBytes(StandardCharsets.UTF_8);
    assertThat(lone.reply("POST", "/mcp", headers()::get, new ByteArrayInputStream(note), "x").status()).isEqualTo(500);
    assertThat(lone.port()).isZero();
    // Closing what never opened, and closing twice, is harmless.
    lone.close();
    transport.close();
  }

  @Test
  void overTheWireARefusalCarriesItsHeaderAndItsBody() throws IOException, InterruptedException {
    final HttpClient client = HttpClient.newHttpClient();
    final URI mcp = URI.create("http://127.0.0.1:" + transport.port() + "/mcp");
    final HttpResponse<String> unsigned = client.send(HttpRequest.newBuilder(mcp).POST(HttpRequest.BodyPublishers.ofString(INITIALIZE)).build(), HttpResponse.BodyHandlers.ofString());
    assertThat(unsigned.statusCode()).isEqualTo(401);
    assertThat(unsigned.headers().firstValue("WWW-Authenticate")).contains("Bearer");
    assertThat(unsigned.headers().firstValue("Content-Type")).contains("application/json");
    assertThat(unsigned.body()).contains("A valid token is required.");
    final HttpResponse<String> get = client.send(HttpRequest.newBuilder(mcp).header("Authorization", "Bearer " + TOKEN).GET().build(), HttpResponse.BodyHandlers.ofString());
    assertThat(get.statusCode()).isEqualTo(405);
    assertThat(get.headers().firstValue("Allow")).contains("POST");
    assertThat(get.headers().firstValue("Content-Type")).isEmpty();
    assertThat(get.body()).isEmpty();
    final HttpResponse<String> elsewhere = client.send(HttpRequest.newBuilder(mcp.resolve("/other")).GET().build(), HttpResponse.BodyHandlers.ofString());
    assertThat(elsewhere.statusCode()).isEqualTo(404);
    final HttpResponse<String> forwarded =
        client.send(
            HttpRequest.newBuilder(mcp).header("X-Forwarded-For", "198.51.100.7, 203.0.113.44").POST(HttpRequest.BodyPublishers.ofString(INITIALIZE)).build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(forwarded.statusCode()).isEqualTo(401);
    assertThat(logged()).contains("refused 401 token from 127.0.0.1\n").contains("refused 401 token from 203.0.113.44\n");
  }

  @Test
  void theCallerIsWhoTheWebServerInFrontSaw() {
    assertThat(HttpTransport.from(null, "127.0.0.1")).isEqualTo("127.0.0.1");
    assertThat(HttpTransport.from(" ", "127.0.0.1")).isEqualTo("127.0.0.1");
    assertThat(HttpTransport.from("203.0.113.9", "127.0.0.1")).isEqualTo("203.0.113.9");
    assertThat(HttpTransport.from("198.51.100.7, 203.0.113.9", "127.0.0.1")).isEqualTo("203.0.113.9");
  }

  @Test
  void portModeDoesNotStartWithoutAUsableTokenOrPort() throws IOException {
    final ByteArrayOutputStream said = new ByteArrayOutputStream();
    final PrintStream out = new PrintStream(said, true, StandardCharsets.UTF_8);
    final Map<String, String> missing = Map.of("APACHE_MCP_PORT", "0", "APACHE_MCP_TOKEN_FILE", dir.resolve("none").toString());
    assertThat(Main.serve(missing, service(), false, McpJsonDefaults.getMapper(), out)).isNull();
    assertThat(said.toString(StandardCharsets.UTF_8)).startsWith("apache-mcp serve: No token: ");
    said.reset();
    assertThat(Main.serve(Map.of("APACHE_MCP_PORT", "web"), service(), false, McpJsonDefaults.getMapper(), out)).isNull();
    assertThat(said.toString(StandardCharsets.UTF_8)).isEqualTo("apache-mcp serve: APACHE_MCP_PORT is a port number, not 'web'.\n");
    said.reset();
    final Map<String, String> taken = new HashMap<>(env());
    taken.put("APACHE_MCP_PORT", String.valueOf(transport.port()));
    assertThat(Main.serve(taken, service(), false, McpJsonDefaults.getMapper(), out)).isNull();
    assertThat(said.toString(StandardCharsets.UTF_8)).startsWith("apache-mcp serve: ");
    said.reset();
    final HttpTransport withReload = Main.serve(env(), service(), true, McpJsonDefaults.getMapper(), out);
    try {
      assertThat(said.toString(StandardCharsets.UTF_8)).endsWith(", version dev, the reload tool is on\n");
      final HttpTransport.Reply list =
          withReload.reply("POST", "/mcp", headers()::get, new ByteArrayInputStream("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}".getBytes(StandardCharsets.UTF_8)), "x");
      assertThat(list.body()).contains("\"apache_reload\"");
    } finally {
      withReload.close();
    }
    assertThat(List.of(Main.command(new String[] {"token"}, service(), out))).containsExactly(0);
    assertThat(said.toString(StandardCharsets.UTF_8).lines().reduce((a, b) -> b).orElseThrow()).hasSize(43);
  }
}
