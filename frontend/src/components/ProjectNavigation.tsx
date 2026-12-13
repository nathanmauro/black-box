export default function ProjectNavigation(props: { current: "projects" | "graph" | "braids" }) {
  return (
    <nav class="projects-workspace-nav" aria-label="Project workspaces">
      <a href="/projects" aria-current={props.current === "projects" ? "page" : undefined}>
        Projects
      </a>
      <a href="/graph" aria-current={props.current === "graph" ? "page" : undefined}>
        Graph
      </a>
      <a
        href="/projects?view=braids"
        aria-current={props.current === "braids" ? "page" : undefined}
      >
        Saved braids
      </a>
    </nav>
  );
}
