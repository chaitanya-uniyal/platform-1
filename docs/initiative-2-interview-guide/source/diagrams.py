"""Diagram sources for the Initiative 2 interview guide, and the small SVG renderer of the Initiative 1 guide (copied, so
the two guides stay independent; standard library only).
No code names anywhere: boxes say "the cache layer", not a class name. Colours: blue = our service, green = data
stores, orange = outside systems, purple = infrastructure, red = failure path.

Two kinds:
  - box diagrams: BOXES = {id: (x, y, w, h, "label\\nsecond line", style)}, EDGES = [(from, to, "label", style)];
    coordinates are in an 680-wide canvas; an edge joins the facing sides of two boxes (or uses "via" points).
  - sequence diagrams: ACTORS = [...], STEPS = [("->", a, b, "label"), ("-->", a, b, "reply"), ("self", a, "label"),
    ("note", a, "text") or ("note", (a, b), "text"), ("alt", "label"), ("else", "label"), ("end",), ("sep", "text")].
Edit the definitions at the bottom; build.py renders every diagram in DIAGRAMS to SVG.
"""
from html import escape

FONT = "Helvetica Neue, Helvetica, Arial, sans-serif"
INK, MUTED, LINE = "#1f2933", "#52606d", "#7b8794"
STYLES = {
    "svc": ("#e8f1fb", "#2b6cb0"), "store": ("#eef7ee", "#2f855a"), "ext": ("#fdf3e6", "#b7791f"),
    "infra": ("#f3f0fa", "#6b46c1"), "plain": ("#ffffff", "#7b8794"), "warn": ("#fdecec", "#c53030"),
    "note": ("#fffbea", "#b7791f"),
    # Initiative 2: the same colours; a part new in Initiative 2 gets a thick outline and a small "new" tag
    "svc2": ("#e8f1fb", "#2b6cb0"), "store2": ("#eef7ee", "#2f855a"), "ext2": ("#fdf3e6", "#b7791f"),
    "ask": ("#ffffff", "#2b6cb0"),
}


def _text(x, y, label, size=11, weight="normal", anchor="middle", color=INK):
    lines = label.split("\n")
    first = y - (len(lines) - 1) * (size + 2) / 2
    out = []
    for i, line in enumerate(lines):
        w = "bold" if (i == 0 and weight == "bold") else "normal"
        out.append(f'<text x="{x:.1f}" y="{first + i * (size + 2):.1f}" font-size="{size}" font-weight="{w}" '
                   f'text-anchor="{anchor}" dominant-baseline="middle" fill="{color}">{escape(line)}</text>')
    return "".join(out)


def _arrowhead(id_, color):
    return (f'<marker id="{id_}" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" '
            f'orient="auto-start-reverse"><path d="M0,0 L10,5 L0,10 z" fill="{color}"/></marker>')


