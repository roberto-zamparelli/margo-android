"""Load desktop Margo's annotation engine (layout, comments, leaders) without its GUI.

The desktop app (../margo-desktop/margo.py) is the reference for the annotation format.
This module executes only its non-GUI top-level definitions, so tests can compare the
Android port against the real thing.  Usage:  import desktop_engine as M; M.write_comment(...)
"""
import ast
import os
import sys

SRC = os.environ.get("MARGO_DESKTOP",
                     os.path.join(os.path.dirname(__file__), "..", "..", "margo-desktop", "margo.py"))

KEEP = {  # top-level names we need
    "text_w", "encodable", "_dilate", "_runs", "Layout", "occupancy", "FreeSpace", "_pdf_string",
    "text_box", "write_comment", "_leader_appearance", "margo_data", "remove_annot", "InkMap",
    "_simplify", "route_leader", "lighter", "MARKUP_TYPES", "write_highlight", "write_ink",
    "write_line", "find_annot", "snapshot", "_Lay", "recreate", "_seg_dist", "annot_at",
    "comment_box", "PageText", "HIGHLIGHT_COLORS",
}


def _load():
    tree = ast.parse(open(SRC, encoding="utf-8").read(), SRC)
    body = []
    for node in tree.body:
        if isinstance(node, (ast.Import, ast.ImportFrom)):
            names = [a.name for a in node.names]
            mod = getattr(node, "module", None) or ""
            if "PySide6" in mod or any("PySide6" in n for n in names):
                continue
            body.append(node)
        elif isinstance(node, ast.Assign):
            tgt = [t.id for t in node.targets if isinstance(t, ast.Name)]
            if tgt and (tgt[0].isupper() or tgt[0] in KEEP):
                body.append(node)
        elif isinstance(node, (ast.FunctionDef, ast.ClassDef)) and node.name in KEEP:
            body.append(node)
        elif isinstance(node, ast.Try):   # the "no MuPDF chatter" block
            body.append(node)
    mod = ast.Module(body=body, type_ignores=[])
    g = {"__name__": "desktop_engine"}
    try:
        exec(compile(mod, SRC, "exec"), g)
    except NameError as e:   # a constant computed from something we skipped
        raise SystemExit("desktop_engine: %s" % e)
    return g


globals().update({k: v for k, v in _load().items() if not k.startswith("__")})
