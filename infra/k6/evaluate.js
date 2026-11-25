// Phase 8 load test for POST /v1/discounts/evaluate. Run through infra/load/run.sh (it resets state first and
// collects server-side numbers afterwards); every parameter is an environment variable (-e NAME=value).
//
// Traffic model (SYNTHETIC):
// - Open model: requests ARRIVE at a set rate whatever the service does (arrival-rate executors). A closed model
//   (N users in a loop) sends less when the service slows down, which hides queueing and understates p99
//   ("coordinated omission"). A request k6 could not start in time is counted in dropped_iterations; any run with
//   dropped iterations is not a valid latency number.
// - Users: 'lt-<k>', k drawn from Zipf(USERS, ZIPF_S); the seed (infra/load/seed.sql) creates the same IDs.
// - Pages: 1,000 pre-built pages of 40 distinct products from a 10,000-product catalog, prices x.99 (so HALF_UP
//   rounding is exercised); a quarter of the pages contain promo-sku-1 (the seeded 30% campaign).
// - Every request carries an X-Correlation-Id, as a request from an upstream service would.
//
// MODE=steady: a warm-up scenario at RATE for WARMUP, then the measured scenario at RATE for DURATION; the numbers
//              that count are the {scenario:measure} ones.
// MODE=ramp:   ramping-arrival-rate through STAGES ("rate:duration,..."), to find the rate where latency or errors
//              break; read it step by step from Prometheus/Grafana.
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import { zipfSampler } from './lib/zipf.js';

const BASE_URL = __ENV.BASE_URL || 'http://app:8080';
const USERS = int('USERS', 1000000);
const ZIPF_S = parseFloat(__ENV.ZIPF_S || '1.0');
const MODE = __ENV.MODE || 'steady';
const RATE = int('RATE', 500);
const WARMUP = __ENV.WARMUP || '60s';
const DURATION = __ENV.DURATION || '120s';
const STAGES = __ENV.STAGES || '500:20s,500:40s,1000:20s,1000:40s,2000:20s,2000:40s';
const VUS = int('VUS', 100);
const MAX_VUS = int('MAX_VUS', 2000);
const SLO_P99_MS = int('SLO_P99_MS', 50);
const RUN = __ENV.RUN || 'adhoc';
const ITEMS = 40;

function int(name, fallback) {
  const v = __ENV[name];
  if (v === undefined || v === '') return fallback;
  const n = parseInt(v, 10);
  if (!(n >= 0)) throw new Error(`${name} must be a non-negative integer, got ${v}`);
  return n;
}

function seconds(duration) {
  const m = /^(\d+)(s|m)$/.exec(duration);
  if (!m) throw new Error(`durations must look like 90s or 5m, got ${duration}`);
  return parseInt(m[1], 10) * (m[2] === 'm' ? 60 : 1);
}

function parseStages(spec) {
  return spec.split(',').map((s) => {
    const [target, duration] = s.trim().split(':');
    return { target: parseInt(target, 10), duration };
  });
}

const URL = `${BASE_URL}/v1/discounts/evaluate`;

