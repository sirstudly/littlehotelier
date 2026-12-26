# ronbot-bridge

WhatsApp staff bridge: **WAHA** (unofficial WhatsApp Web HTTP API) → this service → **Cursor SDK** + **ronbot-ops MCP**.

## What it does

| Channel | Who | When we reply |
|---------|-----|----------------|
| Allowlisted groups (`@g.us`) | Everyone in the group (full context) | WhatsApp @-mention / text `ronbot` / `@~ronbot` (always answered); **or** WhatsApp reply-to a bot message; **or** same human continuing within `RONBOT_FOLLOWUP_MINUTES` of our last reply (short / question / image). Untagged group follow-ups are answered only when the agent is nearly certain (>95%) the latest message is addressed to ronbot indirectly; otherwise it returns `NO_REPLY`. |
| Private DMs (`@c.us` / `@lid`) | Sender must be a **member of an allowlisted group** | Always triggered (treated as directed at us); may still stay silent via `NO_REPLY` |

Images (JPEG/PNG/WebP/GIF screenshots) are downloaded from WAHA and passed to the Cursor agent. In groups, attach a caption that mentions ronbot, send the image as a same-sender follow-up, or reply-to a bot message; in DMs an image alone is enough.

## Risk

WAHA is an unofficial client (ToS risk / ban risk). Use a **burner SIM**. Keep volume low.

## Docker DNS note

`FIX_CONTAINER_DNS=1` keeps Docker’s embedded DNS (`127.0.0.11`) for service names like `waha`, adds public resolvers as fallback, and pins `api.cursor.com` into `/etc/hosts` via DNS-over-HTTPS to `1.1.1.1` (avoids Docker Desktop `EAI_AGAIN` for Cursor).

Do **not** set compose `dns:` to only `8.8.8.8` — that breaks `waha` / `ronbot-read-api` name resolution.

The bridge image is **Debian** (`node:22-bookworm-slim`), not Alpine — `@cursor/sdk` needs glibc (`ld-linux-x86-64.so.2`).

## Prerequisites

1. `ronbot-read-api` up for live Cloudbeds tools (optional for pure codebase/DB questions)
2. `CURSOR_API_KEY` or SDK login (`Cursor.auth.login()`)
3. `GOOGLE_APPLICATION_CREDENTIALS` for MCP Secret Manager / MySQL

For Docker Compose, MCP is built into the `ronbot-bridge` image (no separate host/`ronbot-mcp` container). For local (non-Docker) bridge runs, build MCP first: `(cd ../ronbot-mcp && npm run build)`.

## Env (gitignored `.env`)

Loads repo-root `.env` then `ronbot-bridge/.env` (shell wins).

```bash
# WAHA
WAHA_API_KEY=long-random-secret
WAHA_SESSION=default
WAHA_ENGINE=NOWEB
WAHA_DASHBOARD_USERNAME=admin
WAHA_DASHBOARD_PASSWORD=change-me
WAHA_PORT=3000   # host port published by Compose; container stays on 3000

# Allowlisted staff groups (comma-separated JIDs; optional :property default)
# Property codes: crh | hsh | rmb | lsh — used when staff omit a property in the question.
RONBOT_WHATSAPP_GROUPS=120363...@g.us:hsh,120363...@g.us:lsh,120363...@g.us
# Or edit config/groups.json (strings or { "id", "property?" } objects)

RONBOT_MENTION=@ronbot
# Same-sender group follow-ups after our last reply. Untagged follow-ups still
# need near-certainty (>95%) that the message is addressed to ronbot.
RONBOT_FOLLOWUP_MINUTES=15

# Working directory for the `events` persona (must not contain secrets or the repo)
# RONBOT_EVENTS_SANDBOX_DIR=/tmp/ronbot-events

# Cursor + MCP
CURSOR_API_KEY=cursor_...
GOOGLE_APPLICATION_CREDENTIALS=/absolute/path/to/credentials/gcp-service-account.json
RONBOT_TOKEN=...
RONBOT_READ_API_URL=http://127.0.0.1:8080
GCP_PROJECT_ID=macbackpackers-backoffice

# Optional: read-only MySQL user for MCP run_sql / describe_sql_tables (tools hidden when unset).
# Compose forces RONBOT_SQL_RO_HOST=mysql-tailscale for the container.
RONBOT_SQL_RO_USER=readonly
RONBOT_SQL_RO_PASSWORD=...
```

