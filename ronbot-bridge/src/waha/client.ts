import { config, normalizeJid } from "../env.js";
import type { WahaMessagePayload } from "./types.js";

/** Max inbound image size passed to Cursor (bytes). */
export const MAX_MEDIA_BYTES = 8 * 1024 * 1024;

const HISTORY_TIMEOUT_MS = 5000;

export interface DownloadedImage {
  data: string;
  mimeType: string;
}

/** Image bytes (base64) ready to send to a chat. */
export interface OutboundImage {
  data: string;
  mimeType: string;
  filename: string;
  caption?: string;
}

export class WahaClient {
  constructor(
    private readonly baseUrl = config.wahaBaseUrl,
    private readonly apiKey = config.wahaApiKey,
    private readonly session = config.wahaSession,
  ) {}

  private headers(): HeadersInit {
    const h: Record<string, string> = { "Content-Type": "application/json" };
    if (this.apiKey) h["X-Api-Key"] = this.apiKey;
    return h;
  }

  private mediaHeaders(): HeadersInit {
    const h: Record<string, string> = {};
    if (this.apiKey) h["X-Api-Key"] = this.apiKey;
    return h;
  }

  /**
   * Download image bytes from a WAHA media URL.
   * Rewrites localhost hosts to WAHA_BASE_URL so Docker bridge → waha works.
   */
  async downloadMedia(
    url: string,
    fallbackMimeType = "image/jpeg",
  ): Promise<DownloadedImage> {
    const resolved = rewriteMediaUrl(url, this.baseUrl);
    const res = await fetch(resolved, { headers: this.mediaHeaders() });
    if (!res.ok) {
      const body = await res.text().catch(() => "");
      throw new Error(`WAHA media download ${res.status}: ${body.slice(0, 200)}`);
    }

    const lenHeader = res.headers.get("content-length");
    if (lenHeader) {
      const n = Number(lenHeader);
      if (Number.isFinite(n) && n > MAX_MEDIA_BYTES) {
        throw new Error(`Image too large (${n} bytes; max ${MAX_MEDIA_BYTES})`);
      }
    }

    const buf = Buffer.from(await res.arrayBuffer());
    if (buf.byteLength > MAX_MEDIA_BYTES) {
      throw new Error(
        `Image too large (${buf.byteLength} bytes; max ${MAX_MEDIA_BYTES})`,
      );
    }
    if (buf.byteLength === 0) {
      throw new Error("WAHA media download returned empty body");
    }

    const headerMime = res.headers.get("content-type")?.split(";")[0]?.trim();
    const mimeType =
      headerMime && headerMime.startsWith("image/")
        ? headerMime === "image/jpg"
          ? "image/jpeg"
          : headerMime
        : fallbackMimeType;

    return { data: buf.toString("base64"), mimeType };
  }

  /** Returns WAHA message id when the API includes one (for reply-to follow-ups). */
  /** `mentions`: JIDs of participants whose `@<digits>` token appears in `text` (real WhatsApp tags). */
  async sendText(
    chatId: string,
    text: string,
    mentions: string[] = [],
  ): Promise<string | undefined> {
    const res = await fetch(`${this.baseUrl}/api/sendText`, {
      method: "POST",
      headers: this.headers(),
      body: JSON.stringify({
        session: this.session,
        chatId: normalizeJid(chatId),
        text,
        ...(mentions.length > 0 ? { mentions } : {}),
      }),
    });
    if (!res.ok) {
      const body = await res.text().catch(() => "");
      throw new Error(`WAHA sendText ${res.status}: ${body.slice(0, 500)}`);
    }
    try {
      const data = (await res.json()) as { id?: string; key?: { id?: string } };
      return data.id ?? data.key?.id;
    } catch {
      return undefined;
    }
  }

  /**
   * Send an image (base64) to a chat. Returns the WAHA message id when available.
   * WAHA `file` accepts `data` (base64) or `url`; we only ever send bytes we validated.
   */
  async sendImage(chatId: string, image: OutboundImage): Promise<string | undefined> {
    const res = await fetch(`${this.baseUrl}/api/sendImage`, {
      method: "POST",
      headers: this.headers(),
      body: JSON.stringify({
        session: this.session,
        chatId: normalizeJid(chatId),
        file: {
          mimetype: image.mimeType,
          filename: image.filename,
          data: image.data,
        },
        ...(image.caption ? { caption: image.caption } : {}),
      }),
    });
    if (!res.ok) {
      const body = await res.text().catch(() => "");
      throw new Error(`WAHA sendImage ${res.status}: ${body.slice(0, 500)}`);
    }
    try {
      const data = (await res.json()) as { id?: string; key?: { id?: string } };
      return data.id ?? data.key?.id;
    } catch {
      return undefined;
    }
  }

