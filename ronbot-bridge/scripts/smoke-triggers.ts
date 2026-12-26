/**
 * Offline smoke: trigger policy + transcript + JID normalize (no WAHA / Cursor).
 * Run: npx tsx scripts/smoke-triggers.ts
 */
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import os from "node:os";
import path from "node:path";
import { rememberBotIds } from "../src/botIdentity.js";
import { MembershipCache } from "../src/membership.js";
import { TranscriptStore } from "../src/transcript.js";
import { shouldHandle } from "../src/triggers.js";
import type { NormalizedInbound } from "../src/waha/types.js";
import { extractMentionedIds } from "../src/waha/types.js";
import { isAllowlistedGroup, normalizeJid } from "../src/env.js";

rememberBotIds(["447700900010@c.us", "99900011122233@lid"]);

function assert(cond: unknown, msg: string): void {
  if (!cond) throw new Error(msg);
}

class FakeMembership extends MembershipCache {
  constructor(private readonly allowed: Set<string>) {
    // MembershipCache needs a WahaClient; we never call refresh in this smoke.
    super({} as never);
  }
  override isAuthorizedDmSender(senderId: string): boolean {
    return this.allowed.has(normalizeJid(senderId));
  }
}

const groupId = "120363999999999999@g.us";
const member = "447700900001@c.us";
const memberLid = "99900011122211@lid";
const stranger = "447700900099@c.us";

// Patch allowlist for this process if empty
if (!isAllowlistedGroup(groupId)) {
  const { config } = await import("../src/env.js");
  config.groups.push({ id: groupId });
}

const membership = new FakeMembership(new Set([member, memberLid]));
const transcript = new TranscriptStore();

function msg(partial: Partial<NormalizedInbound> & Pick<NormalizedInbound, "chatId" | "senderId" | "body" | "isGroup">): NormalizedInbound {
  return {
    event: "message",
    messageId: partial.messageId ?? `m-${Math.random()}`,
    fromMe: false,
    timestampMs: Date.now(),
    mentionedIds: [],
    hasMedia: false,
    ...partial,
  };
}

assert(
  shouldHandle(
    msg({ chatId: groupId, senderId: member, body: "hey @ronbot what is EVL?", isGroup: true }),
    membership,
    transcript,
  ) === "mention",
  "group @ronbot should trigger mention",
);

assert(
  shouldHandle(
    msg({
      chatId: groupId,
      senderId: member,
      body: "@99900011122233 looking for a booking?",
      isGroup: true,
      mentionedIds: ["99900011122233@lid"],
    }),
    membership,
    transcript,
  ) === "mention",
  "group LID @-mention should trigger",
);

assert(
  shouldHandle(
    msg({
      chatId: groupId,
      senderId: member,
      body: "@~ronbot ping",
      isGroup: true,
    }),
    membership,
    transcript,
  ) === "mention",
  "group @~ronbot push-name text should trigger",
);

assert(
  shouldHandle(
    msg({ chatId: groupId, senderId: member, body: "unrelated chatter", isGroup: true }),
    membership,
    transcript,
  ) === null,
  "group without mention/follow-up should ignore",
);

assert(
  shouldHandle(
    msg({
      chatId: groupId,
      senderId: member,
      body: "",
      isGroup: true,
      hasMedia: true,
      media: {
        url: "http://localhost:3000/api/files/x.jpg",
        mimetype: "image/jpeg",
      },
    }),
    membership,
    transcript,
  ) === null,
  "group image-only without follow-up should ignore",
);

const extractedMentions = extractMentionedIds({
  _data: {
    message: {
      extendedTextMessage: {
        text: "@99900011122233 hi",
        contextInfo: { mentionedJid: ["99900011122233@lid"] },
      },
    },
  },
});
assert(extractedMentions.includes("99900011122233@lid"), "extract mentionedJid from _data");

transcript.markBotReply(groupId, undefined, member);
assert(
  shouldHandle(
    msg({ chatId: groupId, senderId: member, body: "and for rmb?", isGroup: true }),
    membership,
    transcript,
  ) === "followup",
  "same-sender short follow-up after bot reply should trigger",
);

const otherMember = "447700900002@c.us";
assert(
  shouldHandle(
    msg({ chatId: groupId, senderId: otherMember, body: "unrelated short chatter", isGroup: true }),
    membership,
    transcript,
  ) === null,
  "other member short chatter during follow-up window should ignore",
);

const botMsgId = "bot-msg-1";
transcript.markBotReply(groupId, botMsgId, member);
assert(
  shouldHandle(
    msg({
      chatId: groupId,
      senderId: otherMember,
      body: "also check guest X",
      isGroup: true,
      replyToId: botMsgId,
    }),
    membership,
    transcript,
  ) === "followup",
  "reply-to-bot from another member should trigger",
);

