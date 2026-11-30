#!/bin/sh
# One command against the owner's installed game; see run_local.py for the stages, the exit codes and what it needs.
exec python3 "$(dirname "$0")/run_local.py" "$@"
