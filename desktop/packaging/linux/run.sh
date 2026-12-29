#!/usr/bin/env bash
# Compatibility alias for the original "run.sh" requirement. Prefer burrowin.sh.
exec "$(dirname "$0")/burrowin.sh" "$@"
