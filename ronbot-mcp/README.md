# ronbot-mcp

MCP ops server for Cloudbeds. Exposes allowlisted job enqueue, job/queue queries, log search, and live Cloudbeds booking/availability tools (proxied to `ronbot-read-api`).

## Architecture

- **This package (TypeScript)** — MCP tools over stdio; MySQL for jobs/job_scheduler/queue; log file search; HTTP client to read-api
- **`ronbot-read-api` (Java)** — live `CloudbedsScraper` reads; one child Spring context per property (`crh`/`hsh`/`rmb`/`lsh`)

Cloudbeds mutations are never done from MCP. DB writes are limited to allowlisted `wp_lh_jobs` enqueue, ops-safe job status/param edits, and CRUD on live `job_scheduler` / `job_scheduler_param`.

WhatsApp `reception` agents start this server with `RONBOT_MCP_PERSONA=reception` and `RONBOT_MCP_ALLOWED_PROPERTIES` (comma-separated). Unset means unrestricted (Cursor IDE and WhatsApp `ops`). Reception rejects other hostels on property-scoped tools, defaults occupancy / Channel Production to the allowed set, refuses report `property=all`, and does not register Metabase tools. `get_availability` stays all-hostel.

## Tools

| Tool | Purpose |
|------|---------|
| `list_properties` | Property ids |
| `get_job` / `list_jobs` | `wp_lh_jobs` |
| `update_job_status` | Ops-safe status change on `wp_lh_jobs` (abort/pause/requeue/retry) |
| `update_job_params` | Upsert/delete `wp_lh_job_param` (refuses while `processing`) |
| `list_job_schedulers` / `get_job_scheduler` | Processor schedules (`job_scheduler`) |
| `create_job_scheduler` / `update_job_scheduler` / `delete_job_scheduler` | CRUD on `job_scheduler` (+ params) |
| `get_job_queue_stats` | submitted / processing / retry counts |
| `search_logs` | Grep property log dirs |
| `get_booking` | Booking search by visible id / OTA ref / guest name (calendar DB first for names, then Cloudbeds; returns a list) |
| `search_reservations` | Live Cloudbeds reservation list by free text and/or stay/checkin/checkout/booked date ranges, statuses, OTA sources (read-api; max 1000 rows, 200 via ronbot-bridge) |
| `search_gmail` | Search a hostel reception Gmail inbox (read-api → property `GmailService`; raw `q` and/or structured filters) |
| `list_transactions` | Live folio lines (read-api; unique match required; includes `paymentId` for voids) |
| `get_booking_timeline` | Live booking + transactions + job history (name queries: calendar first) |
| `void_transaction` | Enqueue void of a folio payment (`VoidFolioPaymentJob`; staff must ask explicitly) |
| `lock_bed` / `unlock_bed` | Enqueue native Cloudbeds calendar bed lock/unlock (`CloudbedsLockBedJob` with `lock=true|false`) |
| `check_stay_continuation` | Cleaning / extension: staying on past checkout? (same reservation or linked follow-on in same beds) |
| `get_availability` | Live sellable beds/rooms by room type (read-api; single property, subset, or all hostels in one call) |
| `get_channel_production` | Live Channel Production numbers by source for one month (read-api; single property, subset, or all hostels in one call) |
| `get_occupancy` | Live % of beds occupied over a date range, with monthly breakdown (read-api; single property, subset, or all hostels) |
| `insert_job` | Allowlisted enqueue only (`email` / `to_emails` params accept aliases accounts/hannah/jay/ron) |
| `enqueue_quarterly_evl_6plus_report` | Enqueue EVL nights-6+ room revenue xlsx email job (Edinburgh crh/hsh/rmb or all) |
| `enqueue_channel_production_report` | Enqueue Channel Production xlsx email job (month vs same month in previous 2 years) |
| `email_spreadsheet` | Build a formatted xlsx from agent-supplied table data and email it right away from the ronbot Gmail account (internal recipients only) |
| `email_sql_report` | Run read-only SQL server-side (one query per sheet), build a formatted xlsx and email it (internal recipients only). Only when `RONBOT_SQL_RO_*` is set |
| `describe_sql_tables` | List backoffice DB tables (tagged key / other / defunct) or one table's columns. Only when `RONBOT_SQL_RO_*` is set |
| `run_sql` | One read-only ad-hoc SELECT on any table (row cap, 15s timeout). Only when `RONBOT_SQL_RO_*` is set |

