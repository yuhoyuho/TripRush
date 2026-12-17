// Phase 5 load shapes (PROJECT_PLAN 9.1-9.4): steady, stress, spike, price re-check and the 80:20 mix.
// Same ID order, detail query, 6s request limit and per-state outcome counters as detail-resilience.js. Every phase
// of a shape is its own constant-arrival-rate scenario, so started iterations, drops and states are exported per
// stage (submetrics {scenario:<name>}). No pass/fail thresholds: perf/performance.py judges validity and hypotheses.
//
// MODE   scenarios (after a 60s warm-up at R, WARMUP_SECONDS)
// steady measure: detail R for DURATION_SECONDS
// stress s1 R 60s -> s2 1.5R 60s -> s3 2R 60s (detail)
// spike  base R 60s -> spike 3R 15s -> post R 45s -> tail R 60s (detail; tail = the last 60s of 9.2)
// recheck measure: price re-check R for DURATION_SECONDS
// mix    measure_detail 0.8R + measure_recheck 0.2R for DURATION_SECONDS (shared bulkhead, 9.2 Recovery Test)
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import exec from 'k6/execution';
import { Counter, Rate } from 'k6/metrics';

const partialResponses = new Rate('partial_responses');
const DETAIL_OUTCOMES = ['offers_available', 'offers_sold_out', 'offers_unknown', 'reviews_unavailable',
  'status_200', 'status_503_stay', 'status_other'];
const RECHECK_OUTCOMES = ['recheck_confirmed', 'recheck_price_changed', 'recheck_sold_out',
  'recheck_price_check_unavailable', 'recheck_stay_not_found', 'recheck_stay_data_unavailable',
  'recheck_invalid', 'recheck_other'];
const counters = {};
for (const name of DETAIL_OUTCOMES.concat(RECHECK_OUTCOMES)) {
  counters[name] = new Counter(name);
}
const OFFER_STATES = ['AVAILABLE', 'SOLD_OUT', 'UNKNOWN'];
const REVIEW_STATES = ['AVAILABLE', 'EMPTY', 'UNAVAILABLE'];

const IDS = new SharedArray('stay-ids', () => JSON.parse(open(__ENV.IDS_FILE)));
const TARGET = __ENV.TARGET || 'http://localhost:18080';
const MODE = __ENV.MODE || 'steady';
const RATE = Number(__ENV.RATE);
const WARMUP = Number(__ENV.WARMUP_SECONDS || '60');
const DURATION = Number(__ENV.DURATION_SECONDS || '180');
// failure: the supplier only fails while measured -> no price, SOLD_OUT, CONFIRMED or PRICE_CHANGED may appear.
const FAULT = __ENV.FAULT || 'none';
const QUERY = '?checkIn=2027-01-15&checkOut=2027-01-17&guests=2';
const RECHECK_BODY = JSON.stringify({
  roomId: 'room-1', rateId: 'rate-1', checkIn: '2027-01-15', checkOut: '2027-01-17', guests: 2,
  displayedPrice: { amount: '240000', currency: 'KRW', basis: 'TOTAL_INCL_TAX_FEES' },
});

// Pre-allocate for the highest stage at ~2s responses (faults); VU shortage would show up as drops, which the
// runner separates from server limits through the vus peak.
function stage(name, rate, startSeconds, seconds, fn) {
  return {
    executor: 'constant-arrival-rate', rate: Math.round(rate), timeUnit: '1s', duration: `${seconds}s`,
    startTime: `${startSeconds}s`, preAllocatedVUs: Math.max(10, Math.round(rate * 3)),
    maxVUs: Math.max(50, Math.round(rate * 4)), gracefulStop: '10s', exec: fn, tags: { stage: name },
  };
}

const shapes = {
  steady: () => ({ measure: stage('measure', RATE, WARMUP, DURATION, 'detail') }),
  stress: () => ({
    s1: stage('s1', RATE, WARMUP, 60, 'detail'),
    s2: stage('s2', RATE * 1.5, WARMUP + 60, 60, 'detail'),
    s3: stage('s3', RATE * 2, WARMUP + 120, 60, 'detail'),
  }),
  spike: () => ({
    base: stage('base', RATE, WARMUP, 60, 'detail'),
    spike: stage('spike', RATE * 3, WARMUP + 60, 15, 'detail'),
    post: stage('post', RATE, WARMUP + 75, 45, 'detail'),
    tail: stage('tail', RATE, WARMUP + 120, 60, 'detail'),
  }),
  recheck: () => ({ measure: stage('measure', RATE, WARMUP, DURATION, 'recheck') }),
  mix: () => ({
    measure_detail: stage('measure_detail', RATE * 0.8, WARMUP, DURATION, 'detail'),
    measure_recheck: stage('measure_recheck', RATE * 0.2, WARMUP, DURATION, 'recheck'),
  }),
};
if (!shapes[MODE]) {
  throw new Error(`unknown MODE ${MODE}`);
}
const scenarios = shapes[MODE]();
const measured = Object.keys(scenarios);
if (WARMUP > 0) {
  const warmFn = MODE === 'recheck' ? 'recheck' : 'detail';
  scenarios.warmup = stage('warmup', MODE === 'mix' ? RATE * 0.8 : RATE, 0, WARMUP, warmFn);
  if (MODE === 'mix') {
    scenarios.warmup_recheck = stage('warmup_recheck', RATE * 0.2, 0, WARMUP, 'recheck');
  }
}

