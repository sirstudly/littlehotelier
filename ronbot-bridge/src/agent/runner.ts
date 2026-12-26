import { mkdirSync } from "node:fs";
import {
  Agent,
  Cursor,
  CursorAgentError,
  type Run,
  type SDKAgent,
  type SDKImage,
} from "@cursor/sdk";
import { config, PROPERTY_IDS, type PersonaId, type PropertyId } from "../env.js";
import type { OutboundImage } from "../waha/client.js";
import { buildAgentOptions, PERSONAS } from "./personas.js";
import {
  buildSendImageTool,
  extractGeneratedImagePath,
  GeneratedFiles,
} from "./sendImageTool.js";

interface ChatAgent {
  agent: SDKAgent;
  busy: boolean;
  /** True after the first successful send that included the persona's system prompt. */
  primed: boolean;
  /** Files this agent's generateImage produced; the only files send_image may send. */
  generated: GeneratedFiles;
}

/** Per-turn hooks supplied by the server, bound to the chat that triggered the turn. */
export interface TurnHooks {
  /** Send an image to the triggering chat (returns the WAHA message id). */
  sendImage?: (image: OutboundImage) => Promise<string | undefined>;
}

/** Record every file `generateImage` reports while the run streams. */
async function trackGeneratedImages(run: Run, generated: GeneratedFiles): Promise<void> {
  try {
    for await (const event of run.stream()) {
      const filePath = extractGeneratedImagePath(event);
      if (filePath) await generated.add(filePath);
    }
  } catch (err) {
    console.warn("generated-image tracking stopped", err);
  }
}

const agents = new Map<string, ChatAgent>();

export interface AgentScope {
  persona: PersonaId;
  /** Reception allowlist. Empty for ops (unrestricted) and events. */
  allowedProperties: PropertyId[];
}

export function sortedScopeProperties(properties: PropertyId[]): PropertyId[] {
  return [...new Set(properties)].sort(
    (a, b) => PROPERTY_IDS.indexOf(a) - PROPERTY_IDS.indexOf(b),
  );
}

/** One agent per chat per persona (and reception property scope). */
export function agentKey(chatId: string, scope: AgentScope): string {
  if (scope.persona === "reception") {
    return `${chatId}:reception:${sortedScopeProperties(scope.allowedProperties).join(",")}`;
  }
  return `${chatId}:${scope.persona}`;
}

export function mcpEnv(scope: AgentScope = { persona: "ops", allowedProperties: [] }): Record<string, string> {
  const env: Record<string, string> = {
    GCP_PROJECT_ID: config.gcpProjectId,
    RONBOT_READ_API_URL: config.ronbotReadApiUrl,
    RONBOT_TOKEN: config.ronbotToken,
    LOG_DIR_CRH: config.logDirCrh,
    LOG_DIR_HSH: config.logDirHsh,
    LOG_DIR_RMB: config.logDirRmb,
    LOG_DIR_LSH: config.logDirLsh,
    RONBOT_SEARCH_MAX_ROWS: "200",
    // Ensure MCP child inherits enough PATH for `node`
    PATH: process.env.PATH ?? "/usr/local/bin:/usr/bin:/bin",
    HOME: process.env.HOME ?? "/home/node",
  };
  if (config.googleCredentials) {
    env.GOOGLE_APPLICATION_CREDENTIALS = config.googleCredentials;
  }
  if (config.dbHost) env.DB_HOST = config.dbHost;
  if (config.dbPort) env.DB_PORT = config.dbPort;
  if (config.sqlRoHost) env.RONBOT_SQL_RO_HOST = config.sqlRoHost;
  if (config.sqlRoPort) env.RONBOT_SQL_RO_PORT = config.sqlRoPort;

  if (scope.persona === "reception") {
    const allowed = sortedScopeProperties(scope.allowedProperties);
    env.RONBOT_MCP_PERSONA = "reception";
    env.RONBOT_MCP_ALLOWED_PROPERTIES = allowed.join(",");
    // Per-property RO users only. Never pass the all-hostel ops SQL user, Metabase, or scratch RW.
    for (const id of allowed) {
      const creds = config.sqlRoByProperty[id];
      if (creds.user && creds.password) {
        env[`RONBOT_SQL_RO_${id.toUpperCase()}_USER`] = creds.user;
        env[`RONBOT_SQL_RO_${id.toUpperCase()}_PASSWORD`] = creds.password;
      }
    }
  } else if (config.sqlRoUser && config.sqlRoPassword) {
    env.RONBOT_SQL_RO_USER = config.sqlRoUser;
    env.RONBOT_SQL_RO_PASSWORD = config.sqlRoPassword;
  }

  if (config.gmailUser && config.gmailAppPassword) {
    env.RONBOT_GMAIL_USER = config.gmailUser;
    env.RONBOT_GMAIL_APP_PASSWORD = config.gmailAppPassword;
  }
  if (config.reportFromName) env.RONBOT_REPORT_FROM_NAME = config.reportFromName;
  if (config.reportFromAddress) env.RONBOT_REPORT_FROM_ADDRESS = config.reportFromAddress;
  if (scope.persona !== "reception" && config.metabaseUrl && config.metabaseApiKey) {
    env.METABASE_URL = config.metabaseUrl;
    env.METABASE_API_KEY = config.metabaseApiKey;
    if (config.metabasePublicUrl) {
      env.METABASE_PUBLIC_URL = config.metabasePublicUrl;
    }
  }
  if (
    scope.persona !== "reception" &&
    config.analyticsAdhocRwUser &&
    config.analyticsAdhocRwPassword
  ) {
    env.ANALYTICS_ADHOC_RW_USER = config.analyticsAdhocRwUser;
    env.ANALYTICS_ADHOC_RW_PASSWORD = config.analyticsAdhocRwPassword;
    if (config.analyticsAdhocRwHost) env.ANALYTICS_ADHOC_RW_HOST = config.analyticsAdhocRwHost;
    if (config.analyticsAdhocRwPort) env.ANALYTICS_ADHOC_RW_PORT = config.analyticsAdhocRwPort;
  }
  return env;
}

