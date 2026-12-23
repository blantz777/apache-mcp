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

## How it works

![An MCP client on your computer starts apache-mcp on the web server over ssh; apache-mcp runs httpd's read-only commands, reads the configuration files, fetches mod_status and reads the end of the log files](docs/how-it-works.svg)

1. Your MCP client (Claude Code, Claude Desktop or another) starts the jar on the web server
   through ssh and talks to it over that connection. No port is opened on the web server, and the
   program ends when the connection closes.
2. The program lists its tools. When the assistant calls one, the program does the work on the
   web server and answers in plain text.
3. The answers come from four places: httpd's own read-only commands, the configuration files
   (read into a tree, includes followed, every line with its file and number), mod_status' page
   on loopback, and the end of the log files.
4. Before anything is returned, visitors' addresses are masked and passwords are starred.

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

## Installing

These steps are for Rocky Linux, RHEL and Fedora, with the differences for Debian and Ubuntu
noted. They were written from how the program works and tried on macOS' httpd 2.4.67 only: on
your own server, check each step's result before the next. `www.example.org` is the web server,
`apachemcp` the account the program runs as.

### 1. Build the jar (on your own computer)

```bash
./gradlew shadowJar
```

The result is `build/libs/apache-mcp-<version>.jar`, with everything it needs inside.

### 2. Java on the web server

Any Java 17 or later, without a desktop:

```bash
sudo dnf install java-17-openjdk-headless
```

On Debian and Ubuntu: `sudo apt install openjdk-17-jre-headless`.

### 3. An account of its own, and the jar

```bash
sudo useradd --system --create-home --shell /bin/bash apachemcp
```

```bash
sudo install -d -o root -g root -m 755 /opt/apache-mcp
```

Copy the jar from your computer and put it in place (root owns it, so the account that runs it
cannot change it):

```bash
scp build/libs/apache-mcp-0.1.0-SNAPSHOT.jar www.example.org:/tmp/apache-mcp.jar
```

```bash
sudo install -o root -g root -m 644 /tmp/apache-mcp.jar /opt/apache-mcp/apache-mcp.jar
```

### 4. What the account may read

`apache_logs` and `apache_configtest` tell you afterwards what is still out of reach, so you can
start with the logs and add the rest only if you need it.

- **Logs.** On Rocky and RHEL `/var/log/httpd` belongs to root. Let the account read the folder,
  the files in it, and the files logrotate makes later:

  ```bash
  sudo setfacl -m u:apachemcp:rx /var/log/httpd
  ```

  ```bash
  sudo setfacl -m u:apachemcp:r /var/log/httpd/*
  ```

  ```bash
  sudo setfacl -d -m u:apachemcp:r /var/log/httpd
  ```

  On Debian and Ubuntu, `sudo usermod -aG adm apachemcp` does the same for `/var/log/apache2`.
- **Configuration.** `/etc/httpd` (or `/etc/apache2`) is readable by everyone as installed. A
  file you made private, such as one holding a password, shows up under "Not read" in
  `apache_config_files`.
- **Certificates.** `httpd -t` looks whether each certificate and key file is there. Where the
  folder is root's (`/etc/letsencrypt/live` and `archive`), the syntax check fails with "does
  not exist or is empty" although the site is fine. Letting the account pass through the two
  folders, without reading the keys, should be enough:

  ```bash
  sudo setfacl -m u:apachemcp:x /etc/letsencrypt/live /etc/letsencrypt/archive
  ```

  If the check still fails on a key file, the choice is yours: give the account read access to
  the keys, or live with `apache_configtest` failing on that line and read the rest of its answer.

### 5. mod_status, for `apache_status`

Skip this if you don't want live figures. Put this in a file of its own, for example
`/etc/httpd/conf.d/server-status.conf`, check it and reload:

```apache
<Location "/server-status">
    SetHandler server-status
    Require local
</Location>
```

```bash
sudo apachectl configtest
```

```bash
sudo systemctl reload httpd
```

If the site redirects everything to https or has several virtual hosts, the page may live at
another address: set `APACHE_STATUS_URL` to it (step 6).

### 6. An ssh key that can only start the program

On your own computer, make a key for this purpose alone:

```bash
ssh-keygen -t ed25519 -f ~/.ssh/apache-mcp -C apache-mcp
```

On the web server, put its public half into `/home/apachemcp/.ssh/authorized_keys` (folder mode
700, file mode 600, both owned by `apachemcp`) as one line that begins with what the key may do:

```text
command="/usr/bin/java -jar /opt/apache-mcp/apache-mcp.jar",no-pty,no-port-forwarding,no-agent-forwarding,no-X11-forwarding ssh-ed25519 AAAA... apache-mcp
```

Whoever holds that key gets the program and nothing else: no shell, no file copy, no tunnel.
Settings go in front of `java` in the same line, for example
`command="env APACHE_STATUS_URL=http://127.0.0.1:8080/server-status?auto /usr/bin/java -jar ..."`.

### 7. Try it by hand

From your computer, this should print one line of JSON that names `apache-mcp` and its version:

```bash
echo '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"try","version":"0"}}}' | ssh -i ~/.ssh/apache-mcp apachemcp@www.example.org
```

### 8. Tell your MCP client

Claude Code:

```bash
claude mcp add apache -- ssh -i ~/.ssh/apache-mcp apachemcp@www.example.org
```

Claude Desktop and other clients that take a JSON entry:

```json
{
  "mcpServers": {
    "apache": {
      "command": "ssh",
      "args": ["-i", "/Users/you/.ssh/apache-mcp", "apachemcp@www.example.org"]
    }
  }
}
```

The first connection must not stop to ask about the host's key: connect once by hand (step 7)
and accept it.

### Updating and removing

A new version is a new jar copied over the old one (step 3); the next connection uses it. To
remove everything: delete the client's entry, then on the server `sudo userdel -r apachemcp`,
`sudo rm -r /opt/apache-mcp`, and take the account's entries off the folders with
`sudo setfacl -x u:apachemcp <folder>`.

### On the web server itself

With the client on the same machine as httpd, there is no ssh: the client's command is
`java -jar /opt/apache-mcp/apache-mcp.jar`, run as a user with the rights of step 4.

## Using it

You don't call the tools yourself: you ask, and the assistant picks them. What follows shows
what to ask and what happens.

### Looking around

| You ask | The assistant calls | You get |
|---|---|---|
| "Which sites does this server host?" | `apache_vhosts` | Each virtual host with its names, address, file and line, and what it serves |
| "Is mod_qos loaded?" | `apache_modules` with `filter: qos` | The matching modules, or that none is loaded |
| "What happens to a request for www.example.org/music/song.mp3?" | `apache_directives` with `host` and `path` | The proxy, access, header and rewrite lines that apply, each with file and line |
| "Who may reach /spock/?" | `apache_directives` with `kind: auth` | Only the access rules for that path |
| "How busy is the server?" | `apache_status` | Requests per second, busy and idle workers, what the workers are doing |

### Checking a change before it goes in

This is what the server was built for. Paste the lines you mean to add, or point the assistant
at the file that holds them, and ask whether they will load:

> Check this against the live configuration, as it would sit inside the site's virtual host:
>
> ```apache
> <Location "/demo/music/">
>     ProxyPass "http://10.0.1.252:8085/"
>     RequestHeader set X-Demo "1"
> </Location>
> ```

The assistant calls `apache_configtest` with `proposed` and `context: vhost` and reports
`PASSED`, or `FAILED` with httpd's own message and the line of your text it is about. Then:

1. Ask what already applies to the path ("what applies to /demo/music/ on www.example.org?"), to
   see what your lines will sit beside.
2. Install the lines yourself. The server never writes a configuration file.
3. Ask for a check of the configuration on disk (`apache_configtest` without `proposed`).
4. Reload httpd yourself, or let the assistant do it if you switched `apache_reload` on.

### Finding out what went wrong

| You ask | The assistant calls | You get |
|---|---|---|
| "Any errors in the last while?" | `apache_error_log` with `level: error` | The newest lines at that level or graver |
| "Why is /music/ answering 502?" | `apache_access_log` with `status: 5xx`, `path: /music/`, then `apache_error_log` with `contains: proxy` | The failing requests and the proxy's own complaints |
| "What is being asked for most on www.example.org?" | `apache_access_log` with `host` and `summary: true` | Counts by status, the ten busiest paths and visitors |
| "Which logs can you read?" | `apache_logs` | Every log the configuration names, with its site, and which ones the account cannot read |

Log answers hold at most 500 lines from the last 4 MB of a file, with visitors' addresses
masked, as described under "What it will not do".

### The rights it needs, in short

Run it as a user of its own, not root. That user must be able to run `httpd -t`, `-S`, `-M` and
`-V` (any user can), read the configuration and the log files, see that the certificate files
exist, and reach `APACHE_STATUS_URL`. "Installing", step 4, has the commands.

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
