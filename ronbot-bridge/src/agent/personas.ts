import type { AgentOptions } from "@cursor/sdk";
import type { PersonaId } from "../env.js";
import { SYSTEM_PROMPT } from "./systemPrompt.js";
import { EVENTS_PROMPT } from "./personas/eventsPrompt.js";
import { RECEPTION_PROMPT } from "./personas/receptionPrompt.js";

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
  reception: {
    id: "reception",
    systemPrompt: RECEPTION_PROMPT,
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

/**
 * Built-in tools the `ops` persona may use: read-only source browsing
 * (read/grep/glob/ls), the `mcp` group (ronbot-ops + per-turn `send_image`),
 * image generation, and web search/fetch. No shell (the SDK has no per-command
 * filter, and even "read-only" commands like `cat`/`env` expose secrets), no
 * edit/delete, and no `task` (subagents keep their own toolsets, shell included).
 * Passed as an allowlist so future platform tools stay off unless added here.
 */
export const OPS_TOOLS = [
  "read",
  "grep",
  "glob",
  "ls",
  "mcp",
  "generateImage",
  "webSearch",
  "webFetch",
] as const;

/** Deny-list on top of {@link OPS_TOOLS}; deny wins if one is ever added to the allowlist by mistake. */
export const OPS_DISALLOWED_TOOLS = ["shell", "edit", "delete", "applyAgentDiff", "task"] as const;

export interface AgentBuildInputs {
  apiKey?: string;
  modelId: string;
  agentName: string;
  /** littlehotelier checkout; `ops` and `reception` run here with the ronbot-ops MCP. */
  repoRoot: string;
  /** Empty directory for `events`; must not contain secrets or the repo. */
  eventsSandboxDir: string;
  mcpEntry: string;
  /** Env for the ronbot-ops stdio child (ops and reception; never passed to events). */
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
    // Read-only source access + MCP; no shell/edit/subagents (see OPS_TOOLS).
    tools: [...OPS_TOOLS],
    disallowedTools: [...OPS_DISALLOWED_TOOLS],
    local: {
      cwd: inputs.repoRoot,
      // "project" loads <repo>/.cursor/hooks.json, whose preToolUse path guard keeps
      // read/grep/glob/ls inside the checkout and off secrets (active via
      // RONBOT_OPS_GUARD_ROOT, set by the runner). Ignore files apply regardless.
      settingSources: ["project"],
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