const { addressingPromptLines, isNoReply } = await import("../src/server.js");
const mentionLines = addressingPromptLines({
  isGroup: true,
  reason: "mention",
  replyToBot: false,
  replyToOther: false,
  mentionsOtherPeople: false,
});
assert(
  mentionLines.some((l) => l.startsWith("Addressed=yes")),
  "tagged group message stays Addressed=yes",
);
const followupLines = addressingPromptLines({
  isGroup: true,
  reason: "followup",
  replyToBot: false,
  replyToOther: true,
  mentionsOtherPeople: true,
});
assert(
  followupLines.some((l) => l.includes(">95%")),
  "group follow-up prompt requires >95% certainty",
);
assert(
  followupLines.some((l) => l.startsWith("ReplyToOther=yes")),
  "group follow-up prompt flags reply-to another person",
);
assert(
  followupLines.some((l) => l.startsWith("MentionsOtherPeople=yes")),
  "group follow-up prompt flags tags of other people",
);
assert(
  addressingPromptLines({
    isGroup: false,
    reason: "dm",
    replyToBot: false,
    replyToOther: false,
    mentionsOtherPeople: false,
  }).length === 0,
  "DM prompt does not use the group follow-up bar",
);
assert(isNoReply("NO_REPLY"), "NO_REPLY sentinel recognized");
assert(isNoReply("  no_reply  "), "NO_REPLY is case-insensitive and trimmed");
assert(!isNoReply("NO_REPLY thanks"), "NO_REPLY must be exact");
assert(!isNoReply("ok"), "ordinary text is not silence");

assert(
  shouldHandle(
    msg({ chatId: member, senderId: member, body: "timeline for 123?", isGroup: false }),
    membership,
    transcript,
  ) === "dm",
  "authorized DM should always handle",
);

assert(
  shouldHandle(
    msg({
      chatId: memberLid,
      senderId: memberLid,
      body: "could you lookup a booking?",
      isGroup: false,
    }),
    membership,
    transcript,
  ) === "dm",
  "authorized LID DM should handle",
);

assert(
  shouldHandle(
    msg({ chatId: stranger, senderId: stranger, body: "hello", isGroup: false }),
    membership,
    transcript,
  ) === null,
  "unauthorized DM should ignore",
);

assert(
  shouldHandle(
    msg({
      chatId: memberLid,
      senderId: memberLid,
      body: "",
      isGroup: false,
      hasMedia: true,
      media: {
        url: "http://localhost:3000/api/files/x.jpg",
        mimetype: "image/jpeg",
      },
    }),
    membership,
    transcript,
  ) === "dm",
  "authorized LID DM image-only should handle",
);

const { extractAllowedImageMedia } = await import("../src/waha/types.js");
assert(
  extractAllowedImageMedia({
    hasMedia: true,
    media: { url: "http://waha:3000/api/files/a.jpg", mimetype: "image/jpeg" },
  })?.mimetype === "image/jpeg",
  "allowed jpeg media extracted",
);
assert(
  extractAllowedImageMedia({
    hasMedia: true,
    media: { url: "http://waha:3000/api/files/a.pdf", mimetype: "application/pdf" },
  }) === undefined,
  "pdf media rejected",
);

const { rewriteMediaUrl } = await import("../src/waha/client.js");
assert(
  rewriteMediaUrl(
    "http://localhost:3000/api/files/x.jpg",
    "http://waha:3000",
  ) === "http://waha:3000/api/files/x.jpg",
  "rewrite localhost media URL for Docker",
);

assert(normalizeJid("447700900001@s.whatsapp.net") === "447700900001@c.us", "jid normalize");

const {
  parseGroupEntry,
  parseGroupEntriesFromEnv,
  parseGroupsJson,
} = await import("../src/env.js");
assert(
  JSON.stringify(parseGroupEntry("120363aaa@g.us")) ===
    JSON.stringify({ id: "120363aaa@g.us" }),
  "parse plain group jid",
);
assert(
  JSON.stringify(parseGroupEntry("120363aaa@g.us:hsh")) ===
    JSON.stringify({ id: "120363aaa@g.us", property: "hsh" }),
  "parse group jid with property",
);
assert(
  JSON.stringify(parseGroupEntry("120363aaa@g.us:HSH")) ===
    JSON.stringify({ id: "120363aaa@g.us", property: "hsh" }),
  "parse property case-insensitive",
);
assert(
  JSON.stringify(parseGroupEntry("120363aaa@g.us:nope")) ===
    JSON.stringify({ id: "120363aaa@g.us" }),
  "invalid property ignored, still allowlisted",
);
assert(
  JSON.stringify(
    parseGroupEntriesFromEnv(
      "120363aaa@g.us:hsh, 120363bbb@g.us ,120363ccc@g.us:rmb",
    ),
  ) ===
    JSON.stringify([
      { id: "120363aaa@g.us", property: "hsh" },
      { id: "120363bbb@g.us" },
      { id: "120363ccc@g.us", property: "rmb" },
    ]),
  "parse env comma list",
);
assert(
  JSON.stringify(
    parseGroupsJson({
      groups: [
        { id: "120363aaa@g.us", property: "hsh" },
        "120363ccc@g.us",
        { id: "120363ddd@g.us", property: "bad" },
      ],
    }),
  ) ===
    JSON.stringify([
      { id: "120363aaa@g.us", property: "hsh" },
      { id: "120363ccc@g.us" },
      { id: "120363ddd@g.us" },
    ]),
  "parse groups.json mixed shapes",
);

