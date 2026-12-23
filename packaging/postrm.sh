#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# After removal (not after an upgrade): take the account's access to the logs away again. The
# account itself and its home stay, as is usual for packages; "userdel -r apachemcp" removes them.
set -e
user=apachemcp

case "${1:-}" in
  0 | remove | purge) ;;
  *) exit 0 ;;
esac

if command -v setfacl >/dev/null 2>&1 && getent passwd "$user" >/dev/null 2>&1; then
  for dir in /var/log/httpd /var/log/apache2; do
    [ -d "$dir" ] || continue
    setfacl -x "u:$user" "$dir" 2>/dev/null || true
    setfacl -d -x "u:$user" "$dir" 2>/dev/null || true
    find "$dir" -maxdepth 1 -type f -exec setfacl -x "u:$user" {} + 2>/dev/null || true
  done
fi
