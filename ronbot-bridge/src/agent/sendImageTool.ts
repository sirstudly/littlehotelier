import { promises as fs } from "node:fs";
import path from "node:path";
import type { SDKCustomTool, SDKCustomToolResult, SDKJsonValue } from "@cursor/sdk";
import { MAX_MEDIA_BYTES, type OutboundImage } from "../waha/client.js";

/** Generated files stay sendable (and on disk) this long, then are deleted. */
export const GENERATED_FILE_TTL_MS = 24 * 60 * 60 * 1000;
/** Newest N generated files per chat stay tracked; older ones are deleted. */
export const MAX_TRACKED_FILES = 20;
/** Images the model may send in one turn. */
export const MAX_IMAGES_PER_TURN = 3;
/** How long send_image waits for the stream to report a just-generated file. */
export const WAIT_FOR_GENERATED_MS = 1500;
const MAX_CAPTION_CHARS = 500;

const EXT_ALLOWED = new Set([".png", ".jpg", ".jpeg", ".webp", ".gif"]);

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/** Image type from magic bytes, or undefined when the content is not a supported image. */
export function sniffImageMime(buf: Buffer): string | undefined {
  if (
    buf.length >= 8 &&
    buf[0] === 0x89 &&
    buf[1] === 0x50 &&
    buf[2] === 0x4e &&
    buf[3] === 0x47 &&
    buf[4] === 0x0d &&
    buf[5] === 0x0a &&
    buf[6] === 0x1a &&
    buf[7] === 0x0a
  ) {
    return "image/png";
  }
  if (buf.length >= 3 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) {
    return "image/jpeg";
  }
  const head6 = buf.subarray(0, 6).toString("latin1");
  if (head6 === "GIF87a" || head6 === "GIF89a") return "image/gif";
  if (
    buf.length >= 12 &&
    buf.subarray(0, 4).toString("latin1") === "RIFF" &&
    buf.subarray(8, 12).toString("latin1") === "WEBP"
  ) {
    return "image/webp";
  }
  return undefined;
}

/**
 * Files created by the agent's own `generateImage` tool during this chat.
 * `send_image` may only send these exact files (by real path), so the model can
 * never send an arbitrary file it did not just draw. Expired and overflowing
 * entries are deleted from disk; only tracked files are ever removed.
 */
export class GeneratedFiles {
  private readonly files = new Map<string, number>();

  constructor(
    private readonly ttlMs = GENERATED_FILE_TTL_MS,
    private readonly maxFiles = MAX_TRACKED_FILES,
    private readonly now: () => number = Date.now,
  ) {}

  async add(filePath: string): Promise<void> {
    let real: string;
    try {
      real = await fs.realpath(filePath);
    } catch {
      return; // file is not there; nothing to track
    }
    this.files.delete(real); // re-insert as newest
    this.files.set(real, this.now());
    await this.prune();
  }

  has(realPath: string): boolean {
    const at = this.files.get(realPath);
    return at !== undefined && this.now() - at <= this.ttlMs;
  }

  /** Resolves true as soon as `realPath` is tracked, or false after `waitMs`. */
  async waitFor(realPath: string, waitMs: number): Promise<boolean> {
    const deadline = this.now() + waitMs;
    for (;;) {
      if (this.has(realPath)) return true;
      if (this.now() >= deadline) return false;
      await sleep(100);
    }
  }

  size(): number {
    return this.files.size;
  }

  private async prune(): Promise<void> {
    const drop: string[] = [];
    for (const [file, at] of this.files) {
      if (this.now() - at > this.ttlMs) drop.push(file);
    }
    let live = this.files.size - drop.length;
    for (const file of this.files.keys()) {
      if (live <= this.maxFiles) break;
      if (!drop.includes(file)) {
        drop.push(file);
        live--;
      }
    }
    for (const file of drop) {
      this.files.delete(file);
      await fs.rm(file, { force: true }).catch(() => undefined);
    }
  }
}

/**
 * Pull the saved file path out of a completed `generateImage` stream event.
 * Observed shape: { type: "tool_call", name: "generateImage", status: "completed",
 * result: { status: "success", value: { filePath } } }.
 */
export function extractGeneratedImagePath(event: unknown): string | undefined {
  const e = event as {
    type?: unknown;
    name?: unknown;
    status?: unknown;
    result?: { status?: unknown; value?: { filePath?: unknown } };
  } | null;
  if (!e || e.type !== "tool_call" || e.name !== "generateImage") return undefined;
  if (e.status !== "completed" || e.result?.status !== "success") return undefined;
  const filePath = e.result.value?.filePath;
  return typeof filePath === "string" && filePath.trim() ? filePath : undefined;
}

export type ResolvedImage =
  | { ok: true; image: OutboundImage }
  | { ok: false; error: string };