const { propertyContextLines } = await import("../src/server.js");
class PropMembership extends MembershipCache {
  constructor(private readonly props: Map<string, string[]>) {
    super({} as never);
  }
  override getSenderProperties(senderId: string) {
    return (this.props.get(normalizeJid(senderId)) ?? []) as (
      | "crh"
      | "hsh"
      | "rmb"
      | "lsh"
    )[];
  }
}
const hshGroup = "120363hsh000000000@g.us";
{
  const { config } = await import("../src/env.js");
  if (!config.groups.some((g) => g.id === hshGroup)) {
    config.groups.push({ id: hshGroup, property: "hsh" });
  }
}
assert(
  propertyContextLines(true, hshGroup, member, membership).some((l) =>
    l.startsWith("DefaultProperty=hsh"),
  ),
  "group prompt gets DefaultProperty from tag",
);
assert(
  propertyContextLines(true, groupId, member, membership).length === 0,
  "untagged group has no property context",
);
assert(
  propertyContextLines(
    false,
    member,
    member,
    new PropMembership(new Map([[member, ["lsh"]]])),
  ).some((l) => l.startsWith("DefaultProperty=lsh")),
  "DM single membership property → DefaultProperty",
);
assert(
  propertyContextLines(
    false,
    member,
    member,
    new PropMembership(new Map([[member, ["hsh", "rmb"]]])),
  ).some((l) => l.startsWith("CandidateProperties=hsh,rmb")),
  "DM multi membership → CandidateProperties",
);
assert(
  propertyContextLines(
    false,
    member,
    member,
    new PropMembership(new Map()),
  ).length === 0,
  "DM with no tagged groups → no property context",
);
{
  const { config } = await import("../src/env.js");
  const recGroup = "120363crhrec000000@g.us";
  if (!config.groups.some((g) => g.id === recGroup)) {
    config.groups.push({ id: recGroup, persona: "reception", property: "crh" });
  }
  assert(
    propertyContextLines(true, recGroup, member, membership, "reception").some((l) =>
      l.startsWith("AllowedProperties=crh"),
    ),
    "reception group prompt gets AllowedProperties",
  );
}

// LID + phoneNumber extraction (WAHA NOWEB / addressingMode=lid)
const { extractParticipantIds } = await import("../src/waha/client.js");
const extracted = extractParticipantIds([
  { id: "99900011122211@lid", pn: "447700900003@c.us", role: "superadmin" },
  { id: "99900011122233@lid", phoneNumber: "447700900010@s.whatsapp.net", admin: null },
]).map(normalizeJid);
assert(extracted.includes("99900011122211@lid"), "keep @lid");
assert(extracted.includes("447700900003@c.us"), "keep pn as @c.us");
assert(extracted.includes("447700900010@c.us"), "normalize phoneNumber to @c.us");

const { extractParticipantIdentityGroups } = await import("../src/waha/client.js");
const identityGroups = extractParticipantIdentityGroups({
  participants: [
    { id: "99900011122211@lid", pn: "447700900003@c.us" },
    { id: "447700900004@c.us" },
  ],
});
assert(identityGroups.length === 2, "one identity group per participant");
assert(
  identityGroups[0]!.includes("99900011122211@lid") &&
    identityGroups[0]!.includes("447700900003@c.us"),
  "LID and phone kept together",
);

// Requester resolution (email-aliases.json whatsapp ids)
const { resolveRequester, setUserDirectory, normalizeWhatsAppId } = await import(
  "../src/users.js"
);
assert(normalizeWhatsAppId("+44 7700-900003") === "447700900003@c.us", "phone → @c.us");
assert(
  normalizeWhatsAppId("447700900003@s.whatsapp.net") === "447700900003@c.us",
  "s.whatsapp.net → @c.us",
);
setUserDirectory({
  office: "office@example.com",
  alice: { email: "alice@example.com", whatsapp: ["+447700900003"] },
  bob: { email: "bob@example.com", whatsapp: ["88800011122299@lid"] },
});
assert(
  resolveRequester("447700900003@c.us")?.alias === "alice",
  "phone sender resolves to configured user",
);
assert(
  resolveRequester("99900011122211@lid", ["447700900003@c.us"])?.email ===
    "alice@example.com",
  "LID sender resolves via linked phone",
);
assert(resolveRequester("88800011122299@lid")?.alias === "bob", "configured LID matches");
assert(resolveRequester("447700900099@c.us") === undefined, "unknown sender → undefined");
assert(
  resolveRequester("office@example.com") === undefined,
  "string-only alias never matches a sender",
);

const { requesterContextLine } = await import("../src/server.js");
assert(
  requesterContextLine({ alias: "alice", email: "alice@example.com" }).startsWith(
    "Requester=alice (alice@example.com",
  ),
  "requester line for known user",
);
assert(
  requesterContextLine(undefined).startsWith("Requester=unknown"),
  "requester line for unknown sender",
);

class LinkMembership extends MembershipCache {
  constructor() {
    super({} as never);
  }
}
const linkMembership = new LinkMembership();
const { config: linkConfig } = await import("../src/env.js");
const linkGroup = "120363555555555555@g.us";
if (!linkConfig.groups.some((g) => g.id === linkGroup)) linkConfig.groups.push({ id: linkGroup });
linkMembership.applyParticipantEvent({
  event: "group.v2.participants",
  payload: {
    group: { id: linkGroup },
    type: "join",
    participants: [{ id: "77700011122211@lid", pn: "447700900005@c.us" }],
  },
} as never);
assert(
  linkMembership.getLinkedIds("77700011122211@lid").includes("447700900005@c.us"),
  "join event links LID → phone",
);
assert(
  linkMembership.getLinkedIds("447700900005@c.us").includes("77700011122211@lid"),
  "join event links phone → LID",
);

