import { spawnSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";

const companionDirectory = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const cliPath = path.join(companionDirectory, "node_modules", "playwright", "cli.js");
const browserPath = path.join(companionDirectory, ".browser-cache");
const result = spawnSync(process.execPath, [cliPath, "install", "chromium"], {
  cwd: companionDirectory,
  env: { ...process.env, PLAYWRIGHT_BROWSERS_PATH: browserPath },
  stdio: "inherit",
  shell: false,
});
if (result.error) throw result.error;
process.exitCode = result.status ?? 1;
