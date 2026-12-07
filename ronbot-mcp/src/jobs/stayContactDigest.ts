/**
 * Parameter checks for SendStayContactDigestEmailJob (HSH Christmas digest and similar).
 * Column names must match StayContactDigestService.VALID_COLUMNS in the Java processor.
 */

export const STAY_DIGEST_CLASSNAME = "com.macbackpackers.jobs.SendStayContactDigestEmailJob";

export const STAY_DIGEST_VALID_COLUMNS = [
  "reservation_id",
  "guest_name",
  "email",
  "checkin_date",
  "checkout_date",
  "nights",
  "num_guests",
  "booking_source",
  "booking_reference",
  "booked_date",
  "rate_plan_name",
  "rooms",
  "payment_total",
  "payment_outstanding",
  "visitor_levy_total",
] as const;

const DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

function nonBlank(value: string | undefined): value is string {
  return value !== undefined && value.trim() !== "";
}

/**
 * Throws if a digest job's parameters are invalid. A no-op for other classnames.
 * Pass the full resulting parameter map (existing params merged with the change).
 */
export function validateStayDigestParameters(classname: string, parameters: Record<string, string>): void {
  if (classname !== STAY_DIGEST_CLASSNAME) return;

  if (nonBlank(parameters.columns)) {
    const names = parameters.columns.split(",").map((c) => c.trim().toLowerCase()).filter((c) => c !== "");
    const unknown = names.filter((c) => !(STAY_DIGEST_VALID_COLUMNS as readonly string[]).includes(c));
    if (unknown.length > 0) {
      throw new Error(
        `Unknown digest column(s): ${unknown.join(", ")}. Valid: ${STAY_DIGEST_VALID_COLUMNS.join(", ")}`,
      );
    }
    if (names.length === 0) {
      throw new Error("columns must list at least one column");
    }
  }

  if (nonBlank(parameters.stay_date) && !DATE_RE.test(parameters.stay_date.trim())) {
    throw new Error(`stay_date must be YYYY-MM-DD, got '${parameters.stay_date}'`);
  }
  if (nonBlank(parameters.stop_after_date) && !DATE_RE.test(parameters.stop_after_date.trim())) {
    throw new Error(`stop_after_date must be YYYY-MM-DD, got '${parameters.stop_after_date}'`);
  }
  if (nonBlank(parameters.booked_within_hours) && !/^[1-9]\d*$/.test(parameters.booked_within_hours.trim())) {
    throw new Error(`booked_within_hours must be a positive whole number, got '${parameters.booked_within_hours}'`);
  }
  if (
    nonBlank(parameters.include_cancellations) &&
    !["true", "false"].includes(parameters.include_cancellations.trim().toLowerCase())
  ) {
    throw new Error(`include_cancellations must be true or false, got '${parameters.include_cancellations}'`);
  }
}
