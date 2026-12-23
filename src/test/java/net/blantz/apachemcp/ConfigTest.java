// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigTest {

  @TempDir Path root;
  private Path main;

  @BeforeEach
  void files() throws IOException {
    Files.createDirectories(root.resolve("conf.d/sub"));
    Files.createDirectories(root.resolve("sites/a"));
    main = root.resolve("httpd.conf");
    Files.writeString(
        main,
        """
        # a comment
        ServerRoot "%s"
        Define SITE www.example.test
        Define EMPTY
        Define
        ErrorLog logs/error_log
        ErrorLog "|/usr/bin/logger"
        ErrorLog syslog:local1
        ErrorLogFormat "%%M"
        CustomLog
        LogFormat "%%h \\"%%r\\"" \\
            common
        <IfModule log_config_module>
            CustomLog /var/log/access_log common
        </IfModule>
        <Location /server-status>
            SetHandler server-status
            Require local
        </Location>
        IncludeOptional conf.d/*.conf
        IncludeOptional nowhere/*.conf
        IncludeOptional conf.d/missing.conf
        Include sites
        Include conf.d/absent.conf
        Include ${UNKNOWN}/x.conf
        </Stray>
        """
            .formatted(root));
    Files.writeString(
        root.resolve("conf.d/site.conf"),
        """
        <VirtualHost *:443>
            ServerName https://${SITE}:443
            ServerAlias *.example.test w?w.example.org
            CustomLog logs/site_access_log combined
            ProxyPass /posters/ http://10.0.0.1:8087/
            ProxyPass /music http://user:secret@10.0.0.1:8085/
            ProxyPassMatch ^/img/(.*)$ http://10.0.0.2/$1
            AliasMatch ^/(bad http://10.0.0.3/
            Redirect /old /new
            <Location "/spock/">
                AuthType Basic
                AuthLDAPBindPassword "hunter2"
                ProxyPass "http://10.0.0.1:8083/"
                RequestHeader set Authorization "Basic dXNlcjpwYXNzd29yZA=="
            </Location>
            <LocationMatch "^/(music|posters)/actuator">
                Require all denied
            </LocationMatch>
            <Location ~ "^/re/">
                Require ip 10.0.0.0/8
            </Location>
            <Location ~>
                Require all granted
            </Location>
            <Location>
                Require valid-user
            </Location>
            <Directory /var/www>
                Require all granted
            </Directory>
        </VirtualHost>
        """);
    Files.writeString(root.resolve("conf.d/sub/ignored.conf"), "Listen 1\n");
    Files.writeString(root.resolve("conf.d/b.conf"), "<VirtualHost *:80>\nRedirect / https://x/\n");
    Files.writeString(root.resolve("sites/a/z.conf"), "Listen 81\n");
    Files.writeString(root.resolve("sites/y.conf"), "Listen 82\n");
  }

  private Config config() {
    return ConfigParser.parse(main, Path.of("/nowhere"));
  }

  private static List<String> written(final List<Config.Found> found) {
    return found.stream().map(f -> f.node().written()).toList();
  }

  @Test
  void readsEveryFileInHttpdsOrder() {
    final Config config = config();
    assertThat(config.files())
        .containsExactly(
            main,
            root.resolve("conf.d/b.conf"),
            root.resolve("conf.d/site.conf"),
            root.resolve("sites/a/z.conf"),
            root.resolve("sites/y.conf"));
    assertThat(config.serverRoot()).isEqualTo(root);
    assertThat(config.resolve("/abs/x")).isEqualTo(Path.of("/abs/x"));
    assertThat(config.resolve("logs/../x")).isEqualTo(root.resolve("x"));
  }

  @Test
  void notesWhatDoesNotAddUp() {
    assertThat(config().problems())
        .containsExactly(
            root.resolve("conf.d/b.conf") + ": 1 section(s) never closed",
            main + ":24: Include conf.d/absent.conf matches no file",
            main + ":25: Include ${UNKNOWN}/x.conf matches no file",
            main + ":26: </Stray> closes nothing");
  }

  @Test
  void aFileThatCannotBeReadIsAProblemNotAFailure() {
    final Config config = ConfigParser.parse(root.resolve("none.conf"), root);
    assertThat(config.files()).isEmpty();
    assertThat(config.problems()).containsExactly("Cannot read " + root.resolve("none.conf") + " (NoSuchFileException)");
  }

  @Test
  void aFileThatIncludesItselfIsFollowedOnlySoFar() throws IOException {
    final Path loop = root.resolve("loop.conf");
    Files.writeString(loop, "Include " + loop + "\n");
    final Config config = ConfigParser.parse(loop, root);
    assertThat(config.files()).hasSize(ConfigParser.MAX_DEPTH + 1);
    assertThat(config.problems()).containsExactly(loop + ":1: includes nested more than 20 deep, not followed");
  }

  @Test
  void joinsContinuedLinesAndKeepsTheFirstLinesNumber() {
    final Node format = config().top().stream().filter(n -> n.is("LogFormat")).findFirst().orElseThrow();
    assertThat(format.line()).isEqualTo(11);
    assertThat(format.words()).containsExactly("%h \"%r\"", "common");
    assertThat(format.where()).isEqualTo(main + ":11");
  }

  @Test
  void aServerRootInsideASectionIsNotTheServers() throws IOException {
    final Path file = root.resolve("inner.conf");
    Files.writeString(file, "<IfDefine X>\nServerRoot /elsewhere\n</IfDefine>\n<Unclosed\n");
    final Config config = ConfigParser.parse(file, root);
    assertThat(config.serverRoot()).isEqualTo(root);
    assertThat(config.top().get(1).written()).isEqualTo("<Unclosed>");
  }

  @Test
  void findsVirtualHostsWithTheirNames() {
    final List<Config.Vhost> vhosts = config().vhosts();
    assertThat(vhosts).hasSize(2);
    assertThat(vhosts.get(0).label()).isEqualTo("<VirtualHost *:80>");
    final Config.Vhost site = vhosts.get(1);
    assertThat(site.label()).isEqualTo("https://www.example.test:443");
    assertThat(site.aliases()).containsExactly("*.example.test", "w?w.example.org");
    assertThat(site.answers("WWW.example.test")).isTrue();
    assertThat(site.answers("a.b.example.test")).isTrue();
    assertThat(site.answers("wxw.example.org")).isTrue();
    assertThat(site.answers("wxxw.example.org")).isFalse();
    assertThat(site.answers("example.test")).isFalse();
    assertThat(vhosts.get(0).answers("")).isTrue();
  }

  @Test
  void aVirtualHostInsideAnotherSectionIsFound() throws IOException {
    final Path file = root.resolve("ssl.conf");
    Files.writeString(file, "<IfModule ssl_module>\n<VirtualHost *:443>\nServerName s\n</VirtualHost>\n</IfModule>\n");
    assertThat(ConfigParser.parse(file, root).vhosts()).extracting(Config.Vhost::name).containsExactly("s");
  }

  @Test
  void listsTheProxyRulesForAHostAndPath() {
    final Config config = config();
    assertThat(written(config.applying("www.example.test", "/posters/x.png", "proxy")))
        .containsExactly("ProxyPass /posters/ http://10.0.0.1:8087/");
    assertThat(written(config.applying("www.example.test", "/music/a", "proxy")))
        .containsExactly("ProxyPass /music http://user:secret@10.0.0.1:8085/");
    assertThat(written(config.applying("www.example.test", "/img/a.png", "proxy")))
        .containsExactly("ProxyPassMatch ^/img/(.*)$ http://10.0.0.2/$1");
    assertThat(written(config.applying("www.example.test", "/spock/x", "proxy")))
        .containsExactly("ProxyPass \"http://10.0.0.1:8083/\"");
    assertThat(config.applying("elsewhere.org", "", "proxy")).isEmpty();
    assertThat(config.applying("", "", "proxy")).hasSize(4);
  }

  @Test
  void anAliasMatchIsNotAProxyRuleButARewriteOne() {
    assertThat(written(config().applying("", "/zzz", "rewrite")))
        .containsExactly("Redirect / https://x/", "AliasMatch ^/(bad http://10.0.0.3/", "Redirect /old /new");
  }

  @Test
  void listsTheAccessRulesOfThePathsSections() {
    final Config config = config();
    assertThat(written(config.applying("www.example.test", "/music/actuator/health", "auth")))
        .containsExactly("Require all denied", "Require all granted", "Require valid-user", "Require all granted");
    assertThat(written(config.applying("www.example.test", "/re/x", "auth")))
        .containsExactly("Require ip 10.0.0.0/8", "Require all granted", "Require valid-user", "Require all granted");
    assertThat(written(config.applying("", "/server-status", "auth"))).contains("Require local");
    final Config.Found found = config.applying("www.example.test", "/spock/", "auth").get(0);
    assertThat(found.line())
        .isEqualTo(root.resolve("conf.d/site.conf") + ":11  <VirtualHost *:443> › <Location \"/spock/\"> › AuthType Basic");
  }

  @Test
  void hidesPasswordsAndCredentials() {
    final List<String> lines =
        config().applying("www.example.test", "", "all").stream().map(f -> Config.discreet(f.node())).toList();
    assertThat(lines)
        .contains(
            "AuthLDAPBindPassword ***",
            "RequestHeader set Authorization \"Basic ***\"",
            "ProxyPass /music http://***@10.0.0.1:8085/");
    assertThat(String.join("\n", lines)).doesNotContain("hunter2", "dXNlcjpw", "secret@");
    final Node secret = new Node("OIDCClientSecret", "abc", main, 1, null);
    final Node phrase = new Node("SSLPassPhraseDialog", "builtin", main, 1, null);
    assertThat(Config.discreet(secret)).isEqualTo("OIDCClientSecret ***");
    assertThat(Config.discreet(phrase)).isEqualTo("SSLPassPhraseDialog ***");
  }

  @Test
  void aPrefixCoversThePathItselfAndWhatFollowsASlash() {
    assertThat(Config.under("/music", "/music")).isTrue();
    assertThat(Config.under("/music", "/music/x")).isTrue();
    assertThat(Config.under("/music", "/musical")).isFalse();
    assertThat(Config.under("/music/", "/music/x")).isTrue();
    assertThat(Config.under("/music/", "/music")).isFalse();
    assertThat(Config.under("/x", "/music")).isFalse();
  }

  @Test
  void onlyDirectivesThatNameAPathAreRuledOutByIt() {
    final Node header = new Node("Header", "set X /y", main, 1, null);
    final Node rewrite = new Node("RewriteRule", "^/old$ /new", main, 1, null);
    final Node alias = new Node("Alias", "/icons /usr/share/icons", main, 1, null);
    final Node none = new Node("ProxyPass", "", main, 1, null);
    assertThat(Config.forPath(header, "/music")).isTrue();
    assertThat(Config.forPath(rewrite, "/music")).isTrue();
    assertThat(Config.forPath(alias, "/music")).isFalse();
    assertThat(Config.forPath(alias, "")).isTrue();
    assertThat(Config.forPath(alias, "/icons/a.png")).isTrue();
    assertThat(Config.forPath(none, "/music")).isTrue();
  }

  @Test
  void namesTheLogFilesWithTheirVirtualHost() {
    final List<Config.LogFile> logs = config().logs();
    assertThat(logs).extracting(l -> l.file().toString() + " " + l.error() + " " + l.vhost())
        .containsExactly(
            root.resolve("logs/error_log") + " true ",
            "/var/log/access_log false ",
            root.resolve("logs/site_access_log") + " false https://www.example.test:443");
    assertThat(logs.get(0).node().is("errorlog")).isTrue();
  }

  @Test
  void expandsWildcardsInAnySegment() {
    assertThat(ConfigParser.expand(root.resolve("*/*.conf")))
        .containsExactly(root.resolve("conf.d/b.conf"), root.resolve("conf.d/site.conf"), root.resolve("sites/y.conf"));
    assertThat(ConfigParser.expand(root.resolve("conf.d/[s]ite.con?"))).containsExactly(root.resolve("conf.d/site.conf"));
    assertThat(ConfigParser.expand(main.resolve("*.conf"))).isEmpty();
  }

  @Test
  void splitsArgumentsAsApacheDoes() {
    assertThat(Node.words("a  'b c' \"d \\\" e\" f\\g \"\" 'h")).containsExactly("a", "b c", "d \" e", "f\\g", "", "h");
    assertThat(Node.words("  ")).isEmpty();
    assertThat(Node.words("\"a\\\\b\\")).containsExactly("a\\\\b\\");
    final Node bare = new Node("RewriteEngine", "", main, 3, null);
    assertThat(bare.first()).isEmpty();
    assertThat(bare.written()).isEqualTo("RewriteEngine");
    assertThat(bare.section()).isFalse();
  }
}
