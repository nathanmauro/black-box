# Showcase assets

The [README](../README.md) opens with an illustration. Its five product screenshots come from
the packaged app, seeded through the public capture API with a synthetic story. The terminal GIF
records `scripts/demo.sh` running the decision → handoff → recall loop end to end.

| Asset            | Shows                                                                                                                    | Produced by                                             |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------- |
| `cover.png`      | The illustrated Black Box and its layers of recorded context                                                             | `frontend/art/cover.html` and `frontend/art/render.mjs` |
| `demo.gif`       | A Codex session commits a decision and handoff; a fresh Claude session recalls them, open loop included                  | `scripts/record-demo.sh`                                |
| `recall.png`     | Recall with a project picked, the separate question `revoke-on-logout`, the briefing, and typed Handoff/Decision results | `frontend/tests/e2e/showcase.spec.ts`                   |
| `hero.png`       | Activity scoped to the project: sessions with Decision, Handoff, and Observation landmarks and tool calls                | `frontend/tests/e2e/showcase.spec.ts`                   |
| `browse.png`     | The logout session in Browse, with memory events visible beside the recorded tool activity                               | `frontend/tests/e2e/showcase.spec.ts`                   |
| `graph.png`      | Recalled records grouped by repository or agent source across the isolated browser fixtures                              | `frontend/tests/e2e/showcase.spec.ts`                   |
| `trajectory.png` | The project trajectory across four epochs, with the head node selected and its evidence in the detail rail               | `frontend/tests/e2e/showcase.spec.ts`                   |

## The synthetic story

The screenshots and the recording use the fictional project `/tmp/acme-auth`, with records written only to an
isolated database that is deleted afterwards. The terminal demo simulates two agent sessions
through API requests without launching an agent or model. The screenshots extend that example
with earlier history, a completed logout observation, and projected futures:

- Sixteen days ago, a Codex session decides to terminate auth at the API gateway.
- Eleven days ago, a Claude session decides to store hashed refresh tokens in a SQLite rotation
  table and records a load-test observation.
- Six days ago, a Codex handoff says the login and refresh endpoints shipped behind a flag.
- Today, Codex records the JWT decision and a handoff whose open loop is `revoke-on-logout`.
  A fresh Claude session then wires it and observes the result. Three projected futures fan out
  ahead of the head node.

Graph also includes the other synthetic projects in the packaged browser fixture. Each record
links to the same original event as its counterpart in Recall.

The screenshot spec backdates the earlier epochs with `observedAt`, so the trajectory shows
separate bursts. The decision and handoff that Recall answers from are captured through
`POST /api/decisions` and `POST /api/handoffs`, the same endpoints agents use. Dates in the
images are relative to the day they were generated.

## Regenerate

Use a clean checkout with Java 21, Maven, Node, the frontend dependencies and Playwright
Chromium installed. The GIF also needs `asciinema` 3.x and `agg`. Version 2 lacks the
recording flags used here. Set `LANG` and `LC_ALL` to an installed UTF-8 locale, for example
`C.UTF-8` on a Linux system that lists it in `locale -a`. Use a checkout whose JAR is
not serving a running instance.

The artwork renderer reads the cover, local font and [vector mark](../frontend/public/favicon.svg)
from disk. It writes the cover to `docs/assets/` and the install and touch icons to
`frontend/public/`. Rebuild the app after updating the icons.

```bash
# From the repository root, render the cover and icons without starting a server.
npm --prefix frontend run art
npm --prefix frontend run build

# Screenshots: builds the jar, starts it on the isolated fixture port 8799 with a temporary
# SQLite database and HOME, seeds the story, drives Recall, Activity, Browse, Graph and Trajectory.
cd frontend
SBA_SHOWCASE_OUT="$PWD/../docs/assets" npx playwright test tests/e2e/showcase.spec.ts

# Terminal GIF: records scripts/demo.sh on port 18888 (override with SBA_DEMO_PORT) with a
# private HOME and TMPDIR, then stops only the recorder it started.
cd ..
./scripts/record-demo.sh
```

Run the screenshot spec on its own so the catalog shows only the base fixture and the example.
Without `SBA_SHOWCASE_OUT`, the showcase spec is skipped, so `npm run e2e` never rewrites these
files. `record-demo.sh` refuses a busy port instead of touching another listener. It also refuses
to convert a recording that lacks the recall proof or contains the recording user's home path.

`SBA_DEMO_PACE` (default `1` when recording, `0` for a normal `demo.sh` run) scales the pauses
that `demo.sh` holds on its important output. With pace 1, the GIF holds about 2.5 s on the
"loop just closed" banner and 5 s on the recalled decision and handoff. It then ends on a 6 s
frame with the instructions for exploring the UI. `agg` trims only the idle time above
`5 × pace + 1` seconds, which affects the JVM startup wait and not the scripted holds.

## Verify

The screenshot run is also a test. It fails unless the picked project and question return the
seeded Handoff and Decision. The recalled handoff's Browse link must open the exact captured
session and event. The trajectory must show a head node, projected futures, and a detail panel
with a link back to the stream.

```bash
python3 -m unittest discover -s scripts/demo -p 'test_*.py'  # launcher and recorder isolation
cd frontend
SBA_SHOWCASE_OUT="$(mktemp -d)" npx playwright test tests/e2e/showcase.spec.ts tests/e2e/smoke.spec.ts \
  tests/e2e/continuity.spec.ts tests/e2e/evidence-recall.spec.ts
```

To check the GIF pacing, read the frame delays from the file. `ffmpeg -i docs/assets/demo.gif
frames/f%02d.png` extracts the frames for review. Look at the frames before committing new
media.

The examples contain only synthetic data, loopback URLs, and temporary paths. They contain
no real history or workstation paths, and no provider or model call is made while generating them.
The recorder preserves its temporary directory and exits with an error if it cannot confirm that
its process stopped; it never kills a different listener to complete cleanup.
