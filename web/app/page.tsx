"use client";

import { useCallback, useEffect, useId, useMemo, useState } from "react";

const API = process.env.NEXT_PUBLIC_API_URL ?? "http://localhost:8080";
const MAX_EVENTS = 100;
const FILES_SHOWN = 5;

type Push = {
  delivery: string;
  repo: string;
  branch: string;
  author: string;
  files: string[];
  receivedAt: string;
  diffAvailable: boolean;
};

type Overlap = {
  repo: string;
  branch: string;
  author: string;
  otherBranch: string;
  otherAuthor: string;
  files: string[];
};

type FileDiff = {
  filename: string;
  status: string;
  additions: number;
  deletions: number;
  patch: string | null;
};

type Diff = { scope: "push" | "commit"; truncated: boolean; files: FileDiff[] };

type DiffState =
  | { kind: "loading" }
  | { kind: "error"; message: string }
  | { kind: "ready"; diff: Diff };

type Status = "connecting" | "live" | "reconnecting" | "offline";

const STATUS_LABEL: Record<Status, string> = {
  connecting: "Connecting",
  live: "Live",
  reconnecting: "Reconnecting",
  offline: "Offline",
};

const DIFF_ERRORS: Record<number, string> = {
  404: "No diff available. The repository may be private (the server needs a GitHub token), or the commits no longer exist.",
  503: "GitHub's rate limit was reached. Try again later.",
  502: "GitHub could not be reached or returned an error.",
};

async function getJson<T>(path: string): Promise<T> {
  const res = await fetch(`${API}${path}`);
  if (!res.ok) throw new Error(`${path} failed with ${res.status}`);
  return res.json();
}

async function loadDiff(delivery: string): Promise<DiffState> {
  try {
    const res = await fetch(`${API}/events/${encodeURIComponent(delivery)}/diff`);
    if (res.ok) return { kind: "ready", diff: await res.json() };
    return { kind: "error", message: DIFF_ERRORS[res.status] ?? "Could not load this diff." };
  } catch {
    return { kind: "error", message: "Could not reach the server." };
  }
}

// Union by delivery ID (the stream and the history can both contain the same push), newest first.
function merge(prev: Push[], next: Push[]): Push[] {
  const byId = new Map<string, Push>();
  for (const e of [...prev, ...next]) byId.set(e.delivery, e);
  return [...byId.values()]
    .sort((a, b) => Date.parse(b.receivedAt) - Date.parse(a.receivedAt))
    .slice(0, MAX_EVENTS);
}

function lineClass(line: string): string {
  if (line.startsWith("@@")) return "line hunk";
  if (line.startsWith("+")) return "line add";
  if (line.startsWith("-")) return "line del";
  return "line";
}

function FileList({ files }: { files: string[] }) {
  if (files.length === 0) return <p className="muted">No file changes in this push.</p>;
  const extra = files.length - FILES_SHOWN;
  return (
    <ul className="files">
      {files.slice(0, FILES_SHOWN).map((f) => (
        <li key={f}>
          <code>{f}</code>
        </li>
      ))}
      {extra > 0 && <li className="muted">and {extra} more</li>}
    </ul>
  );
}

function DiffPanel({ delivery, id }: { delivery: string; id: string }) {
  const [state, setState] = useState<DiffState>({ kind: "loading" });

  useEffect(() => {
    let cancelled = false;
    loadDiff(delivery).then((next) => {
      if (!cancelled) setState(next);
    });
    return () => {
      cancelled = true;
    };
  }, [delivery]);

  return (
    <div id={id} className="diff">
      {state.kind === "loading" && <p className="muted">Loading changes…</p>}
      {state.kind === "error" && <p className="muted">{state.message}</p>}
      {state.kind === "ready" && (
        <>
          {state.diff.scope === "commit" && (
            <p className="muted">New branch: showing the latest commit only.</p>
          )}
          {state.diff.files.length === 0 && <p className="muted">GitHub reported no file changes.</p>}
          {state.diff.files.map((f) => (
            <section key={f.filename} className="file">
              <h3>
                <code>{f.filename}</code>{" "}
                <span className="muted">
                  {f.status}, +{f.additions} -{f.deletions}
                </span>
              </h3>
              {f.patch ? (
                <pre>
                  {f.patch.split("\n").map((line, i) => (
                    <span key={i} className={lineClass(line)}>
                      {line}
                    </span>
                  ))}
                </pre>
              ) : (
                <p className="muted">No preview available (binary or very large file).</p>
              )}
            </section>
          ))}
          {state.diff.truncated && (
            <p className="muted">Only the first {state.diff.files.length} files are shown.</p>
          )}
        </>
      )}
    </div>
  );
}

