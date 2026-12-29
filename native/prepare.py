"""Instrument a private checkout of the pinned Blood compiler for JB Blood."""
from pathlib import Path
import subprocess
import sys

root = Path(sys.argv[1]) / "compiler"

def extend(path, anchor, addition):
    file = root / path
    original = subprocess.check_output(["git", "show", "HEAD:compiler/" + path],
                                       cwd=root, text=True)
    if original.count(anchor) != 1:
        raise ValueError(f"Expected one hook in {path}")
    file.write_text(original.replace(anchor, anchor + addition))

extend("cfg/cfg.blood", "pub struct Cfg {", """
    pub jb_expressions: Vec<(u32, blood.TyId)> = []""")
extend("check/check.blood", "pub struct State {", """
    pub jb_values: Vec<(u32, u32)> = []""")
extend("check/check/expr.blood", "        s.elab.lit_blames = []\n    }\n", """    s.jb_values.push((r.expr.id.to_u32(), out))
""")
extend("check/stage/body.blood", "    let plan = state_settle(env, mut s)?\n    defer_late_check(s.b)?", """
    for (eid, value) in s.jb_values {
        if value.to_u64() < s.vals.len() {
            s.b.g.jb_expressions.push((eid, s.vals[value.to_u64()].ty))
        }
    }""")
extend("check/emit/types.blood", "    g.header.ret = emit_ty_at(map, g.header.ret)", """
    for pair in mut g.jb_expressions { pair.1 = emit_ty_at(map, pair.1) }""")
extend("drive/lsp/handlers.blood", "    lsp_enrich_implicit_variants(mut be, mut cs, read, uri_by_rel, by_uri)", """
    jb_insight(be, mut cs, read)""")
(root / "drive/lsp/jb_insight.blood").write_bytes(Path(__file__).with_name("insight.blood").read_bytes())
