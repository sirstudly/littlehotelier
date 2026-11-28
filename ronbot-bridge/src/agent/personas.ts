import type { AgentOptions } from "@cursor/sdk";
import type { PersonaId } from "../env.js";
import { SYSTEM_PROMPT } from "./systemPrompt.js";
import { EVENTS_PROMPT } from "./personas/eventsPrompt.js";

export interface PersonaDefinition {
  id: PersonaId;
  systemPrompt: string;
  /** True when the prompt may include hostel context (DefaultProperty, Requester alias). */
  hostelContext: boolean;
}

export const PERSONAS: Record<PersonaId, PersonaDefinition> = {
  ops: {
    id: "ops",
    systemPrompt: SYSTEM_PROMPT,
    hostelContext: true,
  },
  events: {
    id: "events",
    systemPrompt: EVENTS_PROMPT,
    hostelContext: false,
  },
};

/**
 * Built-in tools the `events` persona may use: web search/fetch, image
 * generation, and the `mcp` capability group. `mcp` is required for the
 * per-turn `send_image` custom tool; no `mcpServers` are configured for this
 * persona, so `send_image` is the only tool in that family. No shell, file,
 * edit, grep, or task (subagent) tools. Passed as an allowlist (verified
 * enforced for local agents), so future platform tools stay off unless added here.
 */
export const EVENTS_TOOLS = ["webSearch", "webFetch", "generateImage", "mcp"] as const;

export interface AgentBuildInputs {
  apiKey?: string;
  modelId: string;
  agentName: string;
  /** littlehotelier checkout; `ops` runs here with the ronbot-ops MCP. */
  repoRoot: string;
  /** Empty directory for `events`; must not contain secrets or the repo. */
  eventsSandboxDir: string;
  mcpEntry: string;
  /** Env for the ronbot-ops stdio child (ops only; never passed to events). */
  mcpEnv: () => Record<string, string>;
}

/** Agent.create options for one persona. Pure: no I/O, no env reads. */
export function buildAgentOptions(
  persona: PersonaId,
  inputs: AgentBuildInputs,
): AgentOptions {
  const base: AgentOptions = {
    ...(inputs.apiKey ? { apiKey: inputs.apiKey } : {}),
    model: { id: inputs.modelId },
    name: inputs.agentName,
  };

  if (persona === "events") {
    return {
      ...base,
      // Web + image tools. "mcp" only admits the per-turn send_image custom tool
      // because no mcpServers are configured. Sandbox cwd keeps file access off the repo.
      tools: [...EVENTS_TOOLS],
      local: {
        cwd: inputs.eventsSandboxDir,
        settingSources: [],
      },
    };
  }

  return {
    ...base,
    local: {
      cwd: inputs.repoRoot,
      settingSources: [],
    },
    mcpServers: {
      "ronbot-ops": {
        type: "stdio",
        command: "node",
        args: [inputs.mcpEntry],
        env: inputs.mcpEnv(),
      },
    },
  };
}
