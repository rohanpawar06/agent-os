import { spawn } from "node:child_process";
import { access, readdir } from "node:fs/promises";
import path from "node:path";

const isWindows = process.platform === "win32";

async function environmentWithJdk() {
  const environment = { ...process.env };
  if (!isWindows || environment.JAVA_HOME) return environment;

  const roots = [...new Set([environment.ProgramFiles, environment["ProgramFiles(x86)"]].filter(Boolean))];
  const candidates = [];
  for (const root of roots) {
    let entries;
    try {
      entries = await readdir(path.join(root, "Java"), { withFileTypes: true });
    } catch {
      continue;
    }
    for (const entry of entries) {
      if (!entry.isDirectory() || !/^jdk(?:[-_]|$)/i.test(entry.name)) continue;
      const candidate = path.join(root, "Java", entry.name);
      try {
        await access(path.join(candidate, "bin", "java.exe"));
        candidates.push(candidate);
      } catch {
        // Ignore incomplete JDK directories.
      }
    }
  }

  candidates.sort((left, right) => path.basename(right).localeCompare(path.basename(left), undefined, { numeric: true, sensitivity: "base" }));
  if (candidates.length === 0) return environment;

  environment.JAVA_HOME = candidates[0];
  const pathKey = Object.keys(environment).find((key) => key.toLowerCase() === "path") ?? "PATH";
  environment[pathKey] = `${path.join(candidates[0], "bin")};${environment[pathKey] ?? ""}`;
  console.log(`Using detected JDK at ${environment.JAVA_HOME}.`);
  return environment;
}

const args = process.argv.slice(2);
const environment = await environmentWithJdk();
const child = isWindows
  ? spawn("cmd.exe", ["/d", "/s", "/c", ["mvn", ...args].join(" ")], { env: environment, stdio: "inherit", windowsHide: true })
  : spawn("mvn", args, { env: environment, stdio: "inherit" });

child.on("error", (error) => {
  console.error(`Could not start Maven: ${error.message}`);
  process.exitCode = 1;
});
child.on("exit", (code, signal) => {
  if (signal) {
    process.kill(process.pid, signal);
    return;
  }
  process.exitCode = code ?? 1;
});
