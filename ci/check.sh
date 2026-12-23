#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# What CI runs for a commit, from a checkout of that commit: every test with the coverage gate,
# then the single jar, which must start and name itself, and the RPM and DEB, which must be there. Works from a bare environment (a
# service's, say): it finds a JDK itself. No httpd is needed: the tests bring their own stand-ins.
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ -z ${JAVA_HOME:-} && -d $HOME/.sdkman/candidates/java/current ]]; then
  export JAVA_HOME=$HOME/.sdkman/candidates/java/current
fi
[[ -n ${JAVA_HOME:-} ]] && PATH=$JAVA_HOME/bin:$PATH
export PATH=$PATH:/opt/homebrew/bin:/usr/local/bin
# No Gradle daemon: one started here must not outlive the job or serve anyone's own builds.
export GRADLE_OPTS="-Dorg.gradle.daemon=false ${GRADLE_OPTS:-}"

command -v java >/dev/null || { echo "check: no java found (set JAVA_HOME)" >&2; exit 1; }
echo "check: $(git rev-parse --short HEAD 2>/dev/null || echo 'no git') with java $(java -version 2>&1 | head -1 | cut -d'"' -f2)"

./gradlew --console=plain clean check packages

jar=
for candidate in build/libs/apache-mcp-*.jar; do
  [[ $candidate == *-thin.jar ]] || jar=$candidate
done
[[ -n $jar ]] || { echo "check: no jar was built" >&2; exit 1; }
# The jar must answer an MCP initialize on its own, with nothing else on the classpath.
answer=$(printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"check","version":"0"}}}' \
  | java -jar "$jar" 2>/dev/null | head -1)
case $answer in
  *'"name":"apache-mcp"'*) echo "check: $jar starts and answers" ;;
  *) echo "check: $jar did not answer an initialize: ${answer:0:200}" >&2; exit 1 ;;
esac
for package in build/distributions/apache-mcp-*.noarch.rpm build/distributions/apache-mcp_*_all.deb; do
  [[ -s $package ]] || { echo "check: no package $package" >&2; exit 1; }
  echo "check: built $package"
done
