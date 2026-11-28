import { unmentionBotIds } from "./botIdentity.js";

/** Resolves the digits of an `@<digits>` token to a WhatsApp JID, or undefined if unknown. */
export type ResolveMentionJid = (digits: string) => string | undefined;

export interface PreparedOutboundText {
  /** Text to send. `@<digits>` tokens are left as written. */
  text: string;
  /** JIDs for the `mentions` field of WAHA `sendText`, deduped, in order of appearance. */
  mentions: string[];
  /**
   * Digits of `@<digits>` tokens that match no known participant. They stay in `text` as raw
   * ids on purpose, so a bad tag is visible in the chat and the caller can log it.
   */
  unresolved: string[];
}

/**
 * Prepare model output for WhatsApp:
 * - the bot's own id becomes plain `ronbot`;
 * - `@<digits>` for a known participant stays in the text and is returned in `mentions`,
 *   so WhatsApp renders a real tag;
 * - any other `@<digits>` is left untouched and reported in `unresolved` for debugging.
 */
export function prepareOutboundText(
  raw: string,
  resolve: ResolveMentionJid,
): PreparedOutboundText {
  const text = unmentionBotIds(raw);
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
  return { text, mentions, unresolved };
}
