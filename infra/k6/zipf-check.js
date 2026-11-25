// Checks lib/zipf.js against the exact Zipf distribution. No HTTP; one iteration.
//   docker compose -f infra/docker-compose.yml --profile load run --rm --no-deps k6 run /scripts/zipf-check.js
// Prints, for each (n, s): a chi-square goodness-of-fit over all ranks (n <= 1,000), and the observed vs exact share
// of the top ranks (the "hot users"). It fails (exit 99) if a chi-square is far outside its expected range.
import { zipfSampler, zipfPmf } from './lib/zipf.js';

export const options = {
  iterations: 1,
  vus: 1,
  thresholds: { checks: ['rate==1'] },
};

import { check } from 'k6';

function chiSquare(n, s, draws) {
  const sample = zipfSampler(n, s);
  const counts = new Float64Array(n + 1);
  for (let i = 0; i < draws; i++) counts[sample()]++;
  const pmf = zipfPmf(n, s);
  let chi2 = 0;
  for (let k = 1; k <= n; k++) {
    const expected = draws * pmf(k);
    chi2 += ((counts[k] - expected) ** 2) / expected;
  }
  // df = n - 1; chi2 has mean df and sd sqrt(2 df). Accept within 5 sd (a broken sampler is off by orders of magnitude).
  const df = n - 1;
  const z = (chi2 - df) / Math.sqrt(2 * df);
  console.log(`zipf n=${n} s=${s} draws=${draws}: chi2=${chi2.toFixed(1)} df=${df} z=${z.toFixed(2)} ` +
      `top1 observed=${(counts[1] / draws).toFixed(5)} exact=${pmf(1).toFixed(5)}`);
  return Math.abs(z) < 5;
}

function headShares(n, s, draws) {
  const sample = zipfSampler(n, s);
  const tops = [1, 10, 100, 1000, 10000];
  const hits = tops.map(() => 0);
  for (let i = 0; i < draws; i++) {
    const k = sample();
    for (let j = 0; j < tops.length; j++) if (k <= tops[j]) hits[j]++;
  }
  const pmf = zipfPmf(n, s);
  let ok = true;
  let cumulative = 0;
  let next = 0;
  for (let k = 1; k <= tops[tops.length - 1]; k++) {
    cumulative += pmf(k);
    if (k === tops[next]) {
      const observed = hits[next] / draws;
      const sd = Math.sqrt(cumulative * (1 - cumulative) / draws);
      ok = ok && Math.abs(observed - cumulative) < 5 * sd;
      console.log(`zipf n=${n} s=${s}: top ${k} users get ${(observed * 100).toFixed(2)}% of requests ` +
          `(exact ${(cumulative * 100).toFixed(2)}%)`);
      next++;
    }
  }
  return ok;
}

export default function () {
  check(null, {
    'n=1000 s=1.0 fits': () => chiSquare(1000, 1.0, 2000000),
    'n=1000 s=0.8 fits': () => chiSquare(1000, 0.8, 2000000),
    'n=1000 s=1.2 fits': () => chiSquare(1000, 1.2, 2000000),
    'n=1e6 s=1.0 head shares': () => headShares(1000000, 1.0, 2000000),
  });
}
