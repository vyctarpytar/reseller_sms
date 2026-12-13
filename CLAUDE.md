# CLAUDE.md

Multi-tenant **reseller SMS platform** (Synq Africa): this Spring Boot backend (Maven,
`com.spa.smart_gate_springboot`) plus a React + Vite frontend in [frontend/](frontend/) with its own
[frontend/CLAUDE.md](frontend/CLAUDE.md). The SMPP gateway is a separate repo (`../sms_smmp_gateway`)
sharing the same database and RabbitMQ.

Hierarchy: **TOP** (platform) → **RESELLER** → **ACCOUNT**. Units and cash flow down; every SMS is billed
against unit balances and sent via Safaricom or Airtel (or SMPP for Tanzania). Money moves through
M-PESA (STK in, B2C out).

## Commands

**Build with JDK 17.** The default JDK 21 breaks Lombok.

```bash
JAVA_HOME=<jdk-17> ./mvnw clean package -DskipTests      # what CI runs
JAVA_HOME=<jdk-17> ./mvnw spring-boot:run                # needs local Postgres + RabbitMQ; dev profile
JAVA_HOME=<jdk-17> ./mvnw test -Dtest=SomeClass#method
```

The app listens on 8443. Swagger is public.

## Architecture

Code is organized by **domain package** (`auth`, `user`, `account_setup/*`, `messaging/*`, `payment/*`,
`dashboad`, `crons`, `MQRes`, `config`), not by layer. `main()` starts with `AppTime.install()`.

**Auth and tenancy.** Stateless JWT (jjwt) carrying `layer`/`role`/`authorities`; lifetime is 12 h,
configured **in milliseconds**. Issued tokens are persisted so logout can revoke them. Public prefixes:
`/auth/**`, `/api/v2/public/**` (DLRs), `/api/v2/payment/**` (M-PESA), `/api/v2/sandbox/**` (API key),
Swagger. **Tenant scoping is per-controller**: the frontend sends `reseller_id`/`account_id`, and
controllers must validate through `AccountService.resolveAccountScope(user, accountId)`. Never trust the
raw param. TOP drilling into a reseller needs the `reseller_id` override handled in each controller.

**API**: `/api/v2/**` is live, and new endpoints go there. `/api/v1/**` is legacy or admin.

### SMS pipeline

1. Controllers (`MessageController` web, `IncomingController` public, `ApiController` API key) →
   `QueueMsgService` / `ApiKeyService` publish through **`RMQPublisher` (publisher confirms, separate
   connection)**, in chunks. A publish failure must surface; never swallow it.
2. `MQReceiverSynq` is a **batch listener** (50 per batch, 8 → 16 consumers). `SmsDispatchService.reserveBatch`
   inserts the arc rows (`msg.message_queue_arc`, never deleted) and debits each account **once** with
   the guarded `acc_msg_bal >= :dedAmt` UPDATE, and only then sends. Idempotency comes from the UNIQUE
   index on `msg_dedup_key`. Every message is acked in `finally`; nothing is requeued.
3. Routing (`SafBulkService.sendArcSms`): Tanzanian `255…` → SMPP (`SmppRouteService`); API-key sends
   to known Airtel numbers → Airtel; everything else → Safaricom DSDP v2, **up to
   `safaricom.max-dataset-size` (50) per request**. Page count is `SmsPages`: **150 characters per page**,
   on every path.
4. DLRs: `/api/v2/public/dlr` → queue → `SafDlrService` updates the arc (a `DeliveredToTerminal`
   status is final). For SMPP-originated rows it then publishes the dedup key to
   `smpp.downstream.dlr.ready` (`SmppDlrNotifier`), so the gateway forwards the client's receipt at once.
5. Retries (`SchedulingConfig`): one batched query, `msg_send_attempts` + `msg_next_retry_at`
   (1/5/15/60 min, max 5). `msg_retry_count` is the **callback** counter. Client HTTP callbacks
   (`crons/ClientDeliveryResponses`) go out in parallel per host.

Schedules (`ScheduleService`) run every 15 s, release each due campaign once (dedup `sched:<id>:…`), and
mark anything more than 60 min late MISSED.

**Sender IDs are per network** (`sh_msn_provider` SAFARICOM/AIRTEL/TELKOM). Uniqueness is
`(sh_code, sh_reseller_id, sh_msn_provider)` and `(sh_code, sh_acc_id, sh_msn_provider)`; never use
`sh_code` alone. Airtel picks the account's (else the reseller's) AIRTEL sender, falling back to
`sms.airtel.defaultSenderId`. A boot routine stamps legacy rows and drops the old UNIQUEs.