// mulberry32: a tiny seeded PRNG, so every run (and every VU) builds the identical page set.
function mulberry32(seed) {
  return function () {
    seed |= 0;
    seed = (seed + 0x6d2b79f5) | 0;
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

// Built once and shared read-only by all VUs; each element is the JSON of one page's "items" array.
const pages = new SharedArray('pages', () => {
  const rnd = mulberry32(20261125);
  const out = [];
  for (let p = 0; p < 1000; p++) {
    const ids = new Set();
    if (p % 4 === 0) ids.add('promo-sku-1');
    while (ids.size < ITEMS) ids.add(`sku-${1 + Math.floor(rnd() * 10000)}`);
    const items = [...ids].map((id) => `{"productId":"${id}","listPrice":${(Math.floor(rnd() * 500) + 0.99).toFixed(2)}}`);
    out.push(`[${items.join(',')}]`);
  }
  return out;
});

const sampleUser = zipfSampler(USERS, ZIPF_S);

const common = { preAllocatedVUs: VUS, maxVUs: MAX_VUS, timeUnit: '1s' };
const scenarios = MODE === 'ramp'
  ? { ramp: { ...common, executor: 'ramping-arrival-rate', startRate: parseStages(STAGES)[0].target, stages: parseStages(STAGES) } }
  : {
      warmup: { ...common, executor: 'constant-arrival-rate', rate: RATE, duration: WARMUP },
      measure: { ...common, executor: 'constant-arrival-rate', rate: RATE, duration: DURATION, startTime: WARMUP },
    };
const measured = MODE === 'ramp' ? 'ramp' : 'measure';

export const options = {
  scenarios,
  discardResponseBodies: true,   // parsing every 40-item response would cost k6 CPU; 1% are checked in full
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'p(99.9)', 'max', 'count'],
  // Thresholds record pass/fail against the SLO; they also make the {scenario:...} sub-metrics appear in the summary.
  thresholds: {
    [`http_req_duration{scenario:${measured}}`]: [`p(99)<${SLO_P99_MS}`],
    [`http_req_failed{scenario:${measured}}`]: ['rate<0.001'],
    [`http_reqs{scenario:${measured}}`]: ['count>0'],
    [`dropped_iterations{scenario:${measured}}`]: ['count<1'],
    [`checks{scenario:${measured}}`]: ['rate>0.999'],
  },
  tags: { run: RUN },
};

export default function () {
  const user = sampleUser();
  const body = `{"userId":"lt-${user}","items":${pages[Math.floor(Math.random() * pages.length)]}}`;
  const full = Math.random() < 0.01;
  const res = http.post(URL, body, {
    headers: { 'Content-Type': 'application/json', 'X-Correlation-Id': `k6-${__VU}-${__ITER}` },
    responseType: full ? 'text' : 'none',
    tags: { name: 'evaluate' },
  });
  check(res, { 'status 200': (r) => r.status === 200 });
  if (full && res.status === 200) {
    check(res, { [`${ITEMS} items priced`]: (r) => (r.json('items') || []).length === ITEMS });
  }
}

function metric(data, name) {
  const m = data.metrics[name];
  return m ? m.values : undefined;
}

export function handleSummary(data) {
  const s = `{scenario:${measured}}`;
  const d = metric(data, `http_req_duration${s}`) || {};
  const reqs = metric(data, `http_reqs${s}`) || {};
  const failed = metric(data, `http_req_failed${s}`) || {};
  const dropped = metric(data, `dropped_iterations${s}`) || { count: 0 };
  const checks = metric(data, `checks${s}`) || {};
  const vus = metric(data, 'vus_max') || {};
  // k6's own `rate` for a sub-metric divides by the WHOLE test (warm-up included), so divide by the measured window.
  const window = MODE === 'ramp' ? parseStages(STAGES).reduce((t, st) => t + seconds(st.duration), 0) : seconds(DURATION);
  const throughput = reqs.count / window;
  const meta = { run: RUN, mode: MODE, rate: RATE, warmup: WARMUP, duration: DURATION, window_s: window,
    throughput_per_s: throughput, stages: MODE === 'ramp' ? STAGES : null, users: USERS, zipf_s: ZIPF_S, items: ITEMS,
    slo_p99_ms: SLO_P99_MS, base_url: BASE_URL };
  const ms = (v) => (v === undefined ? 'n/a' : v.toFixed(2));
  const text = [
    `RESULT run=${RUN} mode=${MODE} rate=${RATE}/s users=${USERS} zipf_s=${ZIPF_S}`,
    `RESULT client latency ms (${measured}): p50=${ms(d.med)} p90=${ms(d['p(90)'])} p95=${ms(d['p(95)'])} p99=${ms(d['p(99)'])} p99.9=${ms(d['p(99.9)'])} max=${ms(d.max)}`,
    `RESULT throughput=${ms(throughput)}/s (count / ${window} s) requests=${reqs.count} failed_rate=${failed.rate} dropped=${dropped.count} checks_rate=${checks.rate} vus_max=${vus.value}`,
    '',
  ].join('\n');
  return { stdout: text, [`/results/${RUN}.json`]: JSON.stringify({ meta, metrics: data.metrics, state: data.state }, null, 1) };
}
