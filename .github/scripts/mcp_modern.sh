#!/usr/bin/env bash
# Source me. The main MCP server serves MCP 2026-07-28 and 2025-11-25 and refuses a request with no
# MCP-Protocol-Version header (only the legacy initialize handshake may omit it). A 2026-07-28
# request also carries params._meta with protocolVersion and clientCapabilities. These helpers
# send exactly that; the watchdog app ignores both, so they are safe against either endpoint.

# modern_rpc <rpc json> -> the same message with the required params._meta (keys already set win).
modern_rpc() {
  jq -c '.params = ((.params // {}) | ._meta = ({
      "io.modelcontextprotocol/protocolVersion": "2026-07-28",
      "io.modelcontextprotocol/clientCapabilities": {},
      "io.modelcontextprotocol/clientInfo": {"name": "hubitat-ci", "version": "1.0"}} + (._meta // {})))' <<<"$1"
}

# modern_post <url> <rpc json> [curl option...] -> POSTs the message with the mirrored 2026-07-28
# headers (MCP-Protocol-Version, Mcp-Method, and Mcp-Name on tools/call and resources/read).
modern_post() {
  local url="$1" rpc method name
  rpc=$(modern_rpc "$2") || return 1
  shift 2
  method=$(jq -r '.method' <<<"$rpc")
  name=$(jq -r 'if .method == "tools/call" then .params.name elif .method == "resources/read" then .params.uri else empty end' <<<"$rpc")
  local headers=(-H "Content-Type: application/json" -H "MCP-Protocol-Version: 2026-07-28" -H "Mcp-Method: ${method}")
  [ -n "$name" ] && headers+=(-H "Mcp-Name: ${name}")
  curl "$@" -X POST "$url" "${headers[@]}" --data-binary "$rpc"
}
