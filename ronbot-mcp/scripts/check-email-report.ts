/**
 * Offline checks (no DB, no SMTP) for the recipient policy, workbook layout options and
 * report column-type inference: npx tsx scripts/check-email-report.ts
 */
import ExcelJS from "exceljs";
import { loadEmailAliases } from "../src/config/emailAliases.js";
import { columnKind, validateSql, REPORT_MAX_ROWS } from "../src/db/adhocSql.js";
import {
  allowedRecipientDomains,
  resolveInternalEmailParamInParameters,
  resolveInternalRecipient,
  resolveInternalRecipientList,
} from "../src/email/recipientPolicy.js";
import { buildWorkbook } from "../src/reports/xlsx.js";

let failures = 0;

function check(label: string, cond: boolean, detail = ""): void {
  if (cond) {
    console.log(`ok   ${label}`);
  } else {
    failures++;
    console.error(`FAIL ${label}${detail ? `\n  ${detail}` : ""}`);
  }
}

function accepts(input: string): void {
  try {
    resolveInternalRecipient(input);
    check(`recipient accepted: ${input}`, true);
  } catch (err) {
    check(`recipient accepted: ${input}`, false, (err as Error).message);
  }
}

function rejects(input: string): void {
  try {
    const out = resolveInternalRecipient(input);
    check(`recipient rejected: ${input}`, false, `accepted as ${out}`);
  } catch (err) {
    check(`recipient rejected: ${input}`, true, (err as Error).message);
  }
}

// --- Recipient policy -------------------------------------------------------------------
delete process.env.RONBOT_EMAIL_ALLOWED_DOMAINS;
check(
  "default domains",
  allowedRecipientDomains().join(",") === "macbackpackers.com,macbackpackerstours.com",
);
accepts("someone@macbackpackers.com");
accepts("Someone@MacBackpackers.COM");
accepts("tours@macbackpackerstours.com");
rejects("someone@gmail.com");
rejects("someone@sub.macbackpackers.com");
rejects("someone@macbackpackers.com.evil.io");
rejects("someone@evilmacbackpackers.com");
rejects("macbackpackers.com@evil.io");
rejects("not-an-email");
rejects("not-an-alias-xyz");
for (const [alias, email] of Object.entries(loadEmailAliases())) {
  try {
    check(`alias ${alias} resolves and is allowed`, resolveInternalRecipient(alias) === email);
  } catch (err) {
    check(`alias ${alias} resolves and is allowed`, false, (err as Error).message);
  }
}
check(
  "list dedupes",
  resolveInternalRecipientList(["a@macbackpackers.com", "a@macbackpackers.com"]).length === 1,
);
try {
  resolveInternalRecipientList(["a@macbackpackers.com", "x@gmail.com"]);
  check("list rejects if any recipient is external", false);
} catch {
  check("list rejects if any recipient is external", true);
}
try {
  resolveInternalEmailParamInParameters({ to_emails: "a@macbackpackers.com,x@gmail.com" });
  check("job params reject external to_emails", false);
} catch {
  check("job params reject external to_emails", true);
}
check(
  "job params keep internal to_emails",
  resolveInternalEmailParamInParameters({ to_emails: "a@macbackpackers.com", other: "x" }).to_emails ===
    "a@macbackpackers.com",
);
process.env.RONBOT_EMAIL_ALLOWED_DOMAINS = "@example.org, extra.example.net";
check(
  "domain override",
  allowedRecipientDomains().join(",") === "example.org,extra.example.net",
);
accepts("a@example.org");
rejects("a@macbackpackers.com");
delete process.env.RONBOT_EMAIL_ALLOWED_DOMAINS;

// --- Column type inference ----------------------------------------------------------------
check("DECIMAL -> number", columnKind({ type: 246 }) === "number");
check("DOUBLE -> number", columnKind({ columnType: 5 }) === "number");
check("INT -> integer", columnKind({ type: 3 }) === "integer");
check("BIGINT -> integer", columnKind({ type: 8 }) === "integer");
check("DATE -> date", columnKind({ type: 10 }) === "date");
check("DATETIME -> date", columnKind({ type: 12 }) === "date");
check("VARCHAR -> text", columnKind({ type: 253 }) === "text");
check("unknown -> text", columnKind({}) === "text");
check("report row cap is 5000", REPORT_MAX_ROWS === 5000);
try {
  validateSql("DELETE FROM wp_lh_jobs", 10);
  check("report SQL still validated", false);
} catch {
  check("report SQL still validated", true);
}

