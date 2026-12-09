#!/usr/bin/env bash
set -euo pipefail

MAVEN_VERSION="${MAVEN_VERSION:-3.9.11}"
TEMP_ROOT="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
MAVEN_HOME="$TEMP_ROOT/apache-maven-$MAVEN_VERSION"
ARCHIVE_NAME="apache-maven-$MAVEN_VERSION-bin.tar.gz"
ARCHIVE="$TEMP_ROOT/$ARCHIVE_NAME"
CHECKSUM="$ARCHIVE.sha512"
BASE_URL="https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$MAVEN_VERSION"

for command_name in curl tar sha512sum; do
  if ! command -v "$command_name" >/dev/null 2>&1; then
    echo "Required base command is missing: $command_name" >&2
    exit 127
  fi
done

mkdir -p "$TEMP_ROOT"

if [[ ! -x "$MAVEN_HOME/bin/mvn" ]]; then
  rm -rf "$MAVEN_HOME"
  echo "Downloading Apache Maven $MAVEN_VERSION"
  curl --fail --silent --show-error --location \
    --retry 5 --retry-all-errors --retry-delay 2 \
    --connect-timeout 20 --max-time 600 \
    "$BASE_URL/$ARCHIVE_NAME" -o "$ARCHIVE"

  curl --fail --silent --show-error --location \
    --retry 5 --retry-all-errors --retry-delay 2 \
    --connect-timeout 20 --max-time 120 \
    "$BASE_URL/$ARCHIVE_NAME.sha512" -o "$CHECKSUM"

  expected_checksum="$(awk '{print $1}' "$CHECKSUM")"
  if [[ ! "$expected_checksum" =~ ^[[:xdigit:]]{128}$ ]]; then
    echo "Maven SHA-512 checksum file has an unexpected format" >&2
    exit 1
  fi

  printf '%s  %s\n' "$expected_checksum" "$ARCHIVE" | sha512sum --check
  tar -xzf "$ARCHIVE" -C "$TEMP_ROOT"
  rm -f "$ARCHIVE" "$CHECKSUM"
fi

if [[ -n "${GITHUB_PATH:-}" ]]; then
  echo "$MAVEN_HOME/bin" >> "$GITHUB_PATH"
else
  export PATH="$MAVEN_HOME/bin:$PATH"
fi

if [[ -n "${GITHUB_ENV:-}" ]]; then
  echo "MAVEN_HOME=$MAVEN_HOME" >> "$GITHUB_ENV"
fi

echo "Maven installed at: $MAVEN_HOME"
"$MAVEN_HOME/bin/mvn" --version
