"""Exercise Blood over stdio with a real source file."""
import json
import os
from pathlib import Path
import subprocess
import sys

source = Path(sys.argv[1]).resolve()
local = Path.home() / ".local/bin/blood"
binary = os.getenv("BLOOD_EXECUTABLE", str(local) if local.exists() else "blood")
server = subprocess.Popen([binary, "lsp"], cwd=source.parent, stdin=subprocess.PIPE, stdout=subprocess.PIPE)


diagnostics = {}


def send(method, params, request=None):
    message = dict(jsonrpc="2.0", method=method, params=params)
    if request is not None:
        message["id"] = request
    body = json.dumps(message).encode()
    server.stdin.write(b"Content-Length: %d\r\n\r\n" % len(body) + body)
    server.stdin.flush()
    if request is None:
        return
    while True:
        length = None
        while (header := server.stdout.readline()) != b"\r\n":
            if not header:
                raise RuntimeError("Language server disconnected")
            if header.lower().startswith(b"content-length:"):
                length = int(header.split(b":")[1])
        response = json.loads(server.stdout.read(length))
        if response.get("method") == "textDocument/publishDiagnostics":
            data = response["params"]
            diagnostics[data["uri"]] = data["diagnostics"]
        if response.get("id") == request:
            return response["result"]


try:
    send("initialize", dict(rootUri=source.parent.as_uri(), capabilities={}), 1)
    send("initialized", {})
    doc = dict(uri=source.as_uri())
    text = source.read_text()
    send("textDocument/didOpen", dict(textDocument=dict(**doc, languageId="blood", version=1, text=text)))
    symbols = send("textDocument/documentSymbol", dict(textDocument=doc), 2)
    assert any("ready" in item["name"] for item in symbols), symbols
    pos = dict(line=19, character=text.splitlines()[19].index("ready") + 1)
    target = send("textDocument/definition", dict(textDocument=doc, position=pos), 3)
    assert target["uri"] == doc["uri"] and target["range"]["start"]["line"] == 2, target
    hover = send("textDocument/hover", dict(textDocument=doc, position=pos), 4)
    assert "ready" in str(hover), hover
    print("PASS symbols, definition and hover")
    for version, (change, expected) in enumerate([
        (text + "fn broken( {", "syntax_error"),
        ('namespace effects\nfn ready() -> bool { "oops" }', "type_mismatch"),
        (text, None),
    ], 2):
        send("textDocument/didChange", dict(textDocument=dict(**doc, version=version),
                                           contentChanges=[dict(text=change)]))
        send("textDocument/documentSymbol", dict(textDocument=doc), version + 3)
        codes = [issue["code"] for issue in diagnostics[doc["uri"]]]
        assert (expected in codes if expected else not codes), codes
    print("PASS compiler diagnostics on unsaved changes and recovery")
    send("shutdown", None, 8)
    send("exit", None)
finally:
    server.stdin.close()
    try:
        server.wait(timeout=2)
    except subprocess.TimeoutExpired:
        server.kill()
        server.wait()
