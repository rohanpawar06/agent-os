import { spawn } from "node:child_process";
import { readFile } from "node:fs/promises";
import { createHash } from "node:crypto";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath, pathToFileURL } from "node:url";
import { buildHostResolverRules, isPublicHostAllowed } from "./browser-security.mjs";

const MAX_CAPTURE_CHARS = 5_000;
const MAX_PAGE_TEXT_CHARS = 8_000;
const POLL_WAIT_SECONDS = 15;
const companionDirectory = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const configPath = path.resolve(process.env.AGENTOS_COMPANION_CONFIG ?? path.join(companionDirectory, "agentos-companion.config.json"));
process.env.PLAYWRIGHT_BROWSERS_PATH ??= path.join(companionDirectory, ".browser-cache");
const { chromium } = await import("playwright");

function validateConfig(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw new Error("Companion configuration must be a JSON object.");
  const serverUrl = new URL(value.serverUrl);
  if (serverUrl.protocol !== "https:" && !(serverUrl.protocol === "http:" && ["localhost", "127.0.0.1", "::1"].includes(serverUrl.hostname))) {
    throw new Error("Use an HTTPS AgentOS address. HTTP is allowed only for a local development server.");
  }
  if (serverUrl.username || serverUrl.password || serverUrl.search || serverUrl.hash) throw new Error("serverUrl must not contain credentials, query parameters, or a fragment.");
  if (typeof value.apiKey !== "string" || value.apiKey.trim().length < 16 || value.apiKey.includes("paste-the-user-api-key-here")) {
    throw new Error("Set apiKey to this user's AgentOS API key in the local companion config.");
  }
  if (typeof value.workingDirectory !== "string" || !path.isAbsolute(value.workingDirectory)) {
    throw new Error("workingDirectory must be an absolute local folder path.");
  }
  const terminalCommands = value.terminalCommands ?? {};
  if (!terminalCommands || typeof terminalCommands !== "object" || Array.isArray(terminalCommands)) throw new Error("terminalCommands must be an object.");
  for (const [id, command] of Object.entries(terminalCommands)) {
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id) || !command || typeof command !== "object") throw new Error(`Invalid terminal command '${id}'.`);
    if (typeof command.executable !== "string" || !command.executable.trim()) throw new Error(`Command '${id}' needs an executable.`);
    if (!Array.isArray(command.args) || command.args.some((arg) => typeof arg !== "string" || arg.includes("\0"))) throw new Error(`Command '${id}' args must be a fixed array of strings.`);
    const timeout = command.timeoutSeconds ?? 30;
    if (!Number.isInteger(timeout) || timeout < 1 || timeout > 60) throw new Error(`Command '${id}' timeout must be 1-60 seconds.`);
  }
  const browserAllowedHosts = value.browserAllowedHosts ?? [];
  if (!Array.isArray(browserAllowedHosts) || browserAllowedHosts.length > 50
      || browserAllowedHosts.some((host) => typeof host !== "string" || !/^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/i.test(host))) {
    throw new Error("browserAllowedHosts must contain exact public DNS hostnames.");
  }
  if (value.browserHeadless !== undefined && typeof value.browserHeadless !== "boolean") throw new Error("browserHeadless must be true or false.");
  return {
    serverUrl: serverUrl.toString().replace(/\/$/, ""),
    apiKey: value.apiKey.trim(),
    workingDirectory: path.resolve(value.workingDirectory),
    terminalCommands,
    browserAllowedHosts: [...new Set(browserAllowedHosts.map((host) => host.toLowerCase()))],
    browserHeadless: value.browserHeadless ?? false,
  };
}

async function loadConfig() {
  try {
    return validateConfig(JSON.parse(await readFile(configPath, "utf8")));
  } catch (error) {
    if (error?.code === "ENOENT") throw new Error(`Create ${configPath} from agentos-companion.config.example.json, then add your AgentOS key and local settings.`);
    throw error;
  }
}

