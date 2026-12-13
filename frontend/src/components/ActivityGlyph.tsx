// Shared by the event rows, session list and conversation outline.
const paths = {
  stream: "M1 11h4l3-8 4 14 3-9 2 3h2",
  browse: "M3 3h14v14H3zM8 3v14M11 7h3m-3 3h3",
  ask: "M3 3h14v11H8l-5 3zM7 7h6m-6 3h3",
  cards: "M3 3h5v5H3zM12 3h5v5h-5zM3 12h5v5H3zM12 12h5v5h-5z",
  views: "m2 7 8-4 8 4-8 4zM2 11l8 4 8-4M2 15l8 4 8-4",
  options: "M3 6h4m4 0h6M7 4h4v4H7zM3 14h8m4 0h2m-6-2h4v4h-4z",
  sessions: "M6 3h11v11H6zM3 6v11h11M9 7h5m-5 3h3",
  user: "M13 6a3 3 0 1 1-6 0 3 3 0 0 1 6 0ZM4 17a6 5 0 0 1 12 0",
  codex: "m10 2 7 4v8l-7 4-7-4V6zM7 8l2 2-2 2m3 0h3",
  claude: "M10 2v16M2 10h16M4.4 4.4l11.2 11.2m-11.2 0L15.6 4.4M7 3l6 14M3 13l14-6",
  cursor: "m4 3 13 8-6 1.5L8 18z",
  agent: "M3 5h14v11H3zM10 2v3M7 9v2m6-2v2",
  Decision: "m10 2 8 8-8 8-8-8zM7 10l2 2 4-4",
  Observation: "M2 10q8-12 16 0-8 12-16 0ZM12 10a2 2 0 1 1-4 0 2 2 0 0 1 4 0Z",
  Handoff: "M2 13h5a4 4 0 0 0 4-4V6h6m-3-3 3 3-3 3M4 11v4",
  Idea: "M8 14a6 6 0 1 1 4 0M8 17h4",
  run: "m4 5 5 5-5 5m6 0h6",
  edit: "m4 13 10-10 3 3L7 16l-4 1zM12 5l3 3",
  read: "M4 3h8l4 4v10H4zM12 3v4h4M7 10h6m-6 3h4",
  response: "M3 4h14v10H8l-5 3zM7 8h6m-6 3h3",
  Projection: "M2 15h5l6-9h5m-4-3 4 3-4 3M7 15h3m3 0h1m3 0h1",
  other: "M4 10h12M10 7v6",
};

export function sourceGlyph(source?: string | null) {
  switch (source?.toLowerCase()) {
    case "codex":
      return "codex";
    case "claude":
      return "claude";
    case "cursor":
      return "cursor";
    default:
      return "agent";
  }
}

export default function ActivityGlyph(props: { name: string }) {
  return (
    <svg class="activity-glyph" viewBox="0 0 20 20" aria-hidden="true">
      <path
        d={Object.hasOwn(paths, props.name) ? paths[props.name as keyof typeof paths] : paths.other}
      />
    </svg>
  );
}
