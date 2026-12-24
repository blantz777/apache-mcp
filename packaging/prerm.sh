#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# Before removal (not before an upgrade): stop port mode's service and take it out of the boot.
case "${1:-}" in
  0 | remove | purge) ;;
  *) exit 0 ;;
esac

if command -v systemctl >/dev/null 2>&1; then
  systemctl disable --now apache-mcp.service >/dev/null 2>&1 || true
fi
