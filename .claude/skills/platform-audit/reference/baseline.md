# Prod baseline — what "correct" looks like (last audit 2026-12-08)

Update this file at the end of every audit. Anything that differs on prod is a finding.

## Box

One Contabo VM: 4 vCPU, 7.8 GB RAM, 4 GB `/swapfile` (in fstab, `vm.swappiness=10` in
`/etc/sysctl.d/99-synq-swap.conf`): a safety net against OOM kills, not working memory. Postgres 16, RabbitMQ,
Redis, nginx, the backend JVM (`sms-app`) and the SMPP gateway JVM (`smmp-app`) all share it.
Design principle: **bounded concurrency**, meaning capped pools and hard timeouts everywhere. The send
path is network-bound, so its threads hold no DB connection while they wait on the carrier.

RAM budget: OS+nginx ~0.75 GB · Postgres ~2 GB (1 GB shared_buffers) · RabbitMQ ≤ 1.5 GB ·
backend heap ≤ 2.5 GB · gateway ~1.2 GB. Low idle "free" RAM is the page cache doing its job; don't
chase it.

## Server config (applied 2026-12-08)

- **Postgres** (`ALTER SYSTEM`, in `postgresql.auto.conf`): `shared_buffers=1GB`,
  `shared_preload_libraries=pg_stat_statements`, `effective_cache_size=3GB`, `work_mem=8MB`,
  `maintenance_work_mem=256MB`, `random_page_cost=1.1`, `effective_io_concurrency=200`,
  `max_wal_size=2GB`, `min_wal_size=512MB`, `checkpoint_completion_target=0.9`, `wal_compression=on`,
  `idle_in_transaction_session_timeout=10min`, `log_min_duration_statement=2s`. `max_connections=100`
  must stay ≥ Hikari (32) + gateway pool (20) + admin. `synchronous_commit` stays **on** (billing).
  Per-table autovacuum `scale_factor 0.02 / analyze 0.01` on `msg.message_queue_arc` and
  `smpp.inbound_dlr`.
- **RabbitMQ** `/etc/rabbitmq/rabbitmq.conf`: `vm_memory_high_watermark.absolute=1536MB`,
  `disk_free_limit.absolute=2GB`.
- **JVMs**: `JAVA_TOOL_OPTIONS=-Xms1g -Xmx2560m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError` (systemd drop-in).
- **Logs**: `/etc/logrotate.d/synq-apps`, daily or at 500 MB, 14 kept, compressed, copytruncate.
- **Indexes**: [db/performance_indexes.sql](../../../../db/performance_indexes.sql) applied, plus
  `idx_grp_members_group`. Duplicates `ix_mqa_dedup_key`, `message_queue_arc_msg_id_idx`,
  `..._msg_acc_id_idx` and `..._msg_code_msg_sub_mobile_no_idx` were dropped. Don't re-add them.
- **Backups**: `/opt/backups/inbound_dlr_2026-12-08.dump` (the 1.48M rows purged that day).
- **Postgres access** (2026-12-08): `listen_addresses=localhost`; pg_hba allows the socket by `peer`
  and TCP from 127.0.0.1/::1 only. The old first-line `local all all trust` is commented out; don't restore it.
- **Firewall** (ufw, since 2026-12-08): allow 22, 80, 443, 2775 (+ "Nginx Full") only. Postgres,
  RabbitMQ, Redis, Erlang and 8443 are localhost-only: carriers and M-PESA reach the app through nginx.
- **Credentials** rotated 2026-12-08 (DB `synqadmin`, RabbitMQ `synqadminuser`, Redis `requirepass`, JWT
  key). RabbitMQ `guest` was deleted. Only `synqadmin`/`synqadminuser` from 127.0.0.1 should appear.

## App design that must hold (regressions are findings)

- **Send consumer** (`MQReceiverSynq`) is a **batch listener**: prefetch = batch =
  `sms.listener.batch-size` (50), concurrency 8 → 16. Each account is reserved with **one** guarded debit
  per batch (`SmsDispatchService.reserveBatch`), and Safaricom gets up to `safaricom.max-dataset-size`
  (50) per DSDP request. Every message is acked in `finally`; never requeue.
- **Publishing** uses `RMQPublisher` with confirms, on a separate publisher connection. Two AMQP
  connections per app is intended.
- **Idempotency**: `msg_dedup_key` has a UNIQUE index (`uq_mqa_dedup_key`), and arc rows are never
  deleted.
- **Retries**: `msg_send_attempts` and `msg_next_retry_at` (1/5/15/60 min), capped by
  `sms.retry.max-attempts`=5. `msg_retry_count` belongs to **client callbacks**; don't reuse it.
- **Client callbacks** (`ClientDeliveryResponses`): parallel per host, 16 threads, 4 streams per
  host, a host skipped after 3 failures in a row.
- **SMPP receipts**: the backend publishes the `smpp:` dedup key to `smpp.downstream.dlr.ready` after
  every DLR, and the gateway forwards it at once (plain-text listener factory). The gateway sweep runs
  every 5 s as a safety net; rows the carrier hasn't reported on yet are re-checked on an age ladder;
  offline clients' rows are not touched; finished rows are purged nightly after 7 days.
- **Reports**: daily and status usage read `msg.rpt_daily_status` (rebuilt every 2 min / 30 min /
  nightly), never the raw arc.
- **SMS pages**: `SmsPages`, 150 characters per page, everywhere.
- `spring.jpa.open-in-view=false`. JWT lifetime is 12 h (in ms); the frontend has no refresh flow.
- **Time**: `AppTime` only, and no DB clock in app queries.

## Reference numbers (2026-12-08, for before/after comparisons)

Traffic peak ~17k SMS/h · carrier p50 263 ms / p95 937 ms · SMPP receipt p95 0.55–0.7 s ·
dashboard date queries 0.11 s · reports 2–3 ms · arc 1.94M rows (2.7 GB) · `inbound_dlr` ~140k rows.

## Known open items (not yet fixed: confirm with the user before re-raising)

- `SAF_SDP_PASSWORD`/`SAF_REST_PASSWORD` are in git history; only Safaricom can change them.
- RabbitMQ (5672/15672/25672, epmd 4369) and the backend (8443) still listen on all interfaces;
  only ufw keeps them private. Binding them to 127.0.0.1 needs a RabbitMQ restart / `server.address`.
- `/opt/apps/java_pid2965837.hprof` (1.3 GB heap dump, 2026-09-05) holds SMS content and old
  credentials. Delete once the user confirms.
- CSV upload sends no sender ID, so its messages fail in the consumer.
- `api/v2/account/filter` fails with "smallint = character varying" on some filters.
- 13 active API keys past expiry. Expiry is logged but not enforced, by decision.
- `AbsentSubscriber` is reported to SMPP clients as DELIVRD, by business rule.
- One dashboard count query (`message_count … delivered_count`) averages ~160 ms; watch it as the arc grows.
- Ideas not yet done: ask Safaricom for the account's TPS limit and the largest `dataSet` it accepts;
  move Postgres or RabbitMQ to its own VM once one box can't keep up.

## Stale-jar gotcha

A green CI run has silently left the old jar running before. After every deploy, check the jar mtime,
`systemctl show <unit> -p ActiveEnterTimestamp`, and one endpoint or log line that only the new code
produces.
