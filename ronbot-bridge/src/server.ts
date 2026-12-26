import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { nameBotMentions, rememberBotIds } from "./botIdentity.js";
import { digitsFromJid, prepareOutboundText } from "./outboundMentions.js";
import {
  config,
  getGroupPersona,
  getGroupProperty,
  isAllowlistedGroup,
  normalizeJid,
  type PersonaId,
  type PropertyId,
} from "./env.js";
import { timingSafeEqual } from "node:crypto";
import { askRonbot, chunkWhatsAppText, hasPrimedAgent } from "./agent/runner.js";
import { PERSONAS } from "./agent/personas.js";
import { extractGuestRequests, guestRequestInputSchema } from "./agent/guestRequests.js";
import { MembershipCache } from "./membership.js";
import {
  TranscriptStore,
  transcriptEntryFromPayload,
  type TranscriptEntry,
} from "./transcript.js";
import { isDirectChat, mentionsOtherPeople, shouldHandle, type TriggerReason } from "./triggers.js";
import { resolveRequester, type Requester } from "./users.js";
import { tryHandleBdc2fa } from "./bdc2fa.js";
import { WahaClient } from "./waha/client.js";
import { startSessionMonitor } from "./waha/sessionMonitor.js";
import { normalizeInbound, type WahaWebhookEvent } from "./waha/types.js";

/** Prompt lines for default / candidate / allowed property context (empty if none). */
export function propertyContextLines(
  isGroup: boolean,
  chatId: string,
  senderId: string,
  membership: MembershipCache,
  persona: PersonaId = "ops",
): string[] {
  if (persona === "reception") {
    const allowed = isGroup
      ? ([getGroupProperty(chatId)].filter(Boolean) as PropertyId[])
      : membership.getSenderReceptionProperties(senderId);
    if (allowed.length === 0) return [];
    return [
      `AllowedProperties=${allowed.join(",")} (hard limit for every property-scoped tool except get_availability, which may query any hostel)`,
    ];
  }

  if (isGroup) {
    const property = getGroupProperty(chatId);
    if (!property) return [];
    return [
      `DefaultProperty=${property} (from this group; use unless staff name another property)`,
    ];
  }

  const properties: PropertyId[] = membership.getSenderProperties(senderId);
  if (properties.length === 1) {
    return [
      `DefaultProperty=${properties[0]} (from staff group membership; use unless they name another)`,
    ];
  }
  if (properties.length > 1) {
    return [
      `CandidateProperties=${properties.join(",")} (ask which unless the message already names a property)`,
    ];
  }
  return [];
}

export function resolveTurnScope(
  isGroup: boolean,
  chatId: string,
  senderId: string,
  membership: MembershipCache,
): { persona: PersonaId; allowedProperties: PropertyId[] } {
  if (isGroup) {
    const persona = getGroupPersona(chatId);
    const property = getGroupProperty(chatId);
    return {
      persona,
      allowedProperties: persona === "reception" && property ? [property] : [],
    };
  }
  const persona = membership.getSenderPersona(senderId) ?? "events";
  return {
    persona,
    allowedProperties: persona === "reception" ? membership.getSenderReceptionProperties(senderId) : [],
  };
}

/** Prompt line identifying who asked, so "email me" maps to their alias. */
export function requesterContextLine(requester: Requester | undefined): string {
  if (!requester) {
    return `Requester=unknown (ask for an email or alias if they want something emailed to "me")`;
  }
  return `Requester=${requester.alias} (${requester.email}; use alias "${requester.alias}" when they say me/my email)`;
}

/**
 * All DM chat ids for one person (phone `@c.us` and linked `@lid`), canonical key first.
 * The phone id is preferred as the key so it stays stable once linked ids are known.
 */
export function dmChatIds(chatId: string, membership: MembershipCache): string[] {
  const ids = [
    ...new Set([chatId, ...membership.getLinkedIds(chatId)].map(normalizeJid)),
  ].filter(isDirectChat);
  const phones = ids.filter((id) => id.endsWith("@c.us")).sort();
  const key = phones[0] ?? normalizeJid(chatId);
  return [key, ...ids.filter((id) => id !== key)];
}

