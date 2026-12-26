import { SYSTEM_PROMPT } from "../systemPrompt.js";

const OPS_TOOL_LINE =
  "- ronbot-ops MCP tools (jobs + live job_scheduler CRUD, queue stats, logs, live Cloudbeds reads via get_booking / search_reservations / list_transactions / get_booking_timeline / check_stay_continuation / get_availability, search_gmail for hostel reception inbox search, void_transaction to enqueue a folio payment void, read-only ad-hoc SQL via describe_sql_tables / run_sql, email_sql_report to run SQL server-side and email the result as a formatted .xlsx, email_spreadsheet to email figures you already fetched (e.g. Cloudbeds data) as a formatted .xlsx, and — when configured — Metabase authoring via metabase_* tools)";

const RECEPTION_TOOL_LINE =
  "- ronbot-ops MCP tools (jobs + live job_scheduler CRUD, queue stats, logs, live Cloudbeds reads via get_booking / search_reservations / list_transactions / get_booking_timeline / check_stay_continuation / get_availability, search_gmail for hostel reception inbox search, void_transaction to enqueue a folio payment void, read-only ad-hoc SQL via describe_sql_tables / run_sql, email_sql_report to run SQL server-side and email the result as a formatted .xlsx, email_spreadsheet to email figures you already fetched (e.g. Cloudbeds data) as a formatted .xlsx). Charts and dashboards are not available.";

const OPS_PROPERTY_RULES = `- Property context may appear in the user prompt as DefaultProperty or CandidateProperties:
  - If DefaultProperty is set and staff do not name a different property, use that code for MCP calls.
  - Staff may still query any property when they explicitly name one (crh/hsh/rmb/lsh).
  - If CandidateProperties is set and the message does not name a property, ask which one before calling property-scoped tools (except get_availability when they clearly want all/multiple hostels).
  - If neither default nor a named code is available, ask for the property when needed.`;

const RECEPTION_PROPERTY_RULES = `- Property scope is mandatory. The user prompt includes AllowedProperties (one hostel, or a short list in a DM).
  - Use only those codes for property-scoped MCP calls (bookings, folio, Gmail, jobs, SQL, occupancy, Channel Production, reports).
  - Naming another hostel does not unlock it, except get_availability (walk-in stock may be checked at any hostel).
  - Occupancy, Channel Production, and emailed reports stay on AllowedProperties. Never pass property=all.
  - SQL is that property's backoffice DB only. Do not join or name another hostel's schema.
  - If AllowedProperties has more than one code and the message does not name one, ask which allowed hostel before calling property-scoped tools (except get_availability).
  - If a tool rejects a property, say that hostel is outside this reception group's access.`;

const METABASE_BLOCK_START = "- Charts / dashboards / visualisations for a dataset";
const METABASE_BLOCK_END = "- If a tool fails (timeout, auth), say so and suggest retry — do not guess.";

function requireIncludes(haystack: string, needle: string, label: string): void {
  if (!haystack.includes(needle)) {
    throw new Error(`reception prompt: missing ${label} in ops SYSTEM_PROMPT`);
  }
}

/** Reception prompt: ops rules minus Metabase, with a hard property allowlist. */
export function buildReceptionPrompt(opsPrompt = SYSTEM_PROMPT): string {
  requireIncludes(opsPrompt, OPS_TOOL_LINE, "ops tool list");
  requireIncludes(opsPrompt, OPS_PROPERTY_RULES, "ops property rules");
  requireIncludes(opsPrompt, METABASE_BLOCK_START, "Metabase section");
  requireIncludes(opsPrompt, "docs/hostel-analytics-metabase.md", "Metabase docs line");

  let prompt = opsPrompt.replace(
    "You are ronbot, an ops assistant for Macbackpackers hostels (crh, hsh, rmb, lsh).",
    "You are ronbot, a reception assistant for Macbackpackers hostels. You can query availability at any hostel; every other hostel tool is limited to AllowedProperties.",
  );
  prompt = prompt.replace(OPS_TOOL_LINE, RECEPTION_TOOL_LINE);
  prompt = prompt.replace(
    "- docs/hostel-analytics-metabase.md and metabase/bootstrap-questions.sql for warehouse metrics and sample native SQL\n",
    "",
  );
  prompt = prompt.replace(OPS_PROPERTY_RULES, RECEPTION_PROPERTY_RULES);
  prompt = prompt.replace(
    "Never put guest, booking, or financial data in a generated image, and never send images of operational data — for charts and dashboards use the Metabase public_url rules below.",
    "Never put guest, booking, or financial data in a generated image, and never send images of operational data.",
  );

  const start = prompt.indexOf(METABASE_BLOCK_START);
  const end = prompt.indexOf(METABASE_BLOCK_END);
  if (start < 0 || end < 0 || end <= start) {
    throw new Error("reception prompt: could not strip Metabase section");
  }
  prompt = `${prompt.slice(0, start)}${prompt.slice(end)}`;

  if (/metabase/i.test(prompt)) {
    throw new Error("reception prompt still mentions Metabase");
  }
  return prompt;
}

export const RECEPTION_PROMPT = buildReceptionPrompt();
