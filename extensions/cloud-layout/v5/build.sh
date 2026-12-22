#!/usr/bin/env bash
# Backwards-compatible entry point. Build with the rest of the application from source.
set -euo pipefail
cd "$(dirname "$0")/../../.."
exec ./gradlew :community-desktop:test :composeApp:createDistributable "$@"
