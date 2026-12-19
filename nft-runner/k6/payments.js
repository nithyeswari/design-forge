// Performance tests for the payments API, run by nft-agent as a Kubernetes Job.
// It calls payment-service inside the cluster, so it skips Caddy and its password.
// Merchant IDs start with "nft-" to separate test payments.
//
// Without a plan it runs a standard load or soak shape with approved payments only. With a
// plan (the PLAN variable, JSON validated by nft-agent's Test Design step) it follows the
// plan's stages, think time, outcome mix, amounts and merchants.
// A bank decline (HTTP 402) is an expected outcome, not a failure; anything else is.
import http from 'k6/http';
import { check, sleep } from 'k6';

const TYPE = __ENV.TEST_TYPE || 'load';
const VUS = Number(__ENV.VUS || 10);
const MINUTES = Number(__ENV.DURATION_MINUTES || 5);
const TARGET = __ENV.TARGET_URL || 'http://payment-service:8080';
const PLAN = __ENV.PLAN ? JSON.parse(__ENV.PLAN) : null; // PLAN-DEFAULT

/** Tokens the simulated bank understands, and the status each should return. */
const OUTCOMES = {
  approve: { token: 'tok_nft_approve', status: 201 },
  declined: { token: 'tok_declined', status: 402 },
  insufficientFunds: { token: 'tok_insufficient_funds', status: 402 },
  fraud: { token: 'tok_fraud', status: 402 },
};

/** Load: ramp up for 20%, hold for 70%, ramp down for 10%. Soak: ramp for up to 5 minutes, then hold. */
function standardStages() {
  const total = MINUTES * 60;
  if (TYPE === 'soak') {
    const ramp = Math.min(300, Math.round(total * 0.1));
    const down = Math.min(120, Math.round(total * 0.05));
    return [
      { duration: `${ramp}s`, target: VUS },
      { duration: `${total - ramp - down}s`, target: VUS },
      { duration: `${down}s`, target: 0 },
    ];
  }
  const up = Math.round(total * 0.2);
  const down = Math.round(total * 0.1);
  return [
    { duration: `${up}s`, target: VUS },
    { duration: `${total - up - down}s`, target: VUS },
    { duration: `${down}s`, target: 0 },
  ];
}

const stages = PLAN ? PLAN.stages.map(s => ({ duration: `${s.durationSeconds}s`, target: s.target })) : standardStages();
const think = PLAN ? PLAN.thinkSeconds : 1;
const merchants = PLAN ? PLAN.merchants : 20;
const amount = PLAN ? PLAN.amount : { min: 1, max: 500 };
const mix = Object.entries(PLAN ? PLAN.mix : { approve: 100 }).filter(([, weight]) => weight > 0);
const totalWeight = mix.reduce((sum, [, weight]) => sum + weight, 0);

http.setResponseCallback(http.expectedStatuses(201, 402));

export const options = {
  scenarios: {
    payments: { executor: 'ramping-vus', startVUs: 0, stages, gracefulRampDown: '30s' },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)'],
};

function pickOutcome() {
  let roll = Math.random() * totalWeight;
  for (const [name, weight] of mix) {
    roll -= weight;
    if (roll <= 0) return OUTCOMES[name];
  }
  return OUTCOMES.approve;
}

export default function () {
  const outcome = pickOutcome();
  const body = JSON.stringify({
    merchantId: `nft-${__VU % merchants}`,
    amount: (amount.min + Math.random() * (amount.max - amount.min)).toFixed(2),
    currency: 'GBP',
    paymentToken: outcome.token,
  });
  const response = http.post(`${TARGET}/api/payments`, body, {
    headers: { 'Content-Type': 'application/json' },
    tags: { name: 'create payment' },
  });
  check(response, { 'expected outcome': r => r.status === outcome.status });
  sleep(think);
}