def boxes(spec, name):
    B, E = spec["boxes"], spec["edges"]
    W = spec.get("width", 680)
    H = max(y + h for x, y, w, h, *_ in B.values()) + 14
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="100%" font-family="{FONT}">',
             "<defs>" + _arrowhead(f"a-{name}", LINE) + _arrowhead(f"r-{name}", "#c53030") + "</defs>"]
    for g in spec.get("groups", []):
        x, y, w, h, label = g
        parts.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="8" fill="none" stroke="#cbd2d9" '
                     f'stroke-dasharray="5 4"/>' + _text(x + 8, y + 10, label, 9.5, anchor="start", color=MUTED))

    def side(a, b):
        ax, ay, aw, ah = B[a][:4]
        bx, by, bw, bh = B[b][:4]
        acx, acy, bcx, bcy = ax + aw / 2, ay + ah / 2, bx + bw / 2, by + bh / 2
        dx, dy = bcx - acx, bcy - acy
        if abs(dx) * ah > abs(dy) * aw:   # leave through left/right; straight across if the boxes overlap vertically
            y1 = y2 = acy if by <= acy <= by + bh else (bcy if ay <= bcy <= ay + ah else None)
            if y1 is None:
                y1, y2 = acy, bcy
            return (ax + aw if dx > 0 else ax, y1), (bx if dx > 0 else bx + bw, y2)
        x1 = x2 = acx if bx <= acx <= bx + bw else (bcx if ax <= bcx <= ax + aw else None)
        if x1 is None:
            x1, x2 = acx, bcx
        return (x1, ay + ah if dy > 0 else ay), (x2, by if dy > 0 else by + bh)

    for e in E:
        a, b, label = e[0], e[1], e[2]
        style = e[3] if len(e) > 3 else ""
        via = e[4] if len(e) > 4 else None
        color = "#c53030" if "red" in style else LINE
        dash = ' stroke-dasharray="5 4"' if "dash" in style else ""
        if via:
            (sx, sy), _ = side(a, a if False else b)
            pts = [_anchor(B[a], via[0])] + list(via) + [_anchor(B[b], via[-1])]
        else:
            (sx, sy), (tx, ty) = side(a, b)
            if abs(sx - tx) > 1 and abs(sy - ty) > 1 and "elbow" in style:
                if abs(B[a][1] + B[a][3] - sy) < 1 or abs(B[a][1] - sy) < 1:   # leaves through top/bottom
                    mid = (sy + ty) / 2
                    pts = [(sx, sy), (sx, mid), (tx, mid), (tx, ty)]
                else:
                    mid = (sx + tx) / 2
                    pts = [(sx, sy), (mid, sy), (mid, ty), (tx, ty)]
            else:
                pts = [(sx, sy), (tx, ty)]
        d = "M" + " L".join(f"{x:.1f},{y:.1f}" for x, y in pts)
        mk = f"r-{name}" if "red" in style else f"a-{name}"
        both = f' marker-start="url(#{mk})"' if "both" in style else ""
        parts.append(f'<path d="{d}" fill="none" stroke="{color}" stroke-width="1.4"{dash} marker-end="url(#{mk})"{both}/>')
        if label:
            i = len(pts) // 2
            (x1, y1), (x2, y2) = pts[i - 1], pts[i]
            lx, ly = (x1 + x2) / 2, (y1 + y2) / 2
            off = e[5] if len(e) > 5 else (0, -8)
            parts.append(_label_bg(lx + off[0], ly + off[1], label))
    for k, (x, y, w, h, label, style) in B.items():
        fill, stroke = STYLES[style]
        new = style.endswith("2")
        dash = ' stroke-dasharray="6 3"' if style == "ask" else ""
        shape = (f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{14 if style == "ask" else 6}" fill="{fill}" '
                 f'stroke="{stroke}" stroke-width="{3.2 if new else 1.3}"{dash}/>')
        if style in ("store", "store2"):   # a cylinder top line marks a data store
            shape += f'<path d="M{x},{y + 7} Q{x + w / 2},{y + 15} {x + w},{y + 7}" fill="none" stroke="{stroke}"/>'
        if new:
            shape += (f'<rect x="{x + w - 34}" y="{y - 8}" width="32" height="15" rx="7" fill="{stroke}"/>'
                      + _text(x + w - 18, y - 0.5, "new", 9.5, "bold", color="#ffffff"))
        parts.append(shape + _text(x + w / 2, y + h / 2 + (3 if style in ("store", "store2") else 0), label,
                                   spec.get("font", 12.5), "bold"))
    parts.append("</svg>")
    return "".join(parts)


def _anchor(box, toward):
    """Where a routed edge meets a box: straight across from the nearest waypoint, so it enters square-on."""
    x, y, w, h = box[:4]
    tx, ty = toward
    if x <= tx <= x + w:
        return (tx, y + h if ty > y + h / 2 else y)
    if y <= ty <= y + h:
        return (x + w if tx > x + w / 2 else x, ty)
    cx, cy = x + w / 2, y + h / 2
    if abs(tx - cx) > w / 2:
        return (x + w if tx > cx else x, cy)
    return (cx, y + h if ty > cy else y)


