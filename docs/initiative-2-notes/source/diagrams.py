"""Diagram sources for the Initiative 2 study book, and the small SVG renderer of the Initiative 1 notes (copied, so
the two books stay independent; standard library only).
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
    # Initiative 2: new components get a green, thicker outline; Initiative 1 components it changed an orange one
    "newsvc": ("#eaf7ef", "#2f855a"), "newstore": ("#eaf7ef", "#2f855a"), "chg": ("#e8f1fb", "#dd6b20"),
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
        sw = 2.4 if style in ("newsvc", "newstore", "chg") else 1.3
        shape = (f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="6" fill="{fill}" stroke="{stroke}" stroke-width="{sw}"/>')
        if style in ("store", "newstore"):   # a cylinder top line marks a data store
            shape += f'<path d="M{x},{y + 7} Q{x + w / 2},{y + 15} {x + w},{y + 7}" fill="none" stroke="{stroke}"/>'
        parts.append(shape + _text(x + w / 2, y + h / 2 + (3 if style in ("store", "newstore") else 0), label, 10.5 if spec.get("font", 10.5) == 10.5 else spec["font"], "bold"))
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


def _label_bg(x, y, label, size=9.5):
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
    row = 25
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
            body.append(_text((x1 + x2) / 2, y - 7, label, 9.5, color=INK))
            y += row
        elif kind == "self":
            a, label = st[1], st[2]
            x = X[a]
            body.append(f'<path d="M{x},{y - 6} h22 v12 h-18" fill="none" stroke="{INK}" stroke-width="1.2" '
                        f'marker-end="url(#a-{name})"/>')
            body.append(_text(x + 28, y, label, 9.5, anchor="start"))
            y += row
        elif kind == "note":
            who, text = st[1], st[2]
            if isinstance(who, tuple):
                x1, x2 = X[who[0]] - 40, X[who[1]] + 40
            else:
                x1, x2 = X[who] - 70, X[who] + 70
            lines = text.count("\n") + 1
            h = lines * 12 + 8
            need = max(len(l) for l in text.split("\n")) * 5.3 + 16   # the note is never narrower than its text
            if x2 - x1 < need:
                mid = (x1 + x2) / 2
                x1, x2 = max(mid - need / 2, 20), min(mid + need / 2, W - 20)
            fill, stroke = STYLES["note"]
            body.append(f'<rect x="{x1}" y="{y - 12}" width="{x2 - x1}" height="{h}" rx="3" fill="{fill}" stroke="{stroke}"/>')
            body.append(_text((x1 + x2) / 2, y - 12 + h / 2, text, 9.2, color=INK))
            y += h + 8
        elif kind in ("alt", "opt", "loop"):
            frames.append([y - 16, st[1], [], kind])
            y += 14
        elif kind == "else":
            frames[-1][2].append((y - 10, st[1]))
            y += 20
        elif kind == "end":
            top, label, elses, k = frames.pop()
            body.insert(0, f'<rect x="18" y="{top}" width="{W - 36}" height="{y - top - 6}" fill="none" stroke="#9aa5b1" rx="3"/>'
                        + f'<rect x="18" y="{top}" width="{len(label) * 5.6 + 40}" height="15" fill="#e4e7eb"/>'
                        + _text(24, top + 8, f"{k} {label}", 9, "bold", "start"))
            for ey, el in elses:
                body.insert(0, f'<line x1="18" y1="{ey}" x2="{W - 18}" y2="{ey}" stroke="#9aa5b1" stroke-dasharray="4 3"/>'
                            + _text(24, ey + 8, f"[{el}]", 9, anchor="start", color=MUTED))
            y += 6
        elif kind == "sep":
            body.append(f'<line x1="18" y1="{y - 4}" x2="{W - 18}" y2="{y - 4}" stroke="#cbd2d9"/>'
                        + _text(W / 2, y + 6, st[1], 9.5, "bold", color=MUTED))
            y += 22
    H = y + 30
    head = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="100%" font-family="{FONT}">',
            "<defs>" + _arrowhead(f"a-{name}", INK) + "</defs>"]
    for a in actors:
        x = X[a]
        label = _wrap_actor(a, gap)
        head.append(f'<line x1="{x}" y1="36" x2="{x}" y2="{H - 8}" stroke="#cbd2d9" stroke-dasharray="3 3"/>')
        w = min(max(len(l) for l in label.split("\n")) * 6.0 + 12, gap - 6)
        head.append(f'<rect x="{x - w / 2:.1f}" y="4" width="{w:.1f}" height="32" rx="4" fill="#e8f1fb" stroke="#2b6cb0"/>'
                    + _text(x, 20, label, 9.5, "bold"))
    return "".join(head + body + ["</svg>"])


def _wrap_actor(name, gap):
    """Splits a long CamelCase actor name over two lines so the boxes of neighbouring actors do not overlap."""
    if len(name) * 6.0 + 12 <= gap - 6 or "\n" in name:
        return name
    import re as _re
    cut = [m.start() for m in _re.finditer(r"(?<=[a-z])(?=[A-Z])|(?<= )", name)]
    if not cut:
        return name
    best = min(cut, key=lambda i: abs(i - len(name) / 2))
    return name[:best].rstrip() + "\n" + name[best:]


def render(name):
    spec = DIAGRAMS[name]
    return sequence(spec, name) if "actors" in spec else boxes(spec, name)


# ---------------------------------------------------------------------------------------------------------------
# The diagrams. Names, classes and topics below are the real ones (build.py checks them against the code).
# ---------------------------------------------------------------------------------------------------------------
DIAGRAMS = {}
# Names, classes, tables and settings below are the real ones; check_identifiers.py checks them against the repository.

DIAGRAMS["components"] = {
    "font": 9.6,
    "groups": [(168, 6, 216, 440, "discount-service (one Spring Boot app)"),
               (8, 458, 664, 62, "migration-toolkit (command line, run by an operator)")],
    "boxes": {
        "page": (10, 22, 125, 40, "Catalog / page view", "ext"),
        "api": (178, 22, 196, 40, "DiscountController\nEvaluationService (I1)", "svc"),
        "cache": (178, 92, 196, 40, "CachingEntitlementReader\n+ CacheTiers (cache tier)", "chg"),
        "cut": (178, 172, 196, 40, "ReadCutover + StoreShadow\n(which store, shadow reads)", "newsvc"),
        "op": (10, 172, 125, 40, "Operator: psql\nUPDATE switch rows", "ext"),
        "kafka": (10, 252, 125, 40, "Kafka orders.placed\n(+ retry, dlt) (I1)", "infra"),
        "cons": (178, 252, 196, 40, "EntitlementEventProcessor\n(strategy read once per event)", "chg"),
        "dual": (178, 322, 196, 40, "DualWriteEntitlementRepository\nWriteStrategySwitch", "newsvc"),
        "relay": (178, 392, 196, 40, "OutboxRelay\nScyllaConnection (lazy)", "newsvc"),
        "redis": (470, 22, 90, 40, "Redis (I1)", "store"),
        "dfly": (580, 22, 90, 40, "Dragonfly", "newstore"),
        "pg": (470, 156, 200, 86, "PostgreSQL (I1)\nentitlements + entitlement_outbox\nmigration_settings, feature_flags\nguard triggers V12-V15", "store"),
        "scylla": (470, 306, 200, 56, "ScyllaDB\ndiscount.entitlements\n(write timestamp = version)", "newstore"),
        "tk": (20, 480, 400, 34, "seed, scylla-migrate, backfill, parity-scan, parity-sample, reconcile, decommission-*", "newsvc"),
        "prom": (470, 480, 200, 34, "Prometheus + Grafana (parity alerts)", "infra"),
    },
    "edges": [
        ("page", "api", "evaluate"),
        ("api", "cache", "find(user)", "", None, (34, 0)),
        ("cache", "redis", "tier by hash", "", [(515, 106)], (-40, -8)),
        ("cache", "dfly", "", "dash", [(625, 118)], (0, 0)),
        ("cache", "cut", "miss: load", "", None, (32, 0)),
        ("cut", "pg", "store by hash", "", None, (0, -8)),
        ("cut", "scylla", "", "dash", [(415, 192), (415, 324)], (0, 0)),
        ("kafka", "cons", "poll"),
        ("cons", "dual", "write(next, strategy)", "", None, (54, 0)),
        ("dual", "pg", "1 tx + outbox", "", [(440, 342), (440, 230)], (-6, -10)),
        ("dual", "scylla", "", "", [(400, 342), (400, 344)], (0, 0)),
        ("relay", "scylla", "owed writes", "", [(570, 412)], (-50, -8)),
        ("op", "pg", "", "dash", [(72, 148), (560, 148)], (0, 0)),
        ("tk", "pg", "", "dash", [(455, 470), (455, 236)], (0, 0)),
        ("tk", "scylla", "", "dash", [(455, 470), (455, 352)], (0, 0)),
    ],
}

DIAGRAMS["read_write"] = {
    "font": 9.4,
    "groups": [(8, 8, 664, 132, "READ PATH (every page view): only routing changed; one entitlement lookup per request, as in Initiative 1"),
               (8, 152, 664, 128, "WRITE PATH (an order event): where the write goes is a database row; what one store missed is owed, not lost")],
    "boxes": {
        "r1": (20, 48, 120, 52, "evaluate\n(userId, 40 items)", "ext"),
        "r2": (160, 48, 150, 52, "cache tier by hash\n(cache-dragonfly-reads)\nRedis or Dragonfly", "chg"),
        "r3": (330, 48, 150, 52, "store by strategy, then\nhash (new-store-reads)\nkey ent:v1 | ent:scylla:v1", "newsvc"),
        "r4": (500, 48, 160, 52, "miss: read that store\nScyllaDB 50 ms, else PostgreSQL\n(NEW_ONLY: 503)", "newsvc"),
        "w1": (20, 192, 120, 52, "orders.placed\nevent (I1)", "infra"),
        "w2": (160, 192, 150, 52, "dedupe + strategy\n(read once; a row,\ncached 5 s)", "chg"),
        "w3": (330, 192, 150, 52, "PostgreSQL + outbox in\none tx, or ScyllaDB first\n(new primary)", "newsvc"),
        "w4": (500, 192, 160, 52, "after commit: ScyllaDB\nwrite; evict both\nnamespaces, every tier", "newsvc"),
    },
    "edges": [("r1", "r2", ""), ("r2", "r3", ""), ("r3", "r4", ""), ("w1", "w2", ""), ("w2", "w3", ""), ("w3", "w4", ""),
              ("w4", "r4", "next miss reloads", "dash", None, (52, 0))],
}

DIAGRAMS["program_flow"] = {
    "font": 9.4,
    "boxes": {
        "start": (230, 6, 220, 30, "Spring Boot starts", "plain"),
        "fly": (230, 50, 220, 30, "Flyway V1..V15 (V8-V15: Initiative 2)", "chg"),
        "beans": (210, 94, 260, 44, "beans: WriteStrategySwitch, CacheTiers, ReadCutover,\nOutboxRelay (SmartLifecycle), ScyllaConnection (lazy)", "newsvc"),
        "ready": (230, 152, 220, 30, "readiness UP (never waits for ScyllaDB)", "plain"),
        "e1": (10, 206, 210, 40, "HTTP evaluate (I1)\nCorrelationIdFilter, validation", "svc"),
        "e2": (235, 206, 210, 40, "Kafka orders.placed (I1)\nOrderEventListener", "infra"),
        "e3": (460, 206, 210, 40, "Operator / toolkit (I2)\nSQL rows, java -jar ... <command>", "newsvc"),
        "a1": (10, 262, 210, 46, "CachingEntitlementReader: tier by\nhash, store by ReadCutover.storeFor", "chg"),
        "a2": (235, 262, 210, 46, "EntitlementEventProcessor: dedupe,\nstrategy once, find in source of truth", "chg"),
        "a3": (460, 262, 210, 46, "guards (V12-V15) accept or\nrefuse every switch change", "newsvc"),
        "b1": (10, 324, 210, 46, "miss: ReadCutover.load (50 ms\nScyllaDB, fallback PostgreSQL)", "newsvc"),
        "b2": (235, 324, 210, 46, "DualWriteEntitlementRepository\n.write / .catchUpOld", "newsvc"),
        "b3": (460, 324, 210, 46, "backfill, parity-scan, reconcile,\ndecommission (exit 0/1/2/3)", "newsvc"),
        "c1": (10, 386, 210, 40, "RulesEngine prices 40 items (I1)\nshadow: StoreShadow (background)", "svc"),
        "c2": (235, 386, 210, 40, "commit; evict; ack offset (I1)\nOutboxRelay delivers what is owed", "chg"),
        "c3": (460, 386, 210, 40, "parity_scan_runs, old_store_state,\nold_store_snapshots", "store"),
    },
    "edges": [("start", "fly", ""), ("fly", "beans", ""), ("beans", "ready", ""),
              ("ready", "e1", "", "elbow"), ("ready", "e2", ""), ("ready", "e3", "", "elbow"),
              ("e1", "a1", ""), ("a1", "b1", ""), ("b1", "c1", ""), ("e2", "a2", ""), ("a2", "b2", ""), ("b2", "c2", ""),
              ("e3", "a3", ""), ("a3", "b3", ""), ("b3", "c3", "")],
}

DIAGRAMS["phases"] = {
    "font": 9.4,
    "boxes": {
        "old": (10, 48, 150, 54, "OLD_ONLY\nreads 0%\n(baseline, I1)", "svc"),
        "do": (190, 48, 150, 54, "DUAL_OLD_PRIMARY\nPostgreSQL + outbox\nreads 0 → 1 → 10 → 50 → 100%", "newsvc"),
        "dn": (370, 48, 150, 54, "DUAL_NEW_PRIMARY\nScyllaDB first, then PG\n(the flip; reads 100%)", "newsvc"),
        "no": (550, 48, 120, 54, "NEW_ONLY\nScyllaDB only\nreads 100%", "newsvc"),
        "snap": (550, 168, 120, 44, "decommission-snapshot\n(verified file)", "newsvc"),
        "del": (550, 252, 120, 44, "decommission-delete\n(TRUNCATE)", "warn"),
        "rest": (370, 252, 150, 44, "decommission-restore\n(the way back)", "newsvc"),
        "purge": (550, 336, 120, 44, "decommission-purge\n(after 30 days)", "warn"),
        "g1": (10, 138, 330, 92, "V12: reads above 0% only while ScyllaDB is written\nand after a parity-scan PASS younger than\nparity-gate-max-age (1 hour); lowering needs no scan.\nOLD_ONLY only at 0%; NEW_ONLY only at 100%.\nEach guard locks the other row FOR SHARE.", "note"),
        "g2": (10, 248, 330, 132, "V14: NEW_ONLY only from DUAL_NEW_PRIMARY, after\nflip-safety-window (24 h) and a PASS that started\nafter the flip. Leaving NEW_ONLY sets PostgreSQL\n'behind': reads go back below 100% only after\nreconcile + a PASS that started switch-propagation\n(30 s, V15) after it was written again.\nWhile deleted: only NEW_ONLY until a restore.", "note"),
    },
    "edges": [("old", "do", "", "both"), ("do", "dn", "", "both"), ("dn", "no", "window + PASS", "", None, (0, -36)),
              ("no", "dn", "behind: reconcile + PASS", "dash red", [(610, 116), (445, 116)], (0, 10)),
              ("no", "snap", "after 30 s"), ("snap", "del", "same rows"), ("del", "rest", "", "dash"),
              ("del", "purge", "after retention"), ("rest", "dn", "then reconcile + PASS", "dash", None, (52, 0))],
}

DIAGRAMS["seq_event"] = {
    "actors": ["Kafka", "EntitlementEventProcessor", "DualWriteEntitlementRepository", "PostgreSQL", "ScyllaDB", "OutboxRelay"],
    "steps": [
        ("->", "Kafka", "EntitlementEventProcessor", "orders.placed (key = userId)"),
        ("alt", "user not known yet (I1)"),
        ("note", ("Kafka", "DualWriteEntitlementRepository"), "UserNotYetKnownException: orders.placed.retry, then orders.placed.dlt"),
        ("else", "duplicate event (I1)"),
        ("->", "EntitlementEventProcessor", "PostgreSQL", "INSERT processed_events ON CONFLICT: 0 rows, skip"),
        ("end",),
        ("note", ("EntitlementEventProcessor", "DualWriteEntitlementRepository"), "strategy = WriteStrategySwitch.current(), read ONCE per event"),
        ("->", "EntitlementEventProcessor", "DualWriteEntitlementRepository", "find(user, strategy): from the source of truth"),
        ("alt", "older version (out of order)"),
        ("note", ("EntitlementEventProcessor", "PostgreSQL"), "STALE; under DUAL_NEW_PRIMARY catchUpOld copies ScyllaDB's row to PostgreSQL if newer"),
        ("else", "OLD_ONLY / DUAL_OLD_PRIMARY"),
        ("->", "DualWriteEntitlementRepository", "PostgreSQL", "upsertIfNewer + INSERT entitlement_outbox (same tx)"),
        ("->", "DualWriteEntitlementRepository", "ScyllaDB", "after commit: upsertAsync (USING TIMESTAMP version)"),
        ("note", ("ScyllaDB", "OutboxRelay"), "failed / down / crash: row stays owed; relay retries"),
        ("->", "OutboxRelay", "ScyllaDB", "claimDue (SKIP LOCKED), deliver, back off"),
        ("else", "DUAL_NEW_PRIMARY / NEW_ONLY"),
        ("->", "DualWriteEntitlementRepository", "ScyllaDB", "upsert first (sync, must succeed)"),
        ("->", "DualWriteEntitlementRepository", "PostgreSQL", "then upsertIfNewer (DUAL_NEW_PRIMARY only)"),
        ("note", ("DualWriteEntitlementRepository", "ScyllaDB"), "any failure: tx rolls back (dedupe row too); Kafka redelivers; rewrite is a no-op"),
        ("end",),
        ("-->", "EntitlementEventProcessor", "Kafka", "commit; evict the user's cache key; offset committed"),
    ],
}

DIAGRAMS["seq_read"] = {
    "actors": ["Client", "CachingEntitlementReader", "ReadCutover", "Redis / Dragonfly", "PostgreSQL", "ScyllaDB"],
    "steps": [
        ("->", "Client", "CachingEntitlementReader", "evaluate: find(userId), once per request"),
        ("->", "CachingEntitlementReader", "ReadCutover", "storeFor(user): strategy first, then hash bucket"),
        ("->", "CachingEntitlementReader", "Redis / Dragonfly", "GET ent:v1:<u> or ent:scylla:v1:<u> on the user's tier"),
        ("alt", "hit / negative hit (I1)"),
        ("-->", "Redis / Dragonfly", "CachingEntitlementReader", "entitlement or __absent__"),
        ("else", "miss (single-flight per store and user)"),
        ("->", "CachingEntitlementReader", "ReadCutover", "load(user, store)"),
        ("->", "ReadCutover", "ScyllaDB", "find(user, 50 ms)  [store = SCYLLA]"),
        ("alt", "timeout / not connected / error"),
        ("->", "ReadCutover", "PostgreSQL", "fallback (counted), only while PostgreSQL is written"),
        ("note", ("ReadCutover", "ScyllaDB"), "NEW_ONLY: nothing to fall back to: NewStoreUnavailableException, 503"),
        ("end",),
        ("note", ("ReadCutover", "ScyllaDB"), "shadow on + both written: StoreShadow reads the other store in background"),
        ("-->", "ReadCutover", "CachingEntitlementReader", "Optional<Entitlement>"),
        ("->", "CachingEntitlementReader", "Redis / Dragonfly", "SET on the read tier, then on the other written tier"),
        ("end",),
        ("-->", "CachingEntitlementReader", "Client", "priced by RulesEngine (I1): 200"),
    ],
}

DIAGRAMS["seq_backfill"] = {
    "actors": ["BackfillJob", "SourcePager", "RateLimiter", "ScyllaDB", "CheckpointStore"],
    "steps": [
        ("->", "BackfillJob", "CheckpointStore", "claim(job, run): LWT owner = this run; resume from safe_key"),
        ("loop", "every page"),
        ("->", "BackfillJob", "SourcePager", "page(afterKey, 1000): keyset on the primary key"),
        ("->", "BackfillJob", "RateLimiter", "acquire(rows): 20,000 rows/s"),
        ("->", "BackfillJob", "ScyllaDB", "upsertAsync each row, USING TIMESTAMP version"),
        ("alt", "a write fails"),
        ("->", "BackfillJob", "ScyllaDB", "retry the whole page, 200 ms x 2^n, 5 attempts, then stop"),
        ("end",),
        ("->", "BackfillJob", "CheckpointStore", "save(last, safe): IF owner = this run"),
        ("note", ("BackfillJob", "CheckpointStore"), "safe = newest position >= durability-window (15 s) old"),
        ("end",),
        ("alt", "second owner took the job"),
        ("-->", "CheckpointStore", "BackfillJob", "save not applied: fenced, stop"),
        ("else", "store crashed (acknowledged writes lost)"),
        ("note", ("BackfillJob", "CheckpointStore"), "the next run resumes from safe_key and re-copies ~15 s of pages: a no-op for rows that survived"),
        ("else", "SIGTERM"),
        ("note", ("BackfillJob", "CheckpointStore"), "finish this page, checkpoint, RESULT line, exit"),
        ("end",),
    ],
}

DIAGRAMS["seq_parity"] = {
    "actors": ["ParityScan", "OldStoreReader", "ParityComparer", "ScyllaDB", "RecheckQueue"],
    "steps": [
        ("sep", "pass 1: PostgreSQL to ScyllaDB (keyset pages of 1,000)"),
        ("->", "ParityScan", "OldStoreReader", "page of rows"),
        ("->", "ParityScan", "ParityComparer", "fromOld(rows): look each up"),
        ("->", "ParityComparer", "ScyllaDB", "findAsync(user) per row"),
        ("note", ("ParityScan", "ParityComparer"), "RowComparison: MISSING / STALE / NEWER / SAME_VERSION_DIFFERENT / INVALID_IN_NEW"),
        ("sep", "pass 2: ScyllaDB to PostgreSQL (driver paging state)"),
        ("->", "ParityScan", "ScyllaDB", "every row"),
        ("->", "ParityScan", "OldStoreReader", "find(keys) in batches: MISSING_IN_OLD"),
        ("sep", "recheck"),
        ("->", "ParityScan", "RecheckQueue", "offer(suspect): due after recheck-delay (10 s)"),
        ("alt", "queue full"),
        ("note", ("ParityScan", "RecheckQueue"), "counted unchecked: the scan FAILS"),
        ("end",),
        ("->", "ParityScan", "ParityComparer", "recheck(keys): both stores again"),
        ("alt", "equal now"),
        ("note", ("ParityScan", "ParityComparer"), "transient (a write was in flight)"),
        ("else", "still different"),
        ("note", ("ParityScan", "ParityComparer"), "confirmed mismatch, under its class at the recheck"),
        ("end",),
        ("note", ("ParityScan", "RecheckQueue"), "PASS = 0 confirmed + 0 unchecked: exit 0, row in parity_scan_runs (db clock)"),
    ],
}

DIAGRAMS["write_skew"] = {
    "actors": ["Transaction A", "migration_settings row", "feature_flags row", "Transaction B"],
    "steps": [
        ("note", ("Transaction A", "Transaction B"), "start: DUAL_NEW_PRIMARY, new-store-reads 100%, safety window passed"),
        ("->", "Transaction A", "migration_settings row", "UPDATE strategy = NEW_ONLY"),
        ("->", "Transaction A", "feature_flags row", "guard: SELECT rollout_pct ... FOR SHARE (100: OK)"),
        ("->", "Transaction B", "feature_flags row", "UPDATE rollout_pct = 50"),
        ("->", "Transaction B", "migration_settings row", "guard: SELECT strategy FOR SHARE: WAITS (A holds the row)"),
        ("->", "Transaction A", "migration_settings row", "COMMIT"),
        ("-->", "migration_settings row", "Transaction B", "lock granted; reads NEW_ONLY"),
        ("note", ("feature_flags row", "Transaction B"), "refused: PostgreSQL is not written under NEW_ONLY"),
        ("note", ("Transaction A", "Transaction B"), "without FOR SHARE both checks pass on old values: NEW_ONLY with 50% of reads on an unwritten store"),
    ],
}

DIAGRAMS["cache_move"] = {
    "font": 9.4,
    "boxes": {
        "a": (10, 20, 150, 56, "REDIS_ONLY\nDragonfly REPLICAOF Redis\n(warms with real keys)", "svc"),
        "b": (185, 20, 150, 56, "kv.py compare:\nevery key, type, value, TTL\n(wait for master_replid)", "newsvc"),
        "c": (360, 20, 150, 56, "BOTH (SET LOCAL\ncache.target_fresh = replica)\nthen REPLICAOF NO ONE", "newsvc"),
        "d": (535, 20, 135, 56, "reads by hash:\ncache-dragonfly-reads\n1 → 10 → 50 → 100%", "newsvc"),
        "e": (535, 120, 135, 56, "DRAGONFLY_ONLY\n(only at 100%, after\na traffic cycle)", "newsvc"),
        "r": (360, 120, 150, 56, "rollback: reads 0%\nRedis stayed warm and\ncurrent (fills + evictions)", "warn"),
        "n": (10, 110, 325, 70, "Why not keep replicating? Replication is one-way:\nRedis cannot follow a Dragonfly master (PSYNC, SYNC\nunknown). Under BOTH the service fills and evicts both\ntiers itself, synchronously.", "note"),
    },
    "edges": [("a", "b", ""), ("b", "c", ""), ("c", "d", ""), ("d", "e", ""), ("d", "r", "", "dash red")],
}

DIAGRAMS["decommission"] = {
    "actors": ["Operator", "migration-toolkit", "PostgreSQL (guards)", "Snapshot file"],
    "steps": [
        ("->", "Operator", "PostgreSQL (guards)", "DUAL_NEW_PRIMARY (the flip); wait flip-safety-window"),
        ("->", "Operator", "migration-toolkit", "parity-scan (PASS, started after the flip)"),
        ("->", "Operator", "PostgreSQL (guards)", "NEW_ONLY: accepted; behind_since set"),
        ("->", "migration-toolkit", "PostgreSQL (guards)", "decommission-snapshot: REPEATABLE READ, COPY out"),
        ("->", "migration-toolkit", "Snapshot file", "gzip CSV, fsync, atomic move, SHA-256"),
        ("->", "migration-toolkit", "PostgreSQL (guards)", "load the FILE into a temp table: counts + EXCEPT ALL"),
        ("note", ("migration-toolkit", "PostgreSQL (guards)"), "only then INSERT old_store_snapshots (times, retention set by the database)"),
        ("->", "migration-toolkit", "PostgreSQL (guards)", "decommission-delete --decommission.snapshot-id=N"),
        ("note", ("migration-toolkit", "Snapshot file"), "re-hash file; lock; newest snapshot?; file = table again; TRUNCATE"),
        ("alt", "restore (until the purge)"),
        ("->", "migration-toolkit", "PostgreSQL (guards)", "decommission-restore: COPY back, clear deleted_at"),
        ("note", ("Operator", "PostgreSQL (guards)"), "then DUAL_NEW_PRIMARY, reconcile, PASS: reads may leave 100%"),
        ("else", "after retain_until (30 days)"),
        ("->", "migration-toolkit", "Snapshot file", "decommission-purge: delete the file; no way back"),
        ("end",),
    ],
}