// --- Workbook layout options ----------------------------------------------------------------
const buffer = await buildWorkbook({
  sheets: [
    {
      name: "Layout",
      columns: [
        { header: "Notes", wrap: true, width: 40 },
        { header: "Net", type: "currency", negativeRed: true, total: "sum" },
        { header: "Rate", type: "percent", total: "avg" },
        { header: "Nights", type: "integer", total: "max" },
        { header: "Min", type: "number", decimals: 1, total: "min" },
        { header: "Ref", total: "count" },
        { header: "Gross", type: "currency" },
      ],
      rows: [
        ["a long note", -12.5, 10, 3, 2.5, "R1", 5],
        ["b", 40, 20, 7, 1.5, "R2", 6],
        ["c", "£10.00", 30, 1, null, null, 7],
      ],
      totals: [6],
    },
    {
      name: "Legacy",
      columns: [
        { header: "A", type: "currency" },
        { header: "B", type: "percent" },
      ],
      rows: [
        [1, 50],
        [2, 25],
      ],
      totals: [0, 1],
    },
  ],
});

const wb = new ExcelJS.Workbook();
await wb.xlsx.load(buffer as unknown as ArrayBuffer);
const layout = wb.getWorksheet("Layout");
check("layout sheet exists", !!layout);
if (layout) {
  check("explicit width applied", layout.getColumn(1).width === 40, String(layout.getColumn(1).width));
  check(
    "wrap alignment applied",
    layout.getCell("A2").alignment?.wrapText === true,
    JSON.stringify(layout.getCell("A2").alignment),
  );
  const fmt = String(layout.getCell("B2").numFmt);
  check("negative red format", fmt.includes("[Red]-"), fmt);
  const total = layout.getRow(5);
  const formula = (col: number) =>
    (total.getCell(col).value as { formula?: string; result?: number } | null) ?? {};
  check("SUM total on Net", formula(2).formula === "SUM(B2:B4)" && formula(2).result === 37.5, JSON.stringify(formula(2)));
  check("AVERAGE total on percent", formula(3).formula === "AVERAGE(C2:C4)" && formula(3).result === 0.2, JSON.stringify(formula(3)));
  check("MAX total", formula(4).formula === "MAX(D2:D4)" && formula(4).result === 7, JSON.stringify(formula(4)));
  check("MIN total", formula(5).formula === "MIN(E2:E4)" && formula(5).result === 1.5, JSON.stringify(formula(5)));
  check("COUNTA total counts non-empty", formula(6).formula === "COUNTA(F2:F4)" && formula(6).result === 2, JSON.stringify(formula(6)));
  check("legacy totals[] still sums", formula(7).formula === "SUM(G2:G4)" && formula(7).result === 18, JSON.stringify(formula(7)));
  check("Total label in first cell", total.getCell(1).value === "Total");
}
const legacy = wb.getWorksheet("Legacy");
if (legacy) {
  const row = legacy.getRow(4);
  const a = row.getCell(1).value as { formula?: string; result?: number };
  const b = row.getCell(2).value as { formula?: string; result?: number };
  check("legacy currency SUM", a.formula === "SUM(A2:A3)" && a.result === 3, JSON.stringify(a));
  check("legacy percent SUM (fraction)", b.formula === "SUM(B2:B3)" && b.result === 0.75, JSON.stringify(b));
}

try {
  await buildWorkbook({
    sheets: [{ name: "Bad", columns: [{ header: "T", type: "text", total: "sum" }], rows: [["x"]] }],
  });
  check("non-numeric sum total rejected", false);
} catch {
  check("non-numeric sum total rejected", true);
}

if (failures > 0) {
  console.error(`\n${failures} check(s) failed`);
  process.exit(1);
}
console.log("\nall checks passed");