def _label_bg(x, y, label, size=11):
    lines = label.split("\n")
    w = max(len(l) for l in lines) * size * 0.52 + 8
    h = len(lines) * (size + 2) + 4
    return (f'<rect x="{x - w / 2:.1f}" y="{y - h / 2:.1f}" width="{w:.1f}" height="{h:.1f}" rx="3" fill="#ffffff" '
            f'fill-opacity="0.92"/>' + _text(x, y, label, size, color=MUTED))


def sequence(spec, name):
    actors, steps = spec["actors"], spec["steps"]
    W = spec.get("width", 680)
    n = len(actors)
    margin = 60
    gap = (W - 2 * margin) / max(n - 1, 1)
    X = {a: margin + i * gap for i, a in enumerate(actors)}
    row = 30
    y = 50
    body = []
    frames = []
    for st in steps:
        kind = st[0]
        if kind in ("->", "-->"):
            a, b, label = st[1], st[2], st[3]
            x1, x2 = X[a], X[b]
            dash = ' stroke-dasharray="5 4"' if kind == "-->" else ""
            body.append(f'<line x1="{x1}" y1="{y}" x2="{x2 + (-4 if x2 > x1 else 4)}" y2="{y}" stroke="{INK}" '
                        f'stroke-width="1.2"{dash} marker-end="url(#a-{name})"/>')
            body.append(_text((x1 + x2) / 2, y - 8, label, 11, color=INK))
            y += row
        elif kind == "self":
            a, label = st[1], st[2]
            x = X[a]
            body.append(f'<path d="M{x},{y - 6} h22 v12 h-18" fill="none" stroke="{INK}" stroke-width="1.2" '
                        f'marker-end="url(#a-{name})"/>')
            body.append(_text(x + 28, y, label, 11, anchor="start"))
            y += row
        elif kind == "note":
            who, text = st[1], st[2]
            if isinstance(who, tuple):
                x1, x2 = X[who[0]] - 40, X[who[1]] + 40
            else:
                x1, x2 = X[who] - 70, X[who] + 70
            lines = text.count("\n") + 1
            h = lines * 14 + 10
            need = max(len(l) for l in text.split("\n")) * 6.0 + 18   # the note is never narrower than its text
            if x2 - x1 < need:
                mid = (x1 + x2) / 2
                x1, x2 = max(mid - need / 2, 20), min(mid + need / 2, W - 20)
            fill, stroke = STYLES["note"]
            body.append(f'<rect x="{x1}" y="{y - 12}" width="{x2 - x1}" height="{h}" rx="3" fill="{fill}" stroke="{stroke}"/>')
            body.append(_text((x1 + x2) / 2, y - 12 + h / 2, text, 10.5, color=INK))
            y += h + 8
        elif kind in ("alt", "opt", "loop"):
            frames.append([y - 16, st[1], [], kind])
            y += 14
        elif kind == "else":
            frames[-1][2].append((y - 10, st[1]))
            y += 12
        elif kind == "end":
            top, label, elses, k = frames.pop()
            body.insert(0, f'<rect x="18" y="{top}" width="{W - 36}" height="{y - top - 6}" fill="none" stroke="#9aa5b1" rx="3"/>'
                        + f'<rect x="18" y="{top}" width="{len(label) * 6.4 + 46}" height="17" fill="#e4e7eb"/>'
                        + _text(24, top + 8, f"{k} {label}", 10.5, "bold", "start"))
            for ey, el in elses:
                body.insert(0, f'<line x1="18" y1="{ey}" x2="{W - 18}" y2="{ey}" stroke="#9aa5b1" stroke-dasharray="4 3"/>'
                            + _text(24, ey + 8, f"[{el}]", 10.5, anchor="start", color=MUTED))
            y += 6
        elif kind == "sep":
            body.append(f'<line x1="18" y1="{y - 4}" x2="{W - 18}" y2="{y - 4}" stroke="#cbd2d9"/>'
                        + _text(W / 2, y + 6, st[1], 11, "bold", color=MUTED))
            y += 22
    H = y + 30
    head = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="100%" font-family="{FONT}">',
            "<defs>" + _arrowhead(f"a-{name}", INK) + "</defs>"]
    for a in actors:
        x = X[a]
        label = _wrap_actor(a, gap)
        head.append(f'<line x1="{x}" y1="36" x2="{x}" y2="{H - 8}" stroke="#cbd2d9" stroke-dasharray="3 3"/>')
        w = min(max(len(l) for l in label.split("\n")) * 6.8 + 14, gap - 6)
        head.append(f'<rect x="{x - w / 2:.1f}" y="4" width="{w:.1f}" height="32" rx="4" fill="#e8f1fb" stroke="#2b6cb0"/>'
                    + _text(x, 20, label, 11, "bold"))
    return "".join(head + body + ["</svg>"])