// History backfill: dedupe, ordering, restored bot reply ids
const { transcriptEntryFromPayload } = await import("../src/transcript.js");
{
  const seedChat = "120363777777777777@g.us";
  const store = new TranscriptStore();
  store.append(seedChat, {
    at: 3_000,
    senderId: member,
    body: "live message",
    fromMe: false,
    messageId: "live-1",
  });
  const history = [
    { id: "h-bot", timestamp: 2, from: seedChat, participant: "447700900010@c.us", fromMe: true, body: "Booking 123 is checked in." },
    { id: "h-q", timestamp: 1, from: seedChat, participant: member, fromMe: false, body: "status of 123?" },
    { id: "live-1", timestamp: 3, from: seedChat, participant: member, fromMe: false, body: "live message" },
    { id: "h-empty", timestamp: 1, from: seedChat, participant: member, fromMe: false, body: "" },
  ]
    .map(transcriptEntryFromPayload)
    .filter((e) => e !== null);
  assert(history.length === 3, "empty history messages dropped");
  assert(!store.isSeeded(seedChat), "not seeded before backfill");
  store.seed(seedChat, history);
  assert(store.isSeeded(seedChat), "seeded after backfill");
  assert(store.hasBackfilledHistory(seedChat), "backfill added entries");
  const ids = store.recent(seedChat).map((e) => e.messageId);
  assert(JSON.stringify(ids) === JSON.stringify(["h-q", "h-bot", "live-1"]), `seed dedupes + sorts (got ${ids})`);
  assert(store.recent(seedChat)[1]!.senderId === "ronbot", "history bot message labelled ronbot");
  assert(store.isReplyToBot(seedChat, "h-bot"), "reply to pre-restart bot message counts as follow-up");
  assert(store.lastHumanTriggerId(seedChat) === member, "follow-up sender restored from history");

  store.append(seedChat, { at: 4_000, senderId: member, body: "live message", fromMe: false, messageId: "live-1" });
  assert(store.recent(seedChat).length === 3, "append skips duplicate messageId");

  const empty = new TranscriptStore();
  empty.seed("x@g.us", []);
  assert(empty.isSeeded("x@g.us") && !empty.hasBackfilledHistory("x@g.us"), "empty backfill still marks seeded");
}

// Recent ronbot exchanges: pairs, chunk merging, limit
{
  const exChat = "120363888888888888@g.us";
  const store = new TranscriptStore();
  const add = (at: number, body: string, fromMe = false, senderId = member) =>
    store.append(exChat, { at, senderId: fromMe ? "ronbot" : senderId, body, fromMe, messageId: `e-${at}` });
  add(1, "chatter");
  add(2, "ronbot how many beds free at hsh?");
  add(3, "hsh has 12 beds free.", true);
  add(4, "and rmb?");
  add(5, "rmb part 1", true);
  add(6, "rmb part 2", true);
  add(7, "unrelated", false, otherMember);
  const out = store.formatRonbotExchanges(exChat, 5);
  const lines = out.split("\n");
  assert(lines.length === 4, `two exchanges, two lines each (got ${lines.length})`);
  assert(out.includes("how many beds free at hsh?") && out.includes("hsh has 12 beds free."), "first pair");
  assert(out.includes("and rmb?") && out.includes("rmb part 1 rmb part 2"), "chunked answer merged");
  assert(!out.includes("unrelated") && !out.includes("chatter"), "non-exchange messages excluded");
  assert(store.formatRonbotExchanges(exChat, 1).split("\n").length === 2, "maxPairs limits output");
  assert(new TranscriptStore().formatRonbotExchanges("none@g.us") === "", "no exchanges → empty");
}

// One conversation per person across phone + LID DM ids
{
  const { dmChatIds } = await import("../src/server.js");
  const lid = "77700011122211@lid";
  const phone = "447700900005@c.us";
  assert(
    JSON.stringify(dmChatIds(lid, linkMembership)) === JSON.stringify([phone, lid]),
    "LID DM keyed by linked phone id",
  );
  assert(
    JSON.stringify(dmChatIds(phone, linkMembership)) === JSON.stringify([phone, lid]),
    "phone DM keyed by itself, LID included",
  );
  assert(
    JSON.stringify(dmChatIds("55500011122299@lid", linkMembership)) ===
      JSON.stringify(["55500011122299@lid"]),
    "unlinked LID keeps its own id",
  );
}

