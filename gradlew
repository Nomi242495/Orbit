#!/usr/bin/env sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
CACHE="${GRADLE_USER_HOME:-$HOME/.gradle}/orbit-bootstrap"
EXE="$CACHE/gradle-8.9/bin/gradle"
if [ ! -x "$EXE" ]; then
  mkdir -p "$CACHE"
  URL=https://services.gradle.org/distributions/gradle-8.9-bin.zip
  TMP=$(mktemp -d)
  trap 'rm -rf "$TMP"' EXIT
  curl -fL "$URL" -o "$TMP/gradle.zip"
  curl -fL "$URL.sha256" -o "$TMP/gradle.sha256"
  EXPECTED=$(tr -d '\r\n' < "$TMP/gradle.sha256")
  if command -v sha256sum >/dev/null 2>&1; then ACTUAL=$(sha256sum "$TMP/gradle.zip" | cut -d ' ' -f1); else ACTUAL=$(shasum -a 256 "$TMP/gradle.zip" | cut -d ' ' -f1); fi
  [ "$EXPECTED" = "$ACTUAL" ] || { echo 'Gradle checksum mismatch' >&2; exit 1; }
  unzip -oq "$TMP/gradle.zip" -d "$CACHE"
fi
exec "$EXE" -p "$ROOT" "$@"