  /** Best-effort recent chat history (any order). Returns [] on failure so replies are never blocked. */
  async getChatMessages(chatId: string, limit: number): Promise<WahaMessagePayload[]> {
    const session = encodeURIComponent(this.session);
    const id = encodeURIComponent(normalizeJid(chatId));
    const url = `${this.baseUrl}/api/${session}/chats/${id}/messages?limit=${limit}&downloadMedia=false`;
    try {
      const res = await fetch(url, {
        headers: this.headers(),
        signal: AbortSignal.timeout(HISTORY_TIMEOUT_MS),
      });
      if (!res.ok) {
        const body = await res.text().catch(() => "");
        console.warn(`WAHA chat messages ${res.status} for ${chatId}: ${body.slice(0, 200)}`);
        return [];
      }
      const data = (await res.json()) as unknown;
      return Array.isArray(data) ? (data as WahaMessagePayload[]) : [];
    } catch (err) {
      console.warn(`WAHA chat messages failed for ${chatId}`, err);
      return [];
    }
  }

  /** Best-effort: show "typing…" in the chat. Failures are ignored. */
  async startTyping(chatId: string): Promise<void> {
    try {
      const res = await fetch(`${this.baseUrl}/api/startTyping`, {
        method: "POST",
        headers: this.headers(),
        body: JSON.stringify({
          session: this.session,
          chatId: normalizeJid(chatId),
        }),
      });
      if (!res.ok) {
        const body = await res.text().catch(() => "");
        console.warn(`WAHA startTyping ${res.status}: ${body.slice(0, 200)}`);
      }
    } catch (err) {
      console.warn("WAHA startTyping failed", err);
    }
  }

  /** Best-effort: clear typing presence. Failures are ignored. */
  async stopTyping(chatId: string): Promise<void> {
    try {
      const res = await fetch(`${this.baseUrl}/api/stopTyping`, {
        method: "POST",
        headers: this.headers(),
        body: JSON.stringify({
          session: this.session,
          chatId: normalizeJid(chatId),
        }),
      });
      if (!res.ok) {
        const body = await res.text().catch(() => "");
        console.warn(`WAHA stopTyping ${res.status}: ${body.slice(0, 200)}`);
      }
    } catch (err) {
      console.warn("WAHA stopTyping failed", err);
    }
  }

  /** Session `me` identities (phone + LID) for mention matching. */
  async getSessionMe(): Promise<{ id?: string; lid?: string; pushName?: string } | null> {
    const session = encodeURIComponent(this.session);
    const urls = [
      `${this.baseUrl}/api/sessions/${session}`,
      `${this.baseUrl}/api/sessions?all=true`,
    ];
    for (const url of urls) {
      try {
        const res = await fetch(url, { headers: this.headers() });
        if (!res.ok) continue;
        const data = (await res.json()) as unknown;
        const me = pickSessionMe(data, this.session);
        if (me) return me;
      } catch {
        // try next
      }
    }
    return null;
  }

  /** Current session status (WORKING, STARTING, FAILED, STOPPED, SCAN_QR_CODE). Throws if WAHA is unreachable. */
  async getSessionStatus(): Promise<{ status: string; detail?: string }> {
    const res = await fetch(
      `${this.baseUrl}/api/sessions/${encodeURIComponent(this.session)}`,
      { headers: this.headers() },
    );
    if (res.status === 404) return { status: "MISSING", detail: "session not found in WAHA" };
    if (!res.ok) {
      const body = await res.text().catch(() => "");
      throw new Error(`WAHA session status ${res.status}: ${body.slice(0, 200)}`);
    }
    const data = (await res.json()) as { status?: unknown };
    return { status: typeof data.status === "string" ? data.status : "UNKNOWN" };
  }