**`msg.airtel_numbers`**: a number is recorded only on a Safaricom `DeliveryImpossible` when Safaricom has
**never** delivered to it (`SWITCHPORT` rows don't count), and a later `DeliveredToTerminal` removes it.
Only API-key sends consult it.

**SMPP** (`account_setup/smpp`): `smpp.smpp_connections` is **owned by the gateway**; mirror its columns
and don't add any. SERVER rows are what clients bind with (`acc_id` = who gets billed). CLIENT rows
(upstream SMSCs) are TOP-only. `system_id` is immutable and rows are never deleted (the gateway caches
system_id → account for 30 min). SMPP 3.4 limits: system_id ≤ 15 chars, password ≤ 8, stored in plaintext.
`acc_smpp_enabled` is written only by `AccountRepository.updateSmppEnabled`.

**Reports**: daily and status usage read `msg.rpt_daily_status` (`DailyStatusSummaryService`, rebuilt
every 2 min / 30 min / nightly). Never aggregate the raw arc per click.

**Status list**: the status dropdown reads `msg.msg_status_catalog` through `MsgStatusService` (cached;
seeded after boot and every 30 min by hopping the `msg_status` index; code that stores a carrier-supplied
status calls `register`). Never `SELECT DISTINCT msg_status` on the arc: it took 7.5 s warm, 20 s+ under
load, and tripped the Hikari leak warning on every page load.

### Wallet: see [WALLET_DEPLOYMENT.md](WALLET_DEPLOYMENT.md), whose money-flow table is authoritative

`cash_wallet` (one per reseller plus `TOP_PLATFORM`, `@Version`) and `cash_wallet_transaction`, an
append-only signed ledger in KSH or UNIT whose **unique `externalRef` is the idempotency key**.
`WalletService.credit/debit` lock the row. Only cash credits (`smsPaymentId != null`) touch the wallet.
M-PESA goes through the Waretech gateway (`WaretechMpesaService`); direct Daraja is deprecated.
Withdrawals are OTP-gated; a failed B2C is reversed atomically (`B2cTransaction.reversed`).

## Time

Every timestamp comes from **`AppTime.now()/today()/nowDate()`** (Africa/Nairobi), never from
`LocalDateTime.now()`/`new Date()`. **No query may read the DB clock** (`now()`, `current_date`): the
Postgres session is UTC, so bind `AppTime` values as parameters, and never give a column `DEFAULT now()`.
Columns are `timestamp without time zone` holding EAT. The SMPP gateway reads `msg_delivered_date` back
into receipts, so this zone is a contract. `AppTimeTest` enforces it.

## Database conventions

- Postgres `synq_africa_rds`, schemas `msg` and `js_core`, `ddl-auto: update`.
- Entities use `@Entity(name = "snake_table")`: **JPQL must use that name**, or boot aborts.
- Optional filters: use a JPA `Specification`, or **cast every param** (`cast(:p as uuid) is null or …`).
  A bare `(:p IS NULL OR …)` fails with 42P18.
- Native SQL: write `cast(x as numeric)`, never `x::numeric` (Hibernate reads `:numeric` as a param).
- Date filters must be ranges on the raw column (`>= :from and < :to + 1`), not
  `cast(msg_created_date as date)`.
- **`ddl-auto` traps**: adding an enum value leaves the old CHECK constraint in place, so drop it;
  removing one orphans rows, so remap them in SQL; Hibernate never drops columns and only ever adds
  UNIQUEs (widening one needs a boot sweep of the old). There is no CI migration step; manual DDL is
  listed in WALLET_DEPLOYMENT.md.

## Deploy

A **push to `main` deploys.** [deploy.yml](.github/workflows/deploy.yml) (backend, ignores `frontend/**`)
builds the jar, copies it to `/opt/apps/` and restarts `sms-app`; [react.yml](.github/workflows/react.yml)
builds the frontend into `/var/www/html/sms`. A green run has silently left a stale jar running
before, so verify the jar mtime and the restart time on prod after every deploy.

Secrets (`DB_PASSWORD`, `RABBITMQ_PASSWORD`, `REDIS_PASSWORD`, `JWT_SECRET_KEY`, `SAF_SDP_PASSWORD`,
`SAF_REST_PASSWORD`) have **no defaults**. Prod gets them from GitHub secrets, written by CI to
`/opt/apps/sms-app.env` (single-quoted, because systemd treats `#` as a comment) plus a drop-in. Locally
they come from the gitignored `application-dev.properties`. To add one: placeholder, `printf` line in
the "Push secrets" step, `envs:`/`env:`, `gh secret set`, dev properties. `deploy.yml` ignores its own
path, so use `gh workflow run deploy.yml` for workflow-only changes. DB, RabbitMQ, Redis and JWT were
rotated on 2026-12-08. DB/RabbitMQ/Redis are shared with the gateway, so a rotation changes the server
user, both `/opt/apps/*.env` files and the GitHub secret in **both** repos, then restarts both apps (a JWT
change logs everyone out). `SAF_SDP_PASSWORD`/`SAF_REST_PASSWORD` are still in git history and can only
be changed at Safaricom.

## Ops

Prod is one 4-core, 8 GB VM (4 GB swapfile, swappiness 10) running Postgres, RabbitMQ, Redis and both JVMs. For audits,
capacity work or "why is X slow", use the **`platform-audit` skill**
([.claude/skills/platform-audit](.claude/skills/platform-audit/SKILL.md)); its `reference/baseline.md`
is the record of how prod is meant to be configured. **Restart Postgres only with `sms-app` and
`smmp-app` stopped.**