export async function resolveApiKey(): Promise<string | undefined> {
  if (config.cursorApiKey) return config.cursorApiKey;
  const status = await Cursor.auth.status();
  if (status.status === "logged-in") return undefined;
  throw new Error(
    "Missing CURSOR_API_KEY and SDK is logged out. Set CURSOR_API_KEY or run Cursor.auth.login().",
  );
}

/** False until the first `askRonbot` for this chat and persona since startup has sent its system prompt. */
export function hasPrimedAgent(chatId: string, scope: AgentScope): boolean {
  return agents.get(agentKey(chatId, scope))?.primed ?? false;
}

async function getOrCreateAgent(chatId: string, scope: AgentScope): Promise<SDKAgent> {
  const key = agentKey(chatId, scope);
  const existing = agents.get(key);
  if (existing) return existing.agent;

  const persona = scope.persona;
  if (persona === "events") {
    // The events persona runs in an empty directory; create it on first use.
    mkdirSync(config.eventsSandboxDir, { recursive: true });
  }

  if (persona === "ops" || persona === "reception") {
    // Activates <repo>/.cursor/hooks/guard-paths.mjs (inherited by the hook process).
    process.env.RONBOT_OPS_GUARD_ROOT = config.repoRoot;
  }

  const apiKey = await resolveApiKey();
  // Do not pass AgentOptions.systemPrompt — the local agent binary rejects
  // unknown option '--system-prompt' (gated / unsupported on this SDK path).
  // Instructions are prepended on the first send per chat and persona instead.
  const agent = await Agent.create(
    buildAgentOptions(persona, {
      apiKey,
      modelId: config.modelId,
      agentName: `ronbot-${persona}-${chatId.slice(0, 24)}`,
      repoRoot: config.repoRoot,
      eventsSandboxDir: config.eventsSandboxDir,
      mcpEntry: config.mcpEntry,
      mcpEnv: () => mcpEnv(scope),
    }),
  );
  agents.set(key, { agent, busy: false, primed: false, generated: new GeneratedFiles() });
  return agent;
}

export async function askRonbot(
  chatId: string,
  scope: AgentScope,
  userPrompt: string,
  images?: SDKImage[],
  hooks?: TurnHooks,
): Promise<string> {
  const persona = scope.persona;
  const key = agentKey(chatId, scope);
  const slot = agents.get(key);
  if (slot?.busy) {
    return "Still working on your previous question — give me a moment, then ask again.";
  }

  const agent = await getOrCreateAgent(chatId, scope);
  const entry = agents.get(key)!;
  entry.busy = true;
  try {
    const messageText = entry.primed
      ? userPrompt
      : `${PERSONAS[persona].systemPrompt}\n\n---\n\n${userPrompt}`;
    // Fresh per turn: send_image is bound to this turn's chat, so the model can never
    // pick a recipient. Applied for every persona (events needs "mcp" in its allowlist).
    const sendImage = hooks?.sendImage;
    const customTools = sendImage
      ? buildSendImageTool({
          generated: entry.generated,
          send: sendImage,
          label: `persona=${persona} chat=${chatId}`,
        })
      : undefined;
    const run = await agent.send(
      images?.length ? { text: messageText, images } : messageText,
      customTools ? { local: { customTools } } : undefined,
    );
    // Consume the event stream concurrently so generateImage results are tracked
    // before the model calls send_image.
    const streamDone = trackGeneratedImages(run, entry.generated);
    const result = await run.wait();
    // The stream normally closes with the run; never let it block the reply.
    let streamTimer: ReturnType<typeof setTimeout> | undefined;
    await Promise.race([
      streamDone,
      new Promise<void>((resolve) => {
        streamTimer = setTimeout(resolve, 5_000);
      }),
    ]);
    if (streamTimer) clearTimeout(streamTimer);
    if (result.status === "error") {
      const detail = result.error?.message ?? result.result ?? "(no error detail)";
      const code = result.error?.code ? ` [${result.error.code}]` : "";
      console.error(
        `agent run error chat=${chatId} persona=${persona} runId=${result.id} durationMs=${result.durationMs ?? "?"}${code}: ${detail}`,
      );
      return `I hit an error running that request (${detail.slice(0, 240)}). Please try again in a minute.`;
    }
    entry.primed = true;
    const text = (result.result ?? "").trim();
    return text || "(no response text)";
  } catch (err) {
    if (err instanceof CursorAgentError) {
      console.error("CursorAgentError", err.message, "retryable=", err.isRetryable);
      return `Agent failed to start: ${err.message}`;
    }
    throw err;
  } finally {
    entry.busy = false;
  }
}

/** Split long answers into WhatsApp-friendly chunks (~3500 chars). */
export function chunkWhatsAppText(text: string, maxLen = 3500): string[] {
  const trimmed = text.trim();
  if (trimmed.length <= maxLen) return [trimmed];
  const chunks: string[] = [];
  let rest = trimmed;
  while (rest.length > maxLen) {
    let cut = rest.lastIndexOf("\n\n", maxLen);
    if (cut < maxLen * 0.4) cut = rest.lastIndexOf("\n", maxLen);
    if (cut < maxLen * 0.4) cut = maxLen;
    chunks.push(rest.slice(0, cut).trim());
    rest = rest.slice(cut).trim();
  }
  if (rest) chunks.push(rest);
  return chunks;
}