  /** One entry per participant: every identity WAHA gave for them (LID and/or phone). */
  async getGroupParticipants(groupId: string): Promise<string[][]> {
    const id = encodeURIComponent(normalizeJid(groupId));
    const session = encodeURIComponent(this.session);
    const urls = [
      `${this.baseUrl}/api/${session}/groups/${id}/participants/v2`,
      `${this.baseUrl}/api/${session}/groups/${id}/participants`,
      // Fallback: full group object often embeds participants
      `${this.baseUrl}/api/${session}/groups/${id}`,
    ];
    let lastErr: Error | undefined;
    for (const url of urls) {
      try {
        const res = await fetch(url, { headers: this.headers() });
        if (!res.ok) {
          const body = await res.text().catch(() => "");
          lastErr = new Error(
            `WAHA participants ${res.status} for ${groupId}: ${body.slice(0, 200)}`,
          );
          continue;
        }
        const data = (await res.json()) as unknown;
        const groups = extractParticipantIdentityGroups(data).map((ids) => [
          ...new Set(ids.map(normalizeJid)),
        ]);
        if (groups.length > 0) return groups;
        lastErr = new Error(`WAHA participants empty for ${groupId} via ${url}`);
      } catch (err) {
        lastErr = err instanceof Error ? err : new Error(String(err));
      }
    }
    throw lastErr ?? new Error(`Failed to load participants for ${groupId}`);
  }
}

/**
 * Collect every usable identity for a participant.
 * Modern WAHA/NOWEB often returns `@lid` as `id` and the phone as `pn` / `phoneNumber`.
 * DM ACL needs both so senders match whether webhook uses LID or @c.us.
 */
export function extractParticipantIds(data: unknown): string[] {
  return extractParticipantIdentityGroups(data).flat();
}

/** Same as `extractParticipantIds`, but keeps each participant's ids (LID + phone) together. */
export function extractParticipantIdentityGroups(data: unknown): string[][] {
  if (Array.isArray(data)) {
    return data
      .map((item) => extractOneParticipant(item))
      .filter((ids) => ids.length > 0);
  }
  if (data && typeof data === "object") {
    const o = data as Record<string, unknown>;
    if (Array.isArray(o.participants)) return extractParticipantIdentityGroups(o.participants);
    if (Array.isArray(o.data)) return extractParticipantIdentityGroups(o.data);
  }
  return [];
}

function extractOneParticipant(item: unknown): string[] {
  if (typeof item === "string") return [item];
  if (!item || typeof item !== "object") return [];
  const o = item as Record<string, unknown>;
  const ids: string[] = [];
  for (const key of ["id", "jid", "participant", "pn", "phoneNumber", "phone"]) {
    const v = o[key];
    if (typeof v === "string" && v.trim()) ids.push(v.trim());
  }
  return ids;
}

/** Point media URLs at the reachable WAHA base (Docker service name). */
export function rewriteMediaUrl(mediaUrl: string, wahaBaseUrl: string): string {
  let parsed: URL;
  try {
    parsed = new URL(mediaUrl);
  } catch {
    // Relative path — join onto base
    return new URL(mediaUrl.replace(/^\//, ""), wahaBaseUrl.endsWith("/") ? wahaBaseUrl : `${wahaBaseUrl}/`).href;
  }

  const host = parsed.hostname;
  if (host === "localhost" || host === "127.0.0.1" || host === "0.0.0.0") {
    const base = new URL(wahaBaseUrl);
    parsed.protocol = base.protocol;
    parsed.host = base.host;
  }
  return parsed.href;
}

function pickSessionMe(
  data: unknown,
  sessionName: string,
): { id?: string; lid?: string; pushName?: string } | null {
  const asMe = (v: unknown) => {
    if (!v || typeof v !== "object") return null;
    const me = v as Record<string, unknown>;
    const id = typeof me.id === "string" ? me.id : undefined;
    const lid = typeof me.lid === "string" ? me.lid : undefined;
    const pushName = typeof me.pushName === "string" ? me.pushName : undefined;
    if (!id && !lid) return null;
    return { id, lid, pushName };
  };

  if (Array.isArray(data)) {
    const match =
      data.find(
        (s) =>
          s &&
          typeof s === "object" &&
          (s as { name?: string }).name === sessionName,
      ) ?? data[0];
    if (match && typeof match === "object") {
      return asMe((match as { me?: unknown }).me);
    }
    return null;
  }

  if (data && typeof data === "object") {
    const o = data as { me?: unknown; name?: string };
    return asMe(o.me);
  }
  return null;
}
