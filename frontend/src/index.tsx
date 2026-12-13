import { render } from "solid-js/web";
import { Navigate, Route, Router } from "@solidjs/router";
import App from "./App";
import { lazyRoute } from "./lib/lazyRoute";
import type { ActivityPageProps } from "./pages/ActivityPage";
import "./theme.css";
import "./activity.css";

const ActivityPage = lazyRoute<ActivityPageProps>(() => import("./pages/ActivityPage"));
const BoardPage = lazyRoute(() => import("./pages/BoardPage"));
const BroadcastsPage = lazyRoute(() => import("./pages/BroadcastsPage"));
const CompanionPage = lazyRoute(() => import("./pages/CompanionPage"));
const GraphPage = lazyRoute(() => import("./pages/GraphPage"));
const IdeasPage = lazyRoute(() => import("./pages/IdeasPage"));
const ProjectsPage = lazyRoute(() => import("./pages/ProjectsPage"));
const RecallPage = lazyRoute(() => import("./pages/RecallPage"));
const SessionsPage = lazyRoute(() => import("./pages/SessionsPage"));

const root = document.getElementById("root");
const HomeRoute = () => <ActivityPage />;
// /stream is the promoted deep-link route (spec §6.6): the same workspace shell, locked to stream
// mode. `/` keeps rendering the stream directly and `?view=stream` links keep working.
const StreamRoute = () => <ActivityPage lockedMode="stream" />;

if (!root) {
  throw new Error("Missing #root mount point");
}

render(
  () => (
    <Router root={App}>
      <Route path="/" component={HomeRoute} />
      <Route path="/stream" component={StreamRoute} />
      <Route path="/sessions" component={SessionsPage} />
      <Route path="/sessions/:sessionId" component={SessionsPage} />
      <Route
        path="/search"
        component={() => <Navigate href={({ location }) => `/${location.search}`} />}
      />
      <Route path="/recall" component={RecallPage} />
      <Route path="/projects" component={ProjectsPage} />
      <Route path="/projects/:projectKey" component={ProjectsPage} />
      <Route path="/graph" component={GraphPage} />
      <Route path="/ideas" component={IdeasPage} />
      <Route path="/board" component={BoardPage} />
      <Route path="/broadcasts" component={BroadcastsPage} />
      <Route path="/companion" component={CompanionPage} />
    </Router>
  ),
  root,
);