The bridge forwards `RONBOT_SQL_RO_*` to the ops MCP child only when user and password are both set. Reception children get `RONBOT_SQL_RO_<PROP>_*` for the allowed property only. The MySQL grant for those users must allow connections from the Tailscale egress node (`TS_HOSTNAME`, default `tailscale-mysql-egress`).

## Docker Compose

From repo root:

```bash
scripts/compose-build.sh waha ronbot-bridge
```

The script wraps `docker compose up -d --build` and bakes the git commit into the image (`docker exec ronbot-bridge printenv GIT_COMMIT`).

Build context is the **repo root**. The bridge image builds `ronbot-mcp` (`dist` + Linux `node_modules`) itself — no host `npm run build` and no `./ronbot-mcp/dist` mount (that mount used to shadow the image with an empty directory).

### Link the burner SIM (one-time)

1. Open WAHA dashboard: http://127.0.0.1:${WAHA_PORT:-3000}/dashboard (creds from env)
2. Start session `default` (or `WAHA_SESSION`)
3. Scan QR with the burner phone’s WhatsApp
4. Add that contact to each staff group
5. Discover group ids (WAHA API / dashboard → groups) and set `RONBOT_WHATSAPP_GROUPS` (optionally `jid:hsh` / `jid:lsh` / etc. for a default property per group)
6. Restart `ronbot-bridge` after updating groups

Tagged groups inject `DefaultProperty` into the agent prompt. DMs infer the default from the sender’s tagged-group memberships; if they belong to multiple tagged properties, ronbot asks which one unless the message already names a property.

### Personas (`ops`, `reception`, `events`)

Each allowlisted group has a **persona** that decides the agent's tools and system prompt. Set it per group in `config/groups.json` (default `ops`):

```json
{
  "groups": [
    { "id": "120363...@g.us", "property": "hsh" },
    { "id": "120363...@g.us", "persona": "reception", "property": "crh" },
    { "id": "120363...@g.us", "persona": "events" }
  ]
}
```

| Persona | Who | Tools | Working directory |
|---------|-----|-------|-------------------|
| `ops` | Hostel staff groups | `ronbot-ops` MCP (Cloudbeds, jobs, logs, SQL, Metabase), plus `read`/`grep`/`glob`/`ls` on the source tree, `generateImage`, web search, web fetch. **No shell, edit, delete, or subagent tools** (allowlist `OPS_TOOLS` plus deny-list in `personas.ts`) | repo root (compose masks `.env`, `credentials/`, `chromeprofile/`; see `.cursorignore`) |
| `reception` | Per-hostel reception groups | Same hostel tools as `ops` except Metabase / scratch tables. Property-scoped tools are limited to the group's `property`. `get_availability` may query any hostel. Occupancy, Channel Production, and emailed reports stay on the allowed property. SQL uses that property's read-only user (`RONBOT_SQL_RO_<PROP>_*`), never the processor RW account. | repo root (same path guard as `ops`) |
| `events` | Events group; members with no ops or reception group | Web search, web fetch, `generateImage`, and the `mcp` group (which only carries the custom `send_image` tool; no MCP servers are configured). No ops MCP, shell, file, or subagent tools | empty sandbox (`RONBOT_EVENTS_SANDBOX_DIR`, default `$TMPDIR/ronbot-events`) |

- **Groups** always use their own persona.
- **Direct messages** use the sender's persona. If the sender is in any `ops` group, they get `ops` (ops wins). Otherwise a reception-group member gets `reception` with the union of their reception properties. Otherwise, an events-group member gets `events`.
- Persona is read from `groups.json` only. If `RONBOT_WHATSAPP_GROUPS` is set, it replaces `groups.json` and every group is `ops`.
- Invalid personas are not allowlisted (they do not fall back to `ops`). A `reception` group without a valid `property` is not allowlisted.
- `events` prompts omit hostel context lines (`DefaultProperty`, `Requester`). Reception prompts include `AllowedProperties`.
- Incoming images go to every persona, since they are sent as message input, not as a tool.
- File tools may still read other hostels' logs under the repo; MCP `search_logs` stays on the requested property, and reception may only request an allowed property.

Persona definitions: [`src/agent/personas.ts`](src/agent/personas.ts) (`buildAgentOptions`), [`src/agent/personas/eventsPrompt.ts`](src/agent/personas/eventsPrompt.ts), and [`src/agent/personas/receptionPrompt.ts`](src/agent/personas/receptionPrompt.ts).

### Sending images ("draw me a sheep")

