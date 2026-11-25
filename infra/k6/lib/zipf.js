// Zipf sampler: returns rank k in 1..n with probability proportional to 1 / k^s.
//
// Rejection-inversion (W. Hormann and G. Derflinger, 1996), the method behind Apache Commons' Zipf sampler, ported
// to JavaScript. It is exact, needs O(1) memory and about one loop per draw. A precomputed CDF would need n * 8 bytes
// in EVERY virtual user (k6 runs init code per VU): 8 MB x 1,000 VUs for a million users.
// Checked against the exact distribution by zipf-check.js (results in HANDBOOK, Phase 8).
export function zipfSampler(n, s, random = Math.random) {
  if (!(n >= 1) || !(s > 0)) {
    throw new Error(`zipf: need n >= 1 and s > 0, got n=${n} s=${s}`);
  }
  // helper1(x) = log1p(x)/x and helper2(x) = expm1(x)/x, with Taylor series near 0 where the division is unstable.
  const helper1 = (x) => (Math.abs(x) > 1e-8 ? Math.log1p(x) / x : 1 - x * (0.5 - x * (1 / 3 - 0.25 * x)));
  const helper2 = (x) => (Math.abs(x) > 1e-8 ? Math.expm1(x) / x : 1 + x * 0.5 * (1 + (x / 3) * (1 + 0.25 * x)));
  const h = (x) => Math.exp(-s * Math.log(x));
  const hIntegral = (x) => {
    const logX = Math.log(x);
    return helper2((1 - s) * logX) * logX;
  };
  const hIntegralInverse = (x) => {
    let t = x * (1 - s);
    if (t < -1) t = -1;  // numerical guard, as in the reference implementation
    return Math.exp(helper1(t) * x);
  };

  const hIntegralX1 = hIntegral(1.5) - 1;
  const hIntegralN = hIntegral(n + 0.5);
  const sBound = 2 - hIntegralInverse(hIntegral(2.5) - h(2));

  return function sample() {
    for (;;) {
      const u = hIntegralN + random() * (hIntegralX1 - hIntegralN);
      const x = hIntegralInverse(u);
      let k = Math.floor(x + 0.5);
      if (k < 1) k = 1;
      else if (k > n) k = n;
      if (k - x <= sBound || u >= hIntegral(k + 0.5) - h(k)) {
        return k;
      }
    }
  };
}

// Exact probability of rank k, for checks: (1/k^s) / sum_{i=1..n} 1/i^s.
export function zipfPmf(n, s) {
  let norm = 0;
  for (let i = 1; i <= n; i++) norm += Math.pow(i, -s);
  return (k) => Math.pow(k, -s) / norm;
}
