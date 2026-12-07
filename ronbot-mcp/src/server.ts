import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import * as readApi from "./cloudbeds/readApiClient.js";
import {
  resolveInternalEmailParamInParameters,
  resolveInternalRecipient,
  resolveInternalRecipientList,
} from "./email/recipientPolicy.js";
import { assertProperty, loadJobAllowlist, loadProperties } from "./config/properties.js";
import { validateStayDigestParameters } from "./jobs/stayContactDigest.js";
import {
  BOOKING_SQL_HINT,
  DEFUNCT_TABLES,
  HARD_MAX_ROWS,
  KEY_TABLES,
  LEGACY_TABLES,
  REPORT_MAX_ROWS,
  describeTables,
  runAdhocSelect,
  runReportSelect,
  type ReportColumnKind,
  type ReportResult,
} from "./db/adhocSql.js";
import * as jobSchedulerDb from "./db/jobScheduler.js";
import * as jobsDb from "./db/jobs.js";
import { searchLogs } from "./db/logs.js";
import { getJobQueueStats } from "./db/queue.js";
import { isReadOnlySqlConfigured } from "./db/readOnlyPool.js";
import {
  dropAdhocTable,
  isScratchMaterializeConfigured,
  listAdhocTables,
  materializeSql,
} from "./db/scratchMaterialize.js";
import { audit } from "./lib/audit.js";
import {
  DEFAULT_COLLECTION,
  DISPLAY_TYPES,
  ANALYTICS_HARD_MAX_ROWS,
  createDashboard,
  createNativeQuestion,
  ensureCollection,
  getDashboard,
  isMetabaseConfigured,
  listCollections,
  listDatabases,
  runAnalyticsSql,
  updateDashboardCards,
} from "./metabase/client.js";
import { sendReportEmail } from "./reports/mailer.js";
import {
  columnLayoutShape,
  toSheetColumn,
  type ColumnLayoutInput,
} from "./reports/sheetSchema.js";
import {
  MAX_COLUMNS,
  MAX_ROWS_PER_SHEET,
  MAX_SHEETS,
  buildWorkbook,
  type CellValue,
  type SheetSpec,
} from "./reports/xlsx.js";

function ok(data: unknown) {
  return {
    content: [{ type: "text" as const, text: JSON.stringify(data, null, 2) }],
  };
}

function fail(err: unknown) {
  const message = err instanceof Error ? err.message : String(err);
  return {
    content: [{ type: "text" as const, text: JSON.stringify({ error: message }, null, 2) }],
    isError: true,
  };
}

const propertySchema = z.enum(["crh", "hsh", "rmb", "lsh"]);
const edinburghPropertySchema = z.enum(["crh", "hsh", "rmb"]);
const EDINBURGH_PROPERTIES = ["crh", "hsh", "rmb"] as const;
const ALL_PROPERTIES = ["crh", "hsh", "rmb", "lsh"] as const;
type PropertyId = (typeof ALL_PROPERTIES)[number];
const yearMonth = z.string().regex(/^\d{4}-(0[1-9]|1[0-2])$/, "Expected YYYY-MM");

