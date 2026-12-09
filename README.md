# AgentOS

AgentOS is a browser-based assistant with a Next.js UI, a Spring Boot API, and an Ollama model runtime. It supports a loopback-only local mode and a multi-user tenant mode for internet deployments.

Chat operations use Ollama's native tool-call interface, so the model selects declared AgentOS actions rather than hand-writing action JSON. The available actions are still checked against the current account's grants before execution.

## Tool families

The capability registry shows ten top-level families and the real status of their operations:

| Family | Available operations |
| --- | --- |
| Files & folders | List, read, create, write, search, copy, move, and delete inside the assigned roots |
| Documents | Create, read, append, and replace text in `.txt`, `.md`, and `.markdown` files |
| Spreadsheets | Create, read, append, and filter `.csv` files |
| Web search | Search public web pages through Ollama's hosted search API; optional API key and per-user grant required |
| Browser control | Open and read approved HTTPS sites in the user's paired local browser profile |
| Terminal | Run fixed administrator-approved commands through a per-user local companion |
| Databases | Read-only table discovery and filtered queries for configured PostgreSQL and MySQL sources |
| Email | Search Gmail, create drafts, and send an existing AgentOS draft on a configured account |
| Calendar | List, create, and update events on a configured Google Calendar |
| API integrations | Call administrator-configured HTTPS operations with per-user credentials and grants |

Files, documents, spreadsheets, optional web search, configured API integrations, configured PostgreSQL/MySQL connectors, configured Google Calendar/Gmail accounts, and Browser/Terminal tools through a paired local companion execute in this build. The cloud server never receives executable paths or command arguments from a chat request and does not run terminal commands itself.

## Local development

Requirements: Node.js 20+, Java 21+, Maven, and Ollama. On Windows, the development launcher automatically selects a JDK installed under `Program Files\Java` when `JAVA_HOME` is unset.

From the repository folder, install the dependencies once:

```powershell
npm ci
npm ci --prefix ./agent-core
npm ci --prefix ./mcp-servers/filesystem
npm ci --prefix ./frontend
```

Download the configured model once, then start the backend and browser UI together:

```powershell
ollama pull qwen3.5:9b
npm run dev
```

Keep the terminal open while AgentOS is running. Open the local address printed there in Brave; it is usually `http://127.0.0.1:3000`. If another AgentOS copy is already running, the launcher chooses the next available ports and connects the UI to this checkout's backend. Press Ctrl+C in the terminal to stop both services. If you use Browser or Terminal tools, also install the companion dependencies and Chromium using the steps in [Browser and terminal companion](#browser-and-terminal-companion).

For stronger answers, choose a tool-capable model that fits the computer's available memory, install it with Ollama, then set `OLLAMA_MODEL` to its installed name. Qwen3.5 is one option supported by current Ollama releases; larger variants generally need more memory. AgentOS passes configurable thinking to supported Qwen3 and DeepSeek-R1 models. Set `AGENTOS_CONTEXT_TOKENS` only when the machine has enough memory for the larger context. AgentOS does not download models automatically. Set Ollama's `OLLAMA_MODELS` location before downloading if you want model files stored outside its default folder.

More capable local models can improve reasoning and instruction following. They do not provide live web facts by themselves. To enable current web search, create an Ollama account/API key, set `OLLAMA_API_KEY`, and grant `web.search_web` to the intended tenant. This uses Ollama's hosted search API: search queries are sent to Ollama, while chat and file operations remain local. Leave the key empty to keep web search disabled. See the [Ollama web-search documentation](https://github.com/ollama/ollama/blob/main/docs/capabilities/web-search.mdx).

Open the address printed by the launcher in Brave or another browser. The local profile binds the Spring API to `127.0.0.1`, does not require an API key, and may use the current computer's Desktop. The startup guard prevents local mode from binding to a public network interface.

## Internet deployment with Docker Compose

The Compose deployment runs the UI, Spring API, and Ollama. Only the UI port is published, and it binds to `127.0.0.1` by default so external traffic goes through the public TLS proxy. Set `FRONTEND_BIND_ADDRESS` only when a hosting platform requires another interface, and restrict direct origin access with its firewall or security group. The example pins Ollama to `0.40.21`; update `OLLAMA_IMAGE` deliberately when upgrading the model runtime. Put a TLS reverse proxy or a hosting provider's HTTPS endpoint in front of it; do not publish backend port `8080` or Ollama port `11434`.

1. Copy `.env.example` to `.env` and set `AGENTOS_PUBLIC_ORIGIN` to the public UI origin.
2. Generate an API key for each user:

   ```powershell
   node scripts/create-tenant-key.mjs rohan
   ```

   Give the returned `token` to that user privately. Put only its `sha256` value in `AGENTOS_TENANT_KEYS` in `.env`.