/**
 * Validate a model-supplied path and load it for sending. Never throws.
 * Rules: absolute path; real path must be a file generated this chat
 * (`isAllowed`); image extension; non-empty, within size cap; magic bytes
 * must be a supported image (the sniffed type wins over the extension).
 */
export async function resolveOutboundImage(
  requestedPath: unknown,
  isAllowed: (realPath: string) => boolean | Promise<boolean>,
  maxBytes = MAX_MEDIA_BYTES,
): Promise<ResolvedImage> {
  if (typeof requestedPath !== "string" || !requestedPath.trim()) {
    return { ok: false, error: "path is required" };
  }
  const requested = requestedPath.trim();
  if (!path.isAbsolute(requested)) {
    return {
      ok: false,
      error: "path must be the absolute filePath returned by generateImage",
    };
  }
  let real: string;
  try {
    real = await fs.realpath(requested);
  } catch {
    return { ok: false, error: "file not found" };
  }
  if (!(await isAllowed(real))) {
    return {
      ok: false,
      error:
        "only images created with generateImage in this chat can be sent (or the file expired); generate it again",
    };
  }
  if (!EXT_ALLOWED.has(path.extname(real).toLowerCase())) {
    return { ok: false, error: "unsupported file type (png, jpg, webp or gif only)" };
  }
  const stat = await fs.stat(real).catch(() => undefined);
  if (!stat?.isFile()) return { ok: false, error: "not a regular file" };
  if (stat.size === 0) return { ok: false, error: "image file is empty" };
  if (stat.size > maxBytes) {
    return { ok: false, error: `image too large (${stat.size} bytes; max ${maxBytes})` };
  }
  const buf = await fs.readFile(real);
  const mimeType = sniffImageMime(buf);
  if (!mimeType) return { ok: false, error: "file content is not a supported image" };
  return {
    ok: true,
    image: { data: buf.toString("base64"), mimeType, filename: path.basename(real) },
  };
}

function textResult(text: string, isError = false): SDKCustomToolResult {
  return { content: [{ type: "text", text }], isError };
}

export interface SendImageToolOptions {
  /** Files `generateImage` produced for this chat (shared across turns). */
  generated: GeneratedFiles;
  /** Send to the chat that triggered this turn; the model never chooses the recipient. */
  send: (image: OutboundImage) => Promise<string | undefined>;
  maxPerTurn?: number;
  /** How long to wait for the stream to report a just-generated file. */
  waitMs?: number;
  /** Short label for the audit log, e.g. `persona=events chat=...@g.us`. */
  label?: string;
}

/** Build the per-turn `send_image` custom tool (call once per `agent.send`). */
export function buildSendImageTool(
  options: SendImageToolOptions,
): Record<string, SDKCustomTool> {
  const maxPerTurn = options.maxPerTurn ?? MAX_IMAGES_PER_TURN;
  const waitMs = options.waitMs ?? WAIT_FOR_GENERATED_MS;
  let sent = 0;

  const sendImage: SDKCustomTool = {
    description:
      "Send an image to the current WhatsApp chat. Only images you created with generateImage in this chat can be sent: " +
      "pass the exact absolute filePath that generateImage returned, plus an optional short caption.",
    inputSchema: {
      type: "object",
      properties: {
        path: {
          type: "string",
          description: "Absolute filePath returned by generateImage",
        },
        caption: { type: "string", description: "Optional short caption" },
      },
      required: ["path"],
    },
    execute: async (args: Record<string, SDKJsonValue>) => {
      if (sent >= maxPerTurn) {
        return textResult(
          `Image limit reached (max ${maxPerTurn} per message). Tell the user instead of sending more.`,
          true,
        );
      }
      const resolved = await resolveOutboundImage(args.path, (real) =>
        options.generated.waitFor(real, waitMs),
      );
      if (!resolved.ok) {
        console.warn(`send_image refused ${options.label ?? ""}: ${resolved.error}`);
        return textResult(`Could not send the image: ${resolved.error}.`, true);
      }
      const caption =
        typeof args.caption === "string" && args.caption.trim()
          ? args.caption.trim().slice(0, MAX_CAPTION_CHARS)
          : undefined;
      try {
        await options.send({ ...resolved.image, ...(caption ? { caption } : {}) });
      } catch (err) {
        console.error(`send_image failed ${options.label ?? ""}`, err);
        return textResult("Could not send the image: WhatsApp send failed. Try again later.", true);
      }
      sent++;
      console.log(
        `send_image ok ${options.label ?? ""} file=${resolved.image.filename} bytes=${Buffer.byteLength(resolved.image.data, "base64")}`,
      );
      return textResult("Image sent to the chat.");
    },
  };
  return { send_image: sendImage };
}
