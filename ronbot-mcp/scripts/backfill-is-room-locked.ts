/**
 * One-shot: set wp_lh_booking_assignment.is_room_locked from live Cloudbeds
 * for current guest rows with checkout_date > CURDATE().
 *
 * Usage (from ronbot-mcp/):
 *   DB_HOST=… RONBOT_READ_API_URL=… RONBOT_TOKEN=… npx tsx scripts/backfill-is-room-locked.ts
 * Optional:
 *   PROPERTY=crh (default: all of crh,hsh,rmb,lsh)
 *   AFTER_RESERVATION_ID=123 — resume after this id (same ORDER BY reservation_id)
 */
import { config } from "dotenv";
import { resolve } from "node:path";
import type { RowDataPacket } from "mysql2/promise";
import { getBookingTimeline } from "../src/cloudbeds/readApiClient.js";
import { closePools, execute, query } from "../src/db/pools.js";

config({ path: resolve(process.cwd(), "../.env") });
config({ path: resolve(process.cwd(), ".env") });

const PROPERTIES = ["crh", "hsh", "rmb", "lsh"] as const;

interface ResRow extends RowDataPacket {
  reservation_id: number;
}

interface RoomRow {
  id?: string;
  roomId?: string;
  isRoomLocked?: string | null;
}

async function backfillProperty(property: string, afterReservationId: number | null): Promise<void> {
  const rows = await query<ResRow[]>(
    property,
    `SELECT DISTINCT reservation_id
       FROM wp_lh_booking_assignment
      WHERE valid_to IS NULL
        AND source = 'guest'
        AND reservation_id > 0
        AND checkout_date > CURDATE()
        ${afterReservationId != null ? "AND reservation_id > ?" : ""}
      ORDER BY reservation_id`,
    afterReservationId != null ? [afterReservationId] : [],
  );
  console.log(
    `[${property}] ${rows.length} reservation(s) to refresh` +
      (afterReservationId != null ? ` (after ${afterReservationId})` : ""),
  );

  let updated = 0;
  let errors = 0;
  let i = 0;
  for (const row of rows) {
    i++;
    const reservationId = String(row.reservation_id);
    try {
      const timeline = (await getBookingTimeline(property, reservationId)) as {
        booking?: { rooms?: RoomRow[] };
      };
      const rooms = timeline.booking?.rooms ?? [];
      let rowUpdates = 0;
      for (const room of rooms) {
        const bookingRoomsId = room.id?.trim();
        const roomId = room.roomId?.trim();
        const locked = room.isRoomLocked === "1" || room.isRoomLocked === "true" ? "1" : "0";
        if (bookingRoomsId) {
          const result = await execute(
            property,
            `UPDATE wp_lh_booking_assignment
                SET is_room_locked = ?
              WHERE valid_to IS NULL
                AND source = 'guest'
                AND reservation_id = ?
                AND booking_rooms_id = ?
                AND is_room_locked <> ?`,
            [locked, reservationId, bookingRoomsId, locked],
          );
          rowUpdates += result.affectedRows;
        } else if (roomId) {
          const result = await execute(
            property,
            `UPDATE wp_lh_booking_assignment
                SET is_room_locked = ?
              WHERE valid_to IS NULL
                AND source = 'guest'
                AND reservation_id = ?
                AND room_id = ?
                AND is_room_locked <> ?`,
            [locked, reservationId, roomId, locked],
          );
          rowUpdates += result.affectedRows;
        }
      }
      updated += rowUpdates;
      console.log(
        `[${property}] ok ${i}/${rows.length} reservation_id=${reservationId} updated_rows=${rowUpdates}`,
      );
    } catch (e) {
      errors++;
      console.error(
        `[${property}] fail ${i}/${rows.length} reservation_id=${reservationId} ${e instanceof Error ? e.message : String(e)}`,
      );
    }
  }
  console.log(`[${property}] done updated_rows=${updated} errors=${errors}`);
}

async function main() {
  const only = process.env.PROPERTY?.trim().toLowerCase();
  const afterRaw = process.env.AFTER_RESERVATION_ID?.trim();
  const afterReservationId =
    afterRaw && afterRaw !== "" ? Number(afterRaw) : null;
  if (afterReservationId != null && !Number.isFinite(afterReservationId)) {
    throw new Error(`AFTER_RESERVATION_ID must be a number, got: ${afterRaw}`);
  }
  const targets = only
    ? PROPERTIES.filter((p) => p === only)
    : [...PROPERTIES];
  if (targets.length === 0) {
    throw new Error(`Unknown PROPERTY=${only}; expected one of ${PROPERTIES.join(",")}`);
  }
  for (const property of targets) {
    await backfillProperty(property, afterReservationId);
  }
}

main()
  .catch((err) => {
    console.error(err);
    process.exitCode = 1;
  })
  .finally(() => closePools());
