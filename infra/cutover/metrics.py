#!/usr/bin/env python3
"""Read cutover drill (Initiative 2, Phase 6): what happened in discount-service between two metric snapshots.

  metrics.py snap <url> <file>          save /actuator/prometheus text
  metrics.py window <before> <after>    one RESULT line for the window: reads per store, the share served by ScyllaDB,
                                        store-read p50/p99 per store (from the histogram buckets, as Prometheus'
                                        histogram_quantile interpolates them), fallbacks, shadow comparisons and
                                        mismatches by class and outcome, cache hits and misses, and (I2 Phase 8)
                                        the evaluate request's count and p50/p99/p99.9, server side
  metrics.py cache-window <before> <after>   the same for the cache tiers (I2 Phase 7, infra/dragonfly/switch_drill.sh):
                                        lookups per tier, the share read from Dragonfly, cache results and miss ratio,
                                        failed writes per tier, HTTP 5xx
  metrics.py value <url> <metric> [label=value ...]   the summed value of one metric now (for polling)

Standard library only. Values are deltas over the window; the numbers come from the app's own counters.
"""
import re
import sys
import urllib.request

LINE = re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{(.*)\})?\s+(\S+)')
LABEL = re.compile(r'(\w+)="((?:[^"\\]|\\.)*)"')


def parse(text):
    series = {}
    for line in text.splitlines():
        if not line or line.startswith('#'):
            continue
        m = LINE.match(line)
        if not m:
            continue
        labels = tuple(sorted(LABEL.findall(m.group(3) or '')))
        try:
            series[(m.group(1), labels)] = float(m.group(4))
        except ValueError:
            pass
    return series


def fetch(url):
    with urllib.request.urlopen(url, timeout=10) as r:
        return r.read().decode()


def total(series, name, **want):
    return sum(v for (n, labels), v in series.items()
               if n == name and all(dict(labels).get(k) == w for k, w in want.items()))


def delta(before, after, name, **want):
    return total(after, name, **want) - total(before, name, **want)


def quantile(before, after, name, q, **want):
    """histogram_quantile over the window's bucket deltas (linear inside a bucket); None without observations."""
    buckets = {}
    for (n, labels), v in after.items():
        d = dict(labels)
        if n != name + '_bucket' or any(d.get(k) != w for k, w in want.items()):
            continue
        le = float('inf') if d['le'] == '+Inf' else float(d['le'])
        buckets[le] = buckets.get(le, 0.0) + v - before.get((n, labels), 0.0)
    if not buckets:
        return None
    bounds = sorted(buckets)
    count = buckets[bounds[-1]]
    if count <= 0:
        return None
    rank, lower, below = q * count, 0.0, 0.0
    for b in bounds:
        if buckets[b] >= rank:
            if b == float('inf'):
                return lower
            inside = buckets[b] - below
            return lower + (b - lower) * ((rank - below) / inside if inside > 0 else 1.0)
        lower, below = b, buckets[b]
    return lower


def ms(v):
    return 'n/a' if v is None else f'{v * 1000:.2f}'


def window(before, after):
    pg = delta(before, after, 'entitlement_store_read_seconds_count', store='postgres')
    sc = delta(before, after, 'entitlement_store_read_seconds_count', store='scylla')
    parts = [f'reads_postgres={pg:.0f}', f'reads_scylla={sc:.0f}',
             f'scylla_share={(sc / (pg + sc) * 100 if pg + sc else 0):.2f}%']
    for store in ('postgres', 'scylla'):
        for q in (0.5, 0.99):
            parts.append(f'{store}_p{int(q * 100)}_ms={ms(quantile(before, after, "entitlement_store_read_seconds", q, store=store))}')
    for reason in ('not_connected', 'error'):
        parts.append(f'fallback_{reason}={delta(before, after, "entitlement_store_read_fallbacks_total", reason=reason):.0f}')
    parts.append(f'shadow_comparisons={delta(before, after, "entitlement_read_shadow_comparisons_total"):.0f}')
    mism = {}
    for (n, labels), v in after.items():
        if n == 'entitlement_read_shadow_mismatch_total':
            d = dict(labels)
            x = v - before.get((n, labels), 0.0)
            if x:
                mism[f'{d["difference"]}/{d["outcome"]}'] = x
    parts.append('shadow_mismatches=[' + ','.join(f'{k}={v:.0f}' for k, v in sorted(mism.items())) + ']')
    parts.append(f'shadow_errors={delta(before, after, "entitlement_read_shadow_errors_total"):.0f}')
    parts.append(f'shadow_skipped={delta(before, after, "entitlement_read_shadow_skipped_total"):.0f}')
    for result in ('hit', 'miss', 'negative_hit', 'error'):
        parts.append(f'cache_{result}={delta(before, after, "entitlement_cache_total", result=result):.0f}')
    parts.append(f'http_5xx={delta(before, after, "http_server_requests_seconds_count", outcome="SERVER_ERROR"):.0f}')
    # I2 Phase 8: the whole evaluate request, server side (all outcomes; the histogram is per status, summed here)
    ev = dict(uri='/v1/discounts/evaluate')
    parts.append(f'evaluate={delta(before, after, "http_server_requests_seconds_count", **ev):.0f}')
    for q in (0.5, 0.99, 0.999):
        parts.append(f'evaluate_p{str(q * 100).rstrip("0").rstrip(".").replace(".", "")}_ms='
                     f'{ms(quantile(before, after, "http_server_requests_seconds", q, **ev))}')
    return 'RESULT window ' + ' '.join(parts)


def cache_window(before, after):
    redis = delta(before, after, 'entitlement_cache_tier_lookups_total', tier='redis')
    df = delta(before, after, 'entitlement_cache_tier_lookups_total', tier='dragonfly')
    results = {r: delta(before, after, 'entitlement_cache_total', result=r)
               for r in ('hit', 'negative_hit', 'miss', 'error', 'write_error', 'evict_error')}
    loads = results['hit'] + results['negative_hit'] + results['miss'] + results['error']
    parts = [f'lookups_redis={redis:.0f}', f'lookups_dragonfly={df:.0f}',
             f'dragonfly_share={(df / (redis + df) * 100 if redis + df else 0):.2f}%']
    parts += [f'cache_{r}={v:.0f}' for r, v in results.items()]
    parts.append(f'miss_ratio={(results["miss"] / loads if loads else 0):.3f}')
    for tier in ('redis', 'dragonfly'):
        for op in ('put', 'evict'):
            parts.append(f'tier_error_{tier}_{op}={delta(before, after, "entitlement_cache_tier_errors_total", tier=tier, op=op):.0f}')
    parts.append(f'http_5xx={delta(before, after, "http_server_requests_seconds_count", outcome="SERVER_ERROR"):.0f}')
    return 'RESULT cache-window ' + ' '.join(parts)


def main(argv):
    if argv[1] == 'snap':
        with open(argv[3], 'w') as f:
            f.write(fetch(argv[2]))
    elif argv[1] == 'window':
        print(window(parse(open(argv[2]).read()), parse(open(argv[3]).read())))
    elif argv[1] == 'cache-window':
        print(cache_window(parse(open(argv[2]).read()), parse(open(argv[3]).read())))
    elif argv[1] == 'value':
        want = dict(a.split('=', 1) for a in argv[4:])
        print(f'{total(parse(fetch(argv[2])), argv[3], **want):.0f}')
    else:
        raise SystemExit(__doc__)


if __name__ == '__main__':
    main(sys.argv)
