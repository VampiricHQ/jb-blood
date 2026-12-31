#!/usr/bin/env bash
# Run the packaged plugin in an isolated RubyMine MCP server.
set -euo pipefail
cd "$(dirname "$0")"
IDE=${IDE:-$HOME/.local/share/JetBrains/Toolbox/apps/rubymine}
./build.sh
sandbox=$(mktemp -d "$PWD/build/mcp-XXXXXXXX")
cleanup() {
    if [[ -n ${server:-} ]]; then
        kill "$server" 2>/dev/null || true
        wait "$server" 2>/dev/null || true
    fi
    rm -rf "$sandbox"
}
trap cleanup EXIT
mkdir -p "$sandbox"/{plugins,config,system}
cp -R test/sample "$sandbox/"
cat >> "$sandbox/sample/helper.blood" <<'BLOOD'

pub fn from_helper() -> bool needs { std.sys.Fs } { ready() }
// fn phantom() { ready() }
pub fn example() -> str { "ready()" }
BLOOD
ln -s "$PWD/build/jb-blood" "$sandbox/plugins/jb-blood"
cat > "$sandbox/idea.properties" <<PROPS
idea.config.path=$sandbox/config
idea.system.path=$sandbox/system
idea.plugins.path=$sandbox/plugins
idea.log.path=$sandbox/log
PROPS
export RUBYMINE_PROPERTIES="$sandbox/idea.properties"
port=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
tools=search_symbol,get_symbol_info,analyze_calls,blood_show,blood_map,blood_type,blood_references,blood_callers,blood_diagnostics,blood_test,blood_build,blood_run
JB_BLOOD_MCP_EXECUTION=1 "$IDE/bin/rubymine.sh" mcpServer --invocation-mode=DIRECT --port="$port" --project="$sandbox/sample" \
    --allowed-tools="$tools" >build/mcp-test.log 2>&1 &
server=$!
timeout 250 python3 test/mcp.py "$port" "$sandbox/sample" "$tools" || {
    tail -30 build/mcp-test.log
    exit 1
}
