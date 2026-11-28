"""Diagram sources for the interview guide, and a small SVG renderer for them (standard library only).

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
        shape = (f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="6" fill="{fill}" stroke="{stroke}" stroke-width="1.3"/>')
        if style == "store":   # a cylinder top line marks a data store
            shape += f'<path d="M{x},{y + 7} Q{x + w / 2},{y + 15} {x + w},{y + 7}" fill="none" stroke="{stroke}"/>'
        parts.append(shape + _text(x + w / 2, y + h / 2 + (3 if style == "store" else 0), label, 12.5, "bold"))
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

DIAGRAMS["system"] = {
    "width": 640,
    "boxes": {
        "page": (10, 20, 150, 56, "Product page\n(asks for prices)", "ext"),
        "api": (235, 20, 170, 56, "Discount service\n(read API)", "svc"),
        "rules": (470, 20, 160, 56, "Rules\n(kept in memory)", "svc"),
        "cache": (235, 130, 170, 56, "Redis\n(entitlement cache)", "store"),
        "db": (235, 240, 170, 60, "PostgreSQL\n(source of truth)", "store"),
        "checkout": (10, 240, 150, 56, "Checkout\n(spends a discount)", "ext"),
        "orders": (10, 360, 150, 56, "Order system\n(sends events)", "ext"),
        "kafka": (235, 360, 170, 56, "Kafka\n(order events)", "store"),
        "consumer": (470, 300, 160, 56, "Order-event\nconsumer", "svc"),
    },
    "edges": [
        ("page", "api", "asks"), ("api", "rules", "prices with"), ("api", "cache", "looks up", "", None, (40, 0)),
        ("cache", "db", "on a miss", "dash", None, (44, 0)), ("checkout", "db", "spends"),
        ("orders", "kafka", "publishes"), ("kafka", "consumer", "delivers"), ("consumer", "db", "updates"),
    ],
}

DIAGRAMS["architecture"] = {
    "width": 640,
    "boxes": {
        "page": (10, 20, 140, 56, "Product page", "ext"),
        "read": (200, 20, 200, 56, "Read API\n(evaluate discounts)", "svc"),
        "exp": (450, 20, 180, 56, "Experiments\n(A/B variants)", "svc"),
        "route": (200, 120, 200, 56, "Rollout switch\n(feature flag, shadow)", "svc"),
        "legacy": (450, 120, 180, 56, "Old order service\n(slow, only in rollout)", "ext"),
        "cache": (200, 220, 200, 56, "Redis cache", "store"),
        "db": (200, 320, 200, 60, "PostgreSQL", "store"),
        "spend": (10, 320, 140, 60, "Redemption API\n(spend budget)", "svc"),
        "consumer": (450, 320, 180, 60, "Order-event consumer\n(from Kafka)", "svc"),
    },
    "edges": [
        ("page", "read", "calls"), ("read", "exp", "variant"), ("read", "route", "gets entitlement", "", None, (55, 0)),
        ("route", "legacy", "old path", "dash"), ("route", "cache", "new path", "", None, (36, 0)),
        ("cache", "db", "on a miss", "dash", None, (40, 0)), ("spend", "db", "writes"),
        ("consumer", "db", "updates"),
    ],
}

DIAGRAMS["read_write"] = {
    "width": 640,
    "groups": [(10, 10, 620, 130, "READ SIDE: every page view, about 40 products, must be fast"),
               (10, 160, 620, 130, "WRITE SIDE: only when an order changes, in the background")],
    "boxes": {
        "r1": (25, 55, 130, 60, "Page asks:\nuser + products", "ext"),
        "r2": (180, 55, 130, 60, "One lookup:\nwho is this user?", "svc"),
        "r3": (335, 55, 130, 60, "Cache\n(DB if missing)", "store"),
        "r4": (490, 55, 125, 60, "Price all items\nfrom memory", "svc"),
        "w1": (25, 205, 130, 60, "Order placed,\ncancelled, refunded", "ext"),
        "w2": (180, 205, 130, 60, "Kafka event", "store"),
        "w3": (335, 205, 130, 60, "Update the user\nin one transaction", "store"),
        "w4": (490, 205, 125, 60, "Delete the\ncached copy", "svc"),
    },
    "edges": [("r1", "r2", ""), ("r2", "r3", ""), ("r3", "r4", ""), ("w1", "w2", ""), ("w2", "w3", ""),
              ("w3", "w4", ""), ("w4", "r3", "next read reloads", "dash", None, (0, 10))],
}

DIAGRAMS["a_readpath"] = vflow([
    ("1. Page sends user ID + up to 50 products", "ext"),
    ("2. Look up the user's entitlement ONCE\n(not once per product)", "svc"),
    ("3. Read it from the cache", "store", ("missing", "Read the database,\nthen fill the cache", "store")),
    ("4. Take the rules from memory", "svc"),
    ("5. Pick one discount per product,\ncap it, compute the final price", "svc"),
    ("6. Return the prices", "ext"),
])

DIAGRAMS["b_cache"] = vflow([
    ("1. Request needs the user's entitlement", "svc"),
    ("2. Ask the cache", "store", ("Redis down", "Read the database;\ndo not write back", "warn")),
    ("3. Found a value? Use it", "svc", ("\"absent\"", "User is new:\nno database read", "svc")),
    ("4. Miss: ONE caller loads from the database;\nothers wait for its answer", "svc"),
    ("5. Store it with a TTL of 10 min ± 20%\n(\"absent\" marker: 30 s ± 20%)", "store"),
    ("6. Return the entitlement", "svc"),
])

DIAGRAMS["c_event"] = {
    "actors": ["Order system", "Kafka", "Event consumer", "Database", "Cache"],
    "steps": [
        ("->", "Order system", "Kafka", "event (key = user ID)"),
        ("->", "Kafka", "Event consumer", "deliver"),
        ("alt", "user not known yet"),
        ("->", "Event consumer", "Kafka", "park on retry topic (wait, try again)"),
        ("note", ("Kafka", "Event consumer"), "still failing after the last try: dead-letter topic"),
        ("else", "normal event"),
        ("->", "Event consumer", "Database", "BEGIN; record event ID (seen? skip)"),
        ("->", "Event consumer", "Database", "update user only if version is newer"),
        ("->", "Event consumer", "Database", "COMMIT"),
        ("->", "Event consumer", "Cache", "delete the user's cached copy"),
        ("end",),
        ("-->", "Event consumer", "Kafka", "mark the offset as done (after the commit)"),
    ],
}

DIAGRAMS["d_redeem"] = {
    "actors": ["Client", "Redemption API", "Database", "Redis (option B)"],
    "steps": [
        ("->", "Client", "Redemption API", "spend 2.50 + idempotency key"),
        ("->", "Redemption API", "Database", "BEGIN; save the key (must be unique)"),
        ("alt", "key already used"),
        ("-->", "Redemption API", "Client", "same request: replay the first answer; else 409"),
        ("else", "option A: SQL (default)"),
        ("->", "Redemption API", "Database", "add to user's spend IF still under the cap"),
        ("->", "Redemption API", "Database", "take from budget IF enough is left"),
        ("note", ("Redemption API", "Database"), "0 rows changed: roll back, answer 422"),
        ("->", "Redemption API", "Database", "COMMIT, answer 201"),
        ("else", "option B: Redis"),
        ("->", "Redemption API", "Redis (option B)", "one script: check and take, atomically"),
        ("->", "Redemption API", "Database", "COMMIT the record"),
        ("note", ("Redemption API", "Redis (option B)"), "commit fails: give the money back"),
        ("end",),
    ],
}

DIAGRAMS["e_rules"] = vflow([
    ("Campaign rule covers this product?", "svc", ("no", "next rule type", "plain")),
    ("First-order rule applies?\n(user has no counted order)", "svc", ("no", "next rule type", "plain")),
    ("Repeat-tier rule applies?\n(BRONZE, SILVER, GOLD)", "svc", ("no", "no discount", "plain")),
    ("Same type: highest priority wins\n(tie: fixed order)", "svc"),
    ("Cap the percent (max 50%)", "svc"),
    ("Final price = price − discount,\nrounded half-up to cents", "svc"),
])

DIAGRAMS["f_ab"] = vflow([
    ("1. Hash (user ID + experiment ID)\n→ a number 0-99 (the bucket)", "svc"),
    ("2. Bucket inside the traffic share?", "svc", ("no", "no experiment,\nnothing logged", "plain")),
    ("3. Bucket range decides the variant\n(0-49 control, 50-99 treatment)", "svc"),
    ("4. Apply the variant's rule change", "svc"),
    ("5. Log ONE exposure per user,\nin the background", "store"),
    ("6. Later: SRM check first,\nthen compare conversion (z-test)", "svc"),
])

DIAGRAMS["g_rollout"] = vflow([
    ("1. Read the flag (cached 5 s):\nrollout % and shadow on/off", "store"),
    ("2. Hash user + flag name → bucket 0-99", "svc"),
    ("3. Bucket < rollout %?", "svc", ("yes", "NEW path:\nprecomputed", "svc")),
    ("4. No: OLD path\n(call the slow order service)", "ext", ("too busy", "bulkhead: fail fast\n(503)", "warn")),
    ("5. Shadow on: also compute the new\nanswer in the background", "svc"),
    ("6. Serve the old answer;\ncount any disagreement", "svc"),
])

DIAGRAMS["h_load"] = {
    "width": 640,
    "boxes": {
        "k6": (10, 40, 170, 70, "k6 load generator\n(5 CPU cores)\nopen model", "ext"),
        "app": (240, 40, 170, 70, "Discount service\n(1 CPU core)", "svc"),
        "redis": (470, 10, 160, 56, "Redis", "store"),
        "pg": (470, 90, 160, 56, "PostgreSQL", "store"),
        "prom": (240, 170, 170, 56, "Prometheus\n(metrics every 5 s)", "store"),
        "verdict": (10, 170, 170, 56, "Run verdict:\nVALID or INVALID", "svc"),
    },
    "edges": [("k6", "app", "requests at\na fixed rate"), ("app", "redis", "reads"), ("app", "pg", "reads"),
              ("prom", "app", "scrapes", "dash", None, (40, 0)), ("verdict", "prom", "reads", "dash"),
              ("verdict", "k6", "reads", "dash", None, (38, 0))],
}

DIAGRAMS["i_tests"] = vflow([
    ("Unit tests: logic in isolation\n(rules, money, hashing)", "svc"),
    ("Integration tests: real PostgreSQL,\nRedis, Kafka in Docker", "store"),
    ("Concurrency tests: many threads\nrace on purpose", "svc"),
    ("Failure experiments: break it on purpose,\nmeasure, fix, measure again", "warn"),
    ("Load tests: k6, open model,\nrepeated runs", "ext"),
    ("Coverage floor in the build", "plain"),
], box_w=380)

DIAGRAMS["lld_data"] = {
    "width": 640,
    "boxes": {
        "ent": (10, 10, 200, 76, "User entitlement\nfirst-order eligible?\ntier · version", "store"),
        "rule": (220, 10, 200, 76, "Discount rule\ntype · percent\npriority · active dates", "store"),
        "camp": (430, 10, 200, 76, "Campaign budget\ntotal · remaining\nper-user cap", "store"),
        "red": (430, 130, 200, 76, "Redemption record\nunique idempotency key\nuser · amount", "store"),
        "evt": (10, 130, 200, 76, "Processed-event record\nevent ID (unique)\nwhen", "store"),
        "exp": (220, 250, 200, 76, "Experiment\nvariants + weights\ntraffic % · status", "store"),
        "expo": (430, 250, 200, 76, "Exposure record\nuser · experiment\n(one per pair)", "store"),
        "flag": (10, 250, 200, 76, "Feature flag\nrollout % · shadow\nupdated when", "store"),
        "spend": (220, 130, 200, 76, "User spend\nper user + campaign\n(for the cap)", "store"),
    },
    "edges": [("red", "camp", "spends from"), ("spend", "camp", "counts against"), ("expo", "exp", "belongs to"),
              ("evt", "ent", "guards updates of")],
}

DIAGRAMS["lld_discount"] = vflow([
    ("1. Validate the request\n(not empty, ≤ 50 items, prices ≥ 0)", "svc", ("invalid", "400 with the\nfield name", "warn")),
    ("2. Find the user's entitlement (one lookup)", "store"),
    ("3. Experiment? Pick the variant by hash", "svc"),
    ("4. Prepare the active rules once", "svc"),
    ("5. For each product: best rule by type,\nthen priority; cap at 50%", "svc"),
    ("6. Round half-up to cents; answer 200", "svc"),
])

DIAGRAMS["lld_redeem"] = vflow([
    ("1. Check the body and the idempotency key", "svc", ("invalid", "400", "warn")),
    ("2. Save the key in a new record\n(unique: a second copy waits)", "store", ("key used", "same body: replay (200)\nother body: 409", "plain")),
    ("3. Campaign exists and is active?", "svc", ("no", "404 / 422", "warn")),
    ("4. Spend under the per-user cap?", "store", ("no", "422 cap exceeded", "warn")),
    ("5. Enough budget left?", "store", ("no", "422 insufficient\nbudget", "warn")),
    ("6. Commit; answer 201 Created", "svc"),
])

DIAGRAMS["lld_event"] = vflow([
    ("1. Read the event; parse it", "svc", ("broken", "dead-letter topic\nat once", "warn")),
    ("2. Is the user known?", "svc", ("not yet", "retry topic, wait,\ntry again", "warn")),
    ("3. Record the event ID", "store", ("seen", "skip: duplicate", "plain")),
    ("4. Update the user IF the version is newer", "store", ("older", "ignore: stale", "plain")),
    ("5. Commit the transaction", "store"),
    ("6. Delete the cached copy;\nthen mark the offset done", "svc"),
])
