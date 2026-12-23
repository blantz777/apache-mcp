// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MainTest {

  private final List<List<String>> ran = new java.util.ArrayList<>();

  private ApacheService service() {
    return new ApacheService(
        Settings.from(Map.of("APACHE_BIN", "httpd", "APACHE_ALLOW_RELOAD", "true")),
        command -> {
          ran.add(command);
          return new Runner.Result(0, command.contains("-M") ? "proxy_module\nssl_module\n" : "said " + command.get(1));
        },
        url -> "BusyWorkers: 1");
  }

  private static String text(final McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().get(0)).text();
  }

  private String call(final List<SyncToolSpecification> tools, final String name, final Map<String, Object> arguments) {
    final SyncToolSpecification tool = tools.stream().filter(t -> t.tool().name().equals(name)).findFirst().orElseThrow();
    final McpSchema.CallToolResult result =
        tool.callHandler().apply(null, McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
    return (Boolean.TRUE.equals(result.isError()) ? "ERROR " : "") + text(result);
  }

  @Test
  void theReloadToolIsListedOnlyWhenSwitchedOn() {
    final List<SyncToolSpecification> readOnly = Main.tools(service(), McpJsonDefaults.getMapper(), false);
    assertThat(readOnly).extracting(t -> t.tool().name())
        .containsExactly(
            "apache_info", "apache_vhosts", "apache_modules", "apache_config_files", "apache_directives",
            "apache_configtest", "apache_status", "apache_logs", "apache_error_log", "apache_access_log",
            "apache_certificates", "apache_backends", "apache_probe", "apache_diagnose", "apache_doctor");
    assertThat(readOnly).allSatisfy(t -> {
      assertThat(t.tool().annotations().readOnlyHint()).isTrue();
      assertThat(t.tool().annotations().destructiveHint()).isFalse();
      assertThat(t.tool().description()).isNotBlank();
      assertThat(t.tool().inputSchema().get("type")).isEqualTo("object");
    });
    final List<SyncToolSpecification> all = Main.tools(service(), McpJsonDefaults.getMapper(), true);
    assertThat(all).hasSize(16);
    assertThat(all.get(15).tool().name()).isEqualTo("apache_reload");
    assertThat(all.get(15).tool().annotations().readOnlyHint()).isFalse();
    assertThat(all.get(15).tool().annotations().idempotentHint()).isFalse();
  }

  @Test
  void everyToolReachesItsService() {
    final List<SyncToolSpecification> tools = Main.tools(service(), McpJsonDefaults.getMapper(), true);
    assertThat(call(tools, "apache_info", Map.of())).isEqualTo("said -V");
    assertThat(call(tools, "apache_modules", Map.of("filter", "ssl"))).isEqualTo("ssl_module");
    assertThat(call(tools, "apache_vhosts", Map.of())).contains("httpd -S");
    assertThat(call(tools, "apache_config_files", Map.of())).startsWith("Server root: /etc/httpd");
    assertThat(call(tools, "apache_directives", Map.of("host", "a", "path", "/x", "kind", "proxy"))).startsWith("No virtual host is named a");
    assertThat(call(tools, "apache_directives", Map.of("kind", "nope"))).startsWith("ERROR kind is one of");
    assertThat(call(tools, "apache_configtest", Map.of())).isEqualTo("PASSED: the configuration on disk\nsaid -t");
    assertThat(call(tools, "apache_configtest", Map.of("proposed", "Header set X y", "context", "vhost"))).contains("virtual-host level");
    assertThat(call(tools, "apache_status", Map.of())).isEqualTo("BusyWorkers: 1");
    assertThat(call(tools, "apache_logs", Map.of())).startsWith("The configuration names no log file");
    assertThat(call(tools, "apache_error_log", Map.of("level", "loud"))).startsWith("ERROR level is one of");
    assertThat(call(tools, "apache_error_log", Map.of("file", "/x", "host", "h", "contains", "c", "lines", 3))).startsWith("ERROR /x is not a log file");
    assertThat(call(tools, "apache_access_log", Map.of("status", "404", "path", "/", "summary", true))).startsWith("ERROR The configuration names no access log");
    assertThat(call(tools, "apache_error_log", Map.of("since", "soon"))).startsWith("ERROR since is a number and m, h or d");
    assertThat(call(tools, "apache_access_log", Map.of("since", "soon"))).startsWith("ERROR since is a number");
    assertThat(call(tools, "apache_certificates", Map.of("host", "a.test"))).isEqualTo("No SSLCertificateFile applies to a.test.");
    assertThat(call(tools, "apache_backends", Map.of())).isEqualTo("No ProxyPass or BalancerMember names a backend.");
    assertThat(call(tools, "apache_probe", Map.of())).startsWith("ERROR No probe address is set");
    assertThat(call(tools, "apache_diagnose", Map.of())).startsWith("1 thing(s) need attention:\n  Configuration not fully read: Cannot read /etc/httpd/conf/httpd.conf");
    assertThat(call(tools, "apache_configtest", Map.of("proposed", "Alias /a /b", "host", "a.test"))).contains("already in the configuration for a.test.");
    assertThat(call(tools, "apache_doctor", Map.of())).startsWith("apache-mcp dev setup check, running as ");
    assertThat(call(tools, "apache_reload", Map.of("dry_run", true))).startsWith("DRY RUN: nothing was reloaded.");
    ran.clear();
    assertThat(call(tools, "apache_reload", Map.of())).startsWith("RELOADED gracefully");
    assertThat(ran).containsExactly(List.of("httpd", "-t"), List.of("httpd", "-k", "graceful"));
  }

  @Test
  void aToolsFailureIsAnErrorResultWithItsMessage() {
    final McpSchema.CallToolResult failed = Main.call(a -> { throw new IOException("no httpd"); }, null);
    assertThat(failed.isError()).isTrue();
    assertThat(text(failed)).isEqualTo("no httpd");
    final McpSchema.CallToolResult fine = Main.call(a -> "ok " + a.size(), null);
    assertThat(fine.isError()).isFalse();
    assertThat(text(fine)).isEqualTo("ok 0");
    assertThat(text(Main.call(a -> "got " + a.get("x"), Map.of("x", 1)))).isEqualTo("got 1");
  }

  @Test
  void readsArgumentsLeniently() {
    final Map<String, Object> a = new HashMap<>();
    a.put("number", 7);
    a.put("text", " 12 ");
    a.put("bad", "many");
    assertThat(Main.integer(a, "number", 50)).isEqualTo(7);
    assertThat(Main.integer(a, "text", 50)).isEqualTo(12);
    assertThat(Main.integer(a, "bad", 50)).isEqualTo(50);
    assertThat(Main.integer(a, "absent", 50)).isEqualTo(50);
    assertThat(Main.string(a, "number")).isEqualTo("7");
    assertThat(Main.string(a, "absent")).isEmpty();
    a.put("yes", true);
    a.put("word", "TRUE");
    assertThat(Main.bool(a, "yes")).isTrue();
    assertThat(Main.bool(a, "word")).isTrue();
    assertThat(Main.bool(a, "absent")).isFalse();
  }

  @Test
  void namesItsVersion() {
    assertThat(Main.version(null)).isEqualTo("dev");
    assertThat(Main.version(" ")).isEqualTo("dev");
    assertThat(Main.version("0.1.0")).isEqualTo("0.1.0");
    assertThat(Main.VERSION).isEqualTo("dev");
  }

  @Test
  void fetchesTheStatusPage() throws IOException {
    final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      final boolean status = exchange.getRequestURI().getPath().equals("/server-status");
      final byte[] body = "BusyWorkers: 3\n".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status ? 200 : 403, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    try {
      final String base = "http://127.0.0.1:" + server.getAddress().getPort();
      assertThat(new Network().get(base + "/server-status?auto")).isEqualTo("BusyWorkers: 3\n");
      assertThatThrownBy(() -> new Network().get(base + "/other")).isInstanceOf(IOException.class).hasMessage("status 403");
      Thread.currentThread().interrupt();
      assertThatThrownBy(() -> new Network().get(base + "/server-status")).isInstanceOf(IOException.class).hasMessage("interrupted");
      assertThat(Thread.interrupted()).isTrue();
      final Network network = new Network();
      assertThat(network.status(base + "/server-status")).isEqualTo(200);
      assertThat(network.status(base + "/other")).isEqualTo(403);
      network.connect("127.0.0.1", server.getAddress().getPort());
      final int port = server.getAddress().getPort();
      server.stop(0);
      assertThatThrownBy(() -> network.connect("127.0.0.1", port)).isInstanceOf(IOException.class);
    } finally {
      server.stop(0);
    }
  }
}
