"""Diagram sources for the study book, and a small SVG renderer for them (standard library only).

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
        parts.append(shape + _text(x + w / 2, y + h / 2 + (3 if style == "store" else 0), label, 10.5, "bold"))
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
            y += 12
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

DIAGRAMS["components"] = {
    # columns A x=10 w=110 | B x=180 w=165 | C x=430 w=120 | D x=575 w=100; rows every 80 px; lanes between columns
    "boxes": {
        "page": (10, 20, 110, 44, "Catalog / page\nview (caller)", "ext"),
        "api": (180, 20, 165, 44, "DiscountController\nEvaluationService, RulesEngine", "svc"),
        "exp": (575, 20, 100, 44, "ExperimentService\nExposureLogger", "svc"),
        "router": (180, 100, 165, 44, "ReadPathRouter\n(feature flag, shadow)", "svc"),
        "redis": (430, 100, 120, 44, "Redis\nentitlement cache", "store"),
        "legacy": (180, 180, 165, 44, "Legacy order service\n(SIMULATED, slow)", "ext"),
        "pg": (430, 180, 120, 206, "PostgreSQL\nsource of truth", "store"),
        "checkout": (10, 260, 110, 44, "Checkout\nclient", "ext"),
        "redeem": (180, 260, 165, 44, "RedemptionController\nRedemptionService", "svc"),
        "consumer": (180, 340, 165, 44, "OrderEventListener\nEntitlementEventProcessor", "svc"),
        "prom": (575, 340, 100, 44, "Prometheus\n+ Grafana", "infra"),
        "orders": (10, 420, 110, 44, "Order service\n(produces events)", "ext"),
        "kafka": (180, 420, 165, 44, "Kafka\norders.placed", "infra"),
    },
    "edges": [
        ("page", "api", "evaluate"),
        ("api", "exp", "bucket + override", "", None, (0, -8)),
        ("api", "router", "entitlement?", "", None, (34, 0)),
        ("router", "redis", "precomputed"),
        ("router", "legacy", "legacy share", "dash", None, (34, 0)),
        ("redis", "pg", "miss", "dash", None, (18, 0)),
        ("checkout", "redeem", "redeem"),
        ("redeem", "pg", "key, budget", "", None, (0, -8)),
        ("consumer", "pg", "dedupe, upsert", "", None, (0, -8)),
        ("orders", "kafka", "key = userId"),
        ("kafka", "consumer", "poll", "", None, (20, 0)),
        ("exp", "pg", "exposure_log", "dash", [(625, 283)], (0, 0)),
    ],
}

DIAGRAMS["read_write"] = {
    "groups": [(10, 10, 660, 120, "READ PATH: every page view, about 40 items, must answer in milliseconds"),
               (10, 150, 660, 110, "WRITE PATH: only when an order changes; asynchronous, at least once")],
    "boxes": {
        "r1": (30, 50, 120, 50, "evaluate request\n(userId, 40 items)", "ext"),
        "r2": (190, 50, 120, 50, "one entitlement\nlookup", "svc"),
        "r3": (350, 50, 120, 50, "Redis hit\n(or PG on miss)", "store"),
        "r4": (510, 50, 140, 50, "rules from JVM memory\nprice all 40 items", "svc"),
        "w1": (30, 190, 120, 50, "order placed /\ncancelled / refunded", "ext"),
        "w2": (190, 190, 120, 50, "orders.placed\n(Kafka, keyed by user)", "infra"),
        "w3": (350, 190, 120, 50, "one transaction:\ndedupe + upsert", "store"),
        "w4": (510, 190, 140, 50, "evict the Redis key\nafter commit", "svc"),
    },
    "edges": [("r1", "r2", ""), ("r2", "r3", ""), ("r3", "r4", ""),
              ("w1", "w2", ""), ("w2", "w3", ""), ("w3", "w4", ""),
              ("w4", "r3", "next read reloads", "dash")],
}

DIAGRAMS["program_flow"] = {
    "boxes": {
        "start": (250, 6, 180, 34, "Spring Boot starts", "plain"),
        "fly": (250, 58, 180, 34, "Flyway: V1..V7 migrations", "store"),
        "warm": (250, 110, 180, 40, "Beans: rule cache, flag cache,\nexperiment catalog, Kafka listener", "svc"),
        "ready": (250, 168, 180, 34, "readiness UP: take traffic", "plain"),
        "req": (20, 230, 200, 40, "HTTP evaluate\n(CorrelationIdFilter, validation)", "svc"),
        "redeem": (240, 230, 200, 40, "HTTP redeem\n(Idempotency-Key)", "svc"),
        "event": (460, 230, 200, 40, "Kafka orders.placed\n(listener thread)", "infra"),
        "q1": (20, 290, 200, 46, "flag: precomputed or legacy?\nexperiment: bucket + override", "svc"),
        "q2": (240, 290, 200, 46, "claim key (INSERT redemption)\nthen reserve budget", "svc"),
        "q3": (460, 290, 200, 46, "dedupe (processed_events)\nupsert if version newer", "svc"),
        "r1": (20, 356, 200, 46, "entitlement: Redis, PG on miss\n(single-flight, negative cache)", "store"),
        "r2": (240, 356, 200, 46, "SQL conditional UPDATE\nor Redis Lua (Option B)", "store"),
        "r3": (460, 356, 200, 46, "commit, then evict Redis key;\nack offset", "store"),
        "o1": (20, 422, 200, 40, "RulesEngine plan: price 40 items\nresponse + exposure (async)", "svc"),
        "o2": (240, 422, 200, 40, "201 created / 200 replay /\n409 / 422 / 404", "svc"),
        "o3": (460, 422, 200, 40, "failure: retry topic (delay),\nthen orders.placed.dlt", "warn"),
        "shut": (250, 484, 180, 34, "SIGTERM: graceful shutdown", "plain"),
    },
    "edges": [("start", "fly", ""), ("fly", "warm", ""), ("warm", "ready", ""),
              ("ready", "req", "", "elbow"), ("ready", "redeem", ""), ("ready", "event", "", "elbow"),
              ("req", "q1", ""), ("q1", "r1", ""), ("r1", "o1", ""),
              ("redeem", "q2", ""), ("q2", "r2", ""), ("r2", "o2", ""),
              ("event", "q3", ""), ("q3", "r3", ""), ("r3", "o3", "on error", "dash red")],
}

DIAGRAMS["seq_evaluate"] = {
    "actors": ["Client", "DiscountController", "EvaluationService", "CachingEntitlementReader", "Redis", "PostgreSQL"],
    "steps": [
        ("->", "Client", "DiscountController", "POST /v1/discounts/evaluate"),
        ("self", "DiscountController", "@Valid + @ValidItems (400 problem+json if invalid)"),
        ("->", "DiscountController", "EvaluationService", "evaluate(request)"),
        ("->", "EvaluationService", "CachingEntitlementReader", "find(userId)  [once per request]"),
        ("->", "CachingEntitlementReader", "Redis", "GET ent:v1:<userId>"),
        ("alt", "cache hit"),
        ("-->", "Redis", "CachingEntitlementReader", "entitlement JSON"),
        ("else", "negative hit"),
        ("-->", "Redis", "CachingEntitlementReader", "\"__absent__\" (new user, 30 s TTL)"),
        ("else", "miss (single-flight: one loader per key)"),
        ("-->", "Redis", "CachingEntitlementReader", "nil"),
        ("->", "CachingEntitlementReader", "PostgreSQL", "SELECT ... FROM entitlements"),
        ("-->", "PostgreSQL", "CachingEntitlementReader", "row or nothing"),
        ("->", "CachingEntitlementReader", "Redis", "SET value (10 min ± 20%) or __absent__ (30 s ± 20%)"),
        ("else", "Redis error or timeout (100 ms)"),
        ("->", "CachingEntitlementReader", "PostgreSQL", "fall back to the database; no write-back"),
        ("end",),
        ("-->", "CachingEntitlementReader", "EvaluationService", "Optional<Entitlement>"),
        ("self", "EvaluationService", "RulesEngine.plan(rules, now), price 40 items"),
        ("-->", "DiscountController", "Client", "200 {items:[...], experiment}"),
    ],
}

DIAGRAMS["seq_event"] = {
    "actors": ["Order service", "Kafka", "OrderEventListener", "EntitlementEventProcessor", "PostgreSQL", "Redis"],
    "steps": [
        ("->", "Order service", "Kafka", "orders.placed (key = userId)"),
        ("->", "Kafka", "OrderEventListener", "onMessage(record)"),
        ("->", "OrderEventListener", "EntitlementEventProcessor", "process(change)  [@Transactional]"),
        ("alt", "user not known yet"),
        ("-->", "EntitlementEventProcessor", "OrderEventListener", "UserNotYetKnownException"),
        ("->", "OrderEventListener", "Kafka", "orders.placed.retry (delay 5 s), up to 4 attempts"),
        ("->", "OrderEventListener", "Kafka", "then orders.placed.dlt (+ kafka_exception-message)"),
        ("else", "duplicate event"),
        ("->", "EntitlementEventProcessor", "PostgreSQL", "INSERT processed_events ... ON CONFLICT DO NOTHING"),
        ("-->", "PostgreSQL", "EntitlementEventProcessor", "0 rows: skip (already applied)"),
        ("else", "new event"),
        ("->", "EntitlementEventProcessor", "PostgreSQL", "INSERT processed_events (1 row)"),
        ("->", "EntitlementEventProcessor", "PostgreSQL", "UPSERT entitlements WHERE version < new"),
        ("note", ("EntitlementEventProcessor", "PostgreSQL"), "older version arriving late: 0 rows updated, counted 'stale'"),
        ("->", "EntitlementEventProcessor", "PostgreSQL", "COMMIT"),
        ("->", "EntitlementEventProcessor", "Redis", "afterCommit: DEL ent:v1:<userId>"),
        ("end",),
        ("-->", "OrderEventListener", "Kafka", "listener returns: offset committed (ack-mode record)"),
        ("note", ("Kafka", "OrderEventListener"), "malformed payload: InvalidEventException, straight to orders.placed.dlt"),
    ],
}

DIAGRAMS["seq_redeem"] = {
    "actors": ["Client", "RedemptionController", "RedemptionService", "PostgreSQL", "Redis (Option B)"],
    "steps": [
        ("->", "Client", "RedemptionController", "POST /v1/redemptions + Idempotency-Key"),
        ("->", "RedemptionController", "RedemptionService", "redeem(command)"),
        ("->", "RedemptionService", "PostgreSQL", "BEGIN; INSERT redemptions (idempotency_key UNIQUE)"),
        ("alt", "key already used"),
        ("-->", "PostgreSQL", "RedemptionService", "unique violation (or waits for the racing tx)"),
        ("->", "RedemptionService", "PostgreSQL", "SELECT the stored redemption"),
        ("-->", "RedemptionController", "Client", "same body: 200 + Idempotent-Replayed / else 409"),
        ("else", "Option A: SQL ledger (default)"),
        ("->", "RedemptionService", "PostgreSQL", "UPSERT user_campaign_spend WHERE spent + amt <= cap"),
        ("->", "RedemptionService", "PostgreSQL", "UPDATE campaigns ... WHERE budget_remaining >= amt"),
        ("note", ("RedemptionService", "PostgreSQL"), "0 rows: ROLLBACK, 422 USER_CAP_EXCEEDED / INSUFFICIENT_BUDGET"),
        ("->", "RedemptionService", "PostgreSQL", "COMMIT: 201 Created"),
        ("else", "Option B: Redis ledger"),
        ("->", "RedemptionService", "Redis (Option B)", "run reserve.lua (check + decrement, atomic)"),
        ("->", "RedemptionService", "PostgreSQL", "COMMIT the redemption row"),
        ("note", ("RedemptionService", "Redis (Option B)"), "commit fails: release.lua gives the reservation back"),
        ("end",),
    ],
}

DIAGRAMS["experiment_rollout"] = {
    "groups": [(10, 10, 325, 330, "EXPERIMENT (Phase 6)"), (345, 10, 325, 330, "ROLLOUT (Phase 7)")],
    "boxes": {
        "e1": (30, 40, 285, 40, "bucket = murmur3_x86_32(userId + \"|\" + experimentId)\nunsigned, mod 100", "svc"),
        "e2": (30, 100, 285, 40, "bucket < traffic_pct ?  (no: no experiment, no exposure)", "svc"),
        "e3": (30, 160, 285, 40, "variant = the one owning the bucket range\n(weights 50/50 → 0-49, 50-99)", "svc"),
        "e4": (30, 220, 285, 40, "apply the variant's rule overrides\n(e.g. first-order percent 25)", "svc"),
        "e5": (30, 280, 285, 40, "ExposureLogger: one row per (user, experiment),\nasync, deduped, ON CONFLICT DO NOTHING", "store"),
        "f1": (365, 40, 285, 40, "feature_flags row 'precomputed-read-path'\n(cached 5 s per instance)", "store"),
        "f2": (365, 100, 285, 40, "Bucketing.bucket(userId, flagKey) < rollout_pct ?", "svc"),
        "f3": (365, 160, 135, 40, "yes: PRECOMPUTED\n(Redis / PostgreSQL)", "svc"),
        "f4": (515, 160, 135, 40, "no: LEGACY\n(slow order service)", "ext"),
        "f5": (515, 220, 135, 50, "shadow on: compute\nprecomputed in the\nbackground, compare", "svc"),
        "f6": (365, 280, 285, 40, "discount_shadow_mismatch_total{reason, cause}\nrollout_pct = 0 is the kill switch", "warn"),
    },
    "edges": [("e1", "e2", ""), ("e2", "e3", "yes"), ("e3", "e4", ""), ("e4", "e5", ""),
              ("f1", "f2", ""), ("f2", "f3", ""), ("f2", "f4", ""), ("f4", "f5", ""), ("f5", "f6", "mismatch")],
}

DIAGRAMS["kafka_topology"] = {
    "boxes": {
        "p": (10, 60, 120, 44, "producer\n(order service)", "ext"),
        "main": (170, 60, 130, 44, "orders.placed\n3 partitions", "infra"),
        "lis": (340, 60, 150, 44, "OrderEventListener\n(group discount-service)", "svc"),
        "db": (530, 60, 140, 44, "PostgreSQL\n(one transaction)", "store"),
        "retry": (340, 150, 150, 44, "orders.placed.retry\n(5 s delay, same interval)", "infra"),
        "dlt": (340, 230, 150, 44, "orders.placed.dlt\n+ exception headers", "warn"),
        "dlh": (530, 230, 140, 44, "@DltHandler onDeadLetter\n(log + count)", "svc"),
    },
    "edges": [("p", "main", "key = userId"), ("main", "lis", "poll"), ("lis", "db", "commit, then ack"),
              ("lis", "retry", "retryable error", "dash"), ("retry", "lis", "", "dash", [(470, 150), (470, 104)]),
              ("retry", "dlt", "attempts used (4)", "dash red"), ("lis", "dlt", "invalid payload", "dash red",
               [(320, 82), (320, 252)]), ("dlt", "dlh", "")],
}
