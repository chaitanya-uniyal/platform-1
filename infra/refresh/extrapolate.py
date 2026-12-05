# Initiative 3a, Phase 8: the x20 EXTRAPOLATION in docs/data/i3a-phase-8-capacity-2026-12-05.txt section 5 (python3
# infra/refresh/extrapolate.py). Inputs are measured worker times at 5,000,000 users; outputs are not measurements.
X = 20
PLAN = 16.4                     # median plan_s, 39 plans
CHANGED = 1_237_207             # rows a 25% SYNTHETIC rule change makes the cycle rewrite
READ = {                        # unchanged cycles, worker time (RESULT wall_ms), 8 workers
    "2 cores, JVM on host": 14.495,
    "2 cores, JVM in network": 10.184,
    "8 cores, JVM in network": 6.168,
}
WRITE = {                       # rows/s of a 25% cycle (its worker time includes reading everyone)
    "2 cores unthrottled": CHANGED / 27.711,
    "8 cores unthrottled": CHANGED / 14.491,
    "throttle cap, 1 process": 10_000.0,
}


def mins(s):
    return f"{s:7.0f} s = {s / 60:6.1f} min"


print("EXTRAPOLATION (x20; not measured)                     at 5M (measured)    at 100M")
print(f"  planning                                          {PLAN:7.1f} s        {mins(PLAN * X)}")
for k, v in READ.items():
    print(f"  unchanged cycle, {k:32s} {v:7.1f} s        {mins(v * X)}")
for share in (0.01, 0.25, 1.0):
    for k, r in WRITE.items():
        n = 100_000_000 * share
        print(f"  {share * 100:3.0f}% of users change, {k:25s} {n / X / r:7.1f} s        {mins(n / r)}")
print(f"  old job (every user, one stream)                  {137:7.1f} s        {mins(137 * X)}")
print(f"  full verify_cycle.sql                             {10.33:7.1f} s        {mins(10.33 * X)}")
print("  WAL: 696-909 MB per 1,237,207 changed rows (560-735 B per row): a 25% change at 100M = 14-18 GB;")
print("       the old job writes 3.2-3.4 GB per run here = 64-68 GB per run at 100M")
print()
print("EXTRAPOLATION, a whole cycle at 100M (planning + work), one process:")
cases = (
    ("no rule change, 2 cores (JVM on host)", READ["2 cores, JVM on host"] * X),
    ("no rule change, 8 cores (JVM in network)", READ["8 cores, JVM in network"] * X),
    ("25% change at the throttle cap", 25_000_000 / WRITE["throttle cap, 1 process"]),
    ("25% change unthrottled, 8 cores", 25_000_000 / WRITE["8 cores unthrottled"]),
    ("100% change at the throttle cap", 100_000_000 / WRITE["throttle cap, 1 process"]),
)
for label, work in cases:
    t = PLAN * X + work
    print(f"  {label:42s} {mins(t)} = {t / 3600:5.2f} h; planning {PLAN * X / t * 100:4.0f}% of it; "
          f"of a 24 h interval {t / 86400 * 100:5.1f}%, of a 1 h interval {t / 3600 * 100:6.1f}%")
