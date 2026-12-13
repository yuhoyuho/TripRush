// Phase 2 detail runs under supplier faults (PROJECT_PLAN 9.2 Supplier Latency/Failure/Recovery, 9.3 groups 1-4).
// Same arrival model, ID order, query and 6s request limit as detail-baseline.js. No pass/fail thresholds: outcomes
// are counted per state and judged by perf/resilience.py. FAULT names the injected fault so the contract check can
// reject outcomes that a fault must never produce (a price or SOLD_OUT while the supplier only fails).
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import exec from 'k6/execution';
import { Counter, Rate } from 'k6/metrics';

const partialResponses = new Rate('partial_responses');
const outcomes = {
  offers_available: new Counter('offers_available'),
  offers_sold_out: new Counter('offers_sold_out'),
  offers_unknown: new Counter('offers_unknown'),
  reviews_unavailable: new Counter('reviews_unavailable'),
  status_200: new Counter('status_200'),
  status_503_stay: new Counter('status_503_stay'),
  status_other: new Counter('status_other'),
};
const OFFER_STATES = ['AVAILABLE', 'SOLD_OUT', 'UNKNOWN'];
const REVIEW_STATES = ['AVAILABLE', 'EMPTY', 'UNAVAILABLE'];

const IDS = new SharedArray('stay-ids', () => JSON.parse(open(__ENV.IDS_FILE)));
const TARGET = __ENV.TARGET || 'http://localhost:18080';
const RATE = Number(__ENV.RATE);
const WARMUP = Number(__ENV.WARMUP_SECONDS || '60');
const DURATION = Number(__ENV.DURATION_SECONDS || '180');
// failure: supplier only fails (5xx/429/contract) for the whole measure window -> never AVAILABLE or SOLD_OUT.
// latency/recovery/none: valid answers can still arrive, only the state contract applies.
const FAULT = __ENV.FAULT || 'none';
// Faults stretch responses to ~2s+: pre-allocate enough VUs (rate x 3) so mid-run VU initialisation does not
// drop arrivals. The arrival rate itself is unchanged.
const PRE_VUS = Math.max(10, RATE * 3);
const MAX_VUS = Math.max(50, RATE * 4);
const QUERY = '?checkIn=2027-01-15&checkOut=2027-01-17&guests=2';

function scenario(startSeconds, seconds, phase) {
  return {
    executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: `${seconds}s`,
    startTime: `${startSeconds}s`, preAllocatedVUs: PRE_VUS, maxVUs: MAX_VUS, gracefulStop: '10s',
    tags: { phase },
  };
}

const scenarios = { measure: scenario(WARMUP, DURATION, 'measure') };
if (WARMUP > 0) {
  scenarios.warmup = scenario(0, WARMUP, 'warmup');
}

// Thresholds only export measure-only submetrics in the summary; none of them can fail.
const thresholds = {
  'dropped_iterations{scenario:measure}': ['count>=0'],
  'http_req_failed{scenario:measure}': ['rate>=0'],
  'checks{scenario:measure}': ['rate>=0'],
  'http_req_duration{scenario:measure}': ['max>=0'],
  'http_reqs{scenario:measure}': ['count>=0'],
  'iterations{scenario:measure}': ['count>=0'],
  'partial_responses{scenario:measure}': ['rate>=0'],
};
for (const name of Object.keys(outcomes)) {
  thresholds[`${name}{scenario:measure}`] = ['count>=0'];
}

export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  thresholds,
};

export default function () {
  const id = IDS[exec.scenario.iterationInTest % IDS.length];
  const res = http.get(`${TARGET}/stays/${id}/detail${QUERY}`, { timeout: '6s', tags: { name: 'GET /stays/{stayId}/detail' } });
  let body = null;
  try {
    body = res.body ? res.json() : null;
  } catch (e) {
    body = null;
  }
  const ok = res.status === 200 && body !== null && body.stay !== undefined;
  if (ok) {
    outcomes.status_200.add(1);
    outcomes[`offers_${body.offers.status.toLowerCase()}`]?.add(1);
    if (body.reviews.status === 'UNAVAILABLE') {
      outcomes.reviews_unavailable.add(1);
    }
    partialResponses.add(body.partial === true);
  } else if (res.status === 503 && body !== null && body.code === 'STAY_DATA_UNAVAILABLE') {
    outcomes.status_503_stay.add(1);
  } else {
    outcomes.status_other.add(1);
  }
  check(res, {
    // API_SPEC: 200 detail with known states, or the documented 503 when the required stay read fails.
    'detail contract': () => (ok && body.stay.id === id && OFFER_STATES.includes(body.offers.status)
        && REVIEW_STATES.includes(body.reviews.status)
        && (body.offers.status === 'AVAILABLE') === (body.offers.items.length > 0)
        && body.partial === (body.offers.status === 'UNKNOWN' || body.reviews.status === 'UNAVAILABLE'))
      || (res.status === 503 && body !== null && body.code === 'STAY_DATA_UNAVAILABLE'),
    // RESILIENCE_POLICY Fallback: a failing supplier never yields a price or a sold-out answer.
    'no unconfirmed offer under failure': () => FAULT !== 'failure' || !ok || body.offers.status === 'UNKNOWN',
  });
}
