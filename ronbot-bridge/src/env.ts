import { existsSync, readFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { parse as parseEnv } from "dotenv";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const bridgeRoot = path.resolve(__dirname, "..");
export const repoRootDefault = path.resolve(bridgeRoot, "..");

const shellEnvKeys = new Set(Object.keys(process.env));

function applyEnvFile(filePath: string, overridePriorFiles: boolean): void {
  if (!existsSync(filePath)) return;
  const parsed = parseEnv(readFileSync(filePath));
  for (const [key, value] of Object.entries(parsed)) {
    if (shellEnvKeys.has(key)) continue;
    if (overridePriorFiles || process.env[key] === undefined) {
      process.env[key] = value;
    }
  }
}

applyEnvFile(path.join(repoRootDefault, ".env"), false);
applyEnvFile(path.join(bridgeRoot, ".env"), true);

function env(name: string, fallback = ""): string {
  return process.env[name]?.trim() || fallback;
}

function envInt(name: string, fallback: number): number {
  const raw = process.env[name]?.trim();
  if (!raw) return fallback;
  const n = Number(raw);
  return Number.isFinite(n) ? n : fallback;
}

export const PROPERTY_IDS = ["crh", "hsh", "rmb", "lsh"] as const;
export type PropertyId = (typeof PROPERTY_IDS)[number];

/**
 * Personas decide which tools and prompt an agent gets for a chat.
 * `ops`: hostel staff (Cloudbeds MCP, all properties).
 * `reception`: same hostel tools as ops except Metabase, scoped to the group's property.
 * `events`: web-only, no MCP, sandboxed cwd.
 * DM priority follows this order: ops > reception > events.
 */
export const PERSONA_IDS = ["ops", "reception", "events"] as const;
export type PersonaId = (typeof PERSONA_IDS)[number];
export const DEFAULT_PERSONA: PersonaId = "ops";

const PERSONA_SET = new Set<string>(PERSONA_IDS);

export function normalizePersonaId(raw: string): PersonaId | undefined {
  const id = raw.trim().toLowerCase();
  return PERSONA_SET.has(id) ? (id as PersonaId) : undefined;
}

export type GroupEntry = { id: string; property?: PropertyId; persona?: PersonaId };

const PROPERTY_SET = new Set<string>(PROPERTY_IDS);

export function normalizePropertyId(raw: string): PropertyId | undefined {
  const code = raw.trim().toLowerCase();
  return PROPERTY_SET.has(code) ? (code as PropertyId) : undefined;
}

/** Parse one allowlist token: `jid` or `jid:property` (property optional). */
export function parseGroupEntry(token: string): GroupEntry | null {
  const trimmed = token.trim();
  if (!trimmed) return null;

  const colon = trimmed.lastIndexOf(":");
  if (colon > 0) {
    const idPart = trimmed.slice(0, colon).trim();
    const maybeProp = trimmed.slice(colon + 1).trim();
    if (idPart && maybeProp) {
      const property = normalizePropertyId(maybeProp);
      if (property) {
        return { id: normalizeJid(idPart), property };
      }
      console.warn(
        `invalid property "${maybeProp}" for group ${idPart}; allowlisting without property`,
      );
      return { id: normalizeJid(idPart) };
    }
  }

  return { id: normalizeJid(trimmed) };
}

/** Comma-separated `jid` / `jid:property` entries from env. */
export function parseGroupEntriesFromEnv(raw: string): GroupEntry[] {
  return raw
    .split(",")
    .map((s) => parseGroupEntry(s))
    .filter((e): e is GroupEntry => e !== null);
}

type GroupsJsonRaw = {
  groups?: Array<
    string | { id?: unknown; property?: unknown; persona?: unknown }
  >;
};

/** Parse groups.json shape (legacy string[] or objects with optional property / persona). */
export function parseGroupsJson(raw: unknown): GroupEntry[] {
  const groups = (raw as GroupsJsonRaw)?.groups;
  if (!Array.isArray(groups)) return [];

  const out: GroupEntry[] = [];
  for (const item of groups) {
    if (typeof item === "string") {
      const entry = parseGroupEntry(item);
      if (entry) out.push(entry);
      continue;
    }
    if (item && typeof item === "object" && item.id != null) {
      const id = normalizeJid(String(item.id));
      if (!id) continue;
      const property =
        item.property != null ? normalizePropertyId(String(item.property)) : undefined;
      if (item.property != null && !property) {
        console.warn(
          `invalid property "${String(item.property)}" for group ${id}; allowlisting without property`,
        );
      }
      const persona =
        item.persona != null ? normalizePersonaId(String(item.persona)) : undefined;
      if (item.persona != null && !persona) {
        console.warn(
          `invalid persona "${String(item.persona)}" for group ${id}; not allowlisting`,
        );
        continue;
      }
      if (persona === "reception" && !property) {
        console.warn(
          `reception group ${id} requires a valid property; not allowlisting`,
        );
        continue;
      }
      const entry: GroupEntry = { id };
      if (property) entry.property = property;
      if (persona) entry.persona = persona;
      out.push(entry);
    }
  }
  return out;
}

function loadGroupAllowlist(): GroupEntry[] {
  const fromEnv = parseGroupEntriesFromEnv(env("RONBOT_WHATSAPP_GROUPS"));
  if (fromEnv.length > 0) return fromEnv;

  const configPath =
    env("RONBOT_GROUPS_CONFIG") ||
    path.join(bridgeRoot, "config", "groups.json");
  try {
    const raw = JSON.parse(readFileSync(configPath, "utf8")) as unknown;
    return parseGroupsJson(raw);
  } catch {
    return [];
  }
}

export const config = {
  port: envInt("PORT", 8787),
  wahaBaseUrl: env("WAHA_BASE_URL", "http://127.0.0.1:3000").replace(/\/$/, ""),
  wahaApiKey: env("WAHA_API_KEY"),
  wahaSession: env("WAHA_SESSION", "default"),
  mention: env("RONBOT_MENTION", "@ronbot"),
  followUpMinutes: envInt("RONBOT_FOLLOWUP_MINUTES", 15),
  transcriptLimit: envInt("RONBOT_TRANSCRIPT_LIMIT", 150),
  /** Messages fetched from WAHA per chat id the first time a chat is seen after startup; 0 disables. */
  backfillLimit: envInt("RONBOT_BACKFILL_LIMIT", 80),
  /** Recent question/answer pairs shown in the "Recent ronbot exchanges" prompt section. */
  exchangePairs: envInt("RONBOT_EXCHANGE_PAIRS", 5),
  membershipRefreshMs: envInt("RONBOT_MEMBERSHIP_REFRESH_MS", 5 * 60 * 1000),
  /** WAHA session health poll interval; 0 disables alerting. */
  sessionCheckMs: envInt("RONBOT_SESSION_CHECK_MS", 2 * 60 * 1000),
  sessionAlertThreshold: envInt("RONBOT_SESSION_ALERT_THRESHOLD", 3),
  /** Property whose Gmail (mounted in ronbot-read-api) sends session alerts. */
  alertProperty: env("RONBOT_ALERT_PROPERTY", "crh"),
  /** Alert recipient; blank sends to the alert property's own inbox. */
  alertEmailTo: env("RONBOT_ALERT_EMAIL_TO"),
  groups: loadGroupAllowlist(),
  repoRoot: env("REPO_ROOT", repoRootDefault),
  /**
   * Empty working directory for the `events` persona (no secrets, no repo).
   * Created at startup by the runner; never point this at the repo.
   */
  eventsSandboxDir: env("RONBOT_EVENTS_SANDBOX_DIR", path.join(os.tmpdir(), "ronbot-events")),
  mcpEntry:
    env("RONBOT_MCP_ENTRY") ||
    path.join(repoRootDefault, "ronbot-mcp", "dist", "index.js"),
  /** Shared with MCP; defaults to `<mcp package>/config/email-aliases.json` next to `mcpEntry`. */
  emailAliasesPath:
    env("RONBOT_EMAIL_ALIASES_PATH") ||
    path.join(
      path.dirname(
        path.dirname(
          env("RONBOT_MCP_ENTRY") || path.join(repoRootDefault, "ronbot-mcp", "dist", "index.js"),
        ),
      ),
      "config",
      "email-aliases.json",
    ),
  cursorApiKey: env("CURSOR_API_KEY") || undefined,
  modelId: env("RONBOT_MODEL", "composer-2.5"),
  extractModelId: env("RONBOT_EXTRACT_MODEL", "composer-2.5"),
  googleCredentials: env("GOOGLE_APPLICATION_CREDENTIALS"),
  gcpProjectId: env("GCP_PROJECT_ID", "macbackpackers-backoffice"),
  ronbotReadApiUrl: env("RONBOT_READ_API_URL", "http://127.0.0.1:8080"),
  ronbotToken: env("RONBOT_TOKEN"),
  /**
   * Forward WhatsApp 2FA codes from this chat to bookingcomscraper.
   * Hidden when URL/token/chat blank. Chat id must match scraper's WAHA_CHAT_ID.
   */
  bdcScraperUrl: env("BDC_SCRAPER_URL"),
  bdcScraperToken: env("BDC_SCRAPER_TOKEN"),
  bdc2faChatId: normalizeBdc2faChatId(env("BDC_2FA_CHAT_ID")),
  logDirCrh: env("LOG_DIR_CRH", path.join(repoRootDefault, "logs", "crh")),
  logDirHsh: env("LOG_DIR_HSH", path.join(repoRootDefault, "logs", "hsh")),
  logDirRmb: env("LOG_DIR_RMB", path.join(repoRootDefault, "logs", "rmb")),
  logDirLsh: env("LOG_DIR_LSH", path.join(repoRootDefault, "logs", "lsh")),
  /** MCP DB host/port (job tools); MCP defaults to mysql-tailscale:3306. */
  dbHost: env("DB_HOST"),
  dbPort: env("DB_PORT"),
  /** Read-only MySQL user for MCP run_sql / describe_sql_tables; tools are hidden when unset. */
  sqlRoHost: env("RONBOT_SQL_RO_HOST"),
  sqlRoPort: env("RONBOT_SQL_RO_PORT"),
  sqlRoUser: env("RONBOT_SQL_RO_USER"),
  sqlRoPassword: process.env.RONBOT_SQL_RO_PASSWORD ?? "",
  /** Per-property RO users for reception SQL; never the processor RW accounts. */
  sqlRoByProperty: {
    crh: {
      user: env("RONBOT_SQL_RO_CRH_USER"),
      password: process.env.RONBOT_SQL_RO_CRH_PASSWORD ?? "",
    },
    hsh: {
      user: env("RONBOT_SQL_RO_HSH_USER"),
      password: process.env.RONBOT_SQL_RO_HSH_PASSWORD ?? "",
    },
    rmb: {
      user: env("RONBOT_SQL_RO_RMB_USER"),
      password: process.env.RONBOT_SQL_RO_RMB_PASSWORD ?? "",
    },
    lsh: {
      user: env("RONBOT_SQL_RO_LSH_USER"),
      password: process.env.RONBOT_SQL_RO_LSH_PASSWORD ?? "",
    },
  } satisfies Record<PropertyId, { user: string; password: string }>,
  /** Optional overrides for the GCP secrets ronbot_gmail_user / ronbot_gmail_app_password (email_spreadsheet). */
  gmailUser: env("RONBOT_GMAIL_USER"),
  gmailAppPassword: process.env.RONBOT_GMAIL_APP_PASSWORD ?? "",
  reportFromName: env("RONBOT_REPORT_FROM_NAME"),
  /** From address for email_spreadsheet; defaults to the Gmail sign-in user. */
  reportFromAddress: env("RONBOT_REPORT_FROM_ADDRESS"),
  /** Metabase REST authoring for MCP (tools hidden when URL+key unset). */
  metabaseUrl: env("METABASE_URL"),
  /** Optional public base for WhatsApp links; defaults to METABASE_URL in MCP. */
  metabasePublicUrl: env("METABASE_PUBLIC_URL"),
  metabaseApiKey: process.env.METABASE_API_KEY ?? "",
  /** Tier 2 scratch materialize (mac_analytics_scratch); tools hidden when unset. */
  analyticsAdhocRwHost: env("ANALYTICS_ADHOC_RW_HOST"),
  analyticsAdhocRwPort: env("ANALYTICS_ADHOC_RW_PORT"),
  analyticsAdhocRwUser: env("ANALYTICS_ADHOC_RW_USER"),
  analyticsAdhocRwPassword: process.env.ANALYTICS_ADHOC_RW_PASSWORD ?? "",
};

/**
 * Secrets that are only needed to build `config` above. The Cursor agent (and any
 * process it spawns, e.g. its shell or the MCP child) inherits `process.env`, so drop
 * them here: everything downstream reads `config` (CURSOR_API_KEY is passed to the SDK
 * explicitly; the MCP child gets its own explicit env from `mcpEnv()`).
 * This only affects processes spawned after this point; the bridge's original
 * `/proc/<pid>/environ` is untouched, so it is not a substitute for blocking file reads.
 */
const STARTUP_ONLY_SECRETS = [
  "CURSOR_API_KEY",
  "WAHA_API_KEY",
  "RONBOT_TOKEN",
  "RONBOT_SQL_RO_PASSWORD",
  "RONBOT_SQL_RO_CRH_PASSWORD",
  "RONBOT_SQL_RO_HSH_PASSWORD",
  "RONBOT_SQL_RO_RMB_PASSWORD",
  "RONBOT_SQL_RO_LSH_PASSWORD",
  "RONBOT_GMAIL_APP_PASSWORD",
  "METABASE_API_KEY",
  "ANALYTICS_ADHOC_RW_PASSWORD",
] as const;
for (const key of STARTUP_ONLY_SECRETS) delete process.env[key];

export function isAllowlistedGroup(chatId: string): boolean {
  const jid = normalizeJid(chatId);
  return config.groups.some((g) => g.id === jid);
}

export function getGroupProperty(chatId: string): PropertyId | undefined {
  const jid = normalizeJid(chatId);
  return config.groups.find((g) => g.id === jid)?.property;
}

/** Persona for an allowlisted group; untagged groups keep the `ops` default. */
export function getGroupPersona(chatId: string): PersonaId {
  const jid = normalizeJid(chatId);
  return config.groups.find((g) => g.id === jid)?.persona ?? DEFAULT_PERSONA;
}

export function normalizeJid(id: string): string {
  let jid = id.trim();
  if (jid.endsWith("@s.whatsapp.net")) {
    jid = jid.replace(/@s\.whatsapp\.net$/, "@c.us");
  }
  return jid;
}

/** Strip leading `=` from dotenv typos like `BDC_2FA_CHAT_ID==1203…@g.us`. */
export function normalizeBdc2faChatId(raw: string): string {
  return raw.trim().replace(/^=+/, "");
}
