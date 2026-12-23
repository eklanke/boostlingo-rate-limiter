#!/usr/bin/env sh
set -eu
PROJECT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
CONFIG=${1:-"$PROJECT_DIR/config/rate-limiter.properties"}
case "$CONFIG" in /*) ;; *) CONFIG="$PWD/$CONFIG" ;; esac
exec "$PROJECT_DIR/gradlew" -p "$PROJECT_DIR" run --args="\"$CONFIG\""
