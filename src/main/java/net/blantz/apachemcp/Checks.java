// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the configuration points at outside itself: the sites' certificates and proxied backends. */
final class Checks {

  /** A certificate with fewer days left than this needs attention. */
  static final int WARN_DAYS = 21;

  /** The most backends looked at in one call. */
  static final int MAX_BACKENDS = 40;

  private static final Pattern TARGET =
      Pattern.compile(
          "(?i)^(https?|wss?|h2c?|ajp|fcgi|scgi|uwsgi)://(?:[^@/\\s]*@)?(\\[[^\\]]+\\]|[^/:\\s]+)(?::(\\d{1,5}))?");
  private static final Map<String, Integer> PORTS =
      Map.of("http", 80, "ws", 80, "h2c", 80, "https", 443, "wss", 443, "h2", 443, "ajp", 8009);
  private static final Set<String> PROXIES = Set.of("proxypass", "proxypassmatch", "balancermember");
  private static final Pattern COMMON_NAME = Pattern.compile("(?i)(?:^|,)CN=([^,]+)");

  private Checks() {}

  /**
   * A site's certificate.
   *
   * @param site the virtual host's label, blank at server level
   * @param file the certificate file
   * @param cert the certificate, or null when it could not be read
   * @param problem why it could not be read, or null
   */
  record Cert(String site, Path file, X509Certificate cert, String problem) {

    /** Whole days until it expires; negative once it has. */
    long daysLeft(final Instant now) {
      return Math.floorDiv(Duration.between(now, cert.getNotAfter().toInstant()).toSeconds(), 86_400L);
    }

    boolean needsAttention(final Instant now) {
      return cert == null || daysLeft(now) < WARN_DAYS;
    }

    /** The names it is for: the common name, then the DNS names, four at most. */
    List<String> names() {
      final Set<String> names = new LinkedHashSet<>();
      final Matcher cn = COMMON_NAME.matcher(cert.getSubjectX500Principal().getName());
      if (cn.find()) {
        names.add(cn.group(1));
      }
      try {
        final Collection<List<?>> alternatives = cert.getSubjectAlternativeNames();
        if (alternatives != null) {
          alternatives.stream().filter(a -> Integer.valueOf(2).equals(a.get(0))).forEach(a -> names.add(a.get(1).toString()));
        }
      } catch (CertificateException e) {
        // The names it has are enough to tell which certificate it is.
      }
      return names.stream().limit(4).toList();
    }

    String line(final Instant now) {
      final String where = (site.isEmpty() ? "(server)" : site) + "  " + file;
      if (cert == null) {
        return "CANNOT READ  " + where + " (" + problem + ")";
      }
      final long days = daysLeft(now);
      final String state =
          days < 0
              ? "EXPIRED " + -days + " day(s) ago"
              : "expires in " + days + " day(s)" + (days < WARN_DAYS ? " (SOON)" : "");
      return state
          + "  "
          + cert.getNotAfter().toInstant().atOffset(ZoneOffset.UTC).toLocalDate()
          + "  "
          + where
          + "  "
          + String.join(" ", names());
    }
  }

  /**
   * The certificates of the sites that answer to a host, the one that expires first on top and
   * the unreadable ones before it.
   *
   * @param config the configuration
   * @param host a host name, blank for every site
   */
  static List<Cert> certificates(final Config config, final String host) {
    final Map<String, Cert> certs = new LinkedHashMap<>();
    for (final Config.Found found : config.applying(host, "", "tls")) {
      if (!found.node().is("SSLCertificateFile") || found.node().first().isEmpty()) {
        continue;
      }
      final String site = config.site(found.context());
      final Path file = config.resolve(found.node().first());
      certs.computeIfAbsent(site + "\n" + file, key -> read(site, file));
    }
    final List<Cert> sorted = new ArrayList<>(certs.values());
    sorted.sort(Comparator.comparing(c -> c.cert() == null ? Instant.MIN : c.cert().getNotAfter().toInstant()));
    return sorted;
  }

  private static Cert read(final String site, final Path file) {
    try (InputStream in = Files.newInputStream(file)) {
      return new Cert(site, file, (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in), null);
    } catch (IOException e) {
      return new Cert(site, file, null, e.getClass().getSimpleName());
    } catch (CertificateException e) {
      return new Cert(site, file, null, "not a certificate");
    }
  }

  /**
   * A server httpd passes requests on to.
   *
   * @param host its name or address
   * @param port its port
   * @param users where the configuration names it, each as "site file:line"
   */
  record Backend(String host, int port, List<String> users) {

    String address() {
      return host + ":" + port;
    }
  }

  /**
   * The backends named by ProxyPass, ProxyPassMatch and BalancerMember lines, each once. Unix
   * sockets, balancer names and targets with no port to tell are left out.
   *
   * @param config the configuration
   * @param host a host name, blank for every site
   */
  static List<Backend> backends(final Config config, final String host) {
    final Map<String, Backend> backends = new LinkedHashMap<>();
    for (final Config.Found found : config.applying(host, "", "proxy")) {
      if (!PROXIES.contains(found.node().lower())) {
        continue;
      }
      for (final String word : found.node().words()) {
        final Matcher m = TARGET.matcher(word);
        if (!m.find()) {
          continue;
        }
        final Integer usual = PORTS.get(m.group(1).toLowerCase(Locale.ROOT));
        if (m.group(3) == null && usual == null) {
          continue;
        }
        final String name = m.group(2).replaceAll("^\\[|\\]$", "");
        final int port = m.group(3) == null ? usual : Integer.parseInt(m.group(3));
        final String site = config.site(found.context());
        backends
            .computeIfAbsent(name + ":" + port, key -> new Backend(name, port, new ArrayList<>()))
            .users()
            .add((site.isEmpty() ? "server" : site) + " " + found.node().where());
        break;
      }
    }
    return backends.values().stream().limit(MAX_BACKENDS).toList();
  }
}
