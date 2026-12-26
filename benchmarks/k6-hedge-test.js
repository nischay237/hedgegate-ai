import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

/**
 * HedgeGate AI — k6 Tail-Latency & Cost Guardrail Benchmark
 *
 * Compare baseline (direct single-provider) vs hedged routing under simulated
 * tail-latency spikes on mock-primary:
 *
 *   # 1. Baseline (no hedging, direct to primary)
 *   k6 run -e MODE=direct benchmarks/k6-hedge-test.js
 *
 *   # 2. Hedged Gateway (150ms hedge timer + 10% token-bucket budget)
 *   k6 run -e MODE=hedged benchmarks/k6-hedge-test.js
 */

const GATEWAY_URL = __ENV.GATEWAY_URL || 'http://localhost:8080';
const MOCK_PRIMARY_URL = __ENV.MOCK_PRIMARY_URL || 'http://localhost:8081';
const MOCK_BACKUP_URL = __ENV.MOCK_BACKUP_URL || 'http://localhost:8082';
const MODE = (__ENV.MODE || 'hedged').toLowerCase(); // 'direct' | 'hedged'
const PRIMARY_SPIKE_PROBABILITY = Number(__ENV.SPIKE_PROB || '0.10');

const inferenceLatency = new Trend('hedgegate_e2e_latency_ms', true);
const hedgedRate = new Rate('hedgegate_hedged_ratio');
const backupWinCount = new Counter('hedgegate_backup_wins');
const primaryWinCount = new Counter('hedgegate_primary_wins');

export const options = {
  scenarios: {
    steady_load: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || '10'),
      duration: __ENV.DURATION || '30s',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.02'],
    hedgegate_e2e_latency_ms: MODE === 'hedged' ? ['p(95)<400', 'p(99)<700'] : ['p(95)<2000'],
  },
};

export function setup() {
  // Configure fast backup (60ms base, 15ms jitter)
  http.put(
    `${MOCK_BACKUP_URL}/admin/config`,
    JSON.stringify({
      baseLatencyMs: 60,
      jitterMs: 15,
      failureRate: 0.0,
      forceFailure: false,
      healthy: true,
    }),
    { headers: { 'Content-Type': 'application/json' } }
  );

  // Configure normal primary baseline (50ms base, 20ms jitter)
  http.put(
    `${MOCK_PRIMARY_URL}/admin/config`,
    JSON.stringify({
      baseLatencyMs: 50,
      jitterMs: 20,
      failureRate: 0.0,
      forceFailure: false,
      healthy: true,
    }),
    { headers: { 'Content-Type': 'application/json' } }
  );

  return { mode: MODE };
}

export default function (data) {
  // Periodically inject tail-latency spikes on mock-primary (~10% of iterations by VU 1)
  if (__VU === 1 && __ITER % 10 === 0) {
    const spikeActive = Math.random() < PRIMARY_SPIKE_PROBABILITY * 5;
    http.put(
      `${MOCK_PRIMARY_URL}/admin/config`,
      JSON.stringify({
        baseLatencyMs: spikeActive ? 900 : 50,
        jitterMs: spikeActive ? 300 : 20,
      }),
      { headers: { 'Content-Type': 'application/json' } }
    );
  }

  const payload = {
    prompt: `Benchmark request vu=${__VU} iter=${__ITER} mode=${data.mode}`,
    maxTokens: 64,
    temperature: 0.2,
  };

  if (data.mode === 'direct') {
    payload.providerId = 'primary-openai-compat';
  }

  const res = http.post(`${GATEWAY_URL}/api/v1/inference`, JSON.stringify(payload), {
    headers: {
      'Content-Type': 'application/json',
      'X-Correlation-Id': `k6-${data.mode}-${__VU}-${__ITER}`,
    },
  });

  inferenceLatency.add(res.timings.duration);

  const isHedged = String(res.headers['X-Hedgegate-Hedged'] || res.headers['X-HedgeGate-Hedged'] || 'false') === 'true';
  const winner = res.headers['X-Hedgegate-Provider'] || res.headers['X-HedgeGate-Provider'] || 'unknown';

  hedgedRate.add(isHedged);
  if (winner.includes('backup')) {
    backupWinCount.add(1);
  } else if (winner.includes('primary')) {
    primaryWinCount.add(1);
  }

  check(res, {
    'status is 200': (r) => r.status === 200,
    'has provider header': () => winner !== 'unknown',
  });

  sleep(0.05);
}

export function teardown() {
  // Restore clean baseline on mock-primary after benchmark
  http.put(
    `${MOCK_PRIMARY_URL}/admin/config`,
    JSON.stringify({ baseLatencyMs: 80, jitterMs: 20, failureRate: 0.0, forceFailure: false, healthy: true }),
    { headers: { 'Content-Type': 'application/json' } }
  );
}