// Thresholds only export per-scenario submetrics in the summary; none of them can fail.
const thresholds = {};
for (const name of measured) {
  const tag = `{scenario:${name}}`;
  for (const metric of ['dropped_iterations', 'http_reqs', 'iterations'].concat(DETAIL_OUTCOMES, RECHECK_OUTCOMES)) {
    thresholds[`${metric}${tag}`] = ['count>=0'];
  }
  thresholds[`http_req_failed${tag}`] = ['rate>=0'];
  thresholds[`checks${tag}`] = ['rate>=0'];
  thresholds[`partial_responses${tag}`] = ['rate>=0'];
  thresholds[`http_req_duration${tag}`] = ['max>=0'];
}

export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  thresholds,
};

function idForIteration() {
  return IDS[exec.scenario.iterationInTest % IDS.length];
}

function parse(res) {
  try {
    return res.body ? res.json() : null;
  } catch (e) {
    return null;
  }
}

export function detail() {
  const id = idForIteration();
  const res = http.get(`${TARGET}/stays/${id}/detail${QUERY}`,
    { timeout: '6s', tags: { name: 'GET /stays/{stayId}/detail' } });
  const body = parse(res);
  const ok = res.status === 200 && body !== null && body.stay !== undefined;
  if (ok) {
    counters.status_200.add(1);
    counters[`offers_${String(body.offers.status).toLowerCase()}`]?.add(1);
    if (body.reviews.status === 'UNAVAILABLE') {
      counters.reviews_unavailable.add(1);
    }
    partialResponses.add(body.partial === true);
  } else if (res.status === 503 && body !== null && body.code === 'STAY_DATA_UNAVAILABLE') {
    counters.status_503_stay.add(1);
  } else {
    counters.status_other.add(1);
  }
  check(res, {
    // API_SPEC: 200 detail with known states, or the documented 503 when the required stay read fails.
    'detail contract': () => (ok && body.stay.id === id && OFFER_STATES.includes(body.offers.status)
        && REVIEW_STATES.includes(body.reviews.status)
        && (body.offers.status === 'AVAILABLE') === (body.offers.items.length > 0)
        && body.offers.items.every((item) => item.price && item.price.currency === 'KRW'
          && item.price.basis === 'TOTAL_INCL_TAX_FEES' && /^[0-9]+(\.[0-9]+)?$/.test(item.price.amount))
        && body.partial === (body.offers.status === 'UNKNOWN' || body.reviews.status === 'UNAVAILABLE'))
      || (res.status === 503 && body !== null && body.code === 'STAY_DATA_UNAVAILABLE'),
    // RESILIENCE_POLICY Fallback: a failing supplier never yields a price or a sold-out answer.
    'no unconfirmed offer under failure': () => FAULT !== 'failure' || !ok || body.offers.status === 'UNKNOWN',
  });
}

export function recheck() {
  const id = idForIteration();
  const res = http.post(`${TARGET}/stays/${id}/price-check`, RECHECK_BODY,
    { timeout: '6s', headers: { 'Content-Type': 'application/json' }, tags: { name: 'POST /stays/{stayId}/price-check' } });
  const body = parse(res);
  const status = body && (body.status || body.code);
  let outcome = 'recheck_other';
  if (res.status === 200 && ['CONFIRMED', 'PRICE_CHANGED', 'SOLD_OUT'].includes(status)) {
    outcome = `recheck_${status.toLowerCase()}`;
  } else if (res.status === 503 && body && body.code === 'PRICE_CHECK_UNAVAILABLE') {
    outcome = 'recheck_price_check_unavailable';
  } else if (res.status === 503 && body && body.code === 'STAY_DATA_UNAVAILABLE') {
    outcome = 'recheck_stay_data_unavailable';
  } else if (res.status === 404 && body && body.code === 'STAY_NOT_FOUND') {
    outcome = 'recheck_stay_not_found';
  } else if (res.status === 400) {
    outcome = 'recheck_invalid';
  }
  counters[outcome].add(1);
  check(res, {
    // API_SPEC 5.2: the fixture price equals the displayed total, so a successful check is CONFIRMED with it;
    // the only failure answers are the documented 503 codes (no price, no checkedAt).
    'recheck contract': () => (outcome === 'recheck_confirmed' && !!body.currentPrice
        && body.currentPrice.currency === 'KRW' && body.currentPrice.basis === 'TOTAL_INCL_TAX_FEES'
        && Number(body.currentPrice.amount) === 240000 && typeof body.checkedAt === 'string')
      || ((outcome === 'recheck_price_check_unavailable' || outcome === 'recheck_stay_data_unavailable')
        && body.checkedAt === undefined && body.currentPrice === undefined),
    // 6.3: a failing supplier never confirms, changes or sells out a selection.
    'no confirmation under failure': () => FAULT !== 'failure' || outcome !== 'recheck_confirmed',
  });
}
