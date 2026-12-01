#!/usr/bin/env node
// preToolUse hook for the ronbot-bridge `ops` agent: keep file tools (read/grep/glob/ls)
// inside the repo checkout and away from secret paths. Fails closed.
//
// Active only when RONBOT_OPS_GUARD_ROOT is set (the bridge sets it before creating the
// agent), so it never interferes with interactive Cursor sessions in this repo.
// Optional RONBOT_OPS_GUARD_EXTRA_ROOTS: path-delimited extra readable roots.
//
// Protocol: JSON event on stdin; reply {"permission":"allow"|"deny","user_message":...}.
import { realpathSync } from "node:fs";
import os from "node:os";
import path from "node:path";

const guardRoot = process.env.RONBOT_OPS_GUARD_ROOT;

function reply(permission, userMessage) {
  process.stdout.write(
    JSON.stringify(userMessage ? { permission, user_message: userMessage } : { permission }),
  );
  process.exit(0);
}

if (!guardRoot) reply("allow");

const real = (p) => {
  try {
    return realpathSync(p);
  } catch {
    return path.resolve(p); // not there (yet): fall back to the lexical path
  }
};

const roots = [guardRoot, ...(process.env.RONBOT_OPS_GUARD_EXTRA_ROOTS ?? "").split(path.delimiter)]
  .filter(Boolean)
  .map(real);
const primaryRoot = roots[0];

// Tools with no file-path arguments worth checking.
const SKIP_TOOLS = /^(websearch|webfetch|generateimage)$/i;
// Argument names that carry file system paths or globs.
const PATH_KEY = /(^|_)(path|paths|file|files|dir|dirs|directory|directories|target|glob|globs|include|cwd)(_|$)|filepath|targetdirectory|targetfile|globpattern/i;

const SECRET_PATTERNS = [
  /(^|\/)\.env(\.(?!example$)[^/]*)?$/i,
  /(^|\/)(credentials|chromeprofile|config)(\/|$)/i,
  /(^|\/)\.cursor\/mcp\.json$/i,
  /\.credentials-notes$/i,
  /\.(pem|key|p12|jks|har|cookies?)$/i,
  /cookie/i,
  /gcp-service-account/i,
  /(^|\/)\.git\/config$/i,
];

// generateImage saves into <home>/.cursor/projects/<workspace-slug>/assets/ and that
// internal write goes through this hook too. Allow that folder only (it holds nothing but
// generated images); the rest of ~/.cursor (auth, stores) stays off limits.
const projectsDir = path.join(os.homedir(), ".cursor", "projects");
const isGeneratedAsset = (abs) => {
  const rel = path.relative(real(projectsDir), abs).split(path.sep);
  return rel.length >= 3 && rel[0] !== ".." && !path.isAbsolute(rel[0]) && rel[1] === "assets" && !rel.includes("..");
};

const hasGlob = (s) => /[*?[\]{}]/.test(s);

function collectPaths(value, key, out) {
  if (typeof value === "string") {
    if (PATH_KEY.test(key)) out.push(value);
  } else if (Array.isArray(value)) {
    for (const v of value) collectPaths(v, key, out);
  } else if (value && typeof value === "object") {
    for (const [k, v] of Object.entries(value)) collectPaths(v, k, out);
  }
}

function check(raw, cwd) {
  const input = raw.trim();
  if (!input) return null;
  // Static part of a glob (up to the first wildcard segment) must still be inside the root.
  let candidate = input;
  if (hasGlob(candidate)) {
    const segs = candidate.split("/");
    const staticSegs = [];
    for (const seg of segs) {
      if (hasGlob(seg)) break;
      staticSegs.push(seg);
    }
    candidate = staticSegs.join("/") || (candidate.startsWith("/") ? "/" : ".");
  }
  if (candidate.startsWith("~")) return `path ${raw} is outside the workspace`;
  const abs = real(path.isAbsolute(candidate) ? candidate : path.join(cwd, candidate));
  const inside =
    roots.some((r) => abs === r || abs.startsWith(r + path.sep)) || isGeneratedAsset(abs);
  if (!inside) return `path ${raw} is outside the workspace`;
  const rel = path.relative(primaryRoot, abs).split(path.sep).join("/");
  const probe = [rel, input.split(path.sep).join("/")];
  if (SECRET_PATTERNS.some((re) => probe.some((p) => re.test(p)))) {
    return `path ${raw} is restricted`;
  }
  // `**/.env` style globs: the static part is the root, so scan the whole pattern too.
  return null;
}

let raw = "";
process.stdin.setEncoding("utf8");
process.stdin.on("data", (c) => (raw += c));
process.stdin.on("end", () => {
  try {
    const event = JSON.parse(raw || "{}");
    const toolName = String(event.tool_name ?? "");
    if (toolName.startsWith("MCP:") || SKIP_TOOLS.test(toolName)) reply("allow");
    const cwd = typeof event.cwd === "string" && event.cwd ? event.cwd : primaryRoot;
    const paths = [];
    collectPaths(event.tool_input ?? {}, "", paths);
    for (const p of paths) {
      const problem = check(p, cwd);
      if (problem) reply("deny", `Blocked: ${problem}. Only the source tree under the workspace can be read.`);
    }
    reply("allow");
  } catch (err) {
    reply("deny", `Blocked: path guard error (${err instanceof Error ? err.message : String(err)})`);
  }
});
