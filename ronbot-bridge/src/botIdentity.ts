import { normalizeJid } from "./env.js";

/** Phone / LID identities for the linked WAHA session (ronbot). */
const botIds = new Set<string>();
const botUserParts = new Set<string>();

function userPart(id: string): string {
  return id.split("@")[0]?.split(":")[0] ?? "";
}

export function rememberBotIds(ids: Array<string | undefined | null>): void {
  for (const raw of ids) {
    if (!raw || typeof raw !== "string") continue;
    const trimmed = raw.trim();
    if (!trimmed) continue;
    const jid = normalizeJid(trimmed);
    botIds.add(jid);
    const user = userPart(jid);
    if (user) botUserParts.add(user);
  }
}

export function getBotIds(): ReadonlySet<string> {
  return botIds;
}

export function getBotUserParts(): ReadonlySet<string> {
  return botUserParts;
}

/**
 * Rewrite WhatsApp mentions of the bot (its LID or phone number, e.g. `@<digits>`) to `@ronbot`
 * so the model can see the message is addressed to it. Other mentions are left alone.
 */
export function nameBotMentions(text: string): string {
  return text.replace(/@(\d{5,})/g, (match, digits: string) =>
    isBotId(digits) || botUserParts.has(digits) ? "@ronbot" : match,
  );
}

/**
 * Outgoing text: replace the bot's own id (`@<digits>`, bare digits, or phone) with
 * `ronbot`, so replies never show a raw WhatsApp id. Plain text, not a mention.
 */
export function unmentionBotIds(text: string): string {
  return text.replace(/@?(\d{5,})/g, (match, digits: string) =>
    isBotId(digits) || botUserParts.has(digits) ? "ronbot" : match,
  );
}

/** True if `id` is the bot (phone, LID, or bare numeric user part). */
export function isBotId(id: string): boolean {
  const jid = normalizeJid(id.trim());
  if (botIds.has(jid)) return true;
  const user = userPart(jid);
  return Boolean(user && botUserParts.has(user));
}