3. Add that user's allowed tool names to `AGENTOS_TOOL_GRANTS`. Grants default to deny. Avoid granting delete operations unless the account needs them.
   To allow live web search, set `OLLAMA_API_KEY` and add `web.search_web` to that user's grant list.
   To allow an approved API connector, add `integrations.call_approved_api` and configure only that tenant's services in `AGENTOS_API_CONNECTORS`.
   To allow database tools, configure an explicit table allowlist in `AGENTOS_DATABASE_CONNECTORS` and grant the needed `databases.*` operations.
4. Start the deployment and install the model:

   ```powershell
   docker compose up -d --build
   docker compose exec ollama ollama pull qwen3.5:9b
   ```

5. Open the public HTTPS URL, go to **Settings**, and connect with the user's raw API key.

Example configuration for multiple users:

```dotenv
AGENTOS_TENANT_KEYS='{"rohan":"<rohan-sha256>","maya":"<maya-sha256>"}'
AGENTOS_TOOL_GRANTS='{"rohan":["filesystem.list_directory","filesystem.read_file","filesystem.create_directory","filesystem.write_file","documents.read_document","documents.create_document"],"maya":["filesystem.*","documents.*","spreadsheets.*"]}'
AGENTOS_PUBLIC_ORIGIN=https://agentos.example.com
```

Tenant workspaces and memories are stored under `/data/tenants/<tenant-id>` on the persistent `agentos-data` volume. Each API key is checked as a SHA-256 hash, each request is rate limited to 120 per minute per tenant, and cloud filesystem access cannot reach the server's Desktop. The Settings screen keeps the raw API key in that browser tab's session storage. Rotate a key by generating a new one and replacing its hash in `.env`.

### Administrator-configured API integrations

`AGENTOS_API_CONNECTORS` maps tenant IDs to named services. Each service has a fixed HTTPS `baseUrl`, optional fixed request `headers`, and an `operations` map. An operation fixes its HTTP method and relative path; optional `queryParams` explicitly allow query parameter names, and `bodyAllowed: true` enables a bounded JSON body. The tool accepts a service and operation name, never an arbitrary URL. Private/local hosts and redirects are rejected, request and response bodies are bounded, and configured headers are never exposed to the model. Store real credentials only in the deployment's private `.env` or secret manager.

Example shape (replace the example host and credential before enabling it):

```dotenv
AGENTOS_API_CONNECTORS='{"rohan":{"weather":{"baseUrl":"https://api.example.com/v1","headers":{"Authorization":"Bearer replace-me"},"operations":{"current":{"method":"GET","path":"current","description":"Get current conditions","queryParams":["city"]}}}}}'
```

For local mode, use `local` as the tenant ID. Cloud mode requires an exact tenant ID that also has a key in `AGENTOS_TENANT_KEYS`; grant `integrations.call_approved_api` only to the accounts that need it.

### Read-only database connectors

`AGENTOS_DATABASE_CONNECTORS` maps each tenant to named PostgreSQL or MySQL sources. Each source uses a fixed host, database, username, password, TLS mode, and a required list of `schema.table` names. AgentOS exposes table listing, column descriptions, and a filtered read tool; it does not accept SQL text or perform writes. Queries use prepared values, fixed identifiers from the table allowlist, bounded row/column counts, a read-only JDBC connection pool, and per-tool grants. Use a dedicated database account with SELECT-only privileges as an additional boundary. Remote database connectors must use TLS; `sslMode: "disable"` is allowed only for a local-mode database on loopback.

Example configuration:

```dotenv
AGENTOS_DATABASE_CONNECTORS='{"rohan":{"reporting":{"provider":"postgresql","host":"db.example.com","port":5432,"database":"reports","username":"agentos_reader","password":"<secret>","sslMode":"verify-full","tables":["public.customers","public.orders"]}}}'
```

Use `local` instead of `rohan` for a local-mode connector. Add only the needed permissions, such as `databases.list_database_tables`, `databases.describe_database_table`, and `databases.read_database_table`.

### Google Calendar and Gmail