// Personas: groups.json `persona`, group lookup, DM ops-wins rule
{
  const { normalizePersonaId, getGroupPersona, config: personaConfig } = await import("../src/env.js");
  assert(normalizePersonaId("EVENTS") === "events", "persona id case-insensitive");
  assert(normalizePersonaId("media") === undefined, "unknown persona id rejected");
  assert(
    JSON.stringify(
      parseGroupsJson({
        groups: [
          { id: "120363eee@g.us", persona: "events" },
          { id: "120363fff@g.us", persona: "nope" },
          { id: "120363rec@g.us", persona: "reception", property: "crh" },
          { id: "120363nop@g.us", persona: "reception" },
        ],
      }),
    ) ===
      JSON.stringify([
        { id: "120363eee@g.us", persona: "events" },
        { id: "120363rec@g.us", property: "crh", persona: "reception" },
      ]),
    "parse groups.json persona; invalid persona and reception without property dropped",
  );

  const opsGroup = "120363ops000000000@g.us";
  const eventsGroup = "120363evt000000000@g.us";
  const receptionGroup = "120363rec000000000@g.us";
  const receptionHshGroup = "120363reh000000000@g.us";
  if (!personaConfig.groups.some((g) => g.id === opsGroup)) {
    personaConfig.groups.push({ id: opsGroup, persona: "ops" });
  }
  if (!personaConfig.groups.some((g) => g.id === eventsGroup)) {
    personaConfig.groups.push({ id: eventsGroup, persona: "events" });
  }
  if (!personaConfig.groups.some((g) => g.id === receptionGroup)) {
    personaConfig.groups.push({ id: receptionGroup, persona: "reception", property: "crh" });
  }
  if (!personaConfig.groups.some((g) => g.id === receptionHshGroup)) {
    personaConfig.groups.push({ id: receptionHshGroup, persona: "reception", property: "hsh" });
  }
  assert(getGroupPersona(eventsGroup) === "events", "events group resolves to events persona");
  assert(getGroupPersona(receptionGroup) === "reception", "reception group resolves to reception persona");
  assert(getGroupPersona(groupId) === "ops", "untagged group defaults to ops persona");

  const personaMembership = new MembershipCache({} as never);
  const joinEvent = (group: string, lid: string) =>
    ({
      event: "group.v2.participants",
      payload: { group: { id: group }, type: "join", participants: [{ id: lid }] },
    }) as never;
  const eventsOnly = "77700011122255@lid";
  const inBoth = "77700011122266@lid";
  const receptionOnly = "77700011122277@lid";
  const receptionAndOps = "77700011122288@lid";
  const twoReception = "77700011122299@lid";
  personaMembership.applyParticipantEvent(joinEvent(eventsGroup, eventsOnly));
  personaMembership.applyParticipantEvent(joinEvent(eventsGroup, inBoth));
  personaMembership.applyParticipantEvent(joinEvent(opsGroup, inBoth));
  personaMembership.applyParticipantEvent(joinEvent(receptionGroup, receptionOnly));
  personaMembership.applyParticipantEvent(joinEvent(receptionGroup, receptionAndOps));
  personaMembership.applyParticipantEvent(joinEvent(opsGroup, receptionAndOps));
  personaMembership.applyParticipantEvent(joinEvent(receptionGroup, twoReception));
  personaMembership.applyParticipantEvent(joinEvent(receptionHshGroup, twoReception));
  assert(personaMembership.getSenderPersona(eventsOnly) === "events", "events-only DM uses events");
  assert(personaMembership.getSenderPersona(inBoth) === "ops", "dual member DM uses ops (ops wins)");
  assert(personaMembership.getSenderPersona(receptionOnly) === "reception", "reception-only DM uses reception");
  assert(
    JSON.stringify(personaMembership.getSenderReceptionProperties(receptionOnly)) ===
      JSON.stringify(["crh"]),
    "reception-only DM allowed properties",
  );
  assert(personaMembership.getSenderPersona(receptionAndOps) === "ops", "ops wins over reception in DM");
  assert(
    JSON.stringify(personaMembership.getSenderReceptionProperties(twoReception)) ===
      JSON.stringify(["crh", "hsh"]),
    "two reception groups union properties",
  );
  assert(
    personaMembership.getSenderPersona("77700099999999@lid") === undefined,
    "unknown sender has no persona",
  );
}