### `insert_job` allowlist

| `job_type` | Required params |
|------------|-----------------|
| `HousekeepingJob` | `selected_date` (YYYY-MM-DD) |
| `AllocationScraperJob` | `start_date`, `days_ahead` |
| `CalculateEdinburghVisitorLevyForBookingJob` | `reservation_id` |
| `ChargeNonRefundableBookingJob` | `reservation_id` |
| `HostelworldPayNowPaymentJob` | `reservation_id` |
| `AirbnbPrepaidPaymentJob` | `reservation_id` |
| `AirbnbImportTransactionJob` | `confirmation_code` (optional `action`) |
| `PollAirbnbPayoutEmailsJob` | optional `days_back` (default 14; amount-mode hostels only) |
| `VoidAirbnbServiceFeeOnCancelJob` | `reservation_id` |
| `VoidFolioPaymentJob` | `reservation_id` plus `payment_id` or `transaction_id` (prefer `void_transaction`) |
| `CloudbedsLockBedJob` | `reservation_id`, `lock` (`true`\|`false`; optional `room_id` / `booking_rooms_id`; prefer `lock_bed` / `unlock_bed`) |
| `RunQuarterlyEvl6PlusNightsReportJob` | `email` (or alias accounts/hannah/jay/ron) |
| `RunChannelProductionReportJob` | `year_month` (YYYY-MM), `to_emails` (comma-delimited; each entry may be an alias) |
| `SendStayContactDigestEmailJob` | `to_emails`, `stay_date` (YYYY-MM-DD). Optional: `cc_emails`, `booked_within_hours`, `stop_after_date`, `columns` (default `reservation_id,email`), `subject`, `include_cancellations` (default true). Emails guests in-house on `stay_date` booked in the last `booked_within_hours`, plus a cancelled block (last 24h) when there are any. Digest columns are checked by `src/jobs/stayContactDigest.ts` |
| `SendTemplatedEmailJob` | `reservation_id`, `email_template`. Optional: `archive_note_yn` (`Y`/`N`), `replacement_map` (JSON). Sends the named template to the guest on the reservation |

### `lock_bed` / `unlock_bed`

- Required: `property`, `reservation_id`; for multi-room bookings also `room_id` (e.g. `112210-6`) or `booking_rooms_id`
- Prefetches the booking via read-api (`get_booking_timeline`); refuses unassigned rooms and already locked/unlocked when `rooms[].isRoomLocked` is present
- Enqueues `CloudbedsLockBedJob` with `lock=true` / `lock=false` (processor sends calendar WebSocket `room_lock` / `room_unlock` and waits for confirmation)
- Requires the hostel processor WebSocket monitor to be connected

### `void_transaction`

- Required: `property`, `reservation_id`, and exactly one of `payment_id` (preferred, from timeline/transactions) or folio `transaction_id`
- Prefetches the folio via read-api and refuses already-voided / non-voidable lines
- Enqueues `VoidFolioPaymentJob` (processor posts MFD-style `connect/payment/add` with `transaction_type=Void`)
- Only when staff explicitly ask to void a payment; gateway charges still need refunds, not void

### `update_job_status` / `update_job_params`

- `update_job_status`: `property`, `job_id`, `status` (`submitted` | `aborted` | `paused` | `retry`)
  - Allowed: → `aborted` from submitted/retry/paused/failed/processing; → `paused` from submitted/retry; → `submitted` (requeue) from failed/aborted/paused/retry/completed; → `retry` from processing/failed/aborted
  - Never sets `completed` or `processing`. Requeue clears `processed_by` / `start_date` / `end_date`
- `update_job_params`: `property`, `job_id`, optional `set` map and/or `delete` name list; refuses while status is `processing`