function spreadsheetFilename(name: string): string {
  const base = name
    .replace(/\.xlsx$/i, "")
    .replace(/[\\/:*?"<>|\r\n\t]+/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 100);
  return `${base || "Ronbot report"}.xlsx`;
}

/** search_reservations row cap; read-api enforces 1000, ronbot-bridge sets RONBOT_SEARCH_MAX_ROWS=200. */
const SEARCH_MAX_ROWS = Math.min(
  1000,
  Math.max(1, Number.parseInt(process.env.RONBOT_SEARCH_MAX_ROWS ?? "", 10) || 1000),
);

export function createServer(): McpServer {
  const server = new McpServer({
    name: "ronbot-ops",
    version: "1.0.0",
  });

  server.tool("list_properties", "List hostel properties available to ronbot", {}, async () => {
    try {
      const props = loadProperties();
      return ok(
        Object.entries(props).map(([id, cfg]) => ({
          id,
          displayName: cfg.displayName,
        })),
      );
    } catch (err) {
      return fail(err);
    }
  });

  server.tool(
    "get_job",
    "Get a single job by id from wp_lh_jobs",
    {
      property: propertySchema,
      job_id: z.number().int().positive(),
    },
    async ({ property, job_id }) => {
      try {
        const job = await jobsDb.getJob(property, job_id);
        if (!job) return fail(new Error(`Job ${job_id} not found`));
        return ok(job);
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "list_jobs",
    "List recent jobs, optionally filtered by status/classname/reservation",
    {
      property: propertySchema,
      status: z.string().optional(),
      classname: z.string().optional(),
      reservation_id: z.string().optional(),
      booking_reference: z.string().optional(),
      since: z.string().optional(),
      until: z.string().optional(),
      limit: z.number().int().positive().max(200).optional(),
    },
    async (args) => {
      try {
        const rows = await jobsDb.listJobs(args.property, {
          status: args.status,
          classname: args.classname,
          reservationId: args.reservation_id,
          bookingReference: args.booking_reference,
          since: args.since,
          until: args.until,
          limit: args.limit,
        });
        return ok(rows);
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "list_job_schedulers",
    "List processor schedules from job_scheduler (+ job_scheduler_param).",
    {
      property: propertySchema,
      active_only: z.boolean().optional(),
      classname: z.string().optional(),
    },
    async ({ property, active_only, classname }) => {
      try {
        return ok(
          await jobSchedulerDb.listJobSchedulers(property, {
            activeOnly: active_only ?? true,
            classname,
          }),
        );
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "get_job_scheduler",
    "Get one job_scheduler row by id (with params)",
    {
      property: propertySchema,
      scheduler_id: z.number().int().positive(),
    },
    async ({ property, scheduler_id }) => {
      try {
        const row = await jobSchedulerDb.getJobScheduler(property, scheduler_id);
        if (!row) return fail(new Error(`Scheduler ${scheduler_id} not found`));
        return ok(row);
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "get_job_queue_stats",
    "Queue depth for server load: submitted, processing, retry counts",
    { property: propertySchema },
    async ({ property }) => {
      try {
        return ok(await getJobQueueStats(property));
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "search_logs",
    "Search processor log files for a property",
    {
      property: propertySchema,
      pattern: z.string().min(1),
      max_lines: z.number().int().positive().max(200).optional(),
      file: z.string().optional(),
    },
    async ({ property, pattern, max_lines, file }) => {
      try {
        return ok(searchLogs(property, pattern, { maxLines: max_lines, file }));
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "get_booking",
    "Booking search (via ronbot-read-api). query may be a visible reservation id, third-party/OTA ref, or guest name. Name-like queries resolve via the local booking-assignment table (wp_lh_booking_assignment) first, then Cloudbeds get_reservation by id; Cloudbeds free-text search runs only when the local table has no matches. Guest names are only stored for current/future stays and those checked out within the last 2 weeks; older stays match by reservation id or OTA ref (a name matching only a recent stay can hide that guest's past stays — use search_reservations). Identifier-like queries go straight to Cloudbeds. Returns a list of matches (exact id matches preferred) — enough to pick a booking; for folio/notes/rooms call get_booking_timeline with reservationId. Prefer get_booking_timeline once when staff already have a unique ref. Capped at 20 matches with no date filter — to list every booking matching a name/term over a date range use search_reservations.",
    {
      property: propertySchema,
      query: z.string().min(1),
    },
    async ({ property, query }) => {
      try {
        return ok(await readApi.getBooking({ property, query }));
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "list_transactions",
    "Live Cloudbeds folio transactions. Prefer reservationId from get_booking/get_booking_timeline; otherwise a unique searchable query. Fails if ambiguous. Skip if you already called get_booking_timeline.",
    {
      property: propertySchema,
      reservation_id: z.string().min(1),
    },
    async ({ property, reservation_id }) => {
      try {
        return ok(await readApi.listTransactions(property, reservation_id));
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "get_booking_timeline",
    "Preferred one-shot live booking + folio transactions + DB job history. Pass the exact staff ref (visible id / OTA ref / HW number) once; do not also call get_booking or list_transactions, and do not probe spelling variants unless this returns no match. Name-like queries resolve via the local booking-assignment table (wp_lh_booking_assignment) first (then Cloudbeds by id) before free-text Cloudbeds search. Fails if the query is ambiguous.",
    {
      property: propertySchema,
      reservation_id: z.string().min(1),
    },
    async ({ property, reservation_id }) => {
      try {
        return ok(await readApi.getBookingTimeline(property, reservation_id));
      } catch (err) {
        return fail(err);
      }
    },
  );

  const isoDate = z.string().regex(/^\d{4}-\d{2}-\d{2}$/, "Expected YYYY-MM-DD");

  server.tool(
    "check_stay_continuation",
    "Cleaning / extension check: is this guest staying on past checkout (same reservation extended, or a new linked booking in the same beds)? Pass property + query (prefer reservationId from get_booking). Optional as_of (YYYY-MM-DD; defaults today). Returns stayingOn, kind (none|same_reservation|linked_reservation), per-bed continuingRooms, and followingBookings when linked. Do not guess from get_booking alone when staff ask about a follow-on booking.",
    {
      property: propertySchema,
      query: z.string().min(1),
      as_of: isoDate.optional(),
    },
    async ({ property, query, as_of }) => {
      try {
        return ok(await readApi.getStayContinuation({ property, query, asOf: as_of }));
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "search_reservations",
    `Live Cloudbeds reservation list search via ronbot-read-api; returns up to max_rows (default and max ${SEARCH_MAX_ROWS}) matching reservations — truncated=true means more matched, so narrow the criteria (shorter date range, statuses, sources) rather than reporting a partial count as the total. Compact rows: reservationId, identifier, thirdPartyIdentifier, status, firstName, lastName, sourceName, checkinDate, checkoutDate, nights, bookingDate, grandTotal, balanceDue. Criteria (combine freely; at least query or one date range required): query = free text (guest name, reservation number, OTA ref — e.g. "tour"); stay_from/stay_to (reservations staying any night in range), checkin_from/checkin_to, checkout_from/checkout_to, booked_from/booked_to (YYYY-MM-DD, inclusive; a lone from or to means that single day); statuses = comma-separated (confirmed, not_confirmed, checked_in, checked_out, canceled, no_show; default all); sources = comma-separated OTA names exactly as in Cloudbeds (e.g. Booking.com, Hostelworld). Use this (not get_booking) to list bookings by name/criteria over a date range, e.g. to collect reservation ids and then join to wp_lh_booking_assignment / the views with run_sql (reservation_id IN (...)). Keep date ranges tight.`,
    {
      property: propertySchema,
      query: z.string().min(1).optional(),
      stay_from: isoDate.optional(),
      stay_to: isoDate.optional(),
      checkin_from: isoDate.optional(),
      checkin_to: isoDate.optional(),
      checkout_from: isoDate.optional(),
      checkout_to: isoDate.optional(),
      booked_from: isoDate.optional(),
      booked_to: isoDate.optional(),
      statuses: z.string().min(1).optional(),
      sources: z.string().min(1).optional(),
      max_rows: z.number().int().min(1).optional(),
    },
    async (args) => {
      try {
        return ok(
          await readApi.searchReservations({
            property: args.property,
            query: args.query,
            stayFrom: args.stay_from,
            stayTo: args.stay_to,
            checkinFrom: args.checkin_from,
            checkinTo: args.checkin_to,
            checkoutFrom: args.checkout_from,
            checkoutTo: args.checkout_to,
            bookedFrom: args.booked_from,
            bookedTo: args.booked_to,
            statuses: args.statuses,
            sources: args.sources,
            limit: Math.min(args.max_rows ?? SEARCH_MAX_ROWS, SEARCH_MAX_ROWS),
          }),
        );
      } catch (err) {
        return fail(err);
      }
    },
  );

  const GMAIL_SEARCH_MAX = 100;

  server.tool(
    "search_gmail",
    `Search a hostel reception Gmail inbox (crh/hsh/rmb/lsh) via ronbot-read-api. Required: property. Pass raw q (Gmail search syntax, e.g. from:alice@x.com newer_than:7d) and/or structured filters from/to/subject/body/after/before/label/has_attachment — filters are AND-combined with q. Or pass message_id to fetch one message from a prior search. max_results default 10, hard max ${GMAIL_SEARCH_MAX}. include_body default false (bodies truncated to 8k when true). Returns id, threadId, from, to, subject, date, snippet, labelIds, attachmentNames, optional body — never attachment bytes. Use for staff questions about emails in a hostel inbox; for "email me this" spreadsheet send use email_spreadsheet instead.`,
    {
      property: propertySchema,
      q: z.string().min(1).optional(),
      from: z.string().min(1).optional(),
      to: z.string().min(1).optional(),
      subject: z.string().min(1).optional(),
      body: z.string().min(1).optional(),
      after: isoDate.optional(),
      before: isoDate.optional(),
      label: z.string().min(1).optional(),
      has_attachment: z.boolean().optional(),
      message_id: z.string().min(1).optional(),
      max_results: z.number().int().min(1).max(GMAIL_SEARCH_MAX).optional(),
      include_body: z.boolean().optional(),
    },
    async (args) => {
      try {
        const hasFilter =
          Boolean(args.q?.trim()) ||
          Boolean(args.from?.trim()) ||
          Boolean(args.to?.trim()) ||
          Boolean(args.subject?.trim()) ||
          Boolean(args.body?.trim()) ||
          Boolean(args.after?.trim()) ||
          Boolean(args.before?.trim()) ||
          Boolean(args.label?.trim()) ||
          args.has_attachment === true ||
          Boolean(args.message_id?.trim());
        if (!hasFilter) {
          throw new Error(
            "Provide q and/or from/to/subject/body/after/before/label/has_attachment, or message_id",
          );
        }
        const result = await readApi.searchGmail({
          property: args.property,
          q: args.q,
          from: args.from,
          to: args.to,
          subject: args.subject,
          body: args.body,
          after: args.after,
          before: args.before,
          label: args.label,
          hasAttachment: args.has_attachment,
          messageId: args.message_id,
          maxResults: args.max_results ?? 10,
          includeBody: args.include_body ?? false,
        });
        audit("search_gmail", {
          property: args.property,
          q: args.q ?? null,
          message_id: args.message_id ?? null,
          max_results: args.max_results ?? 10,
          include_body: args.include_body ?? false,
        });
        return ok(result);
      } catch (err) {
        audit("search_gmail_failed", {
          property: args.property,
          error: err instanceof Error ? err.message : String(err),
        });
        return fail(err);
      }
    },
  );

  server.tool(
    "get_availability",
    "Live Cloudbeds sellable availability (beds for dorms, rooms for privates) via ronbot-read-api. Pass properties for one or more hostels, or omit both properties and property to query all (crh/hsh/rmb/lsh) in one call. Optional from/to (YYYY-MM-DD, inclusive; defaults today→tomorrow). Do not issue multiple get_availability calls for a multi-property question — use one fan-out call.",
    {
      properties: z.array(propertySchema).min(1).max(4).optional(),
      property: propertySchema.optional(),
      from: isoDate.optional(),
      to: isoDate.optional(),
    },
    async ({ properties, property, from, to }) => {
      try {
        let targets: Array<"crh" | "hsh" | "rmb" | "lsh">;
        if (properties && properties.length > 0) {
          targets = [...new Set(properties)];
        } else if (property) {
          targets = [property];
        } else {
          targets = ["crh", "hsh", "rmb", "lsh"];
        }

        const settled = await Promise.allSettled(
          targets.map((p) => readApi.getAvailability({ property: p, from, to })),
        );

        const results = settled.map((outcome, i) => {
          const prop = targets[i];
          if (outcome.status === "fulfilled") {
            return { property: prop, ok: true as const, data: outcome.value };
          }
          const message =
            outcome.reason instanceof Error ? outcome.reason.message : String(outcome.reason);
          return { property: prop, ok: false as const, error: message };
        });

        const anyOk = results.some((r) => r.ok);
        const payload = {
          from: from ?? null,
          to: to ?? null,
          results,
        };
        if (!anyOk) {
          return {
            content: [{ type: "text" as const, text: JSON.stringify(payload, null, 2) }],
            isError: true,
          };
        }
        return ok(payload);
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "get_channel_production",
    "Live Channel Production numbers (Cloudbeds Data Insights) for one stay-date month via ronbot-read-api: revenue, room nights and ADR by source (Booking.com, Hostelworld, Website, Walk-In, ...) with % shares and per-source commission where applicable, plus totals (revenue, roomsSold, commission = sum of per-source commission per the booking-source lookup (Booking.com, Agoda, Airbnb), netRevenue, avgPricePerBed, occupancyPct = % of beds occupied for the month). month is YYYY-MM. Pass properties for one or more hostels, or omit both properties and property to query all (crh/hsh/rmb/lsh) in one call. For year-on-year comparisons call once per month needed. To email the spreadsheet instead, use enqueue_channel_production_report.",
    {
      month: yearMonth,
      properties: z.array(propertySchema).min(1).max(4).optional(),
      property: propertySchema.optional(),
    },
    async ({ month, properties, property }) => {
      try {
        let targets: PropertyId[];
        if (properties && properties.length > 0) {
          targets = [...new Set(properties)];
        } else if (property) {
          targets = [property];
        } else {
          targets = [...ALL_PROPERTIES];
        }

        const settled = await Promise.allSettled(
          targets.map((p) => readApi.getChannelProduction({ property: p, month })),
        );
        const results = settled.map((outcome, i) => {
          const prop = targets[i];
          if (outcome.status === "fulfilled") {
            return { property: prop, ok: true as const, data: outcome.value };
          }
          const message =
            outcome.reason instanceof Error ? outcome.reason.message : String(outcome.reason);
          return { property: prop, ok: false as const, error: message };
        });

        const payload = { month, results };
        if (!results.some((r) => r.ok)) {
          return {
            content: [{ type: "text" as const, text: JSON.stringify(payload, null, 2) }],
            isError: true,
          };
        }
        return ok(payload);
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "get_occupancy",
    "Occupancy rate (% of beds occupied, Cloudbeds Data Insights Occupancy report) over an inclusive stay-date range via ronbot-read-api. Returns overall occupancyPct (night-weighted across the range), bedsBooked, revenue, and a month-by-month breakdown. from/to are YYYY-MM-DD (max 366 nights). Pass properties for one or more hostels, or omit both properties and property to query all (crh/hsh/rmb/lsh) in one call.",
    {
      from: isoDate,
      to: isoDate,
      properties: z.array(propertySchema).min(1).max(4).optional(),
      property: propertySchema.optional(),
    },
    async ({ from, to, properties, property }) => {
      try {
        let targets: PropertyId[];
        if (properties && properties.length > 0) {
          targets = [...new Set(properties)];
        } else if (property) {
          targets = [property];
        } else {
          targets = [...ALL_PROPERTIES];
        }

        const settled = await Promise.allSettled(
          targets.map((p) => readApi.getOccupancy({ property: p, from, to })),
        );
        const results = settled.map((outcome, i) => {
          const prop = targets[i];
          if (outcome.status === "fulfilled") {
            return { property: prop, ok: true as const, data: outcome.value };
          }
          const message =
            outcome.reason instanceof Error ? outcome.reason.message : String(outcome.reason);
          return { property: prop, ok: false as const, error: message };
        });

        const payload = { from, to, results };
        if (!results.some((r) => r.ok)) {
          return {
            content: [{ type: "text" as const, text: JSON.stringify(payload, null, 2) }],
            isError: true,
          };
        }
        return ok(payload);
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "insert_job",
    "Enqueue an allowlisted job into wp_lh_jobs (status=submitted). If parameters include email or to_emails (comma-delimited), shorthand aliases (accounts/hannah/jay/ron) are resolved to full addresses; recipients must be internal (@macbackpackers.com, @macbackpackerstours.com or a known alias). For \"email me\" requests from WhatsApp, pass the Requester alias from the prompt.",
    {
      property: propertySchema,
      job_type: z.string().min(1),
      parameters: z.record(z.string()).default({}),
      requested_by: z.string().optional(),
    },
    async ({ property, job_type, parameters, requested_by }) => {
      try {
        assertProperty(property);
        const allowlist = loadJobAllowlist();
        const entry = allowlist[job_type];
        if (!entry) {
          throw new Error(
            `Job type '${job_type}' is not allowlisted. Allowed: ${Object.keys(allowlist).join(", ")}`,
          );
        }
        for (const required of entry.requiredParams) {
          if (!parameters[required] || String(parameters[required]).trim() === "") {
            throw new Error(`Missing required parameter '${required}' for ${job_type}`);
          }
        }
        if (job_type === "VoidFolioPaymentJob") {
          const paymentId = String(parameters.payment_id ?? "").trim();
          const transactionId = String(parameters.transaction_id ?? "").trim();
          if (!paymentId && !transactionId) {
            throw new Error(
              "VoidFolioPaymentJob requires payment_id or transaction_id (prefer void_transaction tool)",
            );
          }
        }
        // Reject unexpected classname-style input
        if (job_type.includes(".") || job_type.includes("/")) {
          throw new Error("job_type must be a short allowlisted name, not a classname");
        }

        const resolvedParameters = resolveInternalEmailParamInParameters(parameters);
        validateStayDigestParameters(entry.classname, resolvedParameters);
        const jobId = await jobsDb.insertJob(property, entry.classname, resolvedParameters);
        audit("insert_job", {
          property,
          job_type: job_type,
          classname: entry.classname,
          job_id: jobId,
          parameters: resolvedParameters,
          requested_by: requested_by ?? null,
        });
        return ok({
          jobId,
          property,
          jobType: job_type,
          classname: entry.classname,
          status: "submitted",
          parameters: resolvedParameters,
        });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "update_job_status",
    "Change wp_lh_jobs.status with ops-safe transitions only (abort/pause/requeue/retry). Never sets completed or processing. Requeue to submitted clears processed_by/start/end. Confirm property + job id + old→new with staff first.",
    {
      property: propertySchema,
      job_id: z.number().int().positive(),
      status: z.enum(["submitted", "aborted", "paused", "retry"]),
      requested_by: z.string().optional(),
    },
    async ({ property, job_id, status, requested_by }) => {
      try {
        assertProperty(property);
        const before = await jobsDb.getJob(property, job_id);
        if (!before) throw new Error(`Job ${job_id} not found`);
        const job = await jobsDb.updateJobStatus(property, job_id, status);
        audit("update_job_status", {
          property,
          job_id,
          from: before.status,
          to: status,
          classname: job.classname,
          requested_by: requested_by ?? null,
        });
        return ok({ property, before: { status: before.status }, job });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "update_job_params",
    "Upsert or delete wp_lh_job_param rows for a job. Refuses while status is processing. Confirm property + job id + changes with staff first.",
    {
      property: propertySchema,
      job_id: z.number().int().positive(),
      set: z.record(z.string()).optional(),
      delete: z.array(z.string().min(1)).optional(),
      requested_by: z.string().optional(),
    },
    async ({ property, job_id, set, delete: del, requested_by }) => {
      try {
        assertProperty(property);
        const before = await jobsDb.getJob(property, job_id);
        if (!before) throw new Error(`Job ${job_id} not found`);
        // Same recipient policy as create; digest params are checked on the merged result.
        const resolvedSet = set ? resolveInternalEmailParamInParameters(set) : undefined;
        const merged: Record<string, string> = { ...before.parameters, ...(resolvedSet ?? {}) };
        for (const name of del ?? []) delete merged[name];
        validateStayDigestParameters(before.classname, merged);
        const job = await jobsDb.updateJobParams(property, job_id, {
          set: resolvedSet,
          delete: del,
        });
        audit("update_job_params", {
          property,
          job_id,
          set: set ?? {},
          delete: del ?? [],
          before_parameters: before.parameters,
          after_parameters: job.parameters,
          requested_by: requested_by ?? null,
        });
        return ok({ property, before: { parameters: before.parameters }, job });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "create_job_scheduler",
    "Insert a live job_scheduler row (+ optional params). job_type must be allowlisted (same as insert_job). Provide exactly one of repeat_time_minutes or repeat_daily_at (HH:MM or HH:MM:SS). Confirm with staff first.",
    {
      property: propertySchema,
      job_type: z.string().min(1),
      repeat_time_minutes: z.number().int().positive().optional(),
      repeat_daily_at: z.string().min(1).optional(),
      active: z.boolean().optional(),
      parameters: z.record(z.string()).default({}),
      requested_by: z.string().optional(),
    },
    async ({
      property,
      job_type,
      repeat_time_minutes,
      repeat_daily_at,
      active,
      parameters,
      requested_by,
    }) => {
      try {
        assertProperty(property);
        if (job_type.includes(".") || job_type.includes("/")) {
          throw new Error("job_type must be a short allowlisted name, not a classname");
        }
        const allowlist = loadJobAllowlist();
        const entry = allowlist[job_type];
        if (!entry) {
          throw new Error(
            `Job type '${job_type}' is not allowlisted. Allowed: ${Object.keys(allowlist).join(", ")}`,
          );
        }
        for (const required of entry.requiredParams) {
          if (!parameters[required] || String(parameters[required]).trim() === "") {
            throw new Error(`Missing required parameter '${required}' for ${job_type}`);
          }
        }
        const resolvedParameters = resolveInternalEmailParamInParameters(parameters);
        validateStayDigestParameters(entry.classname, resolvedParameters);
        const row = await jobSchedulerDb.createJobScheduler(property, {
          classname: entry.classname,
          repeatTimeMinutes: repeat_time_minutes ?? null,
          repeatDailyAt: repeat_daily_at ?? null,
          active,
          parameters: resolvedParameters,
        });
        audit("create_job_scheduler", {
          property,
          job_type,
          classname: entry.classname,
          scheduler_id: row.schedulerId,
          parameters: resolvedParameters,
          requested_by: requested_by ?? null,
        });
        return ok({ property, jobType: job_type, scheduler: row });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "update_job_scheduler",
    "Update a live job_scheduler row: toggle active, change repeat schedule (setting one clears the other), and/or upsert/delete params. Confirm with staff first.",
    {
      property: propertySchema,
      scheduler_id: z.number().int().positive(),
      active: z.boolean().optional(),
      repeat_time_minutes: z.number().int().positive().nullable().optional(),
      repeat_daily_at: z.string().min(1).nullable().optional(),
      set: z.record(z.string()).optional(),
      delete: z.array(z.string().min(1)).optional(),
      requested_by: z.string().optional(),
    },
    async ({
      property,
      scheduler_id,
      active,
      repeat_time_minutes,
      repeat_daily_at,
      set,
      delete: del,
      requested_by,
    }) => {
      try {
        assertProperty(property);
        const before = await jobSchedulerDb.getJobScheduler(property, scheduler_id);
        if (!before) throw new Error(`Scheduler ${scheduler_id} not found`);
        // Same recipient policy as create; digest params are checked on the merged result.
        const resolvedSet = set ? resolveInternalEmailParamInParameters(set) : undefined;
        const merged: Record<string, string> = { ...before.parameters, ...(resolvedSet ?? {}) };
        for (const name of del ?? []) delete merged[name];
        validateStayDigestParameters(before.classname, merged);
        const scheduler = await jobSchedulerDb.updateJobScheduler(property, scheduler_id, {
          active,
          repeatTimeMinutes: repeat_time_minutes,
          repeatDailyAt: repeat_daily_at,
          set: resolvedSet,
          delete: del,
        });
        audit("update_job_scheduler", {
          property,
          scheduler_id,
          active: active ?? null,
          repeat_time_minutes: repeat_time_minutes ?? null,
          repeat_daily_at: repeat_daily_at ?? null,
          set: set ?? {},
          delete: del ?? [],
          before,
          after: scheduler,
          requested_by: requested_by ?? null,
        });
        return ok({ property, before, scheduler });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "delete_job_scheduler",
    "Delete a live job_scheduler row and its job_scheduler_param rows. Confirm property + scheduler id with staff first.",
    {
      property: propertySchema,
      scheduler_id: z.number().int().positive(),
      requested_by: z.string().optional(),
    },
    async ({ property, scheduler_id, requested_by }) => {
      try {
        assertProperty(property);
        const before = await jobSchedulerDb.getJobScheduler(property, scheduler_id);
        if (!before) throw new Error(`Scheduler ${scheduler_id} not found`);
        await jobSchedulerDb.deleteJobScheduler(property, scheduler_id);
        audit("delete_job_scheduler", {
          property,
          scheduler_id,
          before,
          requested_by: requested_by ?? null,
        });
        return ok({ property, deleted: true, scheduler_id, before });
      } catch (err) {
        return fail(err);
      }
    },
  );

  type BookingRoomLine = {
    id?: string;
    roomId?: string;
    roomIdentifier?: string;
    roomNumber?: string;
    roomTypeName?: string;
    isRoomLocked?: string | null;
  };

  function pickBookingRoom(
    rooms: BookingRoomLine[],
    opts: { room_id?: string; booking_rooms_id?: string },
  ): BookingRoomLine {
    if (!rooms.length) {
      throw new Error("Reservation has no booking rooms");
    }
    const bookingRoomsId = opts.booking_rooms_id?.trim() || "";
    const roomId = opts.room_id?.trim() || "";
    if (bookingRoomsId) {
      const match = rooms.find((r) => String(r.id ?? "") === bookingRoomsId);
      if (!match) {
        throw new Error(`No booking_rooms_id=${bookingRoomsId} on this reservation`);
      }
      return match;
    }
    if (roomId) {
      const matches = rooms.filter((r) => String(r.roomId ?? "") === roomId);
      if (!matches.length) {
        throw new Error(`No room_id=${roomId} on this reservation`);
      }
      if (matches.length > 1) {
        throw new Error(
          `Multiple booking rooms with room_id=${roomId}; pass booking_rooms_id instead`,
        );
      }
      return matches[0];
    }
    if (rooms.length === 1) {
      return rooms[0];
    }
    throw new Error(
      `Reservation has ${rooms.length} booking rooms; pass room_id or booking_rooms_id`,
    );
  }

  async function enqueueBedLockJob(opts: {
    property: PropertyId;
    reservation_id: string;
    room_id?: string;
    booking_rooms_id?: string;
    lock: boolean;
    requested_by?: string;
  }) {
    const { property, reservation_id, lock, requested_by } = opts;
    assertProperty(property);
    const allowlist = loadJobAllowlist();
    const jobType = "CloudbedsLockBedJob";
    const entry = allowlist[jobType];
    if (!entry) {
      throw new Error(`${jobType} is not allowlisted`);
    }

    const timelineRaw = await readApi.getBookingTimeline(property, reservation_id);
    const timeline = timelineRaw as {
      booking?: { reservationId?: string; rooms?: BookingRoomLine[] };
    };
    const rooms = Array.isArray(timeline.booking?.rooms) ? timeline.booking!.rooms! : [];
    const room = pickBookingRoom(rooms, {
      room_id: opts.room_id,
      booking_rooms_id: opts.booking_rooms_id,
    });
    if (!String(room.roomId ?? "").trim()) {
      throw new Error(
        `Booking room ${room.id ?? "(unknown)"} is unassigned (no roomId); assign a bed before locking`,
      );
    }
    if (!String(room.roomIdentifier ?? "").trim()) {
      throw new Error(
        `Booking room ${room.id ?? room.roomId} has no roomIdentifier — cannot lock/unlock`,
      );
    }
    const alreadyLocked = room.isRoomLocked === "1" || room.isRoomLocked === "true";
    if (lock && alreadyLocked) {
      throw new Error(
        `Bed ${room.roomId} is already locked (roomIdentifier=${room.roomIdentifier})`,
      );
    }
    if (!lock && room.isRoomLocked != null && room.isRoomLocked !== "" && !alreadyLocked) {
      throw new Error(
        `Bed ${room.roomId} is already unlocked (roomIdentifier=${room.roomIdentifier})`,
      );
    }

    const parameters: Record<string, string> = {
      reservation_id: String(timeline.booking?.reservationId ?? reservation_id),
      lock: lock ? "true" : "false",
      room_identifier: String(room.roomIdentifier),
    };
    if (room.roomId) parameters.room_id = String(room.roomId);
    if (room.id) parameters.booking_rooms_id = String(room.id);

    const jobId = await jobsDb.insertJob(property, entry.classname, parameters);
    const toolName = lock ? "lock_bed" : "unlock_bed";
    audit(toolName, {
      property,
      job_id: jobId,
      reservation_id: parameters.reservation_id,
      lock: parameters.lock,
      room_id: parameters.room_id ?? null,
      booking_rooms_id: parameters.booking_rooms_id ?? null,
      room_identifier: parameters.room_identifier,
      requested_by: requested_by ?? null,
    });
    return {
      jobId,
      property,
      jobType,
      classname: entry.classname,
      status: "submitted",
      parameters,
      room: {
        id: room.id ?? null,
        roomId: room.roomId ?? null,
        roomIdentifier: room.roomIdentifier ?? null,
        roomNumber: room.roomNumber ?? null,
        roomTypeName: room.roomTypeName ?? null,
        isRoomLocked: room.isRoomLocked ?? null,
      },
    };
  }

  server.tool(
    "lock_bed",
    "Enqueue CloudbedsLockBedJob (lock=true) to lock a Cloudbeds calendar assignment to its current bed (native Classic calendar Lock / Unlock assignments). Pass property + reservation_id; for multi-room bookings also pass room_id (e.g. 112210-6) or booking_rooms_id. Confirm with staff first. Requires the processor WebSocket monitor. After enqueue, confirm job id; re-check with get_booking_timeline (rooms[].isRoomLocked).",
    {
      property: propertySchema,
      reservation_id: z.string().min(1),
      room_id: z.string().min(1).optional(),
      booking_rooms_id: z.string().min(1).optional(),
      requested_by: z.string().optional(),
    },
    async ({ property, reservation_id, room_id, booking_rooms_id, requested_by }) => {
      try {
        return ok(
          await enqueueBedLockJob({
            property,
            reservation_id,
            room_id,
            booking_rooms_id,
            lock: true,
            requested_by,
          }),
        );
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "unlock_bed",
    "Enqueue CloudbedsLockBedJob (lock=false) to unlock a Cloudbeds calendar assignment (native Classic calendar Unlock). Pass property + reservation_id; for multi-room bookings also pass room_id or booking_rooms_id. Confirm with staff first. Requires the processor WebSocket monitor. After enqueue, confirm job id; re-check with get_booking_timeline (rooms[].isRoomLocked).",
    {
      property: propertySchema,
      reservation_id: z.string().min(1),
      room_id: z.string().min(1).optional(),
      booking_rooms_id: z.string().min(1).optional(),
      requested_by: z.string().optional(),
    },
    async ({ property, reservation_id, room_id, booking_rooms_id, requested_by }) => {
      try {
        return ok(
          await enqueueBedLockJob({
            property,
            reservation_id,
            room_id,
            booking_rooms_id,
            lock: false,
            requested_by,
          }),
        );
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "void_transaction",
    "Enqueue VoidFolioPaymentJob to void a Cloudbeds folio payment (MFD Void Payment). Prefer payment_id from get_booking_timeline / list_transactions; otherwise pass folio transaction_id. Only when staff explicitly ask to void a payment. Confirm property + which line first. Does not void gateway charges (those need refunds). After enqueue, confirm job id; re-check folio with get_booking_timeline.",
    {
      property: propertySchema,
      reservation_id: z.string().min(1),
      payment_id: z.string().min(1).optional(),
      transaction_id: z.string().min(1).optional(),
      requested_by: z.string().optional(),
    },
    async ({ property, reservation_id, payment_id, transaction_id, requested_by }) => {
      try {
        assertProperty(property);
        const paymentId = payment_id?.trim() || "";
        const transactionId = transaction_id?.trim() || "";
        if (!paymentId && !transactionId) {
          throw new Error("Provide payment_id (preferred) or transaction_id from the folio line");
        }
        if (paymentId && transactionId) {
          throw new Error("Pass only one of payment_id or transaction_id");
        }

        const allowlist = loadJobAllowlist();
        const entry = allowlist.VoidFolioPaymentJob;
        if (!entry) {
          throw new Error("VoidFolioPaymentJob is not allowlisted");
        }

        // Prefetch folio so we fail fast with a clear message when the line is missing / not voidable.
        const txnsRaw = await readApi.listTransactions(property, reservation_id);
        const txns = Array.isArray(txnsRaw) ? txnsRaw : [];
        type Txn = {
          id?: string;
          paymentId?: string;
          type?: string;
          voidFlag?: unknown;
          canBeVoided?: boolean;
          paid?: string;
          description?: string;
          notes?: string;
        };
        const match = (txns as Txn[]).find((t) => {
          if (paymentId) return String(t.paymentId ?? "") === paymentId;
          return String(t.id ?? "") === transactionId;
        });
        if (!match) {
          throw new Error(
            `No folio line matching ${paymentId ? `payment_id=${paymentId}` : `transaction_id=${transactionId}`} on reservation ${reservation_id}`,
          );
        }
        if (String(match.type ?? "").toLowerCase() !== "payment") {
          throw new Error(`Folio line ${match.id} is type=${match.type}, not a payment`);
        }
        const voided =
          match.voidFlag === true ||
          match.voidFlag === 1 ||
          match.voidFlag === "1" ||
          match.voidFlag === "true";
        if (voided) {
          throw new Error(`Folio payment ${match.paymentId ?? match.id} is already voided`);
        }
        if (match.canBeVoided === false) {
          throw new Error(
            `Folio payment ${match.paymentId ?? match.id} cannot be voided (canBeVoided=false)`,
          );
        }
        if (!match.paymentId) {
          throw new Error(`Folio line ${match.id} has no paymentId — cannot void`);
        }

        const parameters: Record<string, string> = {
          reservation_id,
          payment_id: String(match.paymentId),
        };
        const jobId = await jobsDb.insertJob(property, entry.classname, parameters);
        audit("void_transaction", {
          property,
          job_id: jobId,
          reservation_id,
          payment_id: parameters.payment_id,
          transaction_id: match.id ?? null,
          paid: match.paid ?? null,
          description: match.description ?? null,
          requested_by: requested_by ?? null,
        });
        return ok({
          jobId,
          property,
          jobType: "VoidFolioPaymentJob",
          classname: entry.classname,
          status: "submitted",
          parameters,
          folio: {
            transactionId: match.id ?? null,
            paymentId: parameters.payment_id,
            paid: match.paid ?? null,
            description: match.description ?? null,
            notes: match.notes ?? null,
          },
        });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "enqueue_quarterly_evl_6plus_report",
    "Enqueue RunQuarterlyEvl6PlusNightsReportJob: builds EVL nights-6+ / over-5-nights room revenue xlsx and emails it. Edinburgh hostels only (crh/hsh/rmb). Pass property (or properties), or property=all for all three. Ask the user if property is missing — do not assume. email may be an internal address (@macbackpackers.com or @macbackpackerstours.com) or shorthand accounts|hannah|jay|ron. Synonyms: quarterly EVL report, EVL over 5 nights, nights 6+ room revenue.",
    {
      email: z.string().min(1),
      property: z.union([edinburghPropertySchema, z.literal("all")]).optional(),
      properties: z.array(edinburghPropertySchema).min(1).max(3).optional(),
      requested_by: z.string().optional(),
    },
    async ({ email, property, properties, requested_by }) => {
      try {
        const resolvedEmail = resolveInternalRecipient(email);
        let targets: Array<"crh" | "hsh" | "rmb">;
        if (properties && properties.length > 0) {
          targets = [...new Set(properties)];
        } else if (property === "all") {
          targets = [...EDINBURGH_PROPERTIES];
        } else if (property) {
          targets = [property];
        } else {
          throw new Error(
            "Specify which Edinburgh hostel: crh, hsh, or rmb (or property=all / properties list). EVL does not apply to lsh.",
          );
        }

        const allowlist = loadJobAllowlist();
        const entry = allowlist.RunQuarterlyEvl6PlusNightsReportJob;
        if (!entry) {
          throw new Error("RunQuarterlyEvl6PlusNightsReportJob is not allowlisted");
        }

        const parameters = { email: resolvedEmail };
        const enqueued: Array<{ property: string; jobId: number }> = [];
        for (const target of targets) {
          const jobId = await jobsDb.insertJob(target, entry.classname, parameters);
          audit("enqueue_quarterly_evl_6plus_report", {
            property: target,
            job_type: "RunQuarterlyEvl6PlusNightsReportJob",
            classname: entry.classname,
            job_id: jobId,
            parameters,
            requested_by: requested_by ?? null,
          });
          enqueued.push({ property: target, jobId });
        }

        return ok({
          email: resolvedEmail,
          enqueued,
          status: "submitted",
        });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "enqueue_channel_production_report",
    "Enqueue RunChannelProductionReportJob: builds the Channel Production xlsx (revenue / room nights / ADR by source for year_month, compared with the same month in the previous 2 years, plus commission per the booking-source lookup (Booking.com, Agoda, Airbnb) and net revenue) and emails it. Pass property (or properties), or property=all for every hostel. Ask the user if property or month is missing — do not assume. to_emails entries may be internal addresses (@macbackpackers.com or @macbackpackerstours.com) or shorthand accounts|hannah|jay|ron. Synonyms: channel report, channel production report, revenue by source/channel, monthly channel report. For numbers in chat instead of an email, use get_channel_production.",
    {
      year_month: yearMonth,
      to_emails: z.array(z.string().min(1)).min(1),
      property: z.union([propertySchema, z.literal("all")]).optional(),
      properties: z.array(propertySchema).min(1).max(4).optional(),
      requested_by: z.string().optional(),
    },
    async ({ year_month, to_emails, property, properties, requested_by }) => {
      try {
        const resolvedEmails = resolveInternalRecipientList(to_emails);
        let targets: PropertyId[];
        if (properties && properties.length > 0) {
          targets = [...new Set(properties)];
        } else if (property === "all") {
          targets = [...ALL_PROPERTIES];
        } else if (property) {
          targets = [property];
        } else {
          throw new Error(
            "Specify which hostel: crh, hsh, rmb or lsh (or property=all / properties list).",
          );
        }

        const allowlist = loadJobAllowlist();
        const entry = allowlist.RunChannelProductionReportJob;
        if (!entry) {
          throw new Error("RunChannelProductionReportJob is not allowlisted");
        }

        const parameters = { year_month, to_emails: resolvedEmails.join(",") };
        const enqueued: Array<{ property: string; jobId: number }> = [];
        for (const target of targets) {
          const jobId = await jobsDb.insertJob(target, entry.classname, parameters);
          audit("enqueue_channel_production_report", {
            property: target,
            job_type: "RunChannelProductionReportJob",
            classname: entry.classname,
            job_id: jobId,
            parameters,
            requested_by: requested_by ?? null,
          });
          enqueued.push({ property: target, jobId });
        }

        return ok({
          yearMonth: year_month,
          toEmails: resolvedEmails,
          enqueued,
          status: "submitted",
        });
      } catch (err) {
        return fail(err);
      }
    },
  );

  server.tool(
    "email_spreadsheet",
    `Build a formatted .xlsx from table data and email it immediately from the ronbot Gmail account. Use when staff ask to email/send figures as a spreadsheet (e.g. "email this to me", "send that as a spreadsheet to X"). Fill rows from MCP tool results (re-fetch if needed), never from memory. Each sheet has typed columns: text, integer, number, currency (GBP), percent (pass 0-100, e.g. 85.2 for 85.2%), date (YYYY-MM-DD or YYYY-MM-DD HH:mm). Each row is an array of values in column order (null for blank). totals = zero-based indexes of numeric columns to sum in a bold totals row (don't total percent/ADR-style averages); a column may instead set total to sum|avg|min|max|count. Optional per-column width (8-60), wrap, negative_red. notes = footnotes under the table (caveats such as truncated results). to entries must be internal addresses (@macbackpackers.com or @macbackpackerstours.com) or shorthand accounts|hannah|jay|ron. For figures that come from the database (not Cloudbeds), prefer email_sql_report. Limits: ${MAX_SHEETS} sheets, ${MAX_ROWS_PER_SHEET} rows and ${MAX_COLUMNS} columns per sheet. For the standard channel production or quarterly EVL reports use the enqueue_* tools instead.`,
    {
      to: z.array(z.string().min(1)).min(1).max(20),
      subject: z.string().min(1).max(200),
      body: z.string().max(5000).optional(),
      filename: z.string().max(120).optional(),
      sheets: z
        .array(
          z.object({
            name: z.string().min(1).max(100),
            title: z.string().max(200).optional(),
            subtitle: z.string().max(300).optional(),
            columns: z
              .array(
                z.object({
                  header: z.string().min(1).max(100),
                  ...columnLayoutShape,
                }),
              )
              .min(1)
              .max(MAX_COLUMNS),
            rows: z
              .array(z.array(z.union([z.string(), z.number(), z.null()])))
              .max(MAX_ROWS_PER_SHEET),
            totals: z.array(z.number().int().min(0)).optional(),
            notes: z.array(z.string().max(500)).max(20).optional(),
          }),
        )
        .min(1)
        .max(MAX_SHEETS),
      requested_by: z.string().optional(),
    },
    async ({ to, subject, body, filename, sheets, requested_by }) => {
      try {
        const recipients = resolveInternalRecipientList(to);
        const attachmentName = spreadsheetFilename(filename || subject);
        const buffer = await buildWorkbook({
          sheets: sheets.map((s) => ({
            ...s,
            columns: s.columns.map((c) => toSheetColumn(c.header, c)),
          })),
        });
        const { messageId } = await sendReportEmail({
          to: recipients,
          subject,
          body: body?.trim() || `Please find attached: ${subject}.\n\nSent by Ronbot.`,
          filename: attachmentName,
          attachment: buffer,
        });
        const sheetSummary = sheets.map((s) => ({ name: s.name, rows: s.rows.length }));
        audit("email_spreadsheet", {
          to: recipients,
          subject,
          filename: attachmentName,
          bytes: buffer.length,
          sheets: sheetSummary,
          message_id: messageId,
          requested_by: requested_by ?? null,
        });
        return ok({ status: "sent", to: recipients, filename: attachmentName, sheets: sheetSummary });
      } catch (err) {
        audit("email_spreadsheet_failed", {
          to,
          subject,
          error: err instanceof Error ? err.message : String(err),
          requested_by: requested_by ?? null,
        });
        return fail(err);
      }
    },
  );

  if (isMetabaseConfigured()) {
    const displaySchema = z.enum(DISPLAY_TYPES);

    server.tool(
      "metabase_list_collections",
      "List Metabase collections (folders for questions/dashboards). Use before saving analytics charts.",
      {},
      async () => {
        try {
          return ok(await listCollections());
        } catch (err) {
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_list_databases",
      "List Metabase connected databases (use id/name when creating native questions). Warehouse: mac_analytics. Adhoc ops SQL: backoffice.",
      {},
      async () => {
        try {
          return ok(await listDatabases());
        } catch (err) {
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_ensure_collection",
      `Find or create a Metabase collection by name (default "${DEFAULT_COLLECTION}"). Prefer this before creating dashboards/questions for hostel analytics.`,
      {
        name: z.string().min(1).max(200).optional(),
      },
      async ({ name }) => {
        try {
          const result = await ensureCollection(name);
          audit("metabase_ensure_collection", {
            id: result.id,
            name: result.name,
            created: result.created,
          });
          return ok(result);
        } catch (err) {
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_run_sql",
      `Spot-check SQL via Metabase /api/dataset before creating charts (not the backoffice run_sql tool). Default database_name=mac_analytics (warehouse). For EVL / assignment-view / other ops-only metrics use database_name=backoffice (live wp_*_backoffice; fully-qualified table names OK). MariaDB 10.11; rows capped (default 50, max ${ANALYTICS_HARD_MAX_ROWS}). Do not mix booked-date vs stay-date facts.`,
      {
        sql: z.string().min(1).max(50000),
        database_id: z.number().int().positive().optional(),
        database_name: z.string().min(1).max(200).optional(),
        max_rows: z.number().int().positive().max(ANALYTICS_HARD_MAX_ROWS).optional(),
        requested_by: z.string().optional(),
      },
      async (args) => {
        try {
          const result = await runAnalyticsSql(args);
          audit("metabase_run_sql", {
            database_id: result.database_id,
            row_count: result.row_count,
            truncated: result.truncated,
            requested_by: args.requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          audit("metabase_run_sql_failed", {
            error: err instanceof Error ? err.message : String(err),
            requested_by: args.requested_by ?? null,
          });
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_create_native_question",
      "Create a Metabase native-SQL question (card) and enable a public (no-login) link. Default database_name=mac_analytics (docs/hostel-analytics-metabase.md, metabase/bootstrap-questions.sql). For adhoc ops metrics (EVL, booking views, etc.) pass database_name=backoffice with fully-qualified wp_*_backoffice SQL. Spot-check with metabase_run_sql first. Returns public_url for WhatsApp (prefer over url).",
      {
        name: z.string().min(1).max(200),
        sql: z.string().min(1).max(50000),
        display: displaySchema.optional(),
        description: z.string().max(2000).optional(),
        collection_id: z.number().int().positive().optional(),
        database_id: z.number().int().positive().optional(),
        database_name: z.string().min(1).max(200).optional(),
        visualization_settings: z.record(z.unknown()).optional(),
        requested_by: z.string().optional(),
      },
      async (args) => {
        try {
          const result = await createNativeQuestion(args);
          audit("metabase_create_native_question", {
            id: result.id,
            name: result.name,
            display: result.display,
            public_uuid: result.public_uuid,
            requested_by: args.requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          audit("metabase_create_native_question_failed", {
            name: args.name,
            error: err instanceof Error ? err.message : String(err),
            requested_by: args.requested_by ?? null,
          });
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_create_dashboard",
      "Create a Metabase dashboard with a public (no-login) link enabled. Then add cards with metabase_update_dashboard_cards. Returns public_url for WhatsApp (prefer over url).",
      {
        name: z.string().min(1).max(200),
        description: z.string().max(2000).optional(),
        collection_id: z.number().int().positive().optional(),
        requested_by: z.string().optional(),
      },
      async (args) => {
        try {
          const result = await createDashboard(args);
          audit("metabase_create_dashboard", {
            id: result.id,
            name: result.name,
            public_uuid: result.public_uuid,
            requested_by: args.requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          audit("metabase_create_dashboard_failed", {
            name: args.name,
            error: err instanceof Error ? err.message : String(err),
            requested_by: args.requested_by ?? null,
          });
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_get_dashboard",
      "Fetch a Metabase dashboard (name, collection, dashcard layout, public_url). Ensures a public link exists when possible.",
      {
        dashboard_id: z.number().int().positive(),
      },
      async ({ dashboard_id }) => {
        try {
          return ok(await getDashboard(dashboard_id));
        } catch (err) {
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_update_dashboard_cards",
      "Append saved questions onto a Metabase dashboard (preserves existing cards). Pass card_id from metabase_create_native_question. Optional row/col/size_x/size_y (defaults: full-width 12×6 stacked below existing). Ensures public link; returns public_url for WhatsApp.",
      {
        dashboard_id: z.number().int().positive(),
        add: z
          .array(
            z.object({
              card_id: z.number().int().positive(),
              row: z.number().int().nonnegative().optional(),
              col: z.number().int().nonnegative().optional(),
              size_x: z.number().int().positive().max(24).optional(),
              size_y: z.number().int().positive().max(24).optional(),
            }),
          )
          .min(1)
          .max(20),
        requested_by: z.string().optional(),
      },
      async (args) => {
        try {
          const result = await updateDashboardCards({
            dashboard_id: args.dashboard_id,
            add: args.add,
          });
          audit("metabase_update_dashboard_cards", {
            dashboard_id: result.id,
            added: args.add.length,
            public_uuid: result.public_uuid,
            requested_by: args.requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          audit("metabase_update_dashboard_cards_failed", {
            dashboard_id: args.dashboard_id,
            error: err instanceof Error ? err.message : String(err),
            requested_by: args.requested_by ?? null,
          });
          return fail(err);
        }
      },
    );
  }

  if (isScratchMaterializeConfigured()) {
    server.tool(
      "metabase_materialize_sql",
      "Tier 2: run a validated SELECT (cross-DB wp_* OK) as CREATE TABLE AS into mac_analytics_scratch.adhoc_<slug>_<yyyyMMdd>_<HHmm> (Europe/London). Use when live backoffice SQL is too heavy for a public Metabase card. Then chart with metabase_create_native_question on database_name=mac_analytics querying mac_analytics_scratch.<table>. Fails if table exists or row count would exceed 100000. Prefer live database_name=backoffice when cheap.",
      {
        sql: z.string().min(1).max(50000),
        slug: z.string().min(1).max(41).optional(),
        table_name: z.string().min(1).max(80).optional(),
        requested_by: z.string().optional(),
      },
      async (args) => {
        try {
          const result = await materializeSql({
            sql: args.sql,
            slug: args.slug,
            table_name: args.table_name,
          });
          audit("metabase_materialize_sql", {
            table: result.table,
            row_count: result.row_count,
            create_ms: result.create_ms,
            requested_by: args.requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          audit("metabase_materialize_sql_failed", {
            error: err instanceof Error ? err.message : String(err),
            requested_by: args.requested_by ?? null,
          });
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_list_adhoc_tables",
      "List mac_analytics_scratch.adhoc_* tables (Tier 2 scratch materializations).",
      {
        requested_by: z.string().optional(),
      },
      async (args) => {
        try {
          const result = await listAdhocTables();
          audit("metabase_list_adhoc_tables", {
            count: result.tables.length,
            requested_by: args.requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          return fail(err);
        }
      },
    );

    server.tool(
      "metabase_drop_adhoc_table",
      "Manually DROP one mac_analytics_scratch.adhoc_* table (name must match adhoc_<slug>_<yyyyMMdd>_<HHmm>). No automated purge.",
      {
        table: z.string().min(1).max(80),
        requested_by: z.string().optional(),
      },
      async (args) => {
        try {
          const result = await dropAdhocTable(args.table);
          audit("metabase_drop_adhoc_table", {
            table: result.dropped,
            requested_by: args.requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          audit("metabase_drop_adhoc_table_failed", {
            table: args.table,
            error: err instanceof Error ? err.message : String(err),
            requested_by: args.requested_by ?? null,
          });
          return fail(err);
        }
      },
    );
  }

  if (isReadOnlySqlConfigured()) {
    server.tool(
      "describe_sql_tables",
      "List tables and views in a property's backoffice DB (each tagged key / legacy / other / defunct, with usage notes on key tables), or pass table to get its columns (name, type, nullable, key, default) plus notes. Use before run_sql when unsure of table or column names; always read the notes for wp_lh_booking_assignment before querying bookings.",
      {
        property: propertySchema,
        table: z.string().min(1).max(64).optional(),
      },
      async ({ property, table }) => {
        try {
          return ok(await describeTables(property, table));
        } catch (err) {
          return fail(err);
        }
      },
    );

    server.tool(
      "run_sql",
      `Run one read-only ad-hoc SELECT against a property's backoffice DB (dedicated read-only user). MariaDB 10.11 syntax: CTEs/WITH, window functions and JSON_* functions work; MySQL 8-only syntax (JSON_TABLE, ->/->>, LATERAL) does not. Any table may be queried (UNIONs, subqueries and cross-database joins like wp_hsh_backoffice.wp_lh_booking_assignment are fine). ${BOOKING_SQL_HINT} Key tables: ${KEY_TABLES.join(", ")}. Legacy tables (superseded): ${LEGACY_TABLES.join(", ")}. Defunct tables, not for current data: ${DEFUNCT_TABLES.join(", ")}. Rows are capped by max_rows (default 200, max ${HARD_MAX_ROWS}); truncated=true means more rows exist. Queries are cancelled after 15s. SLEEP/BENCHMARK/GET_LOCK/LOAD_FILE, FOR UPDATE, LOCK IN SHARE MODE and SELECT ... INTO are rejected. Call describe_sql_tables first if unsure of tables or columns. Prefer the specific tools (get_job, list_jobs, get_booking, get_occupancy, ...) when they answer the question.`,
      {
        property: propertySchema,
        sql: z.string().min(1).max(10000),
        max_rows: z.number().int().positive().max(HARD_MAX_ROWS).optional(),
        requested_by: z.string().optional(),
      },
      async ({ property, sql, max_rows, requested_by }) => {
        try {
          const result = await runAdhocSelect(property, sql, { maxRows: max_rows });
          audit("run_sql", {
            property,
            sql: result.sql,
            row_count: result.rowCount,
            truncated: result.truncated,
            requested_by: requested_by ?? null,
          });
          return ok(result);
        } catch (err) {
          audit("run_sql_failed", {
            property,
            sql,
            error: err instanceof Error ? err.message : String(err),
            requested_by: requested_by ?? null,
          });
          return fail(err);
        }
      },
    );

    server.tool(
      "email_sql_report",
      `Run one or more read-only SQL queries server-side and email the results as a formatted .xlsx from the ronbot Gmail account — one sheet per query. Use for ad-hoc database reports staff ask to be emailed (e.g. "email me paid accommodation ex VAT for CRH checkouts in August", "send a spreadsheet of all HSH bookings with X"). The rows never pass through you, so there is no retyping: write the SQL to produce exactly the final columns and do ALL calculations in SQL (ROUND, / 1.2 for VAT, prorating by nights, YEARWEEK/DATE_FORMAT bucketing, CASE, SUM ... GROUP BY). Same MariaDB 10.11 read-only rules as run_sql (call describe_sql_tables first if unsure; read the booking-table hint on run_sql). Each sheet: property (crh|hsh|rmb|lsh; cross-database joins in SQL still work), sql, optional title/subtitle/notes, optional columns[] by position (header overrides the SQL column alias; type text|integer|number|currency|percent|date with decimals — types default from the SQL column type, so set currency/percent explicitly; width 8-60, wrap, negative_red, total sum|avg|min|max|count for a bold totals row), optional totals = zero-based numeric column indexes to sum. Up to ${REPORT_MAX_ROWS} rows per sheet, 30s per query; a sheet over the row limit fails the whole call (nothing is sent) so narrow or split the query. Percent columns must be 0-100. Dates: select DATE/DATETIME columns or YYYY-MM-DD strings. Returns row counts, column types and a 3-row preview per sheet. to entries must be internal addresses (@macbackpackers.com or @macbackpackerstours.com) or shorthand accounts|hannah|jay|ron. Limits: ${MAX_SHEETS} sheets, ${MAX_COLUMNS} columns per sheet. For Cloudbeds-live data (list_transactions, get_booking_timeline) use email_spreadsheet instead; for the standard channel production or quarterly EVL reports use the enqueue_* tools.`,
      {
        to: z.array(z.string().min(1)).min(1).max(20),
        subject: z.string().min(1).max(200),
        body: z.string().max(5000).optional(),
        filename: z.string().max(120).optional(),
        sheets: z
          .array(
            z.object({
              name: z.string().min(1).max(100),
              title: z.string().max(200).optional(),
              subtitle: z.string().max(300).optional(),
              property: propertySchema,
              sql: z.string().min(1).max(10000),
              columns: z
                .array(
                  z.object({
                    header: z.string().min(1).max(100).optional(),
                    ...columnLayoutShape,
                  }),
                )
                .max(MAX_COLUMNS)
                .optional(),
              totals: z.array(z.number().int().min(0)).optional(),
              notes: z.array(z.string().max(500)).max(20).optional(),
            }),
          )
          .min(1)
          .max(MAX_SHEETS),
        requested_by: z.string().optional(),
      },
      async ({ to, subject, body, filename, sheets, requested_by }) => {
        const sqlAudit = sheets.map((s) => ({ name: s.name, property: s.property, sql: s.sql }));
        try {
          const recipients = resolveInternalRecipientList(to);
          const attachmentName = spreadsheetFilename(filename || subject);

          const results: ReportResult[] = [];
          for (const sheet of sheets) {
            const result = await runReportSelect(sheet.property, sheet.sql);
            if (result.truncated) {
              throw new Error(
                `Sheet '${sheet.name}' returned more than ${REPORT_MAX_ROWS} rows; nothing was sent. Narrow the WHERE clause or split into several sheets/queries.`,
              );
            }
            if ((sheet.columns?.length ?? 0) > result.columns.length) {
              throw new Error(
                `Sheet '${sheet.name}' gives ${sheet.columns?.length} column settings but the query returns ${result.columns.length} columns`,
              );
            }
            results.push(result);
          }

          const sheetSpecs = sheets.map((sheet, s) => reportSheetSpec(sheet, results[s]));
          const buffer = await buildWorkbook({ sheets: sheetSpecs });
          const { messageId } = await sendReportEmail({
            to: recipients,
            subject,
            body: body?.trim() || `Please find attached: ${subject}.\n\nSent by Ronbot.`,
            filename: attachmentName,
            attachment: buffer,
          });

          const sheetSummary = sheetSpecs.map((spec, s) => ({
            name: spec.name,
            property: sheets[s].property,
            rows: spec.rows.length,
            columns: spec.columns.map((c) => ({ header: c.header, type: c.type ?? "text" })),
            preview: results[s].rows.slice(0, 3),
          }));
          audit("email_sql_report", {
            to: recipients,
            subject,
            filename: attachmentName,
            bytes: buffer.length,
            sheets: sheetSummary.map(({ name, property, rows }) => ({ name, property, rows })),
            queries: sqlAudit,
            message_id: messageId,
            requested_by: requested_by ?? null,
          });
          return ok({ status: "sent", to: recipients, filename: attachmentName, sheets: sheetSummary });
        } catch (err) {
          audit("email_sql_report_failed", {
            to,
            subject,
            queries: sqlAudit,
            error: err instanceof Error ? err.message : String(err),
            requested_by: requested_by ?? null,
          });
          return fail(err);
        }
      },
    );
  }

  return server;
}

/** Builds a workbook sheet from a query result plus the model's optional per-column layout. */
function reportSheetSpec(
  sheet: {
    name: string;
    title?: string;
    subtitle?: string;
    columns?: Array<{ header?: string } & ColumnLayoutInput>;
    totals?: number[];
    notes?: string[];
  },
  result: ReportResult,
): SheetSpec {
  const columns = result.columns.map((name, i) => {
    const layout = sheet.columns?.[i] ?? {};
    const kind = result.columnKinds[i];
    return toSheetColumn(layout.header ?? name, {
      ...layout,
      type: layout.type ?? (kind === "text" ? undefined : kind),
    });
  });
  const rows = result.rows.map((row) =>
    result.columns.map((name, i) => reportCellValue(row[name], result.columnKinds[i])),
  );
  return {
    name: sheet.name,
    title: sheet.title,
    subtitle: sheet.subtitle,
    columns,
    rows,
    totals: sheet.totals,
    notes: sheet.notes,
  };
}

function reportCellValue(value: unknown, kind: ReportColumnKind): CellValue {
  if (value === null || value === undefined) return null;
  if (typeof value === "number") return Number.isFinite(value) ? value : null;
  if (typeof value === "boolean") return value ? 1 : 0;
  const text = String(value);
  // DATE columns arrive as midnight ISO timestamps; keep just the date.
  if (kind === "date") return text.replace(/T00:00:00(?:\.000)?Z$/, "");
  return text;
}

export async function startStdio(): Promise<void> {
  const server = createServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
}
