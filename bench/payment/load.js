// 고정 도착률 결제 부하. bench.py가 환경 변수를 주어 실행한다.
import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const RATE = Number(__ENV.RATE);
const WARM = Number(__ENV.WARM || 0);
const SECONDS = Number(__ENV.SECONDS);
// 예열과 본 구간의 주문 번호가 겹치지 않게 하는 시작 번호
const MAIN_OFFSET = 100000;

// 응답 코드와 결제 상태의 조합마다 카운터 하나. k6는 지표를 시작할 때 선언해야 한다
const CODES = ['0', '200', '201', '202', '400', '401', '404', '409', '410', '422', '429', '500', '502', '503', '504'];
const STATES = ['PROCESSING', 'UNKNOWN', 'PAID', 'FAILED', 'CANCELING', 'CANCELED', 'RECOVERING', 'NONE'];
const counters = {};
for (const code of CODES) {
  for (const state of STATES) {
    counters[`${code}_${state}`] = new Counter(`resp_${code}_${state}`);
  }
}
const other = new Counter('resp_other_NONE');
const paid = new Trend('paid_ms', true);
// 본 구간에서 보낸 요청 수. 응답 수와 다르면 끝나지 않은 요청이 있는 것이다
const started = new Counter('started');

const arrival = (seconds, start, offset) => ({
  executor: 'constant-arrival-rate',
  rate: RATE,
  timeUnit: '1s',
  duration: `${seconds}s`,
  startTime: `${start}s`,
  preAllocatedVUs: Math.max(50, RATE * 3),
  maxVUs: 1500,
  env: { OFFSET: String(offset) },
});

const scenarios = { main: arrival(SECONDS, WARM, MAIN_OFFSET) };
if (WARM > 0) {
  scenarios.warm = arrival(WARM, 0, 0);
}

export const options = {
  scenarios,
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  const n = Number(__ENV.OFFSET) + exec.scenario.iterationInTest;
  if (exec.scenario.name === 'main') {
    started.add(1);
  }
  const response = http.post(`${__ENV.BASE}/v1/payments`, JSON.stringify({
    orderRef: `B-${n}`,
    channel: 'ONLINE',
    legs: [{ method: 'CARD', amount: 10000 }],
    authToken: 'mock-delay-100',
  }), {
    headers: {
      'Content-Type': 'application/json',
      'X-Client-Token': 'bench-on',
      'X-Member-Id': '1',
      'Idempotency-Key': `bench-${n}`,
    },
  });
  let body = null;
  try {
    body = response.json();
  } catch (e) {
    // 본문이 없거나 JSON이 아니면 상태 없음으로 센다
  }
  const state = body && STATES.includes(body.status) ? body.status : 'NONE';
  if (state === 'UNKNOWN') {
    console.log(`UNKNOWN_ID ${body.paymentId}`);
  }
  if (exec.scenario.name !== 'main') {
    return;
  }
  (counters[`${response.status}_${state}`] || other).add(1);
  if (response.status === 201 && state === 'PAID') {
    paid.add(response.timings.duration);
  }
}

export function handleSummary(data) {
  return { [__ENV.SUMMARY]: JSON.stringify(data) };
}
