import { config, normalizeJid } from "./env.js";
import type { NormalizedInbound } from "./waha/types.js";
import type { WahaClient } from "./waha/client.js";

/**
 * Accept plain SMS codes or `bdc 123456` / `bdc:123456` from the dedicated alert chat.
 */
export function parseBdc2faCode(body: string | undefined | null): string | null {
  if (!body) return null;
  const trimmed = body.trim();
  const prefixed = /^(?:bdc[\s:#-]*|booking\.?com[\s:#-]*)(\d{4,8})$/i.exec(trimmed);
  if (prefixed) return prefixed[1]!;
  if (/^\d{4,8}$/.test(trimmed)) return trimmed;
  return null;
}

export function isBdc2faChat(chatId: string): boolean {
  const expected = config.bdc2faChatId;
  if (!expected) return false;
  return normalizeJid(chatId) === normalizeJid(expected);
}

/**
 * If this inbound message is a BDC 2FA code for the configured alert chat,
 * POST it to bookingcomscraper and ack on WhatsApp. Returns true when handled
 * (caller should not run the Cursor agent).
 */
export async function tryHandleBdc2fa(
  msg: NormalizedInbound,
  waha: WahaClient,
): Promise<boolean> {
  if (!config.bdcScraperUrl || !config.bdcScraperToken || !config.bdc2faChatId) {
    return false;
  }
  if (msg.fromMe) return false;
  if (!isBdc2faChat(msg.chatId)) return false;

  const code = parseBdc2faCode(msg.body);
  if (!code) {
    console.log(
      `bdc-2fa chat matched but body is not a code chat=${normalizeJid(msg.chatId)} bodyLen=${(msg.body ?? "").length}`,
    );
    return false;
  }

  const url = `${config.bdcScraperUrl.replace(/\/$/, "")}/bdc/v1/session/2fa`;
  console.log(`bdc-2fa forwarding code to ${url} chat=${normalizeJid(msg.chatId)}`);
  try {
    const res = await fetch(url, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Accept: "application/json",
        "X-Bdc-Token": config.bdcScraperToken,
      },
      body: JSON.stringify({ code }),
      signal: AbortSignal.timeout(15_000),
    });
    const text = await res.text().catch(() => "");
    if (!res.ok) {
      console.error(`bdc-2fa submit failed status=${res.status} body=${text.slice(0, 300)}`);
      await waha.sendText(
        msg.chatId,
        `Couldn't submit the Booking.com 2FA code to bdc-scraper (HTTP ${res.status}). Try again or use noVNC.`,
      );
      return true;
    }
    await waha.sendText(
      msg.chatId,
      "Got it — submitted the Booking.com 2FA code to bdc-scraper.",
    );
  } catch (err) {
    console.error("bdc-2fa submit error", err);
    await waha.sendText(
      msg.chatId,
      "Couldn't reach bdc-scraper to submit the 2FA code. Check the container / use noVNC.",
    );
  }
  return true;
}
