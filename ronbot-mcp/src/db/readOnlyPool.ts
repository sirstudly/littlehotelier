import mysql, { type Pool } from "mysql2/promise";
import { assertProperty, type PropertyId } from "../config/properties.js";
import { allowedProperties } from "../config/scope.js";
import { dbTarget, type DbTarget } from "./target.js";

const pools = new Map<PropertyId, Pool>();

function globalRoUser(): string {
  return process.env.RONBOT_SQL_RO_USER?.trim() ?? "";
}

function globalRoPassword(): string {
  return process.env.RONBOT_SQL_RO_PASSWORD ?? "";
}

function propertyRoUser(id: PropertyId): string {
  return process.env[`RONBOT_SQL_RO_${id.toUpperCase()}_USER`]?.trim() ?? "";
}

function propertyRoPassword(id: PropertyId): string {
  return process.env[`RONBOT_SQL_RO_${id.toUpperCase()}_PASSWORD`] ?? "";
}

function propertyRoConfigured(id: PropertyId): boolean {
  return propertyRoUser(id) !== "" && propertyRoPassword(id) !== "";
}

function scopedSql(): boolean {
  return allowedProperties() !== null;
}

/** Credentials for one hostel. Reception scope never falls back to the all-hostel ops user. */
export function readOnlyCredentials(property: string): { user: string; password: string } {
  const id = assertProperty(property);
  if (propertyRoConfigured(id)) {
    return { user: propertyRoUser(id), password: propertyRoPassword(id) };
  }
  if (scopedSql()) {
    throw new Error(
      `Read-only SQL is not configured for ${id} (RONBOT_SQL_RO_${id.toUpperCase()}_USER / _PASSWORD)`,
    );
  }
  const user = globalRoUser();
  const password = globalRoPassword();
  if (!user || !password) {
    throw new Error("Read-only SQL is not configured (RONBOT_SQL_RO_USER / RONBOT_SQL_RO_PASSWORD)");
  }
  return { user, password };
}

/** Ad-hoc SQL tools are only exposed when a dedicated read-only DB user is configured. */
export function isReadOnlySqlConfigured(): boolean {
  const allowed = allowedProperties();
  if (allowed) {
    return allowed.some((id) => propertyRoConfigured(id));
  }
  if (globalRoUser() !== "" && globalRoPassword() !== "") return true;
  return (["crh", "hsh", "rmb", "lsh"] as PropertyId[]).some((id) => propertyRoConfigured(id));
}

function resolveTarget(id: PropertyId): DbTarget {
  return dbTarget(id, process.env.RONBOT_SQL_RO_HOST, process.env.RONBOT_SQL_RO_PORT);
}

export async function getReadOnlyPool(property: string): Promise<Pool> {
  if (!isReadOnlySqlConfigured()) {
    throw new Error("Read-only SQL is not configured (RONBOT_SQL_RO_USER / RONBOT_SQL_RO_PASSWORD)");
  }
  const id = assertProperty(property);
  const existing = pools.get(id);
  if (existing) {
    return existing;
  }

  const { host, port, database } = resolveTarget(id);
  const creds = readOnlyCredentials(id);
  const pool = mysql.createPool({
    host,
    port,
    user: creds.user,
    password: creds.password,
    database,
    waitForConnections: true,
    connectionLimit: 2,
    timezone: "local",
    dateStrings: true,
    supportBigNumbers: true,
    multipleStatements: false,
  });

  pools.set(id, pool);
  return pool;
}

/**
 * Cancels a running statement. Uses a one-off connection so it cannot queue behind
 * busy pool connections. MySQL 5.5 has no max_execution_time.
 */
export async function killReadOnlyQuery(property: string, threadId: number): Promise<void> {
  const id = assertProperty(property);
  const { host, port, database } = resolveTarget(id);
  const creds = readOnlyCredentials(id);
  const conn = await mysql.createConnection({
    host,
    port,
    user: creds.user,
    password: creds.password,
    database,
  });
  try {
    await conn.query("KILL QUERY ?", [threadId]);
  } finally {
    await conn.end();
  }
}

export async function closeReadOnlyPools(): Promise<void> {
  for (const pool of pools.values()) {
    await pool.end();
  }
  pools.clear();
}