async function api(config, endpoint, init = {}) {
  const response = await fetch(`${config.serverUrl}/api/companion/${endpoint}`, {
    ...init,
    headers: {
      authorization: `Bearer ${config.apiKey}`,
      ...(init.body ? { "content-type": "application/json" } : {}),
      ...init.headers,
    },
    signal: AbortSignal.timeout(30_000),
  });
  if (!response.ok) throw new Error(`AgentOS companion API returned HTTP ${response.status}.`);
  return response.json();
}

function runCommand(config, commandId) {
  const command = config.terminalCommands[commandId];
  if (!command) throw new Error("That command ID is not present in this computer's local allowlist.");
  const startedAt = new Date().toISOString();
  return new Promise((resolve) => {
    let stdout = "";
    let stderr = "";
    let settled = false;
    const finish = (result) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve({ ...result, commandId, startedAt, workingDirectory: config.workingDirectory });
    };
    const child = spawn(command.executable, command.args, {
      cwd: config.workingDirectory,
      shell: false,
      windowsHide: true,
      stdio: ["ignore", "pipe", "pipe"],
      env: process.env,
    });
    const append = (current, chunk) => {
      const remaining = MAX_CAPTURE_CHARS - current.length;
      return remaining <= 0 ? current : current + chunk.toString("utf8").slice(0, remaining);
    };
    child.stdout.on("data", (chunk) => { stdout = append(stdout, chunk); });
    child.stderr.on("data", (chunk) => { stderr = append(stderr, chunk); });
    child.on("error", (error) => finish({ success: false, error: `Could not start the configured command: ${error.message}`, stdout, stderr }));
    child.on("close", (code, signal) => finish({ success: code === 0, exitCode: code, signal, stdout, stderr,
      ...(code === 0 ? {} : { error: `The configured command exited with code ${code ?? "unknown"}.` }) }));
    const timer = setTimeout(() => {
      child.kill();
      finish({ success: false, error: `Command exceeded its ${command.timeoutSeconds ?? 30} second time limit.`, stdout, stderr });
    }, (command.timeoutSeconds ?? 30) * 1000);
  });
}

let browserContext;
let browserPage;
async function ensureBrowser(config) {
  if (!browserContext) {
    const accountProfile = createHash("sha256").update(config.apiKey).digest("hex").slice(0, 20);
    const profile = path.join(companionDirectory, "browser-profile", accountProfile);
    const resolverRules = await buildHostResolverRules(config.browserAllowedHosts);
    browserContext = await chromium.launchPersistentContext(profile, {
      headless: config.browserHeadless,
      acceptDownloads: false,
      serviceWorkers: "block",
      viewport: { width: 1365, height: 900 },
      args: [`--host-resolver-rules=${resolverRules}`],
    });
    browserContext.setDefaultTimeout(5_000);
    browserContext.setDefaultNavigationTimeout(25_000);
    await browserContext.route("**/*", async (route) => {
      const rawUrl = route.request().url();
      if (rawUrl === "about:blank" || rawUrl.startsWith("data:") || rawUrl.startsWith("blob:")) return route.continue();
      try {
        const url = new URL(rawUrl);
        const safe = url.protocol === "https:" && (!url.port || url.port === "443")
          && await isPublicHostAllowed(url.hostname.toLowerCase(), config.browserAllowedHosts);
        if (!safe) return route.abort("blockedbyclient");
        return route.continue();
      } catch {
        return route.abort("blockedbyclient");
      }
    });
    browserContext.on("page", (page) => { browserPage = page; });
    browserPage = browserContext.pages()[0] ?? await browserContext.newPage();
  }
  return browserPage;
}

async function capturePage(page) {
  const title = (await page.title()).slice(0, 300);
  const url = page.url().slice(0, 2_048);
  const text = (await page.locator("body").innerText({ timeout: 5_000 }).catch(() => "")).slice(0, MAX_PAGE_TEXT_CHARS);
  return { title, url, visibleText: text, truncated: text.length >= MAX_PAGE_TEXT_CHARS };
}

