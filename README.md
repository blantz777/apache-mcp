<!-- SPDX-License-Identifier: Apache-2.0 -->
# apache-mcp

An MCP server for the Apache HTTP Server (cluster-build#85): an assistant reads httpd's
configuration, live status and logs, and checks a configuration change before it is installed.
It runs on the web server's own host, as one jar, and is read-only unless you switch the reload
tool on. An MCP client starts it over ssh (stdio), or reaches it through the web server itself
([port mode](#port-mode)).

It exists because the one server found for httpd
([AIops-tools/Apache-AIops](https://github.com/AIops-tools/Apache-AIops), read 2026-12-23, not run)
checks only the configuration on disk, gives no structured view of what applies to a host and
path, and has no log filters.

## How it works

![An MCP client on your computer starts apache-mcp on the web server over ssh; apache-mcp runs httpd's read-only commands, reads the configuration files, fetches mod_status and a probe address, reads the log files and checks the certificates and backends the configuration names](docs/how-it-works.svg)

1. Your MCP client (Claude Code, Claude Desktop or another) starts the jar on the web server
   through ssh and talks to it over that connection. No port is opened on the web server, and the
   program ends when the connection closes.
2. The program lists its tools. When the assistant calls one, the program does the work on the
   web server and answers in plain text.
3. The answers come from five places: httpd's own read-only commands, the configuration files
   (read into a tree, includes followed, every line with its file and number), mod_status' page
   and the site's own address, the log files with their rotated copies, and what the
   configuration names: each site's certificate file and each proxied backend's port.
4. Before anything is returned, visitors' addresses are masked and passwords are starred.

## Quick start

Two steps, if your own account on the web server can read httpd's configuration and logs. Java 17
or later must be on the server (`java -version`).

1. Put the jar from the [releases page](https://github.com/blantz777/apache-mcp/releases) on the
   web server, in your home folder:

   ```bash
   scp apache-mcp.jar you@www.example.org:
   ```

2. Tell your MCP client to start it over ssh. In Claude Code:

   ```bash
   claude mcp add apache -- ssh you@www.example.org java -jar apache-mcp.jar
   ```

Then ask "is the Apache server set up right for you?". The assistant runs the setup check and
tells you what, if anything, is out of its reach and the command that opens it. You can run the
same check yourself on the server:

```bash
java -jar apache-mcp.jar doctor
```

It prints something like this:

```text
ok        Java 17.0.13
ok        Server version: Apache/2.4.62 (Rocky Linux), asked through /usr/sbin/httpd
ok        Configuration read: 14 file(s), 3 virtual host(s), from /etc/httpd/conf/httpd.conf
FIX       Logs in /var/log/httpd cannot be read by you
              sudo setfacl -m u:you:rx /var/log/httpd
              ...
optional  No status page at http://127.0.0.1/server-status?auto, so apache_status has no figures.

Usable, with 1 thing(s) to fix for the tools that need them.
```

Everything under [Installing](#installing) is for a setup you keep: a package that does the
steps for you, or the same by hand with an account of its own and an ssh key that can only start
the program.

## Tools

| Tool | What it answers |
|---|---|
| `apache_info` | Version, build settings, MPM, where the files are (`httpd -V`) |
| `apache_vhosts` | Each virtual host: names, address, file and line, document root, proxied paths, redirects; then httpd's own view (`httpd -S`) |
| `apache_modules` | Loaded modules (`httpd -M`), optionally by name |
| `apache_config_files` | The configuration files in the order httpd reads them, includes followed |
| `apache_directives` | The directives that apply to a `host` and `path`, by `kind` (`proxy`, `auth`, `headers`, `rewrite`, `tls`, `logs`, `all`), each with file, line and the sections around it |
| `apache_configtest` | `httpd -t` on the configuration on disk; with `proposed`, on the configuration on disk **plus that text**, at server level or inside a virtual host (`context`), without installing it, and with the paths of the text that the site (`host`) already has |
| `apache_status` | mod_status' figures (`server-status?auto`) with the workers counted by state |
| `apache_logs` | The log files that can be read, each with its virtual host |
| `apache_error_log` | Recent error-log lines, by `level`, `contains`, `host` or `file`, for the last `since` (`30m`, `2h`, `7d`); with `summary` the messages counted by kind (AH code), each with its newest line |
| `apache_access_log` | Recent requests by `status` (`404`, `5xx`), `path`, `contains`, `host` or `file`, for the last `since`; with `summary` counts by status and the busiest paths and visitors |
| `apache_certificates` | Each site's certificate: days until it expires (nearest first, `SOON` under 21 days, `EXPIRED` after), its names and its file |
| `apache_backends` | Whether each server httpd passes requests on to (`ProxyPass`, `BalancerMember`) accepts a connection, and which sites and lines use it |
| `apache_probe` | Fetches the site's own address (`APACHE_PROBE_URL`) and says what it answered |
| `apache_diagnose` | All of it in one call: configuration check, files and virtual hosts, workers, probe, certificates near expiry, backends that don't answer, errors in the last hour; what needs attention comes first |
| `apache_doctor` | The setup check: whether the server can run httpd and read the configuration, logs and certificates as the user it runs as, with the command that fixes each thing it cannot |
| `apache_reload` | Only with `APACHE_ALLOW_RELOAD=true`: a graceful reload after `httpd -t` passes, with the site fetched before and after when a probe address is set; `dry_run` does everything but the reload |

## What it will not do

- **Change anything.** It never writes a configuration file. The one action that changes the
  running server is `apache_reload`, which is not even listed unless switched on.
- **Hand out visitors' addresses.** In log lines the last part of an address is replaced
  (`203.0.113.x`), a signed-in name becomes `-`, and a query string is cut at the `?`. A call
  returns at most 500 lines of at most 800 characters each, from the last 4 MB of a file and at
  most ten files. `APACHE_UNMASKED=true` turns the masking off.
- **Read files that are not logs.** A log is read only if the configuration names it
  (`ErrorLog`, `CustomLog`, `TransferLog`) or you list it in `APACHE_LOGS`, together with its
  rotated copies in the same folder. A symbolic link is never followed.
- **Connect where a tool says.** `apache_backends` connects only to the backends the
  configuration names, and `apache_probe` only to the address in the settings; a tool's arguments
  never name an address.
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
| `APACHE_PROBE_URL` | none | An address of the site itself, fetched by `apache_probe`, `apache_diagnose` and around a reload, e.g. `https://www.example.org/` |
| `APACHE_LOGS` | none | More log files that may be read, separated by `:` |
| `APACHE_UNMASKED` | `false` | Return addresses, names and query strings whole |
| `APACHE_ALLOW_RELOAD` | `false` | List and allow `apache_reload` |
| `APACHE_RELOAD_COMMAND` | `<APACHE_BIN> -k graceful` | The reload command, e.g. `sudo systemctl reload httpd` |

Port mode (`apache-mcp serve`) has four more:

| Variable | Default | Meaning |
|---|---|---|
| `APACHE_MCP_PORT` | `8642` | The port on 127.0.0.1. There is no setting for another address |
| `APACHE_MCP_TOKEN_FILE` | `/etc/apache-mcp/token` | The file that holds the token: one line, at least 32 characters, not readable by other accounts |
| `APACHE_MCP_HOSTS` | none | Host names a request may be addressed to besides `localhost` and `127.0.0.1`, separated by commas. Needed only with `ProxyPreserveHost On` |
| `APACHE_MCP_ORIGINS` | none | Origins a browser's request may carry, separated by commas. With none, no web page can call the server |

## Installing

Two ways to a setup you keep: a package, or the same steps by hand. Neither was tried on a real
Rocky or Debian server yet (the program itself was tried on macOS' httpd 2.4.67, and the
packages were built and their contents read, not installed): on your own server, check each
step's result before the next. `www.example.org` is the web server, `apachemcp` the account the
program runs as.

### With a package

The releases page has an RPM (Rocky Linux, RHEL, Fedora) and a DEB (Debian, Ubuntu). Copy the
one for your server to it and install it there:

```bash
sudo dnf install ./apache-mcp-0.2.1-1.noarch.rpm
```

```bash
sudo apt install ./apache-mcp_0.2.1-1_all.deb
```

What that does, and nothing more:

- installs Java 17 or later if none is there, and `setfacl`;
- puts the jar in `/usr/share/apache-mcp`, a launcher at `/usr/bin/apache-mcp` and the settings
  file `/etc/apache-mcp/apache-mcp.conf` (yours to edit; an upgrade keeps it);
- creates the account `apachemcp` (home `/var/lib/apache-mcp`) and lets it read `/var/log/httpd`
  or `/var/log/apache2`, including the files logrotate makes later;
- for [port mode](#port-mode), makes a token in `/etc/apache-mcp/token` that only that account can
  read, and installs the service `apache-mcp.service`, switched off.

It starts no service and opens no port. Removing the package stops the service if you started it,
takes the token and the log access away again, and leaves the account. Then:

1. Check the setup, and do what it says:

   ```bash
   sudo -u apachemcp apache-mcp doctor
   ```

2. Give the account an ssh key that can only start the program: step 6 below, with
   `/var/lib/apache-mcp/.ssh/authorized_keys` as the file and `command="/usr/bin/apache-mcp"` as
   the command.
3. Tell your MCP client: step 8 below.

Settings go in `/etc/apache-mcp/apache-mcp.conf`, one `NAME=value` per line.

### By hand

The same in eight steps, for Rocky Linux, RHEL and Fedora, with the differences for Debian and
Ubuntu noted. After step 3, `java -jar /opt/apache-mcp/apache-mcp.jar doctor` as the new account
tells you which of the rights in step 4 are still missing.

#### 1. Get the jar (on your own computer)

Download it from the releases page, or build it:

```bash
./gradlew shadowJar
```

The result is `build/libs/apache-mcp-<version>.jar`, with everything it needs inside.

#### 2. Java on the web server

Any Java 17 or later, without a desktop:

```bash
sudo dnf install java-17-openjdk-headless
```

On Debian and Ubuntu: `sudo apt install openjdk-17-jre-headless`.

#### 3. An account of its own, and the jar

```bash
sudo useradd --system --create-home --shell /bin/bash apachemcp
```

```bash
sudo install -d -o root -g root -m 755 /opt/apache-mcp
```

Copy the jar from your computer and put it in place (root owns it, so the account that runs it
cannot change it):

```bash
scp build/libs/apache-mcp-0.2.1-SNAPSHOT.jar www.example.org:/tmp/apache-mcp.jar
```

```bash
sudo install -o root -g root -m 644 /tmp/apache-mcp.jar /opt/apache-mcp/apache-mcp.jar
```

#### 4. What the account may read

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
- **Certificates.** `apache_certificates` reads each certificate file (not the key), and
  `httpd -t` looks whether each certificate and key file is there. Where the
  folder is root's (`/etc/letsencrypt/live` and `archive`), the syntax check fails with "does
  not exist or is empty" although the site is fine. Letting the account pass through the two
  folders, without reading the keys, should be enough:

  ```bash
  sudo setfacl -m u:apachemcp:x /etc/letsencrypt/live /etc/letsencrypt/archive
  ```

  If the check still fails on a key file, the choice is yours: give the account read access to
  the keys, or live with `apache_configtest` failing on that line and read the rest of its answer.

#### 5. mod_status, for `apache_status`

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

#### 6. An ssh key that can only start the program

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

#### 7. Try it by hand

From your computer, this should print one line of JSON that names `apache-mcp` and its version:

```bash
echo '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"try","version":"0"}}}' | ssh -i ~/.ssh/apache-mcp apachemcp@www.example.org
```

#### 8. Tell your MCP client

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

#### Updating and removing

A new version is a new jar copied over the old one (step 3); the next connection uses it. To
remove everything: delete the client's entry, then on the server `sudo userdel -r apachemcp`,
`sudo rm -r /opt/apache-mcp`, and take the account's entries off the folders with
`sudo setfacl -x u:apachemcp <folder>`.

#### On the web server itself

With the client on the same machine as httpd, there is no ssh: the client's command is
`java -jar /opt/apache-mcp/apache-mcp.jar`, run as a user with the rights of step 4.

## Port mode

Without ssh: the program runs as a service on the web server and listens on a port of that host's
own loopback address, and httpd passes `https://your.site/mcp` on to it. Use it when your MCP
client cannot start a program over ssh, or when several people or machines share the server.

```
MCP client ── https, with the token ──▶ httpd ── http on 127.0.0.1:8642 ──▶ apache-mcp serve
```

The tools are the same. What differs is who may call them, so port mode has guards of its own:

- **Loopback only.** The port is bound to 127.0.0.1 and no setting changes that. From outside
  the host it is reached only through httpd, over httpd's TLS.
- **A token on every request.** Without `Authorization: Bearer <token>` the answer is 401, whatever
  was asked. The program does not start without a token file, with one that other accounts can
  read, or with a token shorter than 32 characters.
- **Its own names only.** A request addressed to a host name the server does not go by is refused,
  so a web page cannot reach the port through a name of its own that points at 127.0.0.1.
- **No web pages.** A request that carries an `Origin` header is refused unless you allowed that
  origin.
- **A record of every call.** One line per tool call and per refused request: the time, the tool,
  the names of its arguments (never their values), who called, how long it took.

### Setting it up

1. Install the package (above), or by hand make a token only the account can read:

   ```bash
   java -jar apache-mcp.jar token > token && chmod 600 token
   ```

2. Start it. With the package:

   ```bash
   sudo systemctl enable --now apache-mcp
   ```

   By hand, as the account that reads httpd's files:

   ```bash
   APACHE_MCP_TOKEN_FILE=$PWD/token java -jar apache-mcp.jar serve
   ```

3. Let httpd pass it on. Inside the virtual host that serves your site over TLS:

   ```apache
   <Location "/mcp">
       ProxyPass "http://127.0.0.1:8642/mcp"
       # Better still, only from where you work:
       # Require ip 203.0.113.0/24
   </Location>
   ```

   Never put it in a virtual host without TLS: the token would cross the network in the clear.
   Do not put `/mcp` behind Basic auth: both use the `Authorization` header, and the token would
   never arrive. On a host with SELinux, httpd needs `httpd_can_network_connect` to reach a port
   (`sudo setsebool -P httpd_can_network_connect 1`), as for any other backend.

4. Try it. The token is in `/etc/apache-mcp/token` (`sudo cat` it):

   ```bash
   curl -s https://www.example.org/mcp -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
   ```

5. Tell your MCP client the address and the header. In Claude Code:

   ```bash
   claude mcp add --transport http apache https://www.example.org/mcp --header "Authorization: Bearer $TOKEN"
   ```

The record of calls goes to standard error, which the service keeps:

```bash
sudo journalctl -u apache-mcp
```

```
2026-12-23T10:15:30Z apache-mcp call apache_error_log (host,since) from 203.0.113.9 12ms ok
2026-12-23T10:15:41Z apache-mcp refused 401 token from 198.51.100.7
```

To change the token, write a new one to the file and restart the service; every client then needs
the new one.

### The reload tool in port mode

The service may not gain rights it was not started with (`NoNewPrivileges`), so `sudo` does not
work inside it, and the account cannot reload httpd. To switch the reload tool on you lift that
for this service and allow the one command:

```bash
sudo systemctl edit apache-mcp        # add:  [Service]  and  NoNewPrivileges=false
echo 'apachemcp ALL=(root) NOPASSWD: /usr/bin/systemctl reload httpd' | sudo tee /etc/sudoers.d/apache-mcp
```

and in `/etc/apache-mcp/apache-mcp.conf`:

```
APACHE_ALLOW_RELOAD=true
APACHE_RELOAD_COMMAND="sudo systemctl reload httpd"
```

Think twice: in port mode everyone who holds the token can then reload the web server.

## Using it

You don't call the tools yourself: you ask, and the assistant picks them. What follows shows
what to ask and what happens.

### Is anything wrong?

Ask just that. The assistant calls `apache_diagnose`, and the answer starts with what needs
attention: a configuration that fails its check, a certificate that expires within three weeks,
a backend that doesn't answer, the site not answering, errors in the last hour. Under it is one
line per check, so you also see what was fine and what could not be checked.

### Looking around

| You ask | The assistant calls | You get |
|---|---|---|
| "Which sites does this server host?" | `apache_vhosts` | Each virtual host with its names, address, file and line, and what it serves |
| "Is mod_qos loaded?" | `apache_modules` with `filter: qos` | The matching modules, or that none is loaded |
| "What happens to a request for www.example.org/music/song.mp3?" | `apache_directives` with `host` and `path` | The proxy, access, header and rewrite lines that apply, each with file and line |
| "Who may reach /spock/?" | `apache_directives` with `kind: auth` | Only the access rules for that path |
| "How busy is the server?" | `apache_status` | Requests per second, busy and idle workers, what the workers are doing |
| "When do the certificates run out?" | `apache_certificates` | Each site's certificate with the days left, the nearest first |

### Checking a change before it goes in

This is what the server was built for. Paste the lines you mean to add, or point the assistant
at the file that holds them, and ask whether they will load:

> Check this against the live configuration, as it would sit inside the site's virtual host:
>
> ```apache
> <Location "/demo/music/">
>     ProxyPass "http://192.0.2.10:8085/"
>     RequestHeader set X-Demo "1"
> </Location>
> ```

The assistant calls `apache_configtest` with `proposed`, `context: vhost` and the site as `host`,
and reports `PASSED`, or `FAILED` with httpd's own message and the line of your text it is
about. Under the verdict it lists the paths of your text that the site already has, for example
"line 1, /demo/music/: the same path as `<Location "/demo/music/">` at site.conf:41", so you see
before installing that a path would be set twice or sits under another rule. Then:

1. Install the lines yourself. The server never writes a configuration file.
2. Ask for a check of the configuration on disk (`apache_configtest` without `proposed`).
3. Reload httpd yourself. If you switched `apache_reload` on, ask for a dry run first: it checks
   the configuration and the site and says what would run. The real reload then fetches the site
   before and after, and warns if it answered before and not after.

### Finding out what went wrong

| You ask | The assistant calls | You get |
|---|---|---|
| "Any errors in the last hour?" | `apache_error_log` with `level: error`, `since: 1h` | The lines at that level or graver from the last hour |
| "What kinds of error did we have this week?" | `apache_error_log` with `summary: true`, `since: 7d` | Each kind of message with its count and newest line, rotated logs included |
| "Why is /music/ answering 502?" | `apache_backends`, then `apache_access_log` with `status: 5xx`, `path: /music/` and `apache_error_log` with `contains: proxy` | Whether the backend behind it accepts connections, the failing requests and the proxy's own complaints |
| "What is being asked for most on www.example.org?" | `apache_access_log` with `host` and `summary: true` | Counts by status, the ten busiest paths and visitors |
| "Which logs can you read?" | `apache_logs` | Every log the configuration names, with its site, and which ones the account cannot read |

Log answers hold at most 500 lines, with visitors' addresses masked, as described under "What it
will not do". Without `since` only the current log is read; with it, rotated copies
(`access_log-20261220`, `error.log.1`, `error.log.2.gz`) are read too, as far back as the time
asked for and 30 days at most.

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
- A time span is worked out from each line's own time; a log in a format without one cannot be
  cut by `since`.
- `apache_backends` shows that a port accepts connections, not that the right thing answers
  there. Backends reached through a Unix socket are left out.
- `apache_certificates` reads the first certificate in each `SSLCertificateFile`. Certificates
  set another way (mod_md, `SSLCertificateFile` with an engine or a variable) are not seen.
- `httpd -k graceful`, the default reload command, starts httpd when it is not running. Set
  `APACHE_RELOAD_COMMAND` (for example `sudo systemctl reload httpd`) where that matters.

- Port mode answers every request in one JSON body and keeps no session: it opens no stream
  (a `GET` is answered 405), which the tools here never need. One token is shared by every
  caller; there is no sign-in per person (no OAuth), so a client must be able to send a header.
- Port mode was tried with curl, with the MCP Java SDK's client and behind httpd 2.4 as the
  proxy. The service file and the package's scripts were built but not yet run on a Linux host.

## Build

```bash
./gradlew check       # tests and the coverage gate (95% of lines and of branches)
./gradlew shadowJar   # build/libs/apache-mcp-<version>.jar, everything inside
./gradlew packages    # the jar, and an RPM and a DEB in build/distributions
```

The packages are made in pure Java (the Nebula ospackage plugin), so they build on any machine;
`packaging/` holds the launcher, the settings file and the scripts they run on install and
removal. A release is built with `-PreleaseVersion=0.2.1`.

Built with Java 27 to Java 17 bytecode; the MCP Java SDK is the only library.

CI: every push to `master` runs `ci/check.sh` on a clean checkout (Forgejo Actions,
`.forgejo/workflows/check.yml`): the checks above, then the jar must start and answer an MCP
`initialize` on stdio and in port mode, and both packages must be built.

## Licence

Apache License, Version 2.0: see [LICENSE](LICENSE) and [NOTICE](NOTICE). The libraries inside the
single jar (the MCP Java SDK and what it needs) keep their own licences. This project is not part of
the Apache Software Foundation; it only works with its web server.
