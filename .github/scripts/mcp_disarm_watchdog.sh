#!/usr/bin/env bash
# End a run on the test hub: `watchdog_v3.py teardown` releases the run's hold, purges its BAT_E2E_
# fixtures and then any unlabelled Basic Rule; the PR's package stays installed for the next run to
# install over. `--cancelled` first stops any test process the cancel left running, purges only the
# BAT_E2E_ fixtures, is best effort and never fails. Flow: docs/watchdog-v3-1.md, how an e2e run uses the watchdog.
# The file keeps its historical name because hub-e2e.yml on main calls every open PR's scripts by name.
#
# Env: MCP_URL, WATCHDOG_URL (secret WATCHDOG31_MCP_URL), RUNNER_TEMP
set -euo pipefail
: "${MCP_URL:?MCP_URL env var required (the MCP server under test)}"
: "${WATCHDOG_URL:?WATCHDOG_URL env var required (the watchdog endpoint, from secret WATCHDOG31_MCP_URL)}"
exec python3 "$(dirname "$0")/watchdog_v3.py" teardown "$@"
