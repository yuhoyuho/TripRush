// Phase 3 Hot Key Test (PROJECT_PLAN 9.2): the detail workload of Phase 1-2 (fixed arrival rate, 6s request timeout,
// detail contract checks, measure-only thresholds), with 95% of iterations on one popular stay. Every 20th iteration
// takes the next stay of the fixed shuffled order, so the cold remainder is uniform and identical across groups.
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';
import exec from 'k6/execution';
import { Counter, Rate } from 'k6/metrics';

const partialResponses = new Rate('partial_responses');
const hotRequests = new Counter('hot_requests');
const OFFER_STATES = ['AVAILABLE', 'SOLD_OUT', 'UNKNOWN'];
const REVIEW_STATES = ['AVAILABLE', 'EMPTY', 'UNAVAILABLE'];

const IDS = new SharedArray('stay-ids', () => JSON.parse(open(__ENV.IDS_FILE)));
const TARGET = __ENV.TARGET || 'http://localhost:18080';
const RATE = Number(__ENV.RATE);
const WARMUP = Number(__ENV.WARMUP_SECONDS || '60');
const DURATION = Number(__ENV.DURATION_SECONDS || '180');
const HOT_ID = Number(__ENV.HOT_ID || '1');
const PRE_VUS = Math.max(10, Math.ceil(RATE * 0.5));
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

export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  thresholds: {
    'dropped_iterations{scenario:measure}': ['count==0'],
    'http_req_failed{scenario:measure}': ['rate==0'],
    'checks{scenario:measure}': ['rate==1'],
    'http_req_duration{scenario:measure}': ['max>=0'],
    'http_reqs{scenario:measure}': ['count>=0'],
    'iterations{scenario:measure}': ['count>=0'],
    'partial_responses{scenario:measure}': ['rate>=0'],
    'hot_requests{scenario:measure}': ['count>=0'],
  },
};

export default function () {
  const i = exec.scenario.iterationInTest;
  const hot = i % 20 !== 19;
  const id = hot ? HOT_ID : IDS[Math.floor(i / 20) % IDS.length];
  if (hot) {
    hotRequests.add(1);
  }
  const res = http.get(`${TARGET}/stays/${id}/detail${QUERY}`, { timeout: '6s', tags: { name: 'GET /stays/{stayId}/detail' } });
  const body = res.status === 200 ? res.json() : null;
  check(res, {
    'status 200': (r) => r.status === 200,
    'detail contract': () => body !== null && body.stay.id === id && OFFER_STATES.includes(body.offers.status)
      && REVIEW_STATES.includes(body.reviews.status)
      && (body.offers.status === 'AVAILABLE') === (body.offers.items.length > 0)
      && body.partial === (body.offers.status === 'UNKNOWN' || body.reviews.status === 'UNAVAILABLE'),
  });
  if (body !== null) {
    partialResponses.add(body.partial === true);
  }
}
