"""Exercise the real MCP transport, plugin discovery, IDE indexes and compiler."""
import json
import os
import subprocess
import tempfile
import sys
import time
import urllib.request
from pathlib import Path

port, directory, tools = sys.argv[1:]
base = f"http://127.0.0.1:{port}"
deadline = time.monotonic() + 75
while True:
    try:
        stream = urllib.request.urlopen(base + "/sse", timeout=135)
        break
    except urllib.error.URLError:
        if time.monotonic() >= deadline:
            raise
        time.sleep(0.3)


def read():
    for line in stream:
        if line.startswith(b"data:"):
            return line[5:].decode().strip()
    raise RuntimeError("MCP stream closed")


endpoint = read()
assert endpoint.startswith("/") and not endpoint.startswith("//")
request_id = 0


def send(method, params):
    global request_id
    request_id += 1
    message = dict(jsonrpc="2.0", method=method, params=params)
    if not method.startswith("notifications/"):
        message["id"] = request_id
    req = urllib.request.Request(base + endpoint, json.dumps(message).encode(),
                                 {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=40) as response:
        response.read()
    if "id" in message:
        while True:
            reply = json.loads(read())
            if reply.get("id") == request_id:
                assert "result" in reply, reply
                return reply["result"]


events = []


def call(name, error=False, **args):
    start = time.monotonic_ns()
    result = send("tools/call", dict(name=name, arguments=dict(projectPath=directory, **args)))
    assert result.get("isError", False) == error, (name, result)
    if name.startswith("blood_"):
        seconds, nanos = divmod(time.monotonic_ns() - start, 1_000_000_000)
        item = dict(type="McpToolCall", id=str(request_id), server="rubymine", tool=name,
                    arguments=dict(projectPath=directory, **args), status="failed" if error else "completed",
                    result=result, duration=dict(secs=seconds, nanos=nanos))
        events.append(dict(timestamp="2026-12-30T12:00:00Z", type="event_msg",
                           payload=dict(type="item_completed", item=item)))
    return result["content"][0]["text"]


send("initialize", dict(protocolVersion="2025-06-18", capabilities={},
                        clientInfo=dict(name="jb-blood-test", version="1")))
send("notifications/initialized", {})
available = {tool["name"] for tool in send("tools/list", {})["tools"]}
assert set(tools.split(",")) <= available, available

# Content roots can finish indexing just after the server starts listening.
deadline = time.monotonic() + 30
while True:
    items = json.loads(call("search_symbol", q="effects.ready"))["items"]
    if items or time.monotonic() >= deadline:
        break
    time.sleep(0.5)
assert len(items) == 1 and items[0]["filePath"] == "main.blood" and items[0]["startLine"] == 3, items
signature = "fn effects.ready() -> bool"
for line, column in [(3, items[0]["startColumn"]), (20, 22)]:
    info = call("get_symbol_info", filePath="main.blood", line=line, column=column)
    assert signature in info, info
incoming = call("analyze_calls", symbolFqn="effects.ready", analysisKind="INCOMING_CALLS")
assert "effects.main()" in incoming and "a draft stays private" in incoming, incoming
assert "effects.from_helper()" in incoming and "example" not in incoming, incoming
assert not json.loads(call("search_symbol", q="phantom"))["items"]
assert "effects.ready()" in call("analyze_calls", symbolFqn="effects.main", analysisKind="OUTGOING_CALLS")
print("PASS native symbol search, compiler hover and call hierarchy")

file = "main.blood"
source = (Path(directory) / file).read_text()
assert signature in json.loads(call("blood_show", file=file, symbol="effects.ready"))["sig"]
assert json.loads(call("blood_callers", file=file, symbol="effects.ready"))["count"] == 3
assert "effects.should_run" in call("blood_map", file=file)
assert call("blood_type", file=file, offset=source.index("status")) == "str"
refs = call("blood_references", file=file, offset=source.index("ready")).splitlines()
assert any(ref.startswith("helper.blood:") for ref in refs), refs
assert len(refs) == 6 and f"main.blood:{source.rindex('ready')}" in refs, refs
report = json.loads(call("blood_diagnostics", file=file))
assert report["check"]["ok"] and "unused_local" in str(report["lint"])
assert "passed" in call("blood_test", file=file, filter="a draft")
assert "built" in call("blood_build", file=file, entry="effects.main")
assert "Private" in call("blood_run", file=file, args=["--no-color", "two words"])
call("blood_build", file=file, entry="--help", error=True)
call("blood_run", file="../outside.blood", error=True)
call("blood_map", file="../outside.blood", error=True)
call("blood_show", file=file, symbol="--help", error=True)
assert source == (Path(directory) / file).read_text()
print("PASS nine Blood MCP tools and invalid input handling")

# Optional local JB-savings contract. Replay the actual responses in isolation, never into the user's database.
if tracker := os.environ.get("JB_SAVINGS_SCRIPT"):
    with tempfile.TemporaryDirectory() as root:
        Path(root, "rollout-blood.jsonl").write_text("\n".join(map(json.dumps, events)))
        subprocess.run(["ruby", "-r", tracker, "-e", """
            db = JbSavings.open_db(":memory:")
            config = JbSavings.estimate_config("original")
            config["roots"]["codex"] = ARGV[0]
            JbSavings.sync_logs(db, config, agents: ["codex"], full: true, quiet: true)
            report = JbSavings.analyze_db(db, config, ["codex"], nil, nil, nil)
            rows = report.fetch("blood")
            abort "Missing JB Blood tracking" unless rows.map { |r| r["command"] }.sort == ARGV.drop(1).sort
            abort "Wrong savings counts" unless rows.all? { |r| r["compared_calls"] == 1 && r["time_compared"] == 1 }
            abort "Wrong failure counts" unless rows.sum { |r| r["failed"].to_i } == 4
            puts "PASS JB-savings per-command accounting and failed-call exclusions"
        """, root, *sorted(name for name in available if name.startswith("blood_"))], check=True)