// Persona agent options: events is web-only, sandboxed, and never reads MCP env
{
  const { buildAgentOptions, PERSONAS, EVENTS_TOOLS } = await import("../src/agent/personas.js");
  let mcpEnvCalls = 0;
  const inputs = (): Parameters<typeof buildAgentOptions>[1] => ({
    modelId: "composer-2.5",
    agentName: "smoke",
    repoRoot: "/repo",
    eventsSandboxDir: "/tmp/ronbot-events-smoke",
    mcpEntry: "/repo/ronbot-mcp/dist/index.js",
    mcpEnv: () => {
      mcpEnvCalls++;
      return { SMOKE_SECRET: "x" };
    },
  });

  const evOpts = buildAgentOptions("events", inputs());
  assert(mcpEnvCalls === 0, "events never reads MCP env");
  assert(!("mcpServers" in evOpts), "events has no mcpServers");
  assert(
    JSON.stringify(evOpts.tools) ===
      JSON.stringify(["webSearch", "webFetch", "generateImage", "mcp"]),
    "events tools: web, image generation, and mcp (custom send_image only)",
  );
  assert(JSON.stringify([...EVENTS_TOOLS]) === JSON.stringify(evOpts.tools), "EVENTS_TOOLS");
  for (const banned of ["shell", "read", "edit", "grep", "glob", "ls", "task", "delete"]) {
    assert(!(evOpts.tools ?? []).includes(banned), `events tools exclude ${banned}`);
  }
  assert(evOpts.local?.cwd === "/tmp/ronbot-events-smoke", "events cwd is the sandbox, not the repo");

  const opsOpts = buildAgentOptions("ops", inputs());
  assert(mcpEnvCalls === 1, "ops reads MCP env once");
  assert(opsOpts.local?.cwd === "/repo", "ops cwd is the repo");
  assert(
    JSON.stringify(opsOpts.tools) ===
      JSON.stringify(["read", "grep", "glob", "ls", "mcp", "generateImage", "webSearch", "webFetch"]),
    "ops tools: read-only source + mcp + images + web",
  );
  assert(opsOpts.mcpServers !== undefined && "ronbot-ops" in opsOpts.mcpServers, "ops has ronbot-ops MCP");

  const recOpts = buildAgentOptions("reception", inputs());
  assert(mcpEnvCalls === 2, "reception reads MCP env once");
  assert(recOpts.local?.cwd === "/repo", "reception cwd is the repo");
  assert(JSON.stringify(recOpts.tools) === JSON.stringify(opsOpts.tools), "reception tools match ops");
  assert(
    recOpts.mcpServers !== undefined && "ronbot-ops" in recOpts.mcpServers,
    "reception has ronbot-ops MCP",
  );

  assert(
    PERSONAS.ops.hostelContext && PERSONAS.reception.hostelContext && !PERSONAS.events.hostelContext,
    "hostel context for ops and reception",
  );
  assert(
    !/cloudbeds|mcp|ronbot-ops/i.test(PERSONAS.events.systemPrompt),
    "events prompt does not reference hostel tooling",
  );
  assert(PERSONAS.events.systemPrompt.includes("NO_REPLY"), "events prompt keeps silence contract");
  assert(
    PERSONAS.events.systemPrompt.includes(">95%"),
    "events prompt requires near-certainty on group follow-ups",
  );
  assert(
    PERSONAS.ops.systemPrompt.includes(">95%"),
    "ops prompt requires near-certainty on group follow-ups",
  );
  assert(
    PERSONAS.events.systemPrompt.includes("send_image") &&
      PERSONAS.events.systemPrompt.includes("generateImage"),
    "events prompt explains drawing and sending pictures",
  );
  assert(PERSONAS.ops.systemPrompt.includes("send_image"), "ops prompt covers send_image");
  assert(PERSONAS.reception.systemPrompt.includes("AllowedProperties"), "reception prompt requires AllowedProperties");
  assert(!/metabase/i.test(PERSONAS.reception.systemPrompt), "reception prompt omits Metabase");
  assert(
    PERSONAS.reception.systemPrompt.includes("get_availability"),
    "reception prompt keeps availability",
  );
}

