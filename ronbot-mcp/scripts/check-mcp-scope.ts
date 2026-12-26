/**
 * Offline checks for reception MCP property scope (no DB / read-api needed).
 * Run: npx tsx scripts/check-mcp-scope.ts
 */
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { createServer } from "../src/server.js";
import {
  assertAllowedProperty,
  isReceptionScope,
  metabaseToolsEnabled,
  resolveAvailabilityFanout,
  resolveChannelReportTargets,
  resolveEvlReportTargets,
  resolveScopedFanout,
} from "../src/config/scope.js";
import { isReadOnlySqlConfigured, readOnlyCredentials } from "../src/db/readOnlyPool.js";

let failures = 0;

function assert(cond: unknown, msg: string): void {
  if (!cond) {
    failures++;
    console.error(`FAIL ${msg}`);
    return;
  }
  console.log(`ok   ${msg}`);
}

function throws(fn: () => unknown, re: RegExp, msg: string): void {
  try {
    fn();
    failures++;
    console.error(`FAIL ${msg} (did not throw)`);
  } catch (err) {
    const text = err instanceof Error ? err.message : String(err);
    if (!re.test(text)) {
      failures++;
      console.error(`FAIL ${msg} (got: ${text})`);
      return;
    }
    console.log(`ok   ${msg}`);
  }
}

function clearScopeEnv(): void {
  delete process.env.RONBOT_MCP_PERSONA;
  delete process.env.RONBOT_MCP_ALLOWED_PROPERTIES;
}

// --- unrestricted (Cursor / ops) ---
clearScopeEnv();
assert(!isReceptionScope(), "unset env is not reception");
assert(assertAllowedProperty("hsh") === "hsh", "unrestricted allows hsh");
assert(
  JSON.stringify(resolveAvailabilityFanout({})) === JSON.stringify(["crh", "hsh", "rmb", "lsh"]),
  "unrestricted availability fans out to all hostels",
);
assert(
  JSON.stringify(resolveScopedFanout({})) === JSON.stringify(["crh", "hsh", "rmb", "lsh"]),
  "unrestricted occupancy/channel fans out to all hostels",
);
assert(
  JSON.stringify(resolveChannelReportTargets({ property: "all" })) ===
    JSON.stringify(["crh", "hsh", "rmb", "lsh"]),
  "unrestricted channel report accepts property=all",
);

// --- CRH reception ---
process.env.RONBOT_MCP_PERSONA = "reception";
process.env.RONBOT_MCP_ALLOWED_PROPERTIES = "crh";
process.env.RONBOT_SQL_RO_CRH_USER = "ronbot_sql_ro_crh";
process.env.RONBOT_SQL_RO_CRH_PASSWORD = "test-crh";
process.env.RONBOT_SQL_RO_USER = "all_hostel_ro";
process.env.RONBOT_SQL_RO_PASSWORD = "should-not-be-used";
process.env.METABASE_URL = "https://analytics.example.com";
process.env.METABASE_API_KEY = "test-key";