Every persona can send images back to the chat that asked. The agent calls `generateImage`, then a per-turn custom tool `send_image` ([`src/agent/sendImageTool.ts`](src/agent/sendImageTool.ts)), which posts via WAHA `POST /api/sendImage`.

Guard rails (enforced in code, not just the prompt):

- **Recipient is bound to the turn.** `send_image` has no chat parameter; it always sends to the chat that triggered the turn.
- **Only files `generateImage` produced in this chat.** The bridge tracks paths from completed `generateImage` stream events and sends only an exact real-path match (symlinks and `..` resolved). Arbitrary files, URLs, and base64 input are refused.
- **Validated content.** Absolute path, extension in png/jpg/jpeg/webp/gif, magic-byte check (sniffed type wins), non-empty, at most 8 MB.
- **Limits.** At most 3 images per turn. Tracked files expire after 24 hours and only the newest 20 per chat are kept; expired and evicted tracked files are deleted from disk.
- **Audit.** Each send, refusal, and failure is logged with persona and chat.

`generateImage` writes under `~/.cursor/projects/<slug of cwd>/assets/` (in Docker, `/home/node/.cursor/...`). That directory is outside the agent's working directory, so no extra volume or env var is needed; files are removed by the pruning above.

### Requester ("email me")

Each prompt carries `Requester=<alias>` when the sender's WhatsApp number/LID is listed under `whatsapp` in [`ronbot-mcp/config/email-aliases.json`](../ronbot-mcp/config/email-aliases.json) (otherwise `Requester=unknown`, and ronbot asks for an address). Senders arriving as `@lid` are matched through the phone number WAHA reports for the same group participant. The file is re-read when it changes (Compose mounts it read-only); override the path with `RONBOT_EMAIL_ALIASES_PATH`.

Webhook is preconfigured in compose:

`WHATSAPP_HOOK_URL=http://ronbot-bridge:8787/webhooks/waha`  
events: `message`, `group.v2.participants`

### Health

```bash
curl -s http://127.0.0.1:8787/health
```

### Guest request extraction

`POST /internal/guest-requests` backs the WordPress guest comments report. The hostel processors
(`ExtractGuestRequestsJob`) send up to 100 Cloudbeds special-request texts and get back only what the
guest wrote that staff need to action (`null` when it's all OTA boilerplate). It runs a text-only
agent (`tools: []`, no MCP) on `RONBOT_EXTRACT_MODEL` and requires `Authorization: Bearer $RONBOT_TOKEN`.

```bash
curl -s -X POST http://127.0.0.1:8787/internal/guest-requests \
  -H "Authorization: Bearer $RONBOT_TOKEN" -H 'Content-Type: application/json' \
  -d '[{"id":1,"text":"<br />Bottom bunk please. The virtual card expires on 2027-10-01."}]'
```

## Local dev (without Docker for the bridge)

```bash
# Terminal A — WAHA
docker compose up -d waha

# Terminal B — bridge
cd ronbot-bridge
npm install
npm run dev
```

Point WAHA webhook at `http://host.docker.internal:8787/webhooks/waha` if WAHA is in Docker and the bridge is on the host.

Compose sets `FIX_CONTAINER_DNS=1` on `ronbot-bridge` so `api.cursor.com` resolves over TCP DNS (same Docker Desktop issue as `ronbot-read-api`).

## Offline smoke (triggers / ACL)

```bash
cd ronbot-bridge
npm run smoke:triggers
```

Validates `@ronbot` / follow-up / authorized DM / stranger DM ignore without WAHA or Cursor.

## Staff prompts (examples)

- `@ronbot explain the EVL charges on reservation 1234567 (crh)`
- `@ronbot timeline for reservation 1234567 at rmb`
- `@ronbot how many beds free tomorrow at hsh?`
- `@ronbot availability tonight across all hostels`
- `@ronbot send me the latest channel report` (tagged group or single-property DM; emailed to the Requester)
- DM (if you’re in a subscribed group): `if guest cancels last night on 1234567 crh, how much should we refund?`
- `@ronbot how often do we attempt to charge a non-refundable hostelworld booking?`
- `@ronbot when did the last housekeeping job run at hsh?`
- `@ronbot how many jobs failed at crh this week?` (may use read-only `run_sql`)

## Security notes

- Unknown DMs are ignored (membership cache from allowlisted groups)
- Refund answers are advisory only
- `insert_job` only when staff explicitly request an allowlisted enqueue
- Ad-hoc SQL (`run_sql`) runs as a dedicated read-only MySQL user (`SELECT` + `SHOW VIEW`); staff cannot change data through it