const waha = new WahaClient();
const membership = new MembershipCache(waha);
const transcript = new TranscriptStore();
const recentMessageIds = new Set<string>();
const processingChats = new Set<string>();
const historyLoads = new Map<string, Promise<void>>();

/** Load recent WhatsApp history into the transcript once per chat key since startup. */
async function ensureHistory(chatKey: string, chatIds: string[]): Promise<void> {
  if (transcript.isSeeded(chatKey)) return;
  if (config.backfillLimit <= 0) {
    transcript.seed(chatKey, []);
    return;
  }
  let load = historyLoads.get(chatKey);
  if (!load) {
    load = (async () => {
      const batches = await Promise.all(
        chatIds.map((id) => waha.getChatMessages(id, config.backfillLimit)),
      );
      const entries = batches
        .flat()
        .map(transcriptEntryFromPayload)
        .filter((e): e is TranscriptEntry => e !== null);
      transcript.seed(chatKey, entries);
      console.log(
        `history loaded chat=${chatKey} ids=${chatIds.length} messages=${entries.length}`,
      );
    })().finally(() => historyLoads.delete(chatKey));
    historyLoads.set(chatKey, load);
  }
  await load;
}

/** Agent silence contract: exact NO_REPLY (trim + case-insensitive) means skip send. */
export function isNoReply(answer: string): boolean {
  return /^NO_REPLY$/i.test(answer.trim());
}

/**
 * Per-turn addressing rules. The persona system prompt is sent only on the first
 * turn of a chat, so group follow-up silence has to be restated here every time.
 */
export function addressingPromptLines(opts: {
  isGroup: boolean;
  reason: TriggerReason;
  replyToBot: boolean;
  replyToOther: boolean;
  mentionsOtherPeople: boolean;
}): string[] {
  if (opts.reason === "mention") {
    return [
      "Addressed=yes (someone @-tagged you in this message; you must reply to it, not NO_REPLY)",
    ];
  }
  if (!opts.isGroup || opts.reason !== "followup") return [];

  const lines = [
    "Addressed=unknown (group follow-up; you were not tagged in this message)",
    "GroupReplyBar=nearly-certain (>95%) that this latest message is addressed to you indirectly",
    "If you are not nearly certain, reply exactly NO_REPLY and nothing else.",
    "A previous @-mention of you does not make later messages yours. Same sender, related topic, or you having useful information is not enough.",
    "Reply only when the latest message clearly continues YOUR thread: answering a question you asked, asking you a follow-up about your last answer, or quoting/replying to your message.",
    "If they appear to be talking to another person or to the group, NO_REPLY. Do not translate, summarise, or acknowledge other people's messages.",
    "Thanks / ok / emoji / banter with no new request aimed at you: NO_REPLY.",
  ];
  if (opts.replyToBot) {
    lines.push(
      "ReplyToBot=yes (WhatsApp-reply to your message; strong signal, still NO_REPLY if the text is clearly for someone else)",
    );
  }
  if (opts.replyToOther) {
    lines.push(
      "ReplyToOther=yes (this message WhatsApp-replies to another participant, not you). Default NO_REPLY unless nearly certain they still mean you.",
    );
  }
  if (opts.mentionsOtherPeople) {
    lines.push(
      "MentionsOtherPeople=yes (this message @-tags someone else, not you). Default NO_REPLY unless nearly certain they also mean you.",
    );
  }
  return lines;
}

function readJson(req: IncomingMessage): Promise<unknown> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    req.on("data", (c) => chunks.push(Buffer.from(c)));
    req.on("end", () => {
      try {
        const raw = Buffer.concat(chunks).toString("utf8");
        resolve(raw ? JSON.parse(raw) : {});
      } catch (err) {
        reject(err);
      }
    });
    req.on("error", reject);
  });
}

function send(res: ServerResponse, status: number, body: unknown): void {
  const payload = typeof body === "string" ? body : JSON.stringify(body);
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
  res.end(payload);
}

/** Internal endpoints require `Authorization: Bearer $RONBOT_TOKEN`; port 8787 is published on the host. */
export function isAuthorizedInternal(authHeader: string | undefined): boolean {
  if (!config.ronbotToken || !authHeader) return false;
  const expected = Buffer.from(`Bearer ${config.ronbotToken}`);
  const actual = Buffer.from(authHeader);
  return expected.length === actual.length && timingSafeEqual(expected, actual);
}

