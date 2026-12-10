#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check that the Margo comments in an annotated PDF are what desktop Margo would make.

    tools/.venv/bin/python tools/roundtrip_check.py ORIGINAL.pdf ANNOTATED.pdf

ORIGINAL is the PDF before the comments were added (it may have other annotations);
ANNOTATED is a copy saved by Margo for Android (or by desktop Margo).

For every page, the comments of ANNOTATED are written again, in the same order, into
ORIGINAL with the desktop code (../margo-desktop/margo.py, loaded by desktop_engine.py):
same rectangle, text, colour and anchor. The font size, the text lines and the leader
must come out the same; /MargoData must be exactly what Python's json.dumps writes;
every leader must point back to its comment. Exit status 1 if anything differs.
"""
import json
import sys

import pymupdf as fitz

import desktop_engine as E


def comments(doc, page):
    out = []
    for a in page.annots():
        k = doc.xref_get_key(a.xref, "MargoData")
        if k[0] != "string":
            continue
        out.append((a, k[1], json.loads(k[1])))
    return out


def close(a, b, eps=0.011):
    if isinstance(a, (list, tuple)):
        return len(a) == len(b) and all(close(x, y, eps) for x, y in zip(a, b))
    if isinstance(a, str):
        return a == b
    return abs(a - b) <= eps


def main(orig_path, annotated_path):
    ref = fitz.open(orig_path)
    doc = fitz.open(annotated_path)
    errors = 0
    checked = 0
    for pno in range(doc.page_count):
        found = comments(doc, doc[pno])
        if not found:
            continue
        page = ref[pno]
        ids = {d.get("id") for _, _, d in found if d.get("kind") != "leader"}
        for annot, raw, d in found:
            if d.get("kind") == "leader":
                if d.get("id") not in ids:
                    print(f"page {pno + 1}: leader {annot.xref} points to no comment ({d.get('id')})")
                    errors += 1
                continue
            checked += 1
            where = f"page {pno + 1}, comment {d['id']!r}"
            if raw != json.dumps(d):
                print(f"{where}: /MargoData is not written as json.dumps writes it")
                errors += 1
            rect = fitz.Rect(d["rect"])
            lay = E.FreeSpace(page, rect).fit(d["text"])
            if lay is None:
                print(f"{where}: desktop finds no room for the text")
                errors += 1
                continue
            if abs(lay.fs - d["fs"]) > 1e-9:
                print(f"{where}: font size {d['fs']} (desktop: {lay.fs})")
                errors += 1
            want = [[x, b, t] for x, b, t in lay.lines]
            if not close(want, d["lines"]):
                print(f"{where}: lines differ\n  android: {d['lines']}\n  desktop: {want}")
                errors += 1
            anchor = d.get("anchor")
            if anchor and "leader" in d:
                led = E.route_leader(E.InkMap(page), anchor[0], anchor[1], E.text_box(lay, rect))
                if not close([list(p) for p in led], d["leader"]):
                    print(f"{where}: leader differs\n  android: {d['leader']}\n  desktop: {led}")
                    errors += 1
            # continue on the desktop side, so that later comments see this one
            E.write_comment(page, rect, d["text"], lay, tuple(d["color"]), anchor=anchor,
                            leader=[tuple(p) for p in d["leader"]] if "leader" in d else None)
    print(f"{checked} comment(s) checked, {errors} problem(s).")
    return 1 if errors else 0


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    sys.exit(main(sys.argv[1], sys.argv[2]))
