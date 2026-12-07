import { loadEmailAliases, resolveEmailRecipient } from "../config/emailAliases.js";

/** Exact (non-subdomain) domains whose addresses ronbot may email. */
const DEFAULT_ALLOWED_DOMAINS = ["macbackpackers.com", "macbackpackerstours.com"];

export function allowedRecipientDomains(): string[] {
  const raw = process.env.RONBOT_EMAIL_ALLOWED_DOMAINS?.trim();
  const list = raw
    ? raw
        .split(",")
        .map((d) => d.trim().toLowerCase().replace(/^@/, ""))
        .filter((d) => d !== "")
    : DEFAULT_ALLOWED_DOMAINS;
  return list.length > 0 ? list : DEFAULT_ALLOWED_DOMAINS;
}

function isAllowedAddress(address: string, domains: string[], aliasEmails: Set<string>): boolean {
  const lower = address.trim().toLowerCase();
  if (aliasEmails.has(lower)) return true;
  const at = lower.lastIndexOf("@");
  if (at < 1) return false;
  return domains.includes(lower.slice(at + 1));
}

/**
 * Resolves an alias or literal address, then requires it to be internal: an address at one of the
 * allowed domains (exact match, no subdomains) or the email of a known alias in email-aliases.json.
 */
export function resolveInternalRecipient(input: string): string {
  const resolved = resolveEmailRecipient(input);
  const aliases = loadEmailAliases();
  const aliasEmails = new Set(Object.values(aliases).map((e) => e.trim().toLowerCase()));
  const domains = allowedRecipientDomains();
  if (!isAllowedAddress(resolved, domains, aliasEmails)) {
    throw new Error(
      `'${resolved}' is not an allowed recipient. Use an address at ${domains
        .map((d) => `@${d}`)
        .join(" or ")}, or one of the aliases: ${Object.keys(aliases).sort().join(", ")}`,
    );
  }
  return resolved;
}

/** Comma-delimited string or array; blanks dropped, duplicates removed. */
export function resolveInternalRecipientList(input: string | string[]): string[] {
  const entries = (Array.isArray(input) ? input : input.split(","))
    .map((e) => e.trim())
    .filter((e) => e !== "");
  if (entries.length === 0) {
    throw new Error("No email recipients given");
  }
  return [...new Set(entries.map(resolveInternalRecipient))];
}

/** Like resolveEmailParamInParameters, but enforces the internal-recipient policy. */
export function resolveInternalEmailParamInParameters(
  parameters: Record<string, string>,
): Record<string, string> {
  const resolved = { ...parameters };
  if (parameters.email != null) {
    resolved.email = resolveInternalRecipient(parameters.email);
  }
  if (parameters.to_emails != null) {
    resolved.to_emails = resolveInternalRecipientList(parameters.to_emails).join(",");
  }
  // Blank cc_emails clears the CC (used by update_job_scheduler / update_job_params).
  if (parameters.cc_emails != null) {
    resolved.cc_emails = parameters.cc_emails.trim() === ""
      ? ""
      : resolveInternalRecipientList(parameters.cc_emails).join(",");
  }
  return resolved;
}
