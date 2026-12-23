<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# apache-mcp

An MCP server for the Apache HTTP Server (cluster-build#85): an assistant reads httpd's
configuration, live status and logs, and checks a configuration change before it is installed.
It runs on the web server's own host, as one jar over stdio, and is read-only unless you switch
the reload tool on.

It exists because the one server found for httpd
([AIops-tools/Apache-AIops](https://github.com/AIops-tools/Apache-AIops), read 2026-12-23, not run)
checks only the configuration on disk, gives no structured view of what applies to a host and
path, and has no log filters.

## Tools

| Tool | What it answers |
|---|---|
| `apache_info` | Version, build settings, MPM, where the files are (`httpd -V`) |
| `apache_vhosts` | Each virtual host: names, address, file and line, document root, proxied paths, redirects; then httpd's own view (`httpd -S`) |
| `apache_modules` | Loaded modules (`httpd -M`), optionally by name |
| `apache_config_files` | The configuration files in the order httpd reads them, includes followed |
| `apache_directives` | The directives that apply to a `host` and `path`, by `kind` (`proxy`, `auth`, `headers`, `rewrite`, `tls`, `logs`, `all`), each with file, line and the sections around it |
| `apache_configtest` | `httpd -t` on the configuration on disk; with `proposed`, on the configuration on disk **plus that text**, at server level or inside a virtual host (`context`), without installing it |
| `apache_status` | mod_status' figures (`server-status?auto`) with the workers counted by state |
| `apache_logs` | The log files that can be read, each with its virtual host |
| `apache_error_log` | Recent error-log lines, by `level`, `contains`, `host` or `file` |
| `apache_access_log` | Recent requests by `status` (`404`, `5xx`), `path`, `contains`, `host` or `file`; with `summary` counts by status and the busiest paths and visitors |
| `apache_reload` | Only with `APACHE_ALLOW_RELOAD=true`: a graceful reload, after `httpd -t` passes |

## What it will not do

- **Change anything.** It never writes a configuration file. The one action that changes the
  running server is `apache_reload`, which is not even listed unless switched on.
- **Hand out visitors' addresses.** In log lines the last part of an address is replaced
  (`203.0.113.x`), a signed-in name becomes `-`, and a query string is cut at the `?`. A call
  returns at most 500 lines, from the last 4 MB of the file. `APACHE_UNMASKED=true` turns the
  masking off.
- **Read files that are not logs.** A log is read only if the configuration names it
  (`ErrorLog`, `CustomLog`, `TransferLog`) or you list it in `APACHE_LOGS`.
- **Show passwords.** In `apache_directives` and `apache_vhosts` a directive whose name holds
  `Password`, `Secret` or `PassPhrase`, a `Basic`/`Bearer` credential and a `user:password@` in an
  address are replaced by stars.
- **Run what a proposed text names.** A syntax check loads modules and reads included files, so a
  proposed text with `LoadModule`, `LoadFile`, `Include`, `IncludeOptional` or a `Perl…` line is
  refused before httpd sees it.
- **Fetch an address a tool names.** The status address comes from the settings only.

## Settings (environment)

| Variable | Default | Meaning |
|---|---|---|
| `APACHE_BIN` | the first of `/usr/sbin/httpd`, `/usr/local/apache2/bin/httpd`, `/usr/sbin/apache2ctl`, `/usr/sbin/apachectl`, … | The program asked. On Debian and Ubuntu use `apache2ctl` (it sets the variables the configuration needs) |
| `APACHE_CONFIG` | what `httpd -V` names | The main configuration file; when set it is also passed to httpd with `-f` |
| `APACHE_STATUS_URL` | `http://127.0.0.1/server-status?auto` | mod_status' machine-readable page |
| `APACHE_LOGS` | none | More log files that may be read, separated by `:` |
| `APACHE_UNMASKED` | `false` | Return addresses, names and query strings whole |
| `APACHE_ALLOW_RELOAD` | `false` | List and allow `apache_reload` |
| `APACHE_RELOAD_COMMAND` | `<APACHE_BIN> -k graceful` | The reload command, e.g. `sudo systemctl reload httpd` |

## Running it

It needs Java 17 or later on the web server and nothing else:

```bash
java -jar apache-mcp-0.1.0-SNAPSHOT.jar
```

From another machine, start it over ssh, so no port is opened on the web server. In Claude Code:

```bash
claude mcp add apache -- ssh web@www.example.org java -jar /opt/apache-mcp/apache-mcp.jar
```

### The rights it needs

Run it as a user of its own, not root. That user must be able to:

- run `httpd -t`, `-S`, `-M`, `-V` (any user can);
- read the configuration files, and, for `apache_configtest`, whatever httpd checks while
  parsing: on a TLS site that includes seeing that the certificate files exist. Where they are
  private (`/etc/letsencrypt/live` is root's), the check fails with "file does not exist" and
  the answer says so; give the user read access to that folder or accept a failing check;
- read the log files (on Rocky and RHEL `/var/log/httpd` is root's: add the user to a group that
  may read it, or `setfacl -m u:<user>:rx /var/log/httpd` and the files);
- reach `APACHE_STATUS_URL`: mod_status loaded and
  `<Location /server-status> SetHandler server-status; Require local </Location>`.

`apache_logs` shows which logs the user cannot read.

## What the proposed-text check proves

`apache_configtest` with `proposed` writes the text to a temporary file, has httpd parse the
configuration on disk followed by that file (wrapped in a `<VirtualHost>` for `context: vhost`),
and removes the file. It proves the syntax, that each directive is allowed where it stands, and
that the module of each directive is loaded: `QS_ClientEntries` without mod_qos fails here, before
anyone edits the site. It does not prove how the text behaves beside the lines already in a
particular virtual host; `apache_directives` for the host and path shows those.

## Limits

- `apache_directives` reads the files itself, since httpd has no way to dump its parsed tree. It
  follows `Include` and `IncludeOptional` with wildcards and `Define`d `${variables}`; it does not
  evaluate `<IfModule>`, `<IfDefine>` or `<If>` (their contents are listed with the section named),
  and it does not work out which file a path leads to, so `<Directory>` and `<Files>` sections are
  listed whatever the path.
- Per-virtual-host traffic is not in `server-status?auto`; `apache_access_log` with `host` and
  `summary` gives it for a host that has its own log.
- Access logs are read in the common and combined formats, with or without a leading virtual
  host. Lines in another format are returned as they are (IPv4 addresses masked) and cannot be
  filtered by status or path.
- Rotated and compressed logs are not read.

## Build

```bash
./gradlew check       # tests and the coverage gate (95% of lines and of branches)
./gradlew shadowJar   # build/libs/apache-mcp-<version>.jar, everything inside
```

Built with Java 27 to Java 17 bytecode; the MCP Java SDK is the only library.

## Licence

GPL-3.0-or-later. See `LICENSE`.
