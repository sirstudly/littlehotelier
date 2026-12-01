import { isBotId, unmentionBotIds } from "./botIdentity.js";

/** Resolves the digits of an `@<digits>` token to a WhatsApp JID, or undefined if unknown. */
export type ResolveMentionJid = (digits: string) => string | undefined;

export interface PreparedOutboundText {
  /** Text to send. Known-member tags are `@<digits>`; the bot's own id is `ronbot`. */
  text: string;
  /** JIDs for the `mentions` field of WAHA `sendText`, deduped, in order of appearance. */
  mentions: string[];
  /**
   * Digits of `@<digits>` tokens that match no known participant. They stay in `text` as raw
   * ids on purpose, so a bad tag is visible in the chat and the caller can log it.
   */
  unresolved: string[];
  /**
   * Digits the model wrote without a leading `@` (or as `digits@lid` / `digits@c.us`) that were
   * rewritten to `@<digits>` because they match a known participant. Logged for debugging.
   */
  rewritten: string[];
}

/**
 * Prepare model output for WhatsApp:
 * - the bot's own id becomes plain `ronbot`;
 * - bare known-member ids (and `digits@lid` / `digits@c.us`) become `@<digits>`;
 * - `@<digits>` for a known participant is returned in `mentions`, so WhatsApp renders a real tag;
 * - any other `@<digits>` is left untouched and reported in `unresolved` for debugging.
 */
export function prepareOutboundText(
  raw: string,
  resolve: ResolveMentionJid,
): PreparedOutboundText {
  const rewritten: string[] = [];

  // Normalize JID-shaped ids first so the bot rewrite and mention scan see plain `@digits`.
  let text = raw.replace(/\b(\d{5,})@(?:lid|c\.us)\b/gi, (match, digits: string) => {
    const jid = resolve(digits);
    if (!jid && !isBotId(digits)) return match;
    // Members only: bot ids become `ronbot` next and are not reported as rewritten tags.
    if (jid && !rewritten.includes(digits)) rewritten.push(digits);
    return `@${digits}`;
  });

  text = unmentionBotIds(text);

  // Models often copy From=<digits>@lid as bare digits. Promote known members to real tags.
  text = text.replace(/(?<![@\d])(\d{5,})(?!\d)/g, (match, digits: string) => {
    if (!resolve(digits)) return match;
    if (!rewritten.includes(digits)) rewritten.push(digits);
    return `@${digits}`;
  });

  const mentions: string[] = [];
  const unresolved: string[] = [];
  for (const match of text.matchAll(/@(\d{5,})/g)) {
    const digits = match[1]!;
    const jid = resolve(digits);
    if (jid) {
      if (!mentions.includes(jid)) mentions.push(jid);
    } else if (!unresolved.includes(digits)) {
      unresolved.push(digits);
    }
  }
  return { text, mentions, unresolved, rewritten };
}

/** Digits-only form of a WhatsApp JID (`8310…@lid` → `8310…`). */
export function digitsFromJid(jid: string): string {
  return jid.split("@")[0]?.split(":")[0] ?? "";
}
