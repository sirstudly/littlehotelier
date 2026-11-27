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
 * Built-in tools the `events` persona may use. Web only: no shell, file, edit,
 * grep, task (subagents), or MCP tools. Passed as an allowlist, so future
 * platform tools stay off unless added here.
 */
export const EVENTS_TOOLS = ["webSearch", "webFetch"] as const;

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
      // Web tools only; MCP is off because "mcp" is not in the allowlist and no
      // mcpServers are configured. Sandbox cwd keeps file reads away from the repo.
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