function EventCard({ e, flagged }: { e: Push; flagged: boolean }) {
  const [open, setOpen] = useState(false);
  const panelId = useId();

  return (
    <li className="card">
      <div className="row">
        <span>
          <strong>{e.author}</strong> pushed to <code>{e.branch}</code> in {e.repo}
        </span>
        {flagged && <span className="badge">Overlap risk</span>}
      </div>
      <time className="muted" dateTime={e.receivedAt}>
        {new Date(e.receivedAt).toLocaleString()}
      </time>
      <FileList files={e.files} />
      {e.diffAvailable && (
        <>
          <button
            type="button"
            className="link-button"
            aria-expanded={open}
            aria-controls={panelId}
            onClick={() => setOpen((v) => !v)}
          >
            {open ? "Hide changes" : "View changes"}
          </button>
          {open && <DiffPanel delivery={e.delivery} id={panelId} />}
        </>
      )}
    </li>
  );
}

export default function Dashboard() {
  const [events, setEvents] = useState<Push[]>([]);
  const [overlaps, setOverlaps] = useState<Overlap[]>([]);
  const [status, setStatus] = useState<Status>("connecting");

  const loadOverlaps = useCallback(() => {
    getJson<Overlap[]>("/overlaps").then(setOverlaps).catch(console.error);
  }, []);

  useEffect(() => {
    const source = new EventSource(`${API}/events/stream`);

    // Runs on the first connection and on every automatic reconnect, which also fills any gap.
    source.onopen = () => {
      setStatus("live");
      getJson<Push[]>("/events")
        .then((list) => setEvents((prev) => merge(prev, list)))
        .catch(console.error);
      loadOverlaps();
    };
    source.onerror = () =>
      setStatus(source.readyState === EventSource.CLOSED ? "offline" : "reconnecting");

    source.addEventListener("push", (e) => {
      const push: Push = JSON.parse((e as MessageEvent<string>).data);
      setEvents((prev) => merge(prev, [push]));
    });
    // The server owns the conflict state, so re-read it instead of merging it by hand.
    source.addEventListener("overlap", loadOverlaps);

    return () => source.close();
  }, [loadOverlaps]);

  const flagged = useMemo(
    () => new Set(overlaps.flatMap((o) => [`${o.repo}|${o.branch}`, `${o.repo}|${o.otherBranch}`])),
    [overlaps],
  );

  return (
    <main className="page">
      <header className="top">
        <h1>DevPulse</h1>
        <span className={`status ${status}`} role="status">
          {STATUS_LABEL[status]}
        </span>
      </header>

      <section aria-labelledby="overlaps-heading" aria-live="polite">
        <h2 id="overlaps-heading">Overlapping work</h2>
        {overlaps.length === 0 ? (
          <p className="muted">No one is changing the same files on different branches right now.</p>
        ) : (
          <ul className="cards">
            {overlaps.map((o) => (
              <li key={`${o.repo}|${o.branch}|${o.otherBranch}`} className="card warn">
                <p>
                  <strong>{o.repo}</strong>: {o.author} on <code>{o.branch}</code> and {o.otherAuthor} on{" "}
                  <code>{o.otherBranch}</code> are both changing:
                </p>
                <FileList files={o.files} />
              </li>
            ))}
          </ul>
        )}
      </section>

      <section aria-labelledby="activity-heading">
        <h2 id="activity-heading">Activity</h2>
        {events.length === 0 ? (
          <p className="muted">No pushes yet. They appear here as soon as GitHub sends them.</p>
        ) : (
          <ul className="cards">
            {events.map((e) => (
              <EventCard key={e.delivery} e={e} flagged={flagged.has(`${e.repo}|${e.branch}`)} />
            ))}
          </ul>
        )}
      </section>
    </main>
  );
}
