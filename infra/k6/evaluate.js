// Phase 8 load test for POST /v1/discounts/evaluate. Run it through infra/load/run.sh, which builds the code, resets
// state, pre-warms, runs this script, and collects the server-side numbers. Every parameter is an environment
// variable (-e NAME=value); bad values stop k6 at init, before any request is sent.
//
// Traffic model (SYNTHETIC):
// - Open model: requests ARRIVE at a set rate whatever the service does (arrival-rate executors). A closed model
//   (N users in a loop) sends less when the service slows down, which hides queueing and understates p99
//   ("coordinated omission"). A request k6 could not start in time is counted in dropped_iterations; a run with
//   dropped iterations is INVALID as a latency measurement (see handleSummary).
// - Users: 'lt-<k>', k drawn from Zipf(USERS, ZIPF_S); the seed (infra/load/seed.sql) creates the same IDs.
//   USER_PREFIX / USER_PAD change the format: 'usr-' and 7 give the Initiative 2 seed's IDs (usr-0000001).
// - Pages: 1,000 pre-built pages of 40 distinct products from a 10,000-product catalog, prices x.99 (so HALF_UP
//   rounding is exercised); a quarter of the pages contain promo-sku-1 (the seeded 30% campaign).
// - Every request carries an X-Correlation-Id, as a request from an upstream service would.
//
// MODE=prewarm: PREWARM_REQS requests as fast as PREWARM_VUS loops allow (closed model, NOT measured). A fixed COUNT
//               puts the cache in the same state at the END of the pre-warm whatever RATE follows (run.sh runs it
//               first). The steady warm-up that follows runs at RATE for WARMUP, so at the START of the measured
//               window the cache has seen 120,000 + WARMUP x RATE requests: the same state only for runs at the same
//               RATE (the Phase 8 A/Bs), not across rates (Phase 8 review).
// MODE=steady:  a warm-up scenario at RATE for WARMUP (JIT, connection pools, the 30 s negative cache), then the
//               measured scenario at RATE for DURATION. Only {scenario:measure} numbers count.
// MODE=ramp:    ramping-arrival-rate through STAGES ("rate:duration,..."), to find where latency or errors break.
//               Read it step by step in Grafana (k6 latency is exported as native histograms, filtered by testid).
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import { zipfSampler } from './lib/zipf.js';

const MODES = ['prewarm', 'steady', 'ramp'];
const MODE = __ENV.MODE || 'steady';
if (!MODES.includes(MODE)) throw new Error(`MODE must be one of ${MODES.join('|')}, got ${MODE}`);

const BASE_URL = __ENV.BASE_URL || 'http://app:8080';
const USERS = int('USERS', 1000000, 1);
const ZIPF_S = positive('ZIPF_S', 1.0);
const RATE = int('RATE', 500, 1);
const WARMUP = duration('WARMUP', '60s');
const DURATION = duration('DURATION', '120s');
const STAGES_SPEC = __ENV.STAGES || '500:20s,500:40s,1000:20s,1000:40s';
const STAGES = parseStages(STAGES_SPEC);
const PREWARM_REQS = int('PREWARM_REQS', 120000, 1);
const PREWARM_VUS = int('PREWARM_VUS', 32, 1);
const VUS = int('VUS', 200, 1);   // pre-allocated: adding VUs mid-run makes k6 drop iterations (ramp-base-1)
const MAX_VUS = int('MAX_VUS', 500, 1);   // k6 has 1 GB; a run that needs more VUs is saturated anyway (dropped > 0)
const SLO_P99_MS = int('SLO_P99_MS', 50, 1);
const RUN = __ENV.RUN || 'adhoc';
const USER_PREFIX = __ENV.USER_PREFIX || 'lt-';
const USER_PAD = int('USER_PAD', 0, 0);
const ITEMS = 40;

function int(name, fallback, min) {
  const v = __ENV[name];
  if (v === undefined || v === '') return fallback;
  const n = Number(v);   // Number('1e6') is 1000000, parseInt('1e6') would be 1
  if (!Number.isInteger(n) || n < min) throw new Error(`${name} must be an integer >= ${min}, got ${v}`);
  return n;
}

function positive(name, fallback) {
  const v = __ENV[name];
  if (v === undefined || v === '') return fallback;
  const n = Number(v);
  if (!Number.isFinite(n) || n <= 0) throw new Error(`${name} must be a positive number, got ${v}`);
  return n;
}

function seconds(spec) {
  const m = /^(\d+)(s|m)$/.exec(spec);
  if (!m) throw new Error(`durations must look like 90s or 5m, got ${spec}`);
  return parseInt(m[1], 10) * (m[2] === 'm' ? 60 : 1);
}

function duration(name, fallback) {
  const v = __ENV[name] || fallback;
  seconds(v);   // validate now, not in handleSummary after the whole run
  return v;
}

