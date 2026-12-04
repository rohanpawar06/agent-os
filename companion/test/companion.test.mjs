import assert from "node:assert/strict";
import { createServer } from "node:http";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";
import { setTimeout as delay } from "node:timers/promises";
import test from "node:test";
import { fileURLToPath } from "node:url";

const repositoryRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");

test("companion executes only the configured fixed command and returns its bounded result", { timeout: 15_000 }, async () => {
  const directory = await mkdtemp(path.join(os.tmpdir(), "agentos-companion-test-"));
  const configPath = path.join(directory, "config.json");
  const apiKey = "local-companion-test-key-123456";
  let taskSent = false;
  const requests = [];
  let resolveResult;
  let rejectResult;
  const resultPromise = new Promise((resolve, reject) => { resolveResult = resolve; rejectResult = reject; });
  const server = createServer(async (request, response) => {
    requests.push(`${request.method} ${request.url}`);
    if (request.headers.authorization !== `Bearer ${apiKey}`) {
      response.writeHead(401).end();
      return;
    }
    response.setHeader("content-type", "application/json");
    if (request.method === "GET" && request.url.startsWith("/api/companion/poll")) {
      const task = taskSent ? {} : {
        id: "8430b2b0-56e7-40c8-81bc-f06d0f26ca9b",
        tool: "run_approved_command",
        input: { command_id: "node_version" },
      };
      taskSent = true;
      if (!task.id) await delay(500);
      response.end(JSON.stringify({ connected: true, task }));
      return;
    }
    if (request.method === "POST" && request.url === "/api/companion/result") {
      let body = "";
      for await (const chunk of request) body += chunk;
      response.end(JSON.stringify({ accepted: true }));
      resolveResult(JSON.parse(body));
      return;
    }
    response.writeHead(404).end();
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = server.address().port;
  await writeFile(configPath, JSON.stringify({
    serverUrl: `http://127.0.0.1:${port}`,
    apiKey,
    workingDirectory: directory,
    terminalCommands: {
      node_version: { description: "Node version", executable: process.execPath, args: ["--version"], timeoutSeconds: 10 },
    },
  }));
  const child = spawn(process.execPath, [path.join(repositoryRoot, "companion/src/index.mjs")], {
    cwd: repositoryRoot,
    env: {
      ...process.env,
      AGENTOS_COMPANION_CONFIG: configPath,
      PLAYWRIGHT_BROWSERS_PATH: path.join(repositoryRoot, "companion/.browser-cache"),
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
  let childOutput = "";
  child.stdout.setEncoding("utf8").on("data", (chunk) => { childOutput += chunk; });
  child.stderr.setEncoding("utf8").on("data", (chunk) => { childOutput += chunk; });
  const timer = setTimeout(() => rejectResult(new Error(`Companion did not return the command result in time. Requests: ${requests.join(", ")}. Output: ${childOutput}`)), 12_000);
  try {
    const result = await resultPromise;
    assert.equal(result.success, true);
    assert.equal(result.data.commandId, "node_version");
    assert.equal(result.data.workingDirectory, directory);
    assert.match(result.data.stdout, /^v\d/);
    assert.equal(result.data.exitCode, 0);
  } finally {
    clearTimeout(timer);
    child.kill();
    await new Promise((resolve) => {
      if (child.exitCode !== null) resolve();
      else child.once("exit", resolve);
    });
    await new Promise((resolve) => server.close(resolve));
    await rm(directory, { recursive: true, force: true });
  }
});