def _wrap_actor(name, gap):
    """Splits a long CamelCase actor name over two lines so the boxes of neighbouring actors do not overlap."""
    if len(name) * 6.8 + 14 <= gap - 6 or "\n" in name:
        return name
    import re as _re
    cut = [m.start() for m in _re.finditer(r"(?<= )", name)]
    if not cut:
        return name
    best = min(cut, key=lambda i: abs(i - len(name) / 2))
    return name[:best].rstrip() + "\n" + name[best:]


def render(name):
    spec = DIAGRAMS[name]
    return sequence(spec, name) if "actors" in spec else boxes(spec, name)



def vflow(steps, width=640, box_w=300, gap=18, h=46, side_w=190):
    """A top-to-bottom flowchart from a list. Each step: (label, style) or (label, style, side) where side is
    (edge label, side box label, side style): a branch to the right, e.g. a failure or a "no" answer."""
    boxes, edges = {}, []
    x = 20
    y = 10
    for i, st in enumerate(steps):
        label, style = st[0], st[1]
        lines = label.count("\n") + 1
        bh = max(h, lines * 16 + 14)
        boxes[f"s{i}"] = (x, y, box_w, bh, label, style)
        if i:
            edges.append((f"s{i - 1}", f"s{i}", ""))
        if len(st) > 2 and st[2]:
            elabel, slabel, sstyle = st[2]
            sl = slabel.count("\n") + 1
            sh = max(h, sl * 16 + 14)
            boxes[f"b{i}"] = (width - side_w - 10, y + (bh - sh) / 2, side_w, sh, slabel, sstyle)
            edges.append((f"s{i}", f"b{i}", elabel, "dash red" if sstyle == "warn" else "dash"))
        y += bh + gap
    return {"boxes": boxes, "edges": edges, "width": width}

# ---------------------------------------------------------------------------------------------------------------
# The diagrams (plain words only; build.py renders every entry).
# ---------------------------------------------------------------------------------------------------------------
DIAGRAMS = {}
# Plain words only (check.py fails the build on any code name). Thick outline + "new" tag = added in Initiative 2.


def _col(rows, x=170, w=340, h=46, gap=22, top=14):
    """Boxes stacked top to bottom: rows = [(id, label, style)] -> {id: (x, y, w, h, label, style)}."""
    return {i: (x, top + k * (h + gap), w, h, label, style) for k, (i, label, style) in enumerate(rows)}