async function executeBrowserTask(config, task) {
  if (task.tool === "open_browser_page") {
    const rawUrl = task.input?.url;
    if (typeof rawUrl !== "string") throw new Error("The server sent an invalid browser URL.");
    const url = new URL(rawUrl);
    if (url.protocol !== "https:" || (url.port && url.port !== "443")
        || !await isPublicHostAllowed(url.hostname.toLowerCase(), config.browserAllowedHosts)) {
      throw new Error("This page is not in the companion's local HTTPS host allowlist.");
    }
    const page = await ensureBrowser(config);
    await page.goto(url.toString(), { waitUntil: "domcontentloaded" });
    return { success: true, data: await capturePage(page) };
  }
  if (task.tool === "capture_browser_page") {
    if (!browserPage || browserPage.isClosed()) throw new Error("Open an approved browser page first.");
    return { success: true, data: await capturePage(browserPage) };
  }
  if (task.tool === "click_browser_element") {
    if (!browserPage || browserPage.isClosed()) throw new Error("Open an approved browser page first.");
    const text = task.input?.text;
    if (typeof text !== "string" || text.length < 1 || text.length > 200) throw new Error("The server sent invalid element text.");
    const links = browserPage.getByRole("link", { name: text, exact: true });
    const buttons = browserPage.getByRole("button", { name: text, exact: true });
    const linkCount = await links.count();
    const buttonCount = await buttons.count();
    if (linkCount + buttonCount !== 1) throw new Error("The exact text must match one visible link or button.");
    await (linkCount === 1 ? links : buttons).click();
    await browserPage.waitForLoadState("domcontentloaded", { timeout: 3_000 }).catch(() => {});
    return { success: true, data: await capturePage(browserPage) };
  }
  throw new Error("The local companion does not implement that browser operation.");
}

async function executeTask(config, task, state) {
  if (task.tool === "run_approved_command") {
    const commandId = task.input?.command_id;
    if (typeof commandId !== "string") throw new Error("The server sent an invalid command ID.");
    const result = await runCommand(config, commandId);
    state.lastOutput = result;
    return { success: result.success, data: result, ...(!result.success ? { error: result.error } : {}) };
  }
  if (task.tool === "read_command_output") {
    return { success: true, data: state.lastOutput ? { ...state.lastOutput } : { available: false } };
  }
  if (["open_browser_page", "capture_browser_page", "click_browser_element"].includes(task.tool)) {
    return executeBrowserTask(config, task);
  }
  throw new Error("The local companion does not implement that operation.");
}

async function run() {
  const config = await loadConfig();
  const commandCount = Object.keys(config.terminalCommands).length;
  console.log(`AgentOS local companion started for ${config.serverUrl}. Approved commands: ${commandCount}.`);
  console.log(`Commands run only in ${config.workingDirectory}; stop with Ctrl+C.`);
  const state = { lastOutput: undefined };
  let stopping = false;
  process.once("SIGINT", () => { stopping = true; });
  process.once("SIGTERM", () => { stopping = true; });
  while (!stopping) {
    try {
      const polled = await api(config, `poll?waitSeconds=${POLL_WAIT_SECONDS}`);
      const task = polled.task;
      if (!task?.id) continue;
      let result;
      try {
        result = await executeTask(config, task, state);
      } catch (error) {
        result = { success: false, data: {}, error: error instanceof Error ? error.message : String(error) };
      }
      await api(config, "result", { method: "POST", body: JSON.stringify({ taskId: task.id, ...result }) });
    } catch (error) {
      console.error(error instanceof Error ? error.message : String(error));
      await delay(5_000);
    }
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  run().catch((error) => {
    console.error(error instanceof Error ? error.message : String(error));
    process.exitCode = 1;
  });
}