### `job_scheduler` tools

Processors poll `job_scheduler` / `job_scheduler_param`.

- `list_job_schedulers` / `get_job_scheduler` — inspect schedules
- `create_job_scheduler` — allowlisted `job_type` (same file as `insert_job`); exactly one of `repeat_time_minutes` or `repeat_daily_at` (`HH:MM` / `HH:MM:SS`); optional `active` (default true) + `parameters`
- `update_job_scheduler` — toggle `active`, change repeat (setting one clears the other), upsert/delete params
- `delete_job_scheduler` — deletes params then the scheduler row

### Email aliases

Shorthand for job `email` parameters (config/`email-aliases.json`):

| Alias | Address |
|-------|---------|
| `office` / `alice` | office@example.com |
| `bob` | bob@example.com |
| `carol` | carol@example.com |

Each value is either an address string or an object with the user's WhatsApp identities:

```json
{
  "office": "office@example.com",
  "bob": { "email": "bob@example.com", "whatsapp": ["+447700900003", "12345678901234@lid"] }
}
```

`whatsapp` entries are phone numbers (`+`, spaces and dashes ignored; stored as `<digits>@c.us`) or full JIDs (`@c.us` / `@lid`). `ronbot-bridge` reads the same file to resolve the WhatsApp sender to a `Requester=<alias>` prompt line, so "send me the latest channel report" is emailed to that user. MCP itself only resolves aliases; it never sees the sender.

### `enqueue_quarterly_evl_6plus_report`

- Required: `email` (address or alias above)
- Property: `property` = `crh`\|`hsh`\|`rmb`\|`all`, or `properties` array; omit neither — tool errors so the agent asks
- Edinburgh only (not `lsh`)

### `enqueue_channel_production_report`

- Required: `year_month` (YYYY-MM), `to_emails` (array of addresses or aliases)
- Property: `property` = `crh`\|`hsh`\|`rmb`\|`lsh`\|`all`, or `properties` array; omit neither — tool errors so the agent asks
- One job per property; each emails `{PROP} Channel Report {Month} {Year}.xlsx` with one sheet per year (requested month plus the same month in the previous 2 years)

### `email_spreadsheet`

