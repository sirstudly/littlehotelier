import { assertProperty, type PropertyId } from "./properties.js";

const ALL_PROPERTIES: PropertyId[] = ["crh", "hsh", "rmb", "lsh"];
const EDINBURGH_PROPERTIES: Array<"crh" | "hsh" | "rmb"> = ["crh", "hsh", "rmb"];

export type McpPersona = "ops" | "reception";

function rawAllowed(): string {
  return process.env.RONBOT_MCP_ALLOWED_PROPERTIES?.trim() ?? "";
}

/** `ops` or `reception` when the WhatsApp bridge scoped this MCP child; unset for Cursor IDE. */
export function mcpPersona(): McpPersona | undefined {
  const raw = process.env.RONBOT_MCP_PERSONA?.trim().toLowerCase();
  if (raw === "ops" || raw === "reception") return raw;
  return undefined;
}

export function isReceptionScope(): boolean {
  return mcpPersona() === "reception" || rawAllowed() !== "";
}

/**
 * Allowed hostel codes for this MCP process.
 * `null` means unrestricted (Cursor IDE / ops WhatsApp).
 */
export function allowedProperties(): PropertyId[] | null {
  const raw = rawAllowed();
  if (!raw) {
    if (mcpPersona() === "reception") {
      throw new Error("Reception MCP scope requires RONBOT_MCP_ALLOWED_PROPERTIES");
    }
    return null;
  }
  const ids: PropertyId[] = [];
  for (const part of raw.split(",")) {
    const code = part.trim().toLowerCase();
    if (!code) continue;
    const id = assertProperty(code);
    if (!ids.includes(id)) ids.push(id);
  }
  if (ids.length === 0) {
    throw new Error("RONBOT_MCP_ALLOWED_PROPERTIES is empty");
  }
  return ids;
}

/** Format-check plus reception allowlist. Unrestricted processes accept any hostel. */
export function assertAllowedProperty(property: string): PropertyId {
  const id = assertProperty(property);
  const allowed = allowedProperties();
  if (allowed && !allowed.includes(id)) {
    throw new Error(
      `Property '${id}' is not allowed for this reception scope (allowed: ${allowed.join(",")})`,
    );
  }
  return id;
}

export function scopedDefaultProperties(): PropertyId[] {
  return allowedProperties() ?? [...ALL_PROPERTIES];
}

/**
 * Resolve occupancy / channel-production targets.
 * Reception: omitted property defaults to the allowed set, never all hostels.
 * Unrestricted: omitted property still fans out to all four.
 */
export function resolveScopedFanout(opts: {
  properties?: PropertyId[];
  property?: PropertyId;
}): PropertyId[] {
  let targets: PropertyId[];
  if (opts.properties && opts.properties.length > 0) {
    targets = [...new Set(opts.properties)];
  } else if (opts.property) {
    targets = [opts.property];
  } else {
    targets = scopedDefaultProperties();
  }
  for (const id of targets) assertAllowedProperty(id);
  return targets;
}

/** Availability is all-hostel even for reception (walk-in stock checks). */
export function resolveAvailabilityFanout(opts: {
  properties?: PropertyId[];
  property?: PropertyId;
}): PropertyId[] {
  if (opts.properties && opts.properties.length > 0) {
    return [...new Set(opts.properties)];
  }
  if (opts.property) return [opts.property];
  return [...ALL_PROPERTIES];
}

export function resolveChannelReportTargets(opts: {
  properties?: PropertyId[];
  property?: PropertyId | "all";
}): PropertyId[] {
  const allowed = allowedProperties();
  let targets: PropertyId[];
  if (opts.properties && opts.properties.length > 0) {
    targets = [...new Set(opts.properties)];
  } else if (opts.property === "all") {
    if (allowed) {
      throw new Error(
        `property=all is not allowed for this reception scope (allowed: ${allowed.join(",")})`,
      );
    }
    targets = [...ALL_PROPERTIES];
  } else if (opts.property) {
    targets = [opts.property];
  } else {
    throw new Error("Specify which hostel: crh, hsh, rmb or lsh (or property=all / properties list).");
  }
  for (const id of targets) assertAllowedProperty(id);
  return targets;
}

export function resolveEvlReportTargets(opts: {
  properties?: Array<"crh" | "hsh" | "rmb">;
  property?: "crh" | "hsh" | "rmb" | "all";
}): Array<"crh" | "hsh" | "rmb"> {
  const allowed = allowedProperties();
  let targets: Array<"crh" | "hsh" | "rmb">;
  if (opts.properties && opts.properties.length > 0) {
    targets = [...new Set(opts.properties)];
  } else if (opts.property === "all") {
    if (allowed) {
      throw new Error(
        `property=all is not allowed for this reception scope (allowed: ${allowed.join(",")})`,
      );
    }
    targets = [...EDINBURGH_PROPERTIES];
  } else if (opts.property) {
    targets = [opts.property];
  } else {
    throw new Error(
      "Specify which Edinburgh hostel: crh, hsh, or rmb (or property=all / properties list). EVL does not apply to lsh.",
    );
  }
  for (const id of targets) assertAllowedProperty(id);
  return targets;
}

export function metabaseToolsEnabled(configured: boolean): boolean {
  return configured && !isReceptionScope();
}

export function scratchToolsEnabled(configured: boolean): boolean {
  return configured && !isReceptionScope();
}