DIAGRAMS["system"] = {
    "font": 12.5,
    "boxes": {
        "page": (10, 30, 140, 54, "Page view\n(40 products)", "ext"),
        "orders": (10, 170, 140, 54, "Order service\nvia Kafka", "ext"),
        "read": (190, 30, 210, 54, "Read path\n(picks cache tier, store)", "svc2"),
        "write": (190, 170, 210, 54, "Event consumer\n(writes per switch)", "svc2"),
        "tool": (190, 300, 210, 54, "Migration toolkit\n(copy, compare, repair)", "svc2"),
        "redis": (450, 10, 100, 44, "Redis", "store"),
        "dfly": (570, 10, 100, 44, "Dragonfly", "store2"),
        "pg": (450, 150, 220, 64, "PostgreSQL\nold store, switch rows", "store"),
        "scy": (450, 290, 220, 64, "ScyllaDB\nnew store", "store2"),
    },
    "edges": [
        ("page", "read", "asks"), ("orders", "write", "delivers"),
        ("read", "redis", "", "", [(500, 57)], (0, 0)), ("read", "dfly", "", "dash", [(620, 57)], (0, 0)),
        ("read", "pg", "reads on a miss", "", [(425, 70), (425, 165)], (0, 0)),
        ("write", "pg", "writes", "", None, (0, -8)),
        ("write", "scy", "writes", "", [(425, 210), (425, 310)], (-24, 0)),
        ("tool", "scy", "copies to", "", None, (0, -8)),
    ],
}

DIAGRAMS["architecture"] = {
    "font": 12,
    "boxes": {
        "client": (10, 20, 140, 50, "Page view", "ext"),
        "kafka": (10, 210, 140, 50, "Kafka\norder events", "ext"),
        "cache": (180, 20, 240, 50, "Cache layer\n(Redis or Dragonfly, per user)", "svc"),
        "router": (180, 110, 240, 50, "Store router\n(old or new, per user)", "svc2"),
        "consumer": (180, 210, 240, 50, "Event consumer\n(switch read once)", "svc"),
        "dual": (180, 300, 240, 50, "Write router\n+ outbox relay", "svc2"),
        "pg": (500, 100, 170, 80, "PostgreSQL\nold store, outbox,\nswitch rows, guards", "store"),
        "scy": (500, 280, 170, 60, "ScyllaDB\nnew store", "store2"),
        "tool": (10, 380, 410, 40, "Migration toolkit: backfill, parity check, repair, decommission", "svc2"),
    },
    "edges": [
        ("client", "cache", "asks"), ("cache", "router", "on a miss", "", None, (40, 0)),
        ("router", "pg", "reads", "", None, (0, -8)), ("router", "scy", "", "dash", [(470, 135), (470, 300)], (0, 0)),
        ("kafka", "consumer", "sends"), ("consumer", "dual", "hands over", "", None, (44, 0)),
        ("dual", "scy", "writes", "", None, (0, -8)), ("dual", "pg", "", "", [(445, 325), (445, 160)], (0, 0)),
        ("tool", "scy", "", "dash", [(585, 400)], (0, 0)),
    ],
}

DIAGRAMS["timeline"] = {
    "font": 11.5,
    "boxes": _col([
        ("s1", "1. Seed and profile the data (5 million synthetic users)", "svc"),
        ("s2", "2. Design the new table; benchmark three stores", "svc"),
        ("s3", "3. Backfill: copy old rows in pages, rate limited", "svc"),
        ("s4", "4. Dual writes: every change goes to both stores", "svc"),
        ("s5", "5. Parity check: sample always, full scan before each step", "svc"),
        ("s6", "6. Move reads by user hash: 1, 10, 50, 100%", "svc"),
        ("s7", "7. Flip: the new store becomes the source of truth", "svc"),
        ("s8", "8. Decommission: stop old writes, snapshot, delete", "svc"),
    ], x=120, w=440, h=40, gap=20),
    "edges": [(a, b, "") for a, b in zip(["s1", "s2", "s3", "s4", "s5", "s6", "s7"], ["s2", "s3", "s4", "s5", "s6", "s7", "s8"])],
}

