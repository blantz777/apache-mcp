#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# After install or upgrade: an account of its own for apache-mcp, and read access for it to
# httpd's logs, and a token for port mode. Safe to run again. No service is started, no port opened,
# and the certificates' folders are left alone ("apache-mcp doctor" says if they are needed).
set -e
user=apachemcp

if ! getent passwd "$user" >/dev/null 2>&1; then
  useradd --system --create-home --home-dir /var/lib/apache-mcp --shell /bin/sh \
    --comment "apache-mcp" "$user"
fi

if command -v setfacl >/dev/null 2>&1; then
  for dir in /var/log/httpd /var/log/apache2; do
    [ -d "$dir" ] || continue
    setfacl -m "u:$user:rx" "$dir"
    # For the files logrotate makes later.
    setfacl -d -m "u:$user:r" "$dir"
    find "$dir" -maxdepth 1 -type f -exec setfacl -m "u:$user:r" {} +
  done
fi

# A token for port mode, made once and kept across upgrades; only the account can read it. Port
# mode itself stays off until its service is enabled.
token=/etc/apache-mcp/token
if [ ! -s "$token" ]; then
  (umask 077 && od -An -N32 -tx1 /dev/urandom | tr -d ' \n' >"$token" && echo >>"$token")
  chown "$user" "$token"
  chmod 400 "$token"
fi

if command -v systemctl >/dev/null 2>&1; then
  systemctl daemon-reload >/dev/null 2>&1 || true
fi

echo "apache-mcp: installed. Check the setup with:  sudo -u $user apache-mcp doctor"