assert(isReceptionScope(), "reception persona is scoped");
assert(assertAllowedProperty("crh") === "crh", "CRH reception allows crh");
throws(() => assertAllowedProperty("hsh"), /not allowed/, "CRH reception rejects hsh");
assert(
  JSON.stringify(resolveAvailabilityFanout({})) === JSON.stringify(["crh", "hsh", "rmb", "lsh"]),
  "reception availability still fans out to all hostels",
);
assert(
  JSON.stringify(resolveAvailabilityFanout({ property: "hsh" })) === JSON.stringify(["hsh"]),
  "reception may query another hostel's availability",
);
assert(
  JSON.stringify(resolveScopedFanout({})) === JSON.stringify(["crh"]),
  "reception occupancy/channel default to allowed property",
);
throws(() => resolveScopedFanout({ property: "hsh" }), /not allowed/, "reception occupancy rejects hsh");
throws(
  () => resolveChannelReportTargets({ property: "all" }),
  /property=all is not allowed/,
  "reception channel report refuses property=all",
);
throws(
  () => resolveEvlReportTargets({ property: "hsh" }),
  /not allowed/,
  "CRH reception EVL report rejects hsh",
);
assert(resolveEvlReportTargets({ property: "crh" })[0] === "crh", "CRH reception EVL allows crh");
assert(!metabaseToolsEnabled(true), "reception does not enable Metabase tools");
assert(isReadOnlySqlConfigured(), "reception SQL tools enabled with per-property RO user");
assert(
  readOnlyCredentials("crh").user === "ronbot_sql_ro_crh",
  "reception SQL uses the property RO user, not the all-hostel ops user",
);
throws(
  () => readOnlyCredentials("hsh"),
  /not configured for hsh/,
  "reception SQL does not fall back to the all-hostel ops user",
);

async function callTool(
  name: string,
  args: Record<string, unknown>,
): Promise<{ isError?: boolean; text: string }> {
  const server = createServer();
  const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
  await server.connect(serverTransport);
  const client = new Client({ name: "scope-check", version: "1.0.0" });
  await client.connect(clientTransport);
  try {
    const result = await client.callTool({ name, arguments: args });
    const text = Array.isArray(result.content)
      ? result.content.map((c) => ("text" in c ? String(c.text) : "")).join("\n")
      : JSON.stringify(result);
    return { isError: Boolean(result.isError), text };
  } finally {
    await client.close();
    await server.close();
  }
}

async function listToolNames(): Promise<string[]> {
  const server = createServer();
  const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
  await server.connect(serverTransport);
  const client = new Client({ name: "scope-check", version: "1.0.0" });
  await client.connect(clientTransport);
  try {
    const listed = await client.listTools();
    return listed.tools.map((t) => t.name);
  } finally {
    await client.close();
    await server.close();
  }
}

const tools = await listToolNames();
assert(!tools.some((n) => n.startsWith("metabase_")), "reception MCP does not register metabase_*");
assert(tools.includes("get_availability"), "reception MCP still has get_availability");
assert(tools.includes("get_booking"), "reception MCP still has get_booking");
assert(tools.includes("run_sql"), "reception MCP still has run_sql when property RO user is set");

const hshJob = await callTool("get_job", { property: "hsh", job_id: 1 });
assert(hshJob.isError && /not allowed/.test(hshJob.text), "get_job hsh rejected for CRH reception");

const hshGmail = await callTool("search_gmail", { property: "hsh", q: "from:test" });
assert(hshGmail.isError && /not allowed/.test(hshGmail.text), "search_gmail hsh rejected for CRH reception");

const hshOcc = await callTool("get_occupancy", {
  property: "hsh",
  from: "2026-12-01",
  to: "2026-12-02",
});
assert(hshOcc.isError && /not allowed/.test(hshOcc.text), "get_occupancy hsh rejected for CRH reception");

const hshSql = await callTool("run_sql", { property: "hsh", sql: "SELECT 1" });
assert(hshSql.isError && /not allowed/.test(hshSql.text), "run_sql hsh rejected for CRH reception");

const hshInsert = await callTool("insert_job", {
  property: "hsh",
  job_type: "HousekeepingJob",
  parameters: { selected_date: "2026-12-26" },
});
assert(hshInsert.isError && /not allowed/.test(hshInsert.text), "insert_job hsh rejected for CRH reception");

const reportAll = await callTool("enqueue_channel_production_report", {
  year_month: "2026-11",
  to_emails: ["ron"],
  property: "all",
});
assert(
  reportAll.isError && /property=all is not allowed/.test(reportAll.text),
  "channel report property=all rejected for reception",
);

if (failures > 0) {
  console.error(`\n${failures} failure(s)`);
  process.exit(1);
}
console.log("\nall MCP scope checks passed");
