# DevPulse

![CI](https://github.com/ChristopherPerez-CS/DevPulse/actions/workflows/ci.yml/badge.svg)

A live dashboard for small dev teams. It pulls GitHub activity (who pushed what, which files changed) into one feed and warns teammates when two people are editing the same files before it becomes a merge conflict.

## Status

Work in progress.

| Piece                                                    | State   |
| -------------------------------------------------------- | ------- |
| Webhook receiver (HMAC verification, dedup)              | Done    |
| PostgreSQL storage with Flyway migrations                | Done    |
| Integration tests against real Postgres (Testcontainers) | Done    |
| GitHub Actions CI                                        | Done    |
| Live feed (`GET /events` + Server-Sent Events)           | Done    |
| File-overlap detection across branches                   | Done    |
| Next.js dashboard                                        | Done    |
| Diff view (GitHub API)                                   | Done    |
| Access control for the read endpoints                    | Done    |
| Dockerfiles and full-stack compose (Caddy reverse proxy) | Done    |
| Deployment and a real GitHub webhook test                | Planned |

## Stack

Spring Boot, PostgreSQL, Flyway, Next.js (TypeScript), Docker, GitHub Actions.

## Setup

Requires Java 17+, Maven, Node 20+, and Docker.

**Backend**

```
docker compose up -d
export GITHUB_WEBHOOK_SECRET=<your-secret>      # PowerShell: $env:GITHUB_WEBHOOK_SECRET="<your-secret>"
export DASHBOARD_PASSWORD=<12-or-more-characters>   # PowerShell: $env:DASHBOARD_PASSWORD="<12-or-more-characters>"
mvn spring-boot:run
```

The app refuses to start if `GITHUB_WEBHOOK_SECRET` or `DASHBOARD_PASSWORD` (12+ characters) is missing. Flyway creates the schema on startup.

**Dashboard**

```
cd web
npm install
npm run dev
```

Open http://localhost:3000 (use `localhost`, which is the allowed CORS origin) and sign in with the dashboard password.

**Try it without GitHub**

`scripts/send-push.ps1` sends correctly signed fake pushes. With the same secret exported:

```
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass
.\scripts\send-push.ps1 -Author alice -Branch feature-x -Files src/app.js
.\scripts\send-push.ps1 -Author bob -Branch feature-y -Files src/app.js
```

The second push raises an overlap warning on the dashboard.

**Real GitHub events**

Add a webhook in your GitHub repo: payload URL `https://<host>/webhook`, content type `application/json`, the same secret, and the **push** event. For local testing, expose the app with a tunnel such as smee.io or ngrok.

## Run the full stack with Docker

`docker-compose.prod.yml` builds and runs everything behind one address: PostgreSQL, the Spring Boot API, the Next.js dashboard, and a Caddy reverse proxy. Only the proxy is published; the database, API, and dashboard are reachable only inside the Docker network.

```
copy .env.example .env      # macOS/Linux: cp .env.example .env, then fill in the secrets
docker compose -f docker-compose.prod.yml up --build
```

Open http://localhost. If port 80 is taken, set `HTTP_PORT=8088` and `PUBLIC_ORIGIN=http://localhost:8088` in `.env`.

To deploy on a server with a domain name: point the domain's DNS at the server, open ports 80 and 443, and set `DOMAIN=<hostname>`, `PUBLIC_ORIGIN=https://<hostname>`, and `SESSION_COOKIE_SECURE=true`. Caddy obtains and renews the HTTPS certificate automatically. The GitHub webhook URL is `https://<hostname>/api/webhook`.

## Configuration

| Setting                                  | Purpose                                         | Default                                |
| ---------------------------------------- | ----------------------------------------------- | -------------------------------------- |
| `GITHUB_WEBHOOK_SECRET`                  | Shared secret for HMAC verification (required)  | none                                   |
| `DASHBOARD_PASSWORD`                     | Shared password for the dashboard (required, 12+ characters) | none |
| `SESSION_COOKIE_SECURE`                  | Set to `true` when served over HTTPS            | `false`                                |
| `DB_URL`, `DB_USER`, `DB_PASSWORD`       | Database connection                             | local `docker-compose.yml` values      |
| `devpulse.allowed-origin`                | Origin allowed to read the feed from a browser  | `http://localhost:3000`                |
| `NEXT_PUBLIC_API_URL` (dashboard)        | Where the dashboard finds the API               | `http://localhost:8080`                |
| `DEVPULSE_GITHUB_TOKEN`                  | Optional GitHub token for the diff view (higher rate limit, private repos) | none |
| `devpulse.github-api-url`                | GitHub API base URL (overridden in tests)       | `https://api.github.com`               |

## Tests

```
mvn test
```

Docker must be running. The tests start a throwaway `postgres:16` container with Testcontainers, so deduplication and overlap queries are verified against a real database rather than a mock. CI also lints and builds the dashboard.

**Docker Desktop with Engine 29 on Windows:** older Testcontainers versions can fail with `Could not find a valid Docker environment` because the engine rejects their default API version. CI works around this by writing `api.version=1.44` to `~/.docker-java.properties`; do the same locally if you see the error.

## API

Every endpoint except `POST /webhook` and `POST /login` requires a signed-in session.

| Endpoint               | Description                                                                 |
| ---------------------- | --------------------------------------------------------------------------- |
| `POST /webhook`        | GitHub push events (signed, deduplicated)                                   |
| `GET /events?limit=50` | Most recent stored pushes, newest first (max 200)                           |
| `GET /events/stream`   | Server-Sent Events: `push` for each new push, `overlap` for each new conflict |
| `GET /overlaps`        | All current conflicts, one entry per pair of branches                       |
| `GET /events/{delivery}/diff` | Changed files and patches for a push, fetched from GitHub and cached by commit ID |
| `POST /login`          | Sign in with the team password (form fields `username=team`, `password`); sets a session cookie |
| `POST /logout`         | End the session                                                             |
| `GET /session`         | `204` when signed in, `401` otherwise                                       |

### Webhook responses

| Response | Meaning                                                                 |
| -------- | ----------------------------------------------------------------------- |
| `401`    | Missing or invalid `X-Hub-Signature-256`                                |
| `400`    | Missing delivery ID or event type, or malformed payload                 |
| `200`    | Valid but ignored (non-push events, tag pushes) or a duplicate delivery |
| `201`    | New push event stored and broadcast                                     |
| `500`    | Storage error; GitHub will retry the delivery                           |

### What counts as an overlap

Two pushes in the same repo overlap when they are on **different branches**, by **different authors**, and change at least one **file in common**, within the last 7 days. Two people on the same branch, or one person on two branches, are not flagged.

## Design notes

- **Authenticate before parsing.** The HMAC-SHA256 signature is computed over the raw request bytes and compared in constant time. Nothing is parsed or stored until it passes.
- **Fail closed.** No secret, no startup.
- **Deduplicate in the database.** `delivery_id` is the primary key and the insert uses `ON CONFLICT DO NOTHING`, so retried deliveries are safe across restarts and multiple instances. There is no check-then-insert race.
- **Save, then broadcast.** Clients never see an event that failed to store. Duplicate deliveries are neither stored nor broadcast twice.
- **Overlap detection in SQL.** Changed files are stored as `jsonb`, so one query compares a new push against recent activity. A second Flyway migration adds the supporting index.
- **Server-Sent Events over WebSockets.** The feed only flows server to browser, so SSE is enough: plain HTTP, no extra dependency, and the browser reconnects automatically.
- **State first, then the stream.** The dashboard loads `/events` and `/overlaps` on every (re)connection and then follows the stream, so a refresh or a dropped connection never leaves it stale.
- **Plain SQL over an ORM.** The key queries are short and easier to reason about as SQL.
- **Diffs cached by commit ID.** A diff between two commits never changes, so each one costs at most one GitHub API call and is then served from the database.
- **No token needed for public repos.** The token is optional: it raises the GitHub rate limit from 60 to 5,000 requests per hour and unlocks private repos. It is read from an environment variable and never sent to the browser.
- **Library for sessions, hand-written for the webhook.** Login and sessions use Spring Security (cookie is `HttpOnly` and `SameSite=Lax`, the password is bcrypt-hashed at startup and must be 12+ characters). The webhook signature check stays hand-written because it must run on the raw bytes before anything is parsed.
- **One origin in production.** A Caddy reverse proxy serves the dashboard at `/` and the API at `/api`, so the session cookie is first-party, no cross-site CORS is involved, and the live stream is passed through unbuffered.
- **Minimal images.** Multi-stage builds ship a JRE-only API image and a standalone Next.js server, both running as non-root users. CI builds both images on every push.


## Known limitations

- Access uses one shared team password, so there is no per-user identity and no login rate limiting (put a rate-limiting proxy in front when deploying). "Sign in with GitHub" is the natural next step.
- GitHub doesn't report merges, so merged or deleted branches keep triggering warnings until the 7-day window passes.
- GitHub includes at most 20 commits in a push payload, so very large pushes can undercount changed files.
- Connected clients are tracked in one server's memory, so the live feed assumes a single instance. Scaling out would need a shared channel such as Postgres `LISTEN/NOTIFY`.
- Anyone with the team password can read diffs from every repository the configured GitHub token can access. Use a fine-grained, read-only token limited to the repositories you want to share.
- Diffs show at most 50 files per push, and the first push to a new branch shows only its latest commit.
- Authentication uses a personal access token. A GitHub App (short-lived, per-installation tokens that scale with the number of repositories) is the better production choice.
- Unlike IDE-based tools such as GitLive, DevPulse only sees work that has been pushed to GitHub, not local or unpushed changes.
