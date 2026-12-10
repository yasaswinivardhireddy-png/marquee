# Marquee

[![CI](https://github.com/yasaswinivardhireddy-png/marquee/actions/workflows/ci.yml/badge.svg)](https://github.com/yasaswinivardhireddy-png/marquee/actions/workflows/ci.yml)

**Membership commerce for a streaming service: sign-up, plans, recurring billing, dunning, partner bundles and member
messaging.** Java 21, Spring Boot 3, PostgreSQL and Kafka.

Billing systems fail in expensive ways: a retried request charges a card twice, two servers bill the same member, a
crash between "card charged" and "membership extended" leaves a member paying for nothing, a failed card silently
ends a membership. Marquee is built around those failure modes and tests each of them, including a CI run that
kills one of three instances in the middle of a billing run and audits that no one was charged twice and no one was
skipped.

## What it does

| Area | Behavior |
|---|---|
| **Sign-up** | `POST /v1/signups` with an `Idempotency-Key`: a retried or concurrent request replays the first response; the first payment is charged once even if the server crashes mid-request (a recovery job or the client's retry finishes it with the same processor key). |
| **Plans** | Per-country prices. Upgrades start immediately and add a prorated charge to the next invoice; downgrades start at the next billing date. `ETag`/`If-Match` rejects changes made from a stale read. |
| **Recurring billing** | Every instance runs the billing loop. Instances claim due subscriptions with `FOR UPDATE SKIP LOCKED` and a lease, so they share the work and take over a crashed instance's batch. One invoice per subscription and billing date (unique key); one processor charge per attempt (`renewal:<invoice>:<attempt>` idempotency key). |
| **Dunning** | Soft declines retry after 1, 3, 7 and 14 days; the member keeps access for a 7-day grace period, then the account goes on hold; a new payment method retries immediately; the membership ends after the last attempt. Hard declines go on hold right away. Paying late moves the billing day to the day of payment. |
| **Partners** | Memberships sold by partners (for example a telecom bundle) are activated with HMAC-signed requests (timestamp window against replays) and are idempotent by the partner's reference. Marquee never charges these members. |
| **Member messaging** | State changes write events to a transactional outbox in the same database transaction. A relay publishes them in order (one relay at a time, through a PostgreSQL advisory lock) to Kafka, keyed by member. The messaging consumer group sends welcome, receipt and "update your payment method" messages exactly once per event, however often an event is redelivered. |
| **Payments** | An HTTP processor client with timeouts and retries (exponential backoff and jitter, same idempotency key), and a processor simulator with failure injection: declines, outages, slow responses that outlive the client's timeout. |
| **Operations** | Spring Boot Actuator health, Prometheus metrics (`marquee.signups`, `marquee.charges`, `marquee.renewals`, `marquee.notifications`, billing batch timer), RFC 9457 problem details, virtual threads. |

## Architecture

```text
             clients / partners
                    │  REST (Idempotency-Key, If-Match, HMAC signatures)
   ┌────────────────▼─────────────────┐   ┌──────────────────────────────┐
   │ Marquee instance (×N)            │   │ payment processor            │
   │  sign-up · plans · partner API   │──▶│ (idempotent by key)          │
   │  billing loop (SKIP LOCKED+lease)│   └──────────────────────────────┘
   │  outbox relay (advisory lock)    │
   └───────┬──────────────────┬───────┘
           │ SQL              │ member-events (keyed by member)
   ┌───────▼───────┐   ┌──────▼──────┐   ┌──────────────────────────────┐
   │ PostgreSQL    │   │ Kafka       │──▶│ member messaging (consumer   │
   │ (all state)   │   │             │   │ group, dedupes by event id)  │
   └───────────────┘   └─────────────┘   └──────────────────────────────┘
```

All state lives in PostgreSQL, so instances are interchangeable and can be added or killed at any time.

## Results

From the chaos job in CI ([`scripts/chaos.py`](scripts/chaos.py)) on a 4-vCPU GitHub runner hosting three instances,
PostgreSQL 17 and Kafka:

| Measure | Result |
|---|---|
| Sign-up load | 3,000 sign-ups through 3 instances from 32 concurrent clients: **220 sign-ups/s**, p50 130 ms, p95 282 ms, p99 359 ms (2,850 created, 150 declined cards by design, 5% of payments hitting a flaky processor) |
| Renewal run while an instance dies | **3,135 renewals** in 31 s although one instance was killed with SIGKILL one second into the run; the survivors took over its leased batch when the 10 s lease expired |
| Exactly-once charges | **0** invoices charged twice; every paid invoice matches exactly one successful charge in the processor's ledger |
| Member messaging | **6,270** events published and **6,270** notifications sent through Kafka across a consumer-group rebalance: none lost, none duplicated |

**What the chaos run caught.** The first run sent 5,697 of 5,700 messages. The outbox relay marked rows as published
by id range (`id <= last published`), but ids come from a sequence and transactions do not commit in id order: a
transaction holding a lower id could commit between the relay's `SELECT` and its `UPDATE`, and its event was marked
published without being sent. The relay now marks exactly the rows it published, and
[`OutboxOrderingIT`](src/test/java/io/github/yasaswinivardhireddy/marquee/OutboxOrderingIT.java) reproduces the race
deterministically (it fails on the old code).

## API

| Method | Path | |
|---|---|---|
| `GET` | `/v1/plans?country=US` | plans and prices |
| `POST` | `/v1/signups` | sign up (requires `Idempotency-Key`) |
| `GET` | `/v1/members/{id}` | membership, with `ETag` |
| `POST` | `/v1/members/{id}/plan` | change plan (`If-Match` optional) |
| `POST` | `/v1/members/{id}/cancel`, `/resume` | cancel at the end of the paid period, or undo |
| `PUT` | `/v1/members/{id}/payment-method` | new payment method (retries an overdue invoice now) |
| `POST` | `/v1/partners/{partner}/activations`, `/deactivations` | partner API (`X-Partner-Timestamp`, `X-Partner-Signature`) |

```sh
curl -s -X POST localhost:8080/v1/signups -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
  -d '{"email":"ana@example.com","country":"US","plan":"STANDARD","paymentToken":"tok_visa"}'
```

## Running it

Requires Java 21, PostgreSQL and (optionally) Kafka.

```sh
mvn verify                       # tests run against an embedded PostgreSQL; the Kafka test runs if KAFKA_BOOTSTRAP is set
java -jar target/marquee.jar --marquee.sim.enabled=true                                   # in-process messaging
java -jar target/marquee.jar --marquee.sim.enabled=true --marquee.messaging.transport=kafka
```

The database is configured with `MARQUEE_DB_URL`, `MARQUEE_DB_USER` and `MARQUEE_DB_PASSWORD`; Flyway creates the
schema. `marquee.sim.enabled=true` turns on the processor simulator and the `/admin` endpoints used by the chaos test.

## Tests

- **Unit**: calendar-month periods, proration, partner signatures.
- **Integration** (over HTTP against a real PostgreSQL): idempotent and concurrent sign-ups, declines, processor
  outages and timeouts, crashes after the charge (finished by recovery without a second charge), renewals, four
  workers billing the same 300 members, a worker killed after charging and replaced, dunning to hold and recovery,
  exhausted retries, hard declines, proration and downgrades, cancellation, partner activations and signatures,
  redelivered events, the single-relay lock, events committed out of id order, and Kafka end to end. CI runs all 25
  tests, the Kafka test against a real broker.
- **Chaos** ([`scripts/chaos.py`](scripts/chaos.py), in CI): three instances, sign-up load through all of them, then
  a renewal run during which one instance is killed with SIGKILL; the audit checks renewals, double charges, the
  processor's ledger, event delivery and duplicate messages.

## Limitations

- Authentication of member requests is out of scope (it belongs in front of the service, in an API gateway).
- Prices, taxes and currencies are simplified: one price per plan and country, no tax calculation.
- The payment processor is a simulator; a real integration would map the processor's decline codes to soft and hard
  declines and store payment methods as processor tokens, as Marquee already does.

## License

MIT