// --- Image sending: send_image tool, validation, tracking, WAHA payload ---
{
  const {
    buildSendImageTool,
    extractGeneratedImagePath,
    GeneratedFiles,
    resolveOutboundImage,
    sniffImageMime,
  } = await import("../src/agent/sendImageTool.js");
  const { WahaClient } = await import("../src/waha/client.js");

  const PNG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4, 5, 6, 7, 8]);
  const dir = mkdtempSync(path.join(os.tmpdir(), "ronbot-img-smoke-"));
  try {
    assert(sniffImageMime(PNG) === "image/png", "sniff png");
    assert(sniffImageMime(Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0, 0])) === "image/jpeg", "sniff jpeg");
    assert(sniffImageMime(Buffer.from("GIF89a....")) === "image/gif", "sniff gif");
    assert(sniffImageMime(Buffer.from("RIFF\0\0\0\0WEBPVP8 ")) === "image/webp", "sniff webp");
    assert(sniffImageMime(Buffer.from("just some text")) === undefined, "sniff rejects text");

    // extractGeneratedImagePath: observed completed generateImage shape only.
    const doneEvent = {
      type: "tool_call",
      name: "generateImage",
      status: "completed",
      result: { status: "success", value: { filePath: "/x/sheep.jpg" } },
    };
    assert(extractGeneratedImagePath(doneEvent) === "/x/sheep.jpg", "extract generated path");
    assert(extractGeneratedImagePath({ ...doneEvent, status: "running" }) === undefined, "running ignored");
    assert(
      extractGeneratedImagePath({ ...doneEvent, result: { status: "error", value: {} } }) === undefined,
      "failed generateImage ignored",
    );
    assert(extractGeneratedImagePath({ ...doneEvent, name: "shell" }) === undefined, "other tools ignored");
    assert(extractGeneratedImagePath(null) === undefined, "null event ignored");

    // Validation
    const good = path.join(dir, "sheep.png");
    writeFileSync(good, PNG);
    const generated = new GeneratedFiles();
    await generated.add(good);
    const allowed = (real: string) => generated.has(real);

    const ok = await resolveOutboundImage(good, allowed);
    assert(ok.ok && ok.image.mimeType === "image/png", "tracked png is accepted");
    assert(
      ok.ok && Buffer.from(ok.image.data, "base64").equals(PNG) && ok.image.filename === "sheep.png",
      "image bytes and filename preserved",
    );

    const bad = async (p: unknown, isAllowed = allowed, max?: number) =>
      (await resolveOutboundImage(p, isAllowed, max)).ok === false;

    assert(await bad("sheep.png"), "relative path rejected");
    assert(await bad(undefined), "missing path rejected");
    assert(await bad(path.join(dir, "missing.png")), "missing file rejected");

    const untracked = path.join(dir, "other.png");
    writeFileSync(untracked, PNG);
    assert(await bad(untracked), "untracked file rejected");
    assert(await bad(path.join(dir, "..", path.basename(dir), "other.png")), "traversal to untracked rejected");

    const link = path.join(dir, "link.png");
    symlinkSync(untracked, link);
    assert(await bad(link), "symlink to untracked file rejected");
    const linkToGood = path.join(dir, "link-good.png");
    symlinkSync(good, linkToGood);
    assert(!(await bad(linkToGood)), "symlink to tracked file resolves to the tracked file");

    const wrongExt = path.join(dir, "data.txt");
    writeFileSync(wrongExt, PNG);
    await generated.add(wrongExt);
    assert(await bad(wrongExt), "non-image extension rejected even if tracked");

    const fake = path.join(dir, "fake.png");
    writeFileSync(fake, "not really a png");
    await generated.add(fake);
    assert(await bad(fake), "text renamed .png rejected by magic bytes");

    const empty = path.join(dir, "empty.png");
    writeFileSync(empty, "");
    await generated.add(empty);
    assert(await bad(empty), "empty file rejected");
    assert(await bad(good, allowed, 4), "oversize file rejected");

    // GeneratedFiles pruning: per-chat cap and TTL delete only tracked files.
    {
      let t = 0;
      const gf = new GeneratedFiles(1000, 2, () => t);
      const mk = (name: string) => {
        const p = path.join(dir, name);
        writeFileSync(p, PNG);
        return p;
      };
      const f1 = mk("p1.png");
      const f2 = mk("p2.png");
      const f3 = mk("p3.png");
      const bystander = mk("bystander.png");
      await gf.add(f1);
      t = 10;
      await gf.add(f2);
      t = 20;
      await gf.add(f3);
      assert(gf.size() === 2 && !existsSync(f1) && existsSync(f2) && existsSync(f3), "overflow evicts and deletes oldest");
      t = 5000;
      await gf.add(mk("p4.png"));
      assert(!existsSync(f2) && !existsSync(f3), "expired files are deleted");
      assert(existsSync(bystander), "untracked files are never deleted");
    }

    // Tool: bound sender, per-turn cap, audit-safe errors
    {
      const sent: Array<{ filename: string; caption?: string; mimeType: string }> = [];
      let failNext = false;
      const tools = buildSendImageTool({
        generated,
        waitMs: 0,
        maxPerTurn: 2,
        send: async (image) => {
          if (failNext) {
            failNext = false;
            throw new Error("boom");
          }
          sent.push(image);
          return "msg-1";
        },
      });
      assert(Object.keys(tools).join() === "send_image", "only send_image is exposed");
      const exec = async (args: Record<string, string>) =>
        (await tools.send_image.execute(args, {} as never)) as {
          isError?: boolean;
          content: Array<{ text: string }>;
        };
      const props = (tools.send_image.inputSchema as { properties: Record<string, unknown> }).properties;
      assert(!("chatId" in props) && !("to" in props), "model cannot choose a recipient");

      const r1 = await exec({ path: good, caption: "x".repeat(900) });
      assert(!r1.isError && sent.length === 1, "first send succeeds");
      assert(sent[0].caption?.length === 500, "caption capped at 500 chars");
      const rUntracked = await exec({ path: untracked });
      assert(rUntracked.isError === true && sent.length === 1, "untracked path refused, nothing sent");
      failNext = true;
      const rFail = await exec({ path: good });
      assert(rFail.isError === true && sent.length === 1, "send failure reported as error");
      assert(!/boom/.test(rFail.content[0].text), "internal error text is not leaked to the model");
      const r2 = await exec({ path: good });
      assert(!r2.isError && sent.length === 2, "failed sends do not count toward the cap");
      const r3 = await exec({ path: good });
      assert(r3.isError === true && sent.length === 2, "per-turn cap enforced");
    }

    // WahaClient.sendImage payload
    {
      const realFetch = globalThis.fetch;
      let captured: { url: string; init: RequestInit } | undefined;
      let status = 200;
      globalThis.fetch = (async (url: string, init: RequestInit) => {
        captured = { url, init };
        return new Response(JSON.stringify({ id: "true_123@c.us_ABC" }), { status });
      }) as typeof fetch;
      try {
        const waha = new WahaClient("http://waha.test", "key123", "default");
        const id = await waha.sendImage("447700900001@s.whatsapp.net", {
          data: "QUJD",
          mimeType: "image/png",
          filename: "a.png",
          caption: "hi",
        });
        assert(id === "true_123@c.us_ABC", "sendImage returns the message id");
        assert(captured?.url === "http://waha.test/api/sendImage", "sendImage endpoint");
        const body = JSON.parse(String(captured?.init.body));
        assert(
          body.session === "default" &&
            body.chatId === "447700900001@c.us" &&
            body.caption === "hi" &&
            body.file.mimetype === "image/png" &&
            body.file.filename === "a.png" &&
            body.file.data === "QUJD",
          "sendImage payload shape",
        );
        assert(
          (captured?.init.headers as Record<string, string>)["X-Api-Key"] === "key123",
          "sendImage sends the API key",
        );
        status = 500;
        let threw = false;
        try {
          await waha.sendImage("1@c.us", { data: "QUJD", mimeType: "image/png", filename: "a.png" });
        } catch (err) {
          threw = /WAHA sendImage 500/.test(String(err));
        }
        assert(threw, "sendImage throws on non-2xx");
      } finally {
        globalThis.fetch = realFetch;
      }
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

// Outbound mentions: known tags become real mentions, bare known ids rewritten, bot id → ronbot
{
  const { prepareOutboundText, digitsFromJid } = await import("../src/outboundMentions.js");
  const known = new Map([["11122233344455", "11122233344455@lid"]]);
  const resolve = (d: string) => known.get(d);

  const a = prepareOutboundText("My bad @11122233344455 — payroll ate your ping", resolve);
  assert(a.text === "My bad @11122233344455 — payroll ate your ping", "known tag stays in text");
  assert(
    a.mentions.length === 1 && a.mentions[0] === "11122233344455@lid",
    "known tag becomes a mention jid",
  );
  assert(a.unresolved.length === 0 && a.rewritten.length === 0, "proper @tag needs no rewrite");

  const dup = prepareOutboundText("@11122233344455 and again @11122233344455", resolve);
  assert(dup.mentions.length === 1, "duplicate tags dedupe to one mention");

  const bot = prepareOutboundText("speedrun mode @99900011122233 all day", resolve);
  assert(
    bot.text === "speedrun mode ronbot all day" && bot.mentions.length === 0 && bot.unresolved.length === 0,
    "bot id → ronbot",
  );
  assert(
    prepareOutboundText("99900011122233@lid — hey", resolve).text === "ronbot — hey",
    "bot digits@lid → ronbot",
  );

  // Bare known-member digits (and digits@lid) are rewritten to @tags + mentions
  const bare = prepareOutboundText("11122233344455 — OF COURSE I'm proud", resolve);
  assert(
    bare.text === "@11122233344455 — OF COURSE I'm proud" &&
      bare.mentions.length === 1 &&
      bare.rewritten.length === 1 &&
      bare.rewritten[0] === "11122233344455",
    "bare known id rewritten to @tag",
  );
  const jidForm = prepareOutboundText("hey 11122233344455@lid", resolve);
  assert(
    jidForm.text === "hey @11122233344455" && jidForm.mentions.length === 1 && jidForm.rewritten.length === 1,
    "digits@lid rewritten to @tag",
  );

  // Unknown ids are deliberately left raw (visible for debugging) and reported
  const unknown = prepareOutboundText("hello @55566677788899, welcome @55566677788899", resolve);
  assert(
    unknown.text === "hello @55566677788899, welcome @55566677788899" &&
      unknown.mentions.length === 0 &&
      unknown.unresolved.length === 1 &&
      unknown.unresolved[0] === "55566677788899",
    "unknown tag stays raw and is reported once",
  );
  assert(
    prepareOutboundText("hello 55566677788899", resolve).text === "hello 55566677788899",
    "unknown bare digits left alone",
  );

  const mixed = prepareOutboundText("@11122233344455 meet @55566677788899", resolve);
  assert(
    mixed.mentions.length === 1 && mixed.unresolved.length === 1,
    "mixed known and unknown tags are split correctly",
  );

  const none = prepareOutboundText("no tags @ronbot here 12345", resolve);
  assert(
    none.text === "no tags @ronbot here 12345" &&
      none.mentions.length === 0 &&
      none.unresolved.length === 0 &&
      none.rewritten.length === 0,
    "other text untouched",
  );

  assert(digitsFromJid("11122233344455@lid") === "11122233344455", "digitsFromJid strips @lid");
  assert(digitsFromJid("447700900001@c.us") === "447700900001", "digitsFromJid strips @c.us");


  // MembershipCache.resolveMentionJid: LID first, then phone, else undefined
  const mc = new MembershipCache({} as never);
  (mc as unknown as { members: Set<string> }).members = new Set([
    "11122233344455@lid",
    "447700900001@c.us",
  ]);
  assert(mc.resolveMentionJid("11122233344455") === "11122233344455@lid", "resolve LID member");
  assert(mc.resolveMentionJid("447700900001") === "447700900001@c.us", "resolve phone member");
  assert(mc.resolveMentionJid("99999999999") === undefined, "unknown digits do not resolve");

  // WahaClient.sendText payload: mentions only when provided
  const { WahaClient } = await import("../src/waha/client.js");
  const realFetch = globalThis.fetch;
  let body: Record<string, unknown> = {};
  globalThis.fetch = (async (_url: string, init: RequestInit) => {
    body = JSON.parse(String(init.body));
    return new Response(JSON.stringify({ id: "msg1" }), { status: 200 });
  }) as typeof fetch;
  try {
    const waha = new WahaClient("http://waha.test", "key123", "default");
    await waha.sendText("120363999999999999@g.us", "hi @11122233344455", ["11122233344455@lid"]);
    assert(
      Array.isArray(body.mentions) && (body.mentions as string[])[0] === "11122233344455@lid",
      "sendText sends mentions",
    );
    await waha.sendText("120363999999999999@g.us", "hi");
    assert(!("mentions" in body), "sendText omits mentions when none");
  } finally {
    globalThis.fetch = realFetch;
  }
}

console.log("smoke-triggers: ok");