DIAGRAMS["data"] = {
    "font": 12,
    "boxes": {
        "pg": (30, 10, 270, 130, "PostgreSQL (old store)\nentitlements until the flip\nevent dedupe, known users\nthe outbox of owed writes\nswitch rows, verdicts", "store"),
        "scy": (400, 10, 270, 130, "ScyllaDB (new store)\none row per user\nkey = user ID\nwrite time = version\nbackfill progress", "store2"),
        "redis": (30, 180, 270, 80, "Redis (old cache)\ncopies, 10 min TTL\n'absent' markers, 30 s", "store"),
        "dfly": (400, 180, 270, 80, "Dragonfly (new cache)\nthe same copies\nwhile both are written", "store2"),
        "file": (30, 300, 270, 64, "Snapshot file\nthe old table, kept 30 days", "store2"),
    },
    "edges": [("pg", "scy", "copied", "both", None, (0, -8)), ("redis", "dfly", "replicates", "", None, (0, -8)),
              ("pg", "file", "", "dash", [(12, 75), (12, 332)], (0, 0))],
}

DIAGRAMS["f_read"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "A page view asks for one user's discount", "ext"),
            ("b", "Pick the cache tier by the user's hash", "svc"),
            ("c", "Pick the store: only a written store; then the hash", "svc2"),
            ("d", "In that store's cache space?", "ask"),
            ("e", "Read the chosen store", "svc"),
            ("f", "New store slow or down?", "ask"),
            ("g", "Fill the cache; price 40 products", "svc"),
        ], x=150, w=360, h=42, gap=20),
        "hit": (540, 200, 130, 42, "Hit: use it", "svc"),
        "fb": (540, 314, 130, 62, "After 50 ms: read\nthe old store\n(new only: 503)", "svc2"),
    },
    "edges": [("a", "b", ""), ("b", "c", ""), ("c", "d", ""), ("d", "e", "no"), ("e", "f", ""), ("f", "g", "no"),
              ("d", "hit", "yes"), ("f", "fb", "yes", "red"), ("fb", "g", "", "dash", [(605, 398)], (0, 0))],
}

DIAGRAMS["f_event_old"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "An order event arrives (Kafka)", "ext"),
            ("b", "Seen it before? (dedupe record)", "ask"),
            ("c", "Older than the stored version?", "ask"),
            ("d", "One transaction: write PostgreSQL\n+ an outbox row (owed to ScyllaDB)", "svc2"),
            ("e", "After commit: write ScyllaDB", "svc2"),
            ("f", "ScyllaDB said OK?", "ask"),
            ("g", "Delete the outbox row; evict the cache", "svc"),
        ], x=150, w=360, h=42, gap=20),
        "skip": (540, 76, 130, 104, "Skip:\nduplicate or\nold version", "svc"),
        "relay": (540, 324, 130, 58, "Relay retries,\nbacking off", "svc2"),
    },
    "edges": [("a", "b", ""), ("b", "c", "no"), ("c", "d", "no"), ("d", "e", ""), ("e", "f", ""), ("f", "g", "yes"),
              ("b", "skip", "yes"), ("c", "skip", "yes"), ("f", "relay", "no", "red"), ("relay", "g", "", "dash", [(605, 410)], (0, 0))],
}

DIAGRAMS["f_event_new"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "An order event arrives (new store is primary)", "ext"),
            ("b", "Read the current row from ScyllaDB", "svc2"),
            ("c", "Older than ScyllaDB's version?", "ask"),
            ("d", "Write ScyllaDB first (must succeed)", "svc2"),
            ("e", "Then write PostgreSQL (same transaction)", "svc"),
            ("f", "Anything failed?", "ask"),
            ("g", "Commit; evict the cache", "svc"),
        ], x=150, w=360, h=42, gap=20),
        "catch": (540, 138, 130, 72, "Copy ScyllaDB's\nrow to PostgreSQL\nif it is newer", "svc2"),
        "redo": (540, 324, 130, 58, "Roll back all;\nKafka redelivers", "svc"),
    },
    "edges": [("a", "b", ""), ("b", "c", ""), ("c", "d", "no"), ("d", "e", ""), ("e", "f", ""), ("f", "g", "no"),
              ("c", "catch", "yes"), ("f", "redo", "yes", "red"), ("redo", "a", "", "dash", [(605, 37)], (0, 0))],
}