async function handleGuestRequests(req: IncomingMessage, res: ServerResponse): Promise<void> {
  if (!isAuthorizedInternal(req.headers.authorization)) {
    send(res, 401, { error: "unauthorized" });
    return;
  }
  let body: unknown;
  try {
    body = await readJson(req);
  } catch {
    send(res, 400, { error: "invalid json" });
    return;
  }
  const input = guestRequestInputSchema.safeParse(body);
  if (!input.success) {
    send(res, 400, { error: input.error.message });
    return;
  }
  try {
    send(res, 200, await extractGuestRequests(input.data));
  } catch (err) {
    console.error("guest-requests failed", err);
    send(res, 502, { error: (err as Error).message.slice(0, 500) });
  }
}

async function handleWahaWebhook(event: WahaWebhookEvent): Promise<void> {
  if (event.me) {
    rememberBotIds([event.me.id, event.me.lid]);
  }

  if (event.event === "group.v2.participants") {
    membership.applyParticipantEvent(event);
    return;
  }

  const msg = normalizeInbound(event);
  if (!msg) return;

  // Booking.com 2FA codes from the dedicated alert chat → bdc-scraper (no agent).
  if (await tryHandleBdc2fa(msg, waha)) return;

  const chatId = normalizeJid(msg.chatId);
  const senderId = normalizeJid(msg.senderId);
  const transcriptBody = msg.body
    ? nameBotMentions(msg.body)
    : msg.hasMedia
      ? "[image]"
      : "";

  // Always record inbound into transcript for allowlisted groups / authorized DMs
  const trackGroup = msg.isGroup && isAllowlistedGroup(chatId);
  const trackDm =
    !msg.isGroup && isDirectChat(chatId) && membership.isAuthorizedDmSender(senderId);
  const chatIds = msg.isGroup ? [chatId] : dmChatIds(chatId, membership);
  const chatKey = chatIds[0]!;
  if (trackGroup || trackDm) {
    await ensureHistory(chatKey, chatIds);
  }
  if ((trackGroup || trackDm) && transcriptBody) {
    transcript.append(chatKey, {
      at: msg.timestampMs,
      senderId,
      body: transcriptBody,
      fromMe: msg.fromMe,
      messageId: msg.messageId,
    });
  }

  const reason = shouldHandle(msg, membership, transcript, chatKey);
  if (!reason) return;

  // Groups use their own persona. DMs use the sender's highest-priority persona (ops wins).
  // An unknown sender falls back to events, the least-privileged persona.
  const scope = resolveTurnScope(msg.isGroup, chatId, senderId, membership);
  const persona: PersonaId = scope.persona;

  if (recentMessageIds.has(msg.messageId)) return;
  recentMessageIds.add(msg.messageId);
  if (recentMessageIds.size > 500) {
    const first = recentMessageIds.values().next().value;
    if (first) recentMessageIds.delete(first);
  }

  if (processingChats.has(chatKey)) {
    // Group follow-ups may be NO_REPLY; don't post "still working" into the chat.
    if (!(msg.isGroup && reason === "followup")) {
      await waha.sendText(
        chatId,
        "Still working on the previous question in this chat — please wait a moment.",
      );
    }
    return;
  }

  processingChats.add(chatKey);
  let typingTimer: ReturnType<typeof setInterval> | undefined;
  // Group follow-ups often stay silent; don't show "typing" until we actually reply.
  const deferTyping = msg.isGroup && reason === "followup";
  try {
    if (!deferTyping) {
      await waha.startTyping(chatId);
      typingTimer = setInterval(() => {
        void waha.startTyping(chatId);
      }, 15_000);
    }

    let images: { data: string; mimeType: string }[] | undefined;
    if (msg.media) {
      try {
        const downloaded = await waha.downloadMedia(msg.media.url, msg.media.mimetype);
        images = [downloaded];
      } catch (err) {
        console.error("media download failed", err);
        await waha.sendText(
          chatId,
          "I couldn't download that image — please resend it, or paste the reservation id / guest name as text.",
        );
        return;
      }
    }

    const context = transcript.formatForPrompt(chatKey);
    const exchanges = transcript.formatRonbotExchanges(chatKey);
    const restartLines =
      !hasPrimedAgent(chatKey, scope) && transcript.hasBackfilledHistory(chatKey)
        ? [
            "Note: bridge restarted; the history below was reloaded from WhatsApp and you have no memory of earlier turns beyond it.",
          ]
        : [];
    const latestLines = [
      msg.body ? nameBotMentions(msg.body) : "(no caption)",
      images?.length
        ? `Attached image: ${images[0]!.mimeType} (screenshot from WhatsApp)`
        : null,
      msg.replyToBody
        ? `This message replies to: ${nameBotMentions(msg.replyToBody).slice(0, 240)}`
        : null,
    ].filter(Boolean);
    const hostelContext = PERSONAS[persona].hostelContext;
    const propertyLines = hostelContext
      ? propertyContextLines(msg.isGroup, chatId, senderId, membership, persona)
      : [];
    const requester = resolveRequester(senderId, membership.getLinkedIds(senderId));
    const prompt = [
      `WhatsApp ${msg.isGroup ? "group" : "DM"} chatId=${chatId}`,
      `Trigger=${reason}`,
      ...addressingPromptLines({
        isGroup: msg.isGroup,
        reason,
        replyToBot: transcript.isReplyToBot(chatKey, msg.replyToId),
        replyToOther:
          Boolean(msg.replyToId) && !transcript.isReplyToBot(chatKey, msg.replyToId),
        mentionsOtherPeople: mentionsOtherPeople(msg),
      }),
      `From=${senderId}`,
      ...(msg.isGroup && digitsFromJid(senderId)
        ? [
            `ToTagSender=@${digitsFromJid(senderId)} (copy this exact token to tag the sender; From= is not a tag)`,
          ]
        : []),
      `Today=${new Date().toLocaleDateString("en-CA", { timeZone: "Europe/London" })}`,
      ...(hostelContext ? [requesterContextLine(requester)] : []),
      ...propertyLines,
      ...restartLines,
      "",
      "Recent ronbot exchanges (oldest first):",
      exchanges || "(none)",
      "",
      "Recent chat context:",
      context || "(empty)",
      "",
      "Latest message to answer:",
      ...latestLines,
    ].join("\n");

    console.log(
      `handling ${reason} persona=${persona}${scope.allowedProperties.length ? ` properties=${scope.allowedProperties.join(",")}` : ""} chat=${chatId}${chatKey !== chatId ? ` key=${chatKey}` : ""} from=${senderId} requester=${requester?.alias ?? "unknown"}${images?.length ? " images=1" : ""}${restartLines.length ? " history=reloaded" : ""}`,
    );
    const answer = await askRonbot(chatKey, scope, prompt, images, {
      // Bound to this turn's chat: the model cannot choose another recipient.
      sendImage: async (image) => {
        // Captions can't carry real tags, so any `@<digits>` stays raw (bot id becomes `ronbot`).
        const preparedCaption = image.caption
          ? prepareOutboundText(image.caption, (d) => membership.resolveMentionJid(d))
          : undefined;
        if (
          preparedCaption &&
          (preparedCaption.mentions.length ||
            preparedCaption.unresolved.length ||
            preparedCaption.rewritten.length)
        ) {
          console.warn(
            `raw @id in image caption chat=${chatId} known=${preparedCaption.mentions.join(",") || "-"} unknown=${preparedCaption.unresolved.join(",") || "-"} rewritten=${preparedCaption.rewritten.join(",") || "-"}`,
          );
        }
        const caption = preparedCaption?.text;
        const safeImage = { ...image, ...(caption ? { caption } : {}) };
        const messageId = await waha.sendImage(chatId, safeImage);
        // Record as a bot message so replying to the image counts as a follow-up.
        transcript.append(chatKey, {
          at: Date.now(),
          senderId: "ronbot",
          body: safeImage.caption ? `[image sent] ${safeImage.caption}` : "[image sent]",
          fromMe: true,
          messageId,
        });
        return messageId;
      },
    });
    if (isNoReply(answer)) {
      console.log(`silence NO_REPLY chat=${chatId} from=${senderId}`);
      return;
    }
    if (deferTyping) {
      await waha.startTyping(chatId);
    }
    let lastId: string | undefined;
    let sentAny = false;
    for (const chunk of chunkWhatsAppText(answer)) {
      // Known participants' `@<digits>` tags become real WhatsApp mentions; bare known-member
      // ids are rewritten to `@<digits>` first. The bot's own id becomes `ronbot`. Any other
      // `@<digits>` is left raw (and logged) so a bad tag is visible and can be traced.
      const prepared = prepareOutboundText(chunk, (d) => membership.resolveMentionJid(d));
      if (!prepared.text) continue;
      if (prepared.rewritten.length > 0) {
        console.warn(
          `rewrote bare id to @tag chat=${chatId} from=${senderId} ids=${prepared.rewritten.join(",")}`,
        );
      }
      if (prepared.unresolved.length > 0) {
        console.warn(
          `unresolved @id in reply chat=${chatId} from=${senderId} ids=${prepared.unresolved.join(",")}`,
        );
      }
      try {
        lastId = await waha.sendText(chatId, prepared.text, prepared.mentions);
      } catch (err) {
        if (prepared.mentions.length === 0) throw err;
        // WAHA rejected the mentions (e.g. LID ids unsupported): resend the same text without
        // them, so the tags show as raw ids rather than the reply being lost.
        console.warn(
          `sendText with mentions failed chat=${chatId} mentions=${prepared.mentions.join(",")}; resending without mentions`,
          err,
        );
        lastId = await waha.sendText(chatId, prepared.text);
      }
      sentAny = true;
      transcript.append(chatKey, {
        at: Date.now(),
        senderId: "ronbot",
        body: prepared.text,
        fromMe: true,
        messageId: lastId,
      });
    }
    if (sentAny) transcript.markBotReply(chatKey, lastId, senderId);
  } catch (err) {
    console.error("handle failed", err);
    try {
      await waha.sendText(
        chatId,
        "Sorry — I hit an internal error answering that. Please try again shortly.",
      );
    } catch (sendErr) {
      console.error("error reply failed", sendErr);
    }
  } finally {
    if (typingTimer) clearInterval(typingTimer);
    await waha.stopTyping(chatId);
    processingChats.delete(chatKey);
  }
}