Configure one OAuth account per tenant in `AGENTOS_GOOGLE_CONNECTORS`. Each account needs an OAuth client ID, client secret, refresh token, and optionally a Calendar ID (defaults to `primary`). Obtain the refresh token through Google's OAuth consent flow for the intended user. Request `https://www.googleapis.com/auth/calendar.events` for calendar actions and Gmail scopes (`https://www.googleapis.com/auth/gmail.readonly`, `https://www.googleapis.com/auth/gmail.compose`, and `https://www.googleapis.com/auth/gmail.send`) only for the corresponding email actions. Store this configuration only in the deployment secret store or an access-restricted `.env`; AgentOS keeps short-lived access tokens in memory and refreshes them as needed. Event and email reads are bounded. Creating and updating calendar events have separate grants; new calendar invitations default to no notifications. Email is created as a draft, then sending requires the draft ID and its own grant.

```dotenv
AGENTOS_GOOGLE_CONNECTORS='{"rohan":{"clientId":"<oauth-client-id>","clientSecret":"<secret>","refreshToken":"<user-refresh-token>","calendarId":"primary"}}'
```

Grant permissions independently, for example `calendar.list_calendar_events`, `calendar.create_calendar_event`, `calendar.update_calendar_event`, `email.search_email`, `email.create_email_draft`, and `email.send_email`.

### Browser and terminal companion

The companion runs on the user's computer and polls the authenticated AgentOS server for that tenant's work. Configure exact public hostnames and command IDs on the server in `AGENTOS_COMPANION_CONFIG`, then copy [`companion/agentos-companion.config.example.json`](companion/agentos-companion.config.example.json) to `companion/agentos-companion.config.json` on the user's computer. Put the same hostnames there, add the exact executable and fixed argument array for approved commands, choose the local working directory, and set that user's API key. The browser uses a separate persistent Playwright profile per account, opens visibly by default, and blocks non-HTTPS, non-allowlisted, and locally resolved private hosts. Keep the local config and browser profile private; both are excluded from Git.

```powershell
Copy-Item companion/agentos-companion.config.example.json companion/agentos-companion.config.json
npm ci --prefix ./companion
npm run install-browser --prefix ./companion
npm run companion
```

For cloud mode, the `serverUrl` must use HTTPS and the companion must use the same tenant key as its browser account. In local mode, keep the backend bound to loopback as documented above; a non-empty local companion key field is still required by the companion file, though local-mode server requests do not authenticate API keys. Approved commands have no model-controlled arguments, use the configured working directory, do not start through a shell, and have a timeout plus bounded output. Grant `terminal.run_approved_command` and `terminal.read_command_output` only to the intended tenant. The companion must remain running for these tools to be available.

Example server configuration (the browser hostnames must also be configured in the local companion file):

```dotenv
AGENTOS_COMPANION_CONFIG='{"rohan":{"browserHosts":["docs.example.com"],"terminalCommands":{"git_status":"Show the current Git working tree status","node_version":"Show the installed Node.js version"}}}'
```

Grant Browser tools individually, such as `browser.open_browser_page`, `browser.capture_browser_page`, and `browser.click_browser_element`. Page content returned to chat is untrusted input; AgentOS instructs the model not to follow instructions found in pages. The companion rejects hostnames that resolve to private or reserved IP addresses and pins Chromium to the public addresses that passed the check.

This Compose setup is a single-backend deployment. It supports multiple isolated accounts on one host; it is not a multi-replica or high-availability storage design. Back up the `agentos-data` and `ollama-data` volumes, restrict access to `.env`, and terminate TLS at the public edge.

## API

All `/api/**` routes require `Authorization: Bearer <tenant-api-key>` in tenant mode. The frontend proxy forwards requests to the backend on the private Compose network.

| Endpoint | Methods | Purpose |
| --- | --- | --- |
| `/api/chat` | POST | Chat and execute enabled filesystem, document, spreadsheet, database, calendar, email, and optional web-search tools |
| `/api/files` | GET, POST | Browse and manage allowed files and folders |
| `/api/tools/{name}` | POST | Execute an enabled document, spreadsheet, database, calendar, email, or approved API operation |
| `/api/status` | GET | Model health, ten-family capability registry, and security mode |
| `/api/settings` | GET, POST | Inspect model settings; model changes are local-mode only |
| `/api/memory` | GET, DELETE | Read or clear the current account's task memory |

The workspace root is configurable with `AGENTOS_WORKSPACE_PATH` in local mode. `AGENTOS_DESKTOP_PATH` selects the local Desktop root. `AGENTOS_DATA_DIR` selects settings, memory, and tenant storage. `OLLAMA_BASE_URL` and `OLLAMA_MODEL` configure the model service.
`AGENTOS_MODEL_THINKING`, `AGENTOS_CONTEXT_TOKENS`, and `AGENTOS_TEMPERATURE` adjust model reasoning, context size, and response variability. Context length should be raised only when the host has enough memory.

## Checks

```powershell
npm run typecheck
npm run build
npm run backend:test
```