DIAGRAMS["f_backfill"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "Claim the job (compare-and-set on owner)", "svc2"),
            ("b", "Read the next 1,000 rows after the last key", "svc"),
            ("c", "Wait for the rate limiter", "svc"),
            ("d", "Write the page (write time = version)", "store2"),
            ("e", "Every write acknowledged?", "ask"),
            ("f", "Save checkpoint: last key + a safe point", "svc2"),
            ("g", "Next page, until none are left; then done", "svc"),
        ], x=150, w=360, h=42, gap=20),
        "retry": (540, 262, 130, 58, "Retry the page;\nafter 5 tries, stop", "svc"),
        "crash": (10, 324, 125, 72, "Crash? Resume\nfrom the safe\npoint (15 s old)", "svc2"),
    },
    "edges": [("a", "b", ""), ("b", "c", ""), ("c", "d", ""), ("d", "e", ""), ("e", "f", "yes"), ("f", "g", ""),
              ("e", "retry", "no", "red"),
              ("crash", "b", "", "dash", [(72, 107)], (0, 0))],
}

DIAGRAMS["f_parity"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "Read a key from one store", "svc2"),
            ("b", "Look it up in the other store", "svc2"),
            ("c", "Same version and content?", "ask"),
            ("d", "Suspect: wait 10 s, read both again", "svc2"),
            ("e", "Still different?", "ask"),
            ("f", "Confirmed mismatch, counted by class", "svc2"),
            ("g", "Full scan: zero confirmed? PASS", "ask"),
        ], x=150, w=360, h=42, gap=20),
        "ok": (540, 138, 130, 42, "Equal", "svc"),
        "tr": (540, 262, 130, 42, "Transient\n(write in flight)", "svc"),
    },
    "edges": [("a", "b", ""), ("b", "c", ""), ("c", "d", "no"), ("d", "e", ""), ("e", "f", "yes"), ("f", "g", ""),
              ("c", "ok", "yes"), ("e", "tr", "no")],
}

DIAGRAMS["f_cutover"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "Operator: raise new-store reads (1, 10, 50, 100%)", "ext"),
            ("b", "Is the new store written right now?", "ask"),
            ("c", "Latest full scan a PASS, under 1 hour old?", "ask"),
            ("d", "Database accepts the change", "store"),
            ("e", "Each instance picks it up (about 5 s)", "svc"),
            ("f", "Watch: shadow mismatches, errors, latency", "svc2"),
        ], x=150, w=360, h=42, gap=20),
        "no": (540, 76, 130, 104, "Database refuses,\nwith the reason", "svc2"),
        "rb": (540, 324, 130, 58, "Problem? Set\nthe share to 0%", "svc2"),
    },
    "edges": [("a", "b", ""), ("b", "c", "yes"), ("c", "d", "yes"), ("d", "e", ""), ("e", "f", ""),
              ("b", "no", "no", "red"), ("c", "no", "no", "red"), ("f", "rb", "", "red")],
}

DIAGRAMS["f_cache"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "Make Dragonfly a replica of Redis", "store2"),
            ("b", "Compare every key: type, value, TTL", "svc2"),
            ("c", "Write both tiers (state the new one is fresh)", "svc2"),
            ("d", "Stop replication; both stay warm", "svc"),
            ("e", "Move reads by user hash: 1, 10, 50, 100%", "svc2"),
            ("f", "After a traffic cycle: Dragonfly only", "store2"),
        ], x=150, w=360, h=42, gap=20),
        "rb": (540, 262, 130, 58, "Rollback: reads\nto 0%; Redis\nis still current", "svc"),
    },
    "edges": [("a", "b", ""), ("b", "c", ""), ("c", "d", ""), ("d", "e", ""), ("e", "f", ""), ("e", "rb", "", "red")],
}

