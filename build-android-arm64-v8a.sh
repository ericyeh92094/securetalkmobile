#!/usr/bin/env bash
# SecureTalk Mobile Android native build entry point.
set -euo pipefail
exec bash "$(cd "$(dirname "$0")" && pwd)/scripts/build-native-android.sh" "$@"
