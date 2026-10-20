// core-api load test (roadmap 5.2) against the IMPLEMENTATION_PLAN §2 targets: 2,000 req/s at peak, p99 under 300 ms for
// non-payment endpoints, and no failed requests. drills/README.md says how to run it; the rate is set per run.
//
//   BASE_URL   the backend (default http://localhost:8080)
//   RATE       browsing requests per second (default 200; the target is 2000)
//   DEALS      deals per second, each 4 writes (default 5)
//   DURATION   default 2m
import { check } from "k6";
import http from "k6/http";
import { SharedArray } from "k6/data";
import { randomBytes } from "k6/crypto";

const BASE = __ENV.BASE_URL || "http://localhost:8080";
const RATE = Number(__ENV.RATE || 200);
const DEALS = Number(__ENV.DEALS || 5);
const DURATION = __ENV.DURATION || "2m";

const tokens = new SharedArray("tokens", () => JSON.parse(open(__ENV.TOKENS || "./tokens.json")));

export const options = {
  discardResponseBodies: false,
  scenarios: {
    browse: {
      executor: "constant-arrival-rate",
      exec: "browse",
      rate: RATE,
      timeUnit: "1s",
      duration: DURATION,
      preAllocatedVUs: Math.max(50, RATE / 4),
      maxVUs: Math.max(200, RATE),
    },
    deals: {
      executor: "constant-arrival-rate",
      exec: "deal",
      rate: DEALS,
      timeUnit: "1s",
      duration: DURATION,
      preAllocatedVUs: Math.max(10, DEALS * 4),
      maxVUs: Math.max(50, DEALS * 20),
    },
  },
  thresholds: {
    "http_req_duration{kind:read}": ["p(99)<300"],
    "http_req_duration{kind:write}": ["p(99)<300"],
    http_req_failed: ["rate<0.001"],
    checks: ["rate>0.999"],
  },
};

/** A random UUID for each Idempotency-Key. */
function uuidv4() {
  const b = new Uint8Array(randomBytes(16));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  const hex = [...b].map((x) => x.toString(16).padStart(2, "0")).join("");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

const pick = () => tokens[Math.floor(Math.random() * tokens.length)];
const auth = (token, extra = {}) => ({ headers: { Authorization: `Bearer ${token}`, ...extra } });
const write = (token) => auth(token, { "Content-Type": "application/json", "Idempotency-Key": uuidv4() });

/** A customer looking at their deals: who am I, my escrows, my offers. */
export function browse() {
  const token = pick();
  const path = ["/v1/me", "/v1/escrows", "/v1/offers"][Math.floor(Math.random() * 3)];
  const response = http.get(`${BASE}${path}`, { ...auth(token), tags: { kind: "read", name: path } });
  check(response, { "read 200": (r) => r.status === 200 });
}

/** A seller offers, a buyer claims and accepts, the buyer cancels: every write a deal makes before money moves. */
export function deal() {
  const seller = pick();
  let buyer = pick();
  while (buyer === seller) buyer = pick();
  const phone = () => `telebirr:09${String(Math.floor(10_000_000 + Math.random() * 89_999_999))}`;
  const offer = http.post(
    `${BASE}/v1/offers`,
    JSON.stringify({
      role: "SELLER",
      amount: { minor: "500000", currency: "ETB" },
      feePayer: "SELLER",
      description: "Load test",
      deliveryDeadline: new Date(Date.now() + 3 * 86_400_000).toISOString(),
      inspectionHours: 48,
      destination: phone(),
    }),
    { ...write(seller), tags: { kind: "write", name: "create offer" } },
  );
  if (!check(offer, { "offer 201": (r) => r.status === 201 })) return;
  const claimed = http.post(
    `${BASE}/v1/offers/claim`,
    JSON.stringify({ inviteCode: offer.json("inviteCode"), destination: phone() }),
    { ...write(buyer), tags: { kind: "write", name: "claim offer" } },
  );
  if (!check(claimed, { "claim 201": (r) => r.status === 201 })) return;
  const id = claimed.json("id");
  const accepted = http.post(`${BASE}/v1/escrows/${id}/accept`, null, { ...write(buyer), tags: { kind: "write", name: "accept" } });
  check(accepted, { "accept 200": (r) => r.status === 200 });
  const cancelled = http.post(`${BASE}/v1/escrows/${id}/cancel`, null, { ...write(buyer), tags: { kind: "write", name: "cancel" } });
  check(cancelled, { "cancel 200": (r) => r.status === 200 });
}