- Required: `to` (array of internal addresses or aliases — see [Recipient policy](#recipient-policy)), `subject` (also the file name unless `filename` is given), `sheets` (1–10)
- Each sheet: `name`, optional `title` / `subtitle`, `columns[]` (`header`, `type` = `text`\|`integer`\|`number`\|`currency`\|`percent`\|`date`, optional `decimals`, `width` 8–60, `wrap`, `negative_red`, `total` = `sum`\|`avg`\|`min`\|`max`\|`count`), `rows` (arrays of string/number/null in column order, max 5000), optional `totals` (zero-based numeric column indexes, summed in a bold `SUM()` row; a column's own `total` wins) and `notes` (footnotes)
- Percent values are passed as 0–100; dates as `YYYY-MM-DD` (optionally with `HH:mm`); numeric strings like `£1,234.50` are parsed
- Built in memory with `exceljs` (`src/reports/xlsx.ts`): bold header with fill, frozen header row, autofilter, £/%/date formats, auto column widths
- Sent with `nodemailer` over Gmail SMTP (`src/reports/mailer.ts`) using an app password. Credentials come from GCP secrets `ronbot_gmail_user` / `ronbot_gmail_app_password`; locally `RONBOT_GMAIL_USER` / `RONBOT_GMAIL_APP_PASSWORD` override them. `RONBOT_REPORT_FROM_NAME` sets the sender name (default `Ronbot`). `RONBOT_REPORT_FROM_ADDRESS` optionally sends from an alias of the Gmail user; it must be listed under Gmail Settings → Accounts → "Send mail as", or Gmail rewrites From to the account address
- Runs in the MCP process inside `ronbot-bridge`, independent of the hostel processors

### `email_sql_report`

Replaces ad-hoc shell report scripts: the SQL runs inside the MCP process, so rows never pass through the model and nothing is retyped.

- Required: `to`, `subject`, `sheets` (1–10); optional `body`, `filename`, `requested_by`
- Each sheet: `name`, `property` (`crh`\|`hsh`\|`rmb`\|`lsh`; cross-database joins still work), `sql` (one SELECT, validated like `run_sql`), optional `title` / `subtitle` / `notes` / `totals`, and `columns[]` by position with the same layout options as `email_spreadsheet` plus an optional `header` override. Types default from the SQL column type (decimal → `number`, int → `integer`, date/datetime → `date`); set `currency` / `percent` explicitly (percent is 0–100)
- All maths belongs in SQL (VAT `/ 1.2`, nights proration, `ROUND`, `YEARWEEK`, `GROUP BY`); layout is declarative only, no code runs
- Row cap 5000 per sheet and 30s per query (`runReportSelect` in `src/db/adhocSql.ts`). A truncated sheet fails the whole call and nothing is sent
- Returns row counts, column types and a 3-row preview per sheet; the audit log records every query and recipient
- Cloudbeds-live data (`list_transactions` etc.) is not in SQL: use `email_spreadsheet` for that
- Offline checks: `npm run check:email-report`

### Recipient policy

`email_spreadsheet`, `email_sql_report`, both `enqueue_*_report` tools and `insert_job` / `create_job_scheduler` email params (`email`, `to_emails`) go through `src/email/recipientPolicy.ts`. After alias resolution an address is accepted only if its domain is exactly `macbackpackers.com` or `macbackpackerstours.com` (no subdomains), or it is the email of an alias in `config/email-aliases.json`. Override the domain list with `RONBOT_EMAIL_ALLOWED_DOMAINS` (comma-separated).

### `get_channel_production`

- Required: `month` (YYYY-MM); optional `property` / `properties` (omit both for all hostels)
- Proxies `GET /ronbot/{property}/channel-production?month=YYYY-MM` on read-api
- Returns per-source revenue, room nights, ADR, % shares and `commission` (revenue / divisor from `wp_lh_booking_source_lookup`, e.g. Booking.com, Agoda, Airbnb; null when none applies), plus totals: `revenue`, `roomsSold`, `commission` (sum of per-source commission), `netRevenue`, `avgPricePerBed`, `occupancyPct`

### `get_occupancy`

- Required: `from`, `to` (YYYY-MM-DD, inclusive, max 366 nights); optional `property` / `properties` (omit both for all hostels)
- Proxies `GET /ronbot/{property}/occupancy?from=&to=` on read-api (Data Insights classic Occupancy report; one request per calendar year)
- Returns overall `occupancyPct` (weighted by nights of each month inside the range), `bedsBooked`, `revenue`, and `months[]` with the same fields per month

### `search_reservations`

- Optional: `query` (free text: name, reservation number, OTA ref), `stay_from`/`stay_to`, `checkin_from`/`checkin_to`, `checkout_from`/`checkout_to`, `booked_from`/`booked_to` (YYYY-MM-DD, inclusive; a lone from/to is a single day), `statuses` (comma-separated), `sources` (comma-separated OTA names as in Cloudbeds), `max_rows`. At least `query` or one date range is required.
- Proxies `GET /ronbot/{property}/reservation-search?query=&stayFrom=&stayTo=&...&limit=` on read-api (Cloudbeds `mapi/reservation/list`, paging stops at the limit)
- Row cap: read-api default/hard max 1000; the MCP caps at `RONBOT_SEARCH_MAX_ROWS` (default 1000, set to 200 by ronbot-bridge); `max_rows` can only lower it
- Returns `count`, `truncated` (more rows matched) and compact `reservations[]` rows (reservationId, identifier, thirdPartyIdentifier, status, names, source, dates, nights, bookingDate, grandTotal, balanceDue)
- Use it to resolve name-based filters for SQL: guest names are NULL on older `wp_lh_booking_assignment` rows, so e.g. LSH "tour" bookings are found with `query=tour` + a date range, then `run_sql ... WHERE reservation_id IN (...)`.

### `search_gmail`

- Required: `property` (`crh`\|`hsh`\|`rmb`\|`lsh`)
- Filters (at least one required): raw `q` (Gmail search syntax) and/or `from` / `to` / `subject` / `body` / `after` / `before` (`YYYY-MM-DD`) / `label` / `has_attachment`; or `message_id` to fetch one message from a prior result
- Structured filters are AND-combined with `q` on read-api into a single Gmail `q` string
- `max_results` default 10, hard max 100; `include_body` default false (body truncated to ~8k chars when true)
- Proxies `GET /ronbot/{property}/gmail/search?...` on read-api → that property's `GmailService` (OAuth under `credentials/{prop}_gmail`)
- Returns `property`, `query`, `count`, and `messages[]` (`id`, `threadId`, `from`, `to`, `subject`, `date`, `snippet`, `labelIds`, `attachmentNames`, optional `body`) — never attachment bytes
- Hostel reception inboxes only; sending spreadsheets stays on `email_spreadsheet` (ronbot SMTP)

### Metabase authoring (`metabase_*`)

Create/update Metabase collections, native-SQL questions, and dashboards over the Metabase REST API (`X-API-Key`). Registered only when both are set (repo-root `.env` for Cursor; host `.env` → `ronbot-bridge` in production):

```bash
METABASE_URL=https://analytics.example.com
METABASE_PUBLIC_URL=https://analytics.example.com   # WhatsApp links; defaults to METABASE_URL
METABASE_API_KEY=...
```

| Tool | Purpose |
|------|---------|
| `metabase_list_collections` / `metabase_ensure_collection` | List or find/create a collection (default **Hostel analytics**) |
| `metabase_list_databases` | Connected DBs (`mac_analytics` warehouse; `backoffice` for live `wp_*`) |
| `metabase_run_sql` | Spot-check via Metabase `/api/dataset` (default `mac_analytics`; pass `database_name=backoffice` for ops SQL) |
| `metabase_create_native_question` | `POST /api/card` + enable public link (`database_name` as above) |
| `metabase_create_dashboard` | Empty dashboard + enable public link |
| `metabase_get_dashboard` | Read layout; ensure public link |
| `metabase_update_dashboard_cards` | Append cards; return `public_url` |
| `metabase_materialize_sql` | Tier 2: `CREATE TABLE AS` into `mac_analytics_scratch.adhoc_*` (needs `ANALYTICS_ADHOC_RW_*`) |
| `metabase_list_adhoc_tables` / `metabase_drop_adhoc_table` | List / manually drop scratch tables |

Tool results include `public_url` (`/public/dashboard|question/{uuid}`) for no-login WhatsApp sharing. Metric definitions and adhoc/backoffice/scratch routing: [`docs/hostel-analytics-metabase.md`](../docs/hostel-analytics-metabase.md). Curated KPIs use `mac_analytics`; EVL / booking-assignment charts use `database_name=backoffice` ([`scripts/apply-metabase-ops-ro.sh`](../scripts/apply-metabase-ops-ro.sh)). Heavy snapshots: materialize then chart `mac_analytics_scratch.adhoc_*` ([`scripts/apply-mac-analytics-scratch.sh`](../scripts/apply-mac-analytics-scratch.sh)).

### `run_sql` / `describe_sql_tables`

Ad-hoc read-only queries against `wp_<prop>_backoffice`, over a separate pool that logs in as a dedicated MySQL user with only `SELECT` and `SHOW VIEW`. The tools are registered only when these are set: locally from the repo-root `.env` (loaded by Cursor via `envFile` in `.cursor/mcp.json`); in production from the host `.env` via the `ronbot-bridge` Compose service, which forwards them to MCP with `RONBOT_SQL_RO_HOST=mysql-tailscale`:

```bash
RONBOT_SQL_RO_USER=...
RONBOT_SQL_RO_PASSWORD=...
# Optional; default to DB_HOST / DB_PORT (then mysql-tailscale:3306)
# RONBOT_SQL_RO_HOST=...
# RONBOT_SQL_RO_PORT=3306
```

Reception WhatsApp SQL uses per-property users instead (`RONBOT_SQL_RO_CRH_USER` / `_PASSWORD`, and the HSH/RMB/LSH equivalents). Create them with [`scripts/apply-reception-sql-ro.sh`](../scripts/apply-reception-sql-ro.sh). A reception MCP child is started with `RONBOT_MCP_ALLOWED_PROPERTIES` and those per-property credentials only.

- `run_sql`: `property`, `sql`, optional `max_rows` (default 200, max 1000), optional `requested_by`
  - Exactly one `SELECT` (UNIONs, subqueries, cross-database joins OK); no table restrictions
  - Rejected: `SLEEP` / `BENCHMARK` / `GET_LOCK` / `LOAD_FILE` (and other lock functions), `FOR UPDATE`, `LOCK IN SHARE MODE`, `SELECT ... INTO`
  - A `LIMIT` is appended when absent and clamped when larger than `max_rows`; `truncated: true` means more rows exist
  - Cancelled with `KILL QUERY` after 15s
  - MariaDB 10.11 syntax: CTEs/`WITH`, window functions and `JSON_*` work; MySQL 8-only syntax (`JSON_TABLE`, `->`/`->>`, `LATERAL`) does not
  - Dates are returned as stored (strings), not converted to UTC
- `describe_sql_tables`: `property`, optional `table`. Without `table` lists tables and views; with `table` lists its columns. Key and legacy tables carry `notes` (`TABLE_NOTES` in `src/db/adhocSql.ts`) explaining how to query them
- Booking/stay SQL defaults to the `wp_lh_booking_assignment` views (`src/main/config/migrations/2026-09-26-booking-assignment-views.sql`): `v_wp_lh_booking_reservation` (one row per current reservation, money safe to sum), `v_wp_lh_booking_current` (one row per bed), `v_wp_lh_booking_removed` (cancelled/removed assignments), then `wp_lh_booking_assignment` itself for history and point-in-time queries
- Key tables (hinted to the agent): `v_wp_lh_booking_reservation`, `v_wp_lh_booking_current`, `v_wp_lh_booking_removed`, `wp_lh_booking_assignment`, `wp_lh_rooms`, `wp_lh_jobs`, `wp_lh_job_param`, `job_scheduler`, `job_scheduler_param`, `wp_booking_lookup_key`, `wp_invoice`, `wp_invoice_notes`, `wp_lh_bedcounts`, `wp_lh_group_bookings`, `wp_lh_housekeeping_bed`, `wp_lh_occupancy`, `wp_lh_rpt_guest_comments`, `wp_lh_rpt_mostly_full_dorms`, `wp_lh_rpt_split_rooms`, `wp_lh_rpt_unpaid_deposit`, `wp_stripe_transaction`, `wp_stripe_tx_refund`, `wp_tx_refund`, `wp_hwl_cancel_booking_exempt`, `wp_options`
- Legacy tables (no longer written, due to be dropped): `wp_lh_calendar` (stale allocation snapshots; use `wp_lh_booking_assignment`)
- Defunct tables (not for current data): `wp_hw_booking`, `wp_hw_booking_dates`, `wp_pxpost_transaction`, `wp_sagepay_transaction`, `wp_sagepay_tx_auth`, `wp_sagepay_tx_refund`

## Local development

```bash
cd ronbot-mcp
npm install
npm run build

# Terminal A — Java read API (needs GCP creds + Spring profile secrets)
export GOOGLE_APPLICATION_CREDENTIALS=/path/to/credentials/gcp-service-account.json
java -Dloader.main=com.macbackpackers.ronbot.RunRonbotReadApi \
  -jar ../target/lilhotelier.jar

# Terminal B — MCP (stdio; Cursor uses .cursor/mcp.json)
export RONBOT_READ_API_URL=http://127.0.0.1:8080
export GOOGLE_APPLICATION_CREDENTIALS=/path/to/credentials/gcp-service-account.json
# DB for job/queue tools: wp_<prop>_backoffice on DB_HOST (default mysql-tailscale, only resolvable inside Compose);
# credentials from GCP secrets db_username_<prop> / db_password_<prop>
export DB_HOST=your-mysql-host.tailnet-name.ts.net
# Optional overrides when not using Docker log mounts:
# export LOG_DIR_CRH=../logs/crh LOG_DIR_HSH=../logs/hsh ...
node dist/index.js
```

Read-api via Compose (MCP stays on the host for Cursor):

```bash
export RONBOT_TOKEN='some-shared-secret'
scripts/compose-build.sh ronbot-read-api
```

`scripts/compose-build.sh` wraps `docker compose up -d --build` and bakes the git commit into the image; check a running container with `docker inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' <container>`.

Set the same `RONBOT_TOKEN` in `.cursor/mcp.json` when calling that read-api. Production WhatsApp uses MCP baked into the `ronbot-bridge` image — there is no separate `ronbot-mcp` Compose service.

## Cursor wiring

See [`.cursor/mcp.json`](../.cursor/mcp.json). Point `args` at `ronbot-mcp/dist/index.js` after `npm run build`.

### Smoke prompts (IDE chat)

- "How many submitted jobs are queued at hsh?" → `get_job_queue_stats`
- "What's the live balance for reservation 4586958844219 at crh?" → `get_booking` with `query`
- "Find bookings for Jane Smith at hsh" → `get_booking` with guest name as `query`
- "Timeline of events for reservation 4586958844219 at crh" → `get_booking_timeline` (unique match)
- "Is booking 4586958844219 at crh staying another night / extended?" → `check_stay_continuation`
- "How many beds free tomorrow at hsh?" → `get_availability` with `property=hsh` (or omit from/to for today→tomorrow)
- "Availability tonight across all hostels" → `get_availability` once with `properties` omitted (fans out to crh/hsh/rmb/lsh)
- "Run housekeeping for crh for today" → `insert_job` with `HousekeepingJob` / `selected_date`
- "Abort stuck job 12345 at hsh" → `update_job_status` with `status=aborted`
- "Re-run completed job 12345 at crh" → `update_job_status` with `status=submitted`
- "List active job schedules at crh" → `list_job_schedulers`
- "Disable scheduler 12 at crh" → `update_job_scheduler` with `active=false`
- "Run the quarterly EVL nights 6+ report for hsh to accounts" → `enqueue_quarterly_evl_6plus_report` with `property=hsh`, `email=accounts`
- "EVL over 5 nights report for all Edinburgh hostels, email jay" → `enqueue_quarterly_evl_6plus_report` with `property=all`, `email=jay`
- "Channel report for August 2026 at rmb, email accounts and ron" → `enqueue_channel_production_report` with `property=rmb`, `year_month=2026-08`, `to_emails=["accounts","ron"]`
- WhatsApp: "send me the latest channel report" (from a tagged hsh group, sender listed in `email-aliases.json`) → `enqueue_channel_production_report` with `property=hsh`, previous month, `to_emails=[<Requester alias>]`
- "Revenue by channel at hsh for July 2026" → `get_channel_production` with `property=hsh`, `month=2026-07`
- "Occupancy at rmb from 2026-06-01 to 2026-08-31" → `get_occupancy` with `property=rmb`, `from=2026-06-01`, `to=2026-08-31`
- Follow-up: "can you email that to me as a spreadsheet?" → `get_occupancy` again if needed, then `email_spreadsheet` with `to=[<Requester alias>]`, one sheet with month / occupancy % / beds booked / revenue columns
- "How many HousekeepingJob runs failed at hsh this week?" → `run_sql` on `wp_lh_jobs`
- "Which beds at crh have checkin 2026-09-25?" → `describe_sql_tables` (`table=v_wp_lh_booking_current`), then `run_sql`
- "How many tour bookings at lsh in March 2025?" → `search_reservations` with `property=lsh`, `query=tour`, `stay_from=2025-03-01`, `stay_to=2025-03-31`; if bed/room detail is needed, `run_sql` on `v_wp_lh_booking_reservation` with `reservation_id IN (...)`
- "How many reservations checked in at hsh in March 2025 and what did they pay?" → `run_sql` on `v_wp_lh_booking_reservation`

## Phase 2: Local SDK `Agent.prompt` smoke

One-shot script that runs a **local** Cursor agent against the repo root with **inline** `ronbot-ops` MCP (stdio). Proves:

1. **Codebase** — agent cites `CloudbedsScraper` reservation-load method from source
2. **Ops** — agent calls MCP `get_job_queue_stats` for `hsh` (MySQL via Secret Manager)

Live Cloudbeds (`get_booking`) is optional and only runs when `RONBOT_SMOKE_RESERVATION` is set **and** read-api health is OK.

### Preconditions / `.env`

`npm run smoke:agent` loads env files automatically:

1. Repo root [`.env`](../.env)
2. [`ronbot-mcp/.env`](.env) (overrides root for the same keys)

Already-exported shell variables always win. Both `.env` paths are gitignored.

```bash
CURSOR_API_KEY=cursor_...
GOOGLE_APPLICATION_CREDENTIALS=/absolute/path/to/credentials/gcp-service-account.json
RONBOT_TOKEN=...
RONBOT_READ_API_URL=http://127.0.0.1:8080
GCP_PROJECT_ID=macbackpackers-backoffice
# Optional live Cloudbeds leg:
# RONBOT_SMOKE_RESERVATION=1234567
# RONBOT_SMOKE_PROPERTY=crh
# LOG_DIR_CRH=/absolute/path/to/logs/crh
```

`CURSOR_API_KEY` can be omitted if you have already run SDK login (`~/.cursor/sdk/auth.json`):

```bash
node --input-type=module -e 'import { Cursor } from "@cursor/sdk"; await Cursor.auth.login()'
```

Requires **Node ≥ 22.13** (`@cursor/sdk`). Needs network access to GCP Secret Manager and MySQL (same as the MCP server).

### Run

```bash
cd ronbot-mcp
npm install
npm run build
npm run smoke:agent
```

### Exit codes

| Code | Meaning |
|------|---------|
| 0 | Run finished successfully |
| 1 | `CursorAgentError` — did not start (auth / config / network), or missing env / unbuilt MCP |
| 2 | Run executed but `result.status === "error"` |

### Optional live booking

Set in `.env` (or the shell):

```bash
RONBOT_SMOKE_RESERVATION=1234567
RONBOT_SMOKE_PROPERTY=crh   # default crh
```

Ensure read-api is up (`docker compose up -d ronbot-read-api`), then `npm run smoke:agent`.

## WhatsApp bridge (Phase 3)

Staff groups / authorized DMs via WAHA + [`ronbot-bridge`](../ronbot-bridge/README.md):

```bash
scripts/compose-build.sh waha ronbot-bridge
```

MCP `dist` is compiled inside the `ronbot-bridge` image; rebuilding the bridge is enough after MCP source changes.

## Security notes

- MCP never calls Cloudbeds directly
- `insert_job` / `create_job_scheduler` classname comes only from `config/job-allowlist.json`
- Job status changes are ops-safe transition-gated; never set `completed` / `processing` from MCP
- `run_sql` / `describe_sql_tables` use a dedicated read-only DB user (`SELECT` + `SHOW VIEW` only), never the read/write pool
- Reception SQL uses per-property RO users (`RONBOT_SQL_RO_CRH_*` etc., `scripts/apply-reception-sql-ro.sh`). A scoped MCP process never falls back to the all-hostel ops RO user
- Those tools are not registered unless `RONBOT_SQL_RO_USER` / `RONBOT_SQL_RO_PASSWORD` are set. `ronbot-bridge` forwards them to its MCP child when set (Compose uses `RONBOT_SQL_RO_HOST=mysql-tailscale`), so WhatsApp staff get them in production
- Booking/transaction responses redact full card numbers
- Optional shared secret: `X-Ronbot-Token` / `RONBOT_TOKEN`
- Keep secrets in gitignored `.env` files (repo root and/or `ronbot-mcp/.env`); do not commit them