DIAGRAMS["f_flip"] = {
    "font": 11.5,
    "boxes": {
        **_col([
            ("a", "Reads at 100% from the new store", "svc"),
            ("b", "Flip: new store first, old store still written", "svc2"),
            ("c", "Safety window (24 h) + a PASS during it", "ask"),
            ("d", "New only: old store stops getting writes", "svc2"),
            ("e", "Snapshot the old table; prove the file restores", "store2"),
            ("f", "Delete the old table (snapshot kept 30 days)", "svc2"),
            ("g", "Purge the snapshot: no way back", "ext"),
        ], x=150, w=360, h=42, gap=20),
        "back": (540, 200, 130, 104, "Way back:\nwrite old again,\nreconcile, PASS,\nthen move reads", "svc2"),
        "rest": (10, 324, 125, 58, "Restore from\nthe snapshot", "svc2"),
    },
    "edges": [("a", "b", ""), ("b", "c", ""), ("c", "d", "yes"), ("d", "e", ""), ("e", "f", ""), ("f", "g", "after 30 days"),
              ("d", "back", "", "red"), ("f", "rest", "", "dash", [(72, 353)], (0, 0))],
}

# Flowcharts: a yes/no label on a vertical arrow sits beside the line, not on it.
for _name, _spec in DIAGRAMS.items():
    if _name.startswith("f_"):
        _spec["edges"] = [(e[0], e[1], e[2], e[3] if len(e) > 3 else "", e[4] if len(e) > 4 else None, (16, 0))
                          if e[2] and len(e) <= 4 and _spec["boxes"][e[0]][0] == _spec["boxes"][e[1]][0] else e
                          for e in _spec["edges"]]

DIAGRAMS["mini"] = {
    "font": 12,
    "boxes": {
        "page": (10, 10, 120, 40, "Page view", "ext"),
        "cache": (160, 10, 160, 40, "Cache (by hash)", "svc"),
        "route": (350, 10, 150, 40, "Store router", "svc2"),
        "pg": (530, 10, 140, 40, "PostgreSQL", "store"),
        "kafka": (10, 90, 120, 40, "Kafka", "ext"),
        "write": (160, 90, 160, 40, "Write router", "svc2"),
        "out": (350, 90, 150, 40, "Outbox relay", "svc2"),
        "scy": (530, 90, 140, 40, "ScyllaDB", "store2"),
    },
    "edges": [("page", "cache", ""), ("cache", "route", ""), ("route", "pg", ""), ("route", "scy", "", "dash"),
              ("kafka", "write", ""), ("write", "out", ""), ("out", "scy", "")],
}

CAPTIONS = {
    "mini": "The system in eight boxes. The write router also writes PostgreSQL, in the same transaction as the outbox row.",
    "system": "The whole system. Blue: our service. Green: data stores. Orange: outside systems. Thick outline and "
              "\"new\": added in Initiative 2. An operator flips the switch rows; the database checks each change.",
    "architecture": "Architecture. Reads are routed per user. Writes follow one switch. The toolkit runs beside the service.",
    "timeline": "The migration, step by step. Each step is reversible. No step starts until the one before is verified.",
    "data": "What lives where, and why. The two stores are kept equal until the old one is deleted.",
    "f_read": "A page view during the migration. The store is chosen before the cache, so a rollback is never hidden by "
              "a cached answer.",
    "f_event_old": "An order event while the old store is the source of truth. A failed new-store write is owed, never lost.",
    "f_event_new": "An order event while the new store is the source of truth. Kafka is the retry queue.",
    "f_backfill": "The backfill. It can be killed at any moment and simply run again.",
    "f_parity": "The parity check. A difference counts only if it is still there 10 seconds later.",
    "f_cutover": "Raising the read share. The database checks the rules, whoever sends the change.",
    "f_cache": "Swapping Redis for Dragonfly without a cold cache.",
    "f_flip": "The flip and the decommission. Every step has a way back until the purge.",
}