export function startServer(): void {
  const server = createServer(async (req, res) => {
    const url = new URL(req.url ?? "/", `http://${req.headers.host ?? "localhost"}`);

    if (req.method === "GET" && url.pathname === "/health") {
      send(res, 200, {
        ok: true,
        groups: config.groups.length,
        membersCached: membership.size(),
      });
      return;
    }

    if (req.method === "POST" && url.pathname === "/webhooks/waha") {
      try {
        const body = (await readJson(req)) as WahaWebhookEvent;
        // Ack quickly; process async
        send(res, 200, { ok: true });
        void handleWahaWebhook(body);
      } catch (err) {
        console.error("webhook parse error", err);
        send(res, 400, { error: "invalid json" });
      }
      return;
    }

    if (req.method === "POST" && url.pathname === "/internal/guest-requests") {
      await handleGuestRequests(req, res);
      return;
    }

    send(res, 404, { error: "not found" });
  });

  server.listen(config.port, () => {
    console.log(`ronbot-bridge listening on :${config.port}`);
    console.log(`allowlisted groups: ${config.groups.length}`);
    void refreshBotIdentity();
    void membership.refresh(true);
    setInterval(() => void membership.refresh(false), config.membershipRefreshMs);
    setInterval(() => void refreshBotIdentity(), config.membershipRefreshMs);
    startSessionMonitor(waha);
  });
}

async function refreshBotIdentity(): Promise<void> {
  try {
    const me = await waha.getSessionMe();
    if (!me) {
      console.warn("WAHA session me unavailable — LID mentions may not match until a webhook arrives");
      return;
    }
    rememberBotIds([me.id, me.lid]);
    console.log(
      `bot identity: ${[me.pushName, me.id, me.lid].filter(Boolean).join(" / ")}`,
    );
  } catch (err) {
    console.warn("failed to refresh WAHA bot identity", err);
  }
}
