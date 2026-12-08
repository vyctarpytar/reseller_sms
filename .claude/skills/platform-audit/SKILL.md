---
name: platform-audit
description: Full capacity, accuracy and security audit of the Synq SMS platform — the prod VM, Postgres, RabbitMQ, both apps (sms_reseller_backend + sms_smmp_gateway) and their code. Use when the user asks to audit the server or codebase, prepare for heavy traffic, find why sends/DLRs/reports are slow, check prod health, or "make sure we didn't miss anything". Read-only until the user approves each fix.
---

# Platform audit

Goal: find everything that limits **throughput, accuracy or safety** under heavy SMS traffic, measured
with numbers, then fix it one item at a time with the user's approval. Never change prod during the
audit itself.

## Ground rules

- **Read-only first.** The script and the queries below change nothing. Every fix (config, DDL,
  deploy, restart) needs the user's go-ahead. Pushing to `main` deploys, in either repo.
- Prod: `ssh -o BatchMode=yes deploy@62.171.173.25` (default key). `deploy` has NOPASSWD sudo. It
  **cannot read journald**: app logs are `/opt/logs/smart_gate_springboot-*.log` and
  `/opt/logs/sms_smmp_gateway-*.log`. Units: `sms-app` (backend), `smmp-app` (gateway).
- Query timestamps with `PGTZ=Africa/Nairobi` and `localtimestamp`. The columns hold EAT wall-clock;
  the DB session is UTC.
- **Restarting Postgres:** stop `sms-app` and `smmp-app` first. A consumer that loses the DB acks and
  loses its message. RabbitMQ holds queued work while both are down.
- Compare every finding against [reference/baseline.md](reference/baseline.md). That file records how
  prod is meant to be configured and what earlier audits already fixed. A drift from it is a finding;
  re-discovering a closed item is not.

## Step 1: Server and data (one command)

```bash
ssh -o BatchMode=yes deploy@62.171.173.25 'bash -s' \
  < .claude/skills/platform-audit/scripts/server_audit.sh > "$SCRATCH/audit.txt" 2>&1
```

It covers: host/CPU/RAM/disk/OOM, services and JVM flags, log sizes and rotation, ERROR/WARN types in
both apps, Safaricom `carrierMs` p50/p95/p99 and **average batch size**, RabbitMQ queues/alarms, PG
settings with `pending_restart`, connections, a 30-second cache-hit delta, per-table **write churn**
(updates per live row, HOT %), unused indexes, `pg_stat_statements` top queries, traffic by hour,
data red flags, SMPP receipt backlog and latency, callback backlog, and exposed ports and firewall.

Read it against the thresholds:

| Signal | Healthy | Investigate |
|---|---|---|
| `pending_restart` | all `f` | any `t`: a setting was changed but never took effect |
| Swap / OOM | 4 GB, near 0 used / 0 kills | swap used > 1 GB (RAM is short) or any OOM kill |
| Queue `messages` | ~0, consumers > 0 | backlog growing, or 0 consumers |
| `avg_batch` (Safaricom) | rises toward 50 under load | stays ~1 while a queue has a backlog |
| `carrierMs` p95 | < 1 s | > 2 s: carrier-bound, ask Safaricom for the TPS limit |
| Table `upd_per_row` | < 5 | > 20: something rewrites rows in a loop (the `inbound_dlr` lesson) |
| `dead` tuples | < 5 % of live | > 10 %, or `last_av` older than a week on a busy table |
| Query mean (UI-facing) | < 300 ms | > 1 s: rewrite it, or read a summary table |
| SMPP receipt p95 | < 2 s | > 5 s: check the `smpp.downstream.dlr.ready` consumers |
| `SENT >24h no DLR` | small and stable | growing: carrier DLRs are being lost |
| Exposed ports | 22, 80, 443, 2775 (+8443 if a carrier needs it) | 5432, 5672, 15672, 25672, 4369 reachable |

Also confirm the **live jar is the new build** (see the stale-jar note in the baseline): compare the
jar mtime and the unit's `ActiveEnterTimestamp` against the deploy run.

## Step 2: Code (both repos)

Grep for these. Each one cost real time or money before:

| Pattern | Why it's a problem | Grep |
|---|---|---|
| Function on an indexed column in a WHERE | defeats the index (dashboards 1.7 s → 0.1 s once fixed) | `cast(msg_created_date as date)` |
| `(:p IS NULL OR col = :p)` without casts | Postgres 42P18; also defeats indexes | `IS NULL OR` in `@Query` |
| DB clock in app SQL | UTC vs EAT skew of 3 h | `now()`, `current_date`, `current_timestamp` in `@Query` |
| JVM default clock | zone drift | `LocalDateTime.now()`, `new Date()` outside `AppTime` |
| Per-message work in a consumer or cron | N round trips; per-account row lock | loops calling `save(`, `findById(`, `.execute()` |
| Load-then-save of a whole row in a hot loop | rewrites every index, defeats HOT | `findById(...).ifPresent(... save` |
| Sequential outbound HTTP in a cron | one slow client stalls all tenants | `for (...) { ... .execute()` in `crons/` |
| Missing HTTP timeouts | a hung carrier pins threads | `new RestTemplate()`, OkHttp builders without timeouts |
| Publish without a confirm, or a swallowed publish exception | silently lost SMS | `convertAndSend` outside `RMQPublisher`, `catch (Exception e) {}` near publishes |
| `@Transactional` around long loops or HTTP | holds a DB connection for minutes | `@Transactional` on schedulers and exports |
| Report or dashboard aggregating `message_queue_arc` per click | grows with traffic | `SUM(`/`COUNT(` over the arc in report repos |
| Unbounded export or list | heap blow-up | `findAll()` without a page, Excel export without a cap |
| Enum value added or removed | CHECK constraint or orphaned rows (see global CLAUDE.md) | `@Enumerated(EnumType.STRING)` diffs |
| Page counting | billing drift | any `/ 160` or `/ 160.0`; all paths must use `SmsPages` (150) |

For each hit, decide whether it's on a hot path (send, DLR, callback, retry, schedule, login). Off-path
hits are low priority.

## Step 3: Report

Give the user **one table**: finding · evidence (a number) · impact under heavy load · fix · risk/effort.
Order it: data loss or billing errors → security → throughput → latency → housekeeping. Keep it
separate from what is already fine.

Then **fix one item at a time**: implement, compile with JDK 17, test against local Postgres and
RabbitMQ (and the mock DSDP where useful), commit, and deploy only when told. After each deploy, verify
on prod with numbers (`pg_stat_statements`, logs, the latency queries in the script) before moving on.
Finally, update [reference/baseline.md](reference/baseline.md) with anything new, so the next audit
starts from the true state.