function parseStages(spec) {
  return spec.split(',').map((s) => {
    const m = /^(\d+):(\d+(s|m))$/.exec(s.trim());
    if (!m) throw new Error(`STAGES must look like 500:30s,1000:1m, got ${s}`);
    return { target: parseInt(m[1], 10), duration: m[2] };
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
const scenarios = {
  prewarm: { prewarm: { executor: 'shared-iterations', vus: PREWARM_VUS, iterations: PREWARM_REQS, maxDuration: '15m' } },
  steady: {
    warmup: { ...common, executor: 'constant-arrival-rate', rate: RATE, duration: WARMUP },
    measure: { ...common, executor: 'constant-arrival-rate', rate: RATE, duration: DURATION, startTime: WARMUP },
  },
  ramp: { ramp: { ...common, executor: 'ramping-arrival-rate', startRate: STAGES[0].target, stages: STAGES } },
}[MODE];
const measured = { prewarm: 'prewarm', steady: 'measure', ramp: 'ramp' }[MODE];
const s = `{scenario:${measured}}`;

export const options = {
  scenarios,
  discardResponseBodies: true,   // parsing every 40-item response would cost k6 CPU; 1% are checked in full
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'p(99.9)', 'max', 'count'],
  // Thresholds record pass/fail against the SLO; they also make the {scenario:...} sub-metrics appear in the summary.
  thresholds: {
    [`http_req_duration${s}`]: MODE === 'prewarm' ? ['max>=0'] : [`p(99)<${SLO_P99_MS}`],
    [`http_req_failed${s}`]: ['rate<0.001'],
    [`http_reqs${s}`]: ['count>0'],
    [`dropped_iterations${s}`]: ['count<1'],
    [`checks${s}`]: ['rate>0.999'],
  },
  tags: { run: RUN },
};

export default function () {
  const user = sampleUser();
  const body = `{"userId":"${USER_PREFIX}${String(user).padStart(USER_PAD, '0')}","items":${pages[Math.floor(Math.random() * pages.length)]}}`;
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

function values(data, name) {
  const m = data.metrics[name];
  return m ? m.values : undefined;
}

export function handleSummary(data) {
  const d = values(data, `http_req_duration${s}`) || {};
  const reqs = values(data, `http_reqs${s}`) || { count: 0 };
  const failed = values(data, `http_req_failed${s}`) || {};
  const dropped = values(data, `dropped_iterations${s}`) || { count: 0 };
  const checks = values(data, `checks${s}`) || {};
  const vus = values(data, 'vus_max') || {};
  const ranMs = data.state.testRunDurationMs;

  // The measured window, and how long the test should have run. k6's own `rate` for a sub-metric divides by the
  // WHOLE test (warm-up included), so throughput is count / window.
  const window = MODE === 'ramp' ? STAGES.reduce((t, st) => t + seconds(st.duration), 0)
    : MODE === 'steady' ? seconds(DURATION) : ranMs / 1000;
  const expectedMs = (MODE === 'steady' ? seconds(WARMUP) + window : window) * 1000;
  const complete = MODE === 'prewarm' ? reqs.count >= PREWARM_REQS : ranMs >= expectedMs - 1000;
  const throughput = reqs.count / window;

  // Valid = the numbers measure the service at the intended load. An SLO miss or HTTP errors are RESULTS (they stay
  // VALID); a run is INVALID when k6 could not deliver the load or the run was cut short.
  const reasons = [];
  if (!complete) reasons.push(`stopped early (${(ranMs / 1000).toFixed(0)} s of ${(expectedMs / 1000).toFixed(0)} s)`);
  // A run that took much LONGER than planned was frozen part of the time (the laptop slept in ramp-base-2).
  if (MODE !== 'prewarm' && ranMs > expectedMs + 30000) reasons.push(`ran ${(ranMs / 1000).toFixed(0)} s, planned ${(expectedMs / 1000).toFixed(0)} s (sleep or freeze?)`);
  if ((dropped.count || 0) > 0) reasons.push(`dropped_iterations=${dropped.count}`);
  if (!(reqs.count > 0)) reasons.push('no requests');
  if (MODE !== 'prewarm' && !(checks.rate > 0.999)) reasons.push(`checks_rate=${checks.rate}`);
  const valid = reasons.length === 0;

  const provenance = {};
  for (const [k, v] of Object.entries(__ENV)) if (k.startsWith('META_')) provenance[k.slice(5).toLowerCase()] = v;
  const meta = { run: RUN, mode: MODE, rate: RATE, warmup: WARMUP, duration: DURATION, window_s: window,
    expected_ms: expectedMs, ran_ms: ranMs, complete, valid, reasons, throughput_per_s: throughput,
    stages: MODE === 'ramp' ? STAGES_SPEC : null,   // the stages used, default included (ramp_steps.py reads them) prewarm_reqs: MODE === 'prewarm' ? PREWARM_REQS : null,
    users: USERS, zipf_s: ZIPF_S, items: ITEMS, slo_p99_ms: SLO_P99_MS, vus: VUS, max_vus: MAX_VUS,
    base_url: BASE_URL, ...provenance };
  const ms = (v) => (v === undefined || v === null ? 'n/a' : v.toFixed(2));
  const text = [
    `RESULT run=${RUN} mode=${MODE} rate=${MODE === 'prewarm' ? 'closed' : RATE + '/s'} users=${USERS} zipf_s=${ZIPF_S}`,
    `RESULT client latency ms (${measured}, exact): p50=${ms(d.med)} p90=${ms(d['p(90)'])} p95=${ms(d['p(95)'])} p99=${ms(d['p(99)'])} p99.9=${ms(d['p(99.9)'])} max=${ms(d.max)}`,
    `RESULT throughput=${ms(throughput)}/s (count / ${window.toFixed(0)} s) requests=${reqs.count} failed_rate=${failed.rate} dropped=${dropped.count} checks_rate=${checks.rate} vus_max=${vus.value}`,
    `RESULT k6 validity=${valid ? 'VALID' : 'INVALID reason=' + reasons.join(',')}`,
    '',
  ].join('\n');
  return { stdout: text, [`/results/${RUN}.json`]: JSON.stringify({ meta, metrics: data.metrics, state: data.state }, null, 1) };
}
