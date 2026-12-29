import ActivityGlyph, { sourceGlyph } from "../components/ActivityGlyph";
import EventIndex from "../components/EventIndex";
import EmptyState from "../components/EmptyState";
import {
  insideLoadedHistory,
  readTranscriptArrivals,
  type EventPosition,
} from "../lib/transcriptArrivals";
import { useNavigate, useParams, useSearchParams } from "@solidjs/router";
import {
  batch,
  createEffect,
  createMemo,
  createResource,
  createSignal,
  createUniqueId,
  For,
  onCleanup,
  onMount,
  on,
  Show,
  useContext,
  untrack,
} from "solid-js";
import CommandRow from "../components/CommandRow";
import CommandDurationDistribution from "../components/CommandDurationDistribution";
import {
  commandTiming,
  formatCommandDuration,
  sessionCommands,
  type SessionCommand,
} from "../lib/sessionCommands";
import VirtualReaderList, { type ReaderScroll } from "../components/VirtualReaderList";
import ConversationNavigator, {
  type ConversationNavigatorTurn,
} from "../components/ConversationNavigator";
import SessionLineage from "../components/SessionLineage";
import SourceDot from "../components/SourceDot";
import { EventRenderer, ReaderText } from "../components/events/EventRow";
import {
  getEvent,
  getProjectSessions,
  getSession,
  getSessionChildCounts,
  getSessionDag,
  getSessionEvents,
  getSessionLinks,
  getSessionTranscript,
  getSessions,
  type AgentEvent,
  type AgentSession,
  type ProjectSummary,
  type SessionLink,
  type SessionTranscriptResponse,
} from "../lib/api";
import { sourceColor, sourceLabel, timeAgo, truncatePath } from "../lib/format";
import { distinctTitle, humanOnly, leadLine, withHumanText } from "../lib/humanOnly";
import { projectMatchesSession } from "../lib/projects";
import { parseQuery } from "../lib/query";
import { readerTextPreview } from "../lib/payloadPreview";
import {
  filterSessionTranscriptTurns,
  isSessionMemoryEvent as isMemoryEvent,
  isSessionReaderEvent as isPrimaryReaderEvent,
  mergeSessionPages,
  sessionConversationRole as conversationRole,
} from "../lib/sessionTranscript";
import { LiveStoreContext } from "../lib/sse";
import { sourceFilter } from "../lib/stores";

export type SessionsPageProps = {
  indexMount?: HTMLElement;
  selectedSessionId?: string;
  targetEventId?: string;
  project?: ProjectSummary | null;
  defaultToFirst?: boolean;
  onSelectSession?: (id: string) => void;
  params?: unknown;
  location?: unknown;
  data?: unknown;
  children?: unknown;
};

type PromptTurn = {
  id: string;
  prompt: AgentEvent | null;
  events: AgentEvent[];
};

type ReaderMode = "turns" | "commands";
type ReaderAnchor = { id: string; top: number };
type ReadingPositions = Partial<Record<ReaderMode, ReaderAnchor>>;
type ReaderGroup = {
  id: string;
  turnId: string;
  events: AgentEvent[];
  first: boolean;
  preamble: boolean;
  missingResponse: boolean;
};

type ProjectSessionResult = {
  projectKey: string;
  sessions: AgentSession[];
};

type SessionTranscriptRequest = {
  sessionId: string;
  targetEventId?: string;
  query: string;
  humanOnly: boolean;
};

type SessionTranscriptState = SessionTranscriptResponse & {
  query: string;
  humanOnly: boolean;
  legacyFallback: boolean;
};

const DUPLICATE_PROMPT_WINDOW_MS = 2 * 60 * 1_000;
const RECENT_SESSION_LIMIT = 120;
const VIRTUAL_READER_THRESHOLD = 20;
const OLDER_PAGE_LIMIT = 250;
const TRANSCRIPT_PAGE_LIMIT = 50;
const TRANSCRIPT_SEARCH_DEBOUNCE_MS = 240;
const EMPTY_TRANSCRIPT: SessionTranscriptState = {
  sessionId: "",
  available: true,
  complete: true,
  reason: null,
  limit: TRANSCRIPT_PAGE_LIMIT,
  count: 0,
  events: [],
  nextBefore: null,
  query: "",
  humanOnly: false,
  legacyFallback: false,
};

export default function SessionsPage(props: SessionsPageProps = {}) {
  const params = useParams<{ sessionId?: string }>();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams<{ reveal?: string }>();
  // Only an explicit direct source link can reveal one session without changing saved filters.
  const revealLinkedSession = () =>
    Boolean(
      params.sessionId &&
      !props.selectedSessionId &&
      !props.project &&
      searchParams.reveal === "session",
    );
  const readerHumanOnly = () => humanOnly() && !revealLinkedSession();
  const live = useContext(LiveStoreContext);
  let transcriptGeneration = 0;
  let readerInteraction = 0;

  function interruptAnchorRestore() {
    readerInteraction++;
  }

  let timelinePane!: HTMLDivElement;
  const [virtualScroll, setVirtualScroll] = createSignal<ReaderScroll>();
  const [visibleTurn, setVisibleTurn] = createSignal("");
  const [readerMode, setReaderMode] = createSignal<ReaderMode>("turns");
  const [expandedCommands, setExpandedCommands] = createSignal(new Set<string>());
  const [pendingSearchRestore, setPendingSearchRestore] = createSignal<{
    anchor: ReaderAnchor;
    mode: ReaderMode;
    interaction: number;
  }>();
  const commandsMode = () => readerMode() === "commands";
  let readingPositions: ReadingPositions = {};
  let positionsBeforeSearch: ReadingPositions | undefined;

  function switchReaderMode(mode: ReaderMode) {
    if (mode === readerMode()) {
      return;
    }

    interruptAnchorRestore();
    readingPositions[readerMode()] =
      (timelinePane && captureReaderAnchor(timelinePane)) || undefined;
    setActiveSearchTurnId("");
    setReaderMode(mode);

    if (!timelinePane) {
      return;
    }

    const anchor = readingPositions[mode];

    if (anchor) {
      void restoreReaderAnchor(anchor, () => readerMode() === mode);
    } else {
      timelinePane.scrollTop = 0;
    }
  }

  const [sessionFilter, setSessionFilter] = createSignal("");
  const [transcriptQuery, setTranscriptQuery] = createSignal("");
  const [debouncedTranscriptQuery, setDebouncedTranscriptQuery] = createSignal("");
  const [activeSearchTurnId, setActiveSearchTurnId] = createSignal("");
  const [baselineEvents, setBaselineEvents] = createSignal(EMPTY_TRANSCRIPT);
  const [olderEventsLoading, setOlderEventsLoading] = createSignal(false);
  const [olderEventsError, setOlderEventsError] = createSignal("");
  const [showMemoryEvents, setShowMemoryEvents] = createSignal(false);
  const compactMedia =
    typeof window.matchMedia === "function" ? window.matchMedia("(max-width: 880px)") : null;
  const [compactReader, setCompactReader] = createSignal(compactMedia?.matches ?? false);
  const [chooserOpen, setChooserOpen] = createSignal(false);
  const [detailsOpen, setDetailsOpen] = createSignal(false);
  const chooserId = createUniqueId();
  const titleDetailsId = createUniqueId();
  const summaryDetailsId = createUniqueId();
  let pageElement: HTMLElement | undefined;
  let chooserButton: HTMLButtonElement | undefined;
  let detailsButton: HTMLButtonElement | undefined;
  let sessionSearch: HTMLInputElement | undefined;
  let readerHeading: HTMLHeadingElement | undefined;

  onMount(() => {
    const update = () => {
      const focused = document.activeElement as HTMLElement | null;
      const compact = compactMedia?.matches ?? false;
      const selected = selectedId();

      // A dismissed mobile chooser filter must not remove the current reader on desktop.
      if (!compact && selected && !filteredSessions().some((session) => session.id === selected)) {
        setSessionFilter("");
      }

      setCompactReader(compact);
      setChooserOpen(false);
      setDetailsOpen(false);
      queueMicrotask(() => {
        if (focused && pageElement?.contains(focused) && focused.closest("[hidden]")) {
          (compact ? chooserButton : (readerHeading ?? sessionSearch))?.focus({
            preventScroll: true,
          });
        }
      });
    };

    compactMedia?.addEventListener("change", update);
    onCleanup(() => compactMedia?.removeEventListener("change", update));
  });
  const [allSessions, { refetch: refetchSessions }] = createResource(
    () => (props.project ? null : { source: sourceFilter.key(), human: humanOnly() }),
    async ({ human }) =>
      sourceFilter.matches(await getSessions(RECENT_SESSION_LIMIT, false, human)),
    { initialValue: [] as AgentSession[] },
  );
  const [projectSessions, { refetch: refetchProjectSessions }] = createResource(
    () => ({ projectKey: props.project?.projectKey, human: humanOnly() }),
    async ({ projectKey, human }): Promise<ProjectSessionResult | null> =>
      projectKey
        ? {
            projectKey,
            sessions: (await getProjectSessions(projectKey, RECENT_SESSION_LIMIT, human)).filter(
              (s) => !s.spawnedBy,
            ),
          }
        : null,
    { initialValue: null as ProjectSessionResult | null },
  );
  const sessionListFailed = () =>
    Boolean(props.project ? projectSessions.error : allSessions.error);
  const scopedProjectSessions = createMemo(() => {
    const projectKey = props.project?.projectKey;
    const result = projectSessions.error ? null : projectSessions();

    if (!projectKey || result?.projectKey !== projectKey) {
      return [];
    }

    return sourceFilter.matches(result.sessions);
  });
  const requestedSessionId = createMemo(() => props.selectedSessionId || params.sessionId || "");
  const [requestedSession, { refetch: refetchRequestedSession }] = createResource(
    requestedSessionId,
    async (id) => {
      if (!id) {
        return null;
      }

      try {
        return await getSession(id);
      } catch {
        return null;
      }
    },
    { initialValue: null as AgentSession | null },
  );
  const sessions = createMemo(() => {
    // Hide stale nonhuman rows immediately while the server-filtered request is refreshing.
    const recent = props.project ? scopedProjectSessions() : allSessions.error ? [] : allSessions();
    const listed = recent.filter(
      (session) => !humanOnly() || Boolean(session.firstHumanTurn?.trim()),
    );
    const requested = requestedSession();

    if (revealLinkedSession() && requested?.id === requestedSessionId()) {
      return [requested, ...listed.filter((session) => session.id !== requested.id)];
    }

    if (humanOnly() && !props.targetEventId && !requested?.firstHumanTurn?.trim()) {
      return listed;
    }

    if (!requested || listed.some((session) => session.id === requested.id)) {
      return listed;
    }

    if (props.project && !projectMatchesSession(props.project, requested)) {
      return listed;
    }

    if (!sourceFilter.matches([requested]).length) {
      return listed;
    }

    return [requested, ...listed];
  });
  const filteredSessions = createMemo(() => filterSessions(sessions(), sessionFilter()));
  const requestedExcludedByHumanMode = createMemo(() => {
    const requested = requestedSession();

    return (
      humanOnly() &&
      !revealLinkedSession() &&
      !props.targetEventId &&
      requested?.id === requestedSessionId() &&
      !requested.firstHumanTurn?.trim() &&
      (!props.project || projectMatchesSession(props.project, requested)) &&
      sourceFilter.matches([requested]).length > 0
    );
  });
  const selectedId = createMemo(() => {
    // Searching the mobile chooser must not switch the reader before a session is chosen.
    const scopedSessions = compactReader() ? sessions() : filteredSessions();
    const requestedId = requestedSessionId();

    if (revealLinkedSession()) {
      return requestedSession()?.id === requestedId ? requestedId : "";
    }

    if (requestedId && scopedSessions.some((session) => session.id === requestedId)) {
      return requestedId;
    }

    if (requestedId && requestedSession.loading) {
      return "";
    }

    return props.defaultToFirst || requestedExcludedByHumanMode()
      ? (scopedSessions[0]?.id ?? "")
      : "";
  });
  const selectedSession = createMemo(() =>
    (compactReader() || revealLinkedSession() ? sessions() : filteredSessions()).find(
      (session) => session.id === selectedId(),
    ),
  );

  createEffect(() => {
    if (!requestedExcludedByHumanMode() || allSessions.loading || projectSessions.loading) {
      return;
    }

    const requested = requestedSession();
    const selected = selectedId();

    if (
      requested?.id === requestedSessionId() &&
      !requested.firstHumanTurn?.trim() &&
      selected &&
      selected !== requested.id
    ) {
      selectSession(selected);
    }
  });

  const chooserVisible = () =>
    !compactReader() || chooserOpen() || (!selectedSession() && !revealLinkedSession());

  function toggleChooser() {
    const open = !chooserVisible();

    setChooserOpen(open);

    if (open) {
      setDetailsOpen(false);
    }

    queueMicrotask(() => (open ? sessionSearch : chooserButton)?.focus({ preventScroll: true }));
  }

  function handleDisclosureEscape(event: KeyboardEvent) {
    if (event.key !== "Escape" || event.defaultPrevented || !compactReader()) {
      return;
    }

    if (chooserOpen() && (selectedSession() || revealLinkedSession())) {
      event.preventDefault();
      setChooserOpen(false);
      chooserButton?.focus({ preventScroll: true });
    } else if (detailsOpen()) {
      event.preventDefault();
      setDetailsOpen(false);
      detailsButton?.focus({ preventScroll: true });
    }
  }

  const [lineageDag, { refetch: refetchLineageDag }] = createResource(
    () => (selectedId() ? selectedId() : undefined),
    async (sessionId) => ({ sessionId, dag: await getSessionDag(sessionId) }),
  );
  const lineageDagData = createMemo(() => {
    if (lineageDag.error) {
      return null;
    }

    const result = lineageDag();

    if (!result || result.sessionId !== selectedId()) {
      return null;
    }

    const dag = result.dag;

    return dag && dag.nodes.filter((node) => node.type === "session").length > 1 ? dag : null;
  });
  const railSessionIds = createMemo(() => sessions().map((session) => session.id));
  const [childCounts, { refetch: refetchChildCounts }] = createResource(
    () => railSessionIds().join(","),
    async () => getSessionChildCounts(railSessionIds()),
    { initialValue: {} as Record<string, number> },
  );
  // Reading a resource in the errored state throws — guard the same way lineageDagData guards
  // lineageDag.error, so a rejected batch (e.g. a chunk request failing) degrades the rail to "no
  // expanders" instead of crashing the whole session list (there is no ErrorBoundary above this).
  const childCountsData = createMemo<Record<string, number>>(() =>
    childCounts.error ? {} : childCounts(),
  );
  const [expandedParents, setExpandedParents] = createSignal<ReadonlySet<string>>(
    new Set<string>(),
  );
  const isExpanded = (id: string) => expandedParents().has(id);

  const toggleExpanded = (id: string) => {
    setExpandedParents((current) => {
      const next = new Set(current);

      if (next.has(id)) {
        next.delete(id);
      } else {
        next.add(id);
      }

      return next;
    });
  };

  const lateArrivals = new Map<string, EventPosition>();
  let transcriptRequest = 0;
  const [transcript, { refetch: refetchEvents, mutate: mutateTranscript }] = createResource(
    (): SessionTranscriptRequest | undefined => {
      const sessionId = selectedId();

      return sessionId
        ? {
            sessionId,
            targetEventId: props.targetEventId,
            query: debouncedTranscriptQuery(),
            humanOnly: readerHumanOnly(),
          }
        : undefined;
    },
    async (
      { sessionId, targetEventId, query, humanOnly: human },
      info,
    ): Promise<SessionTranscriptState> => {
      const currentRequest = ++transcriptRequest;
      const arrivals = [...lateArrivals.values()];
      try {
        const response = await getSessionTranscript(sessionId, {
          limit: TRANSCRIPT_PAGE_LIMIT,
          q: query || undefined,
          humanOnly: human || undefined,
        });
        const listed = (
          !query && targetEventId
            ? await mergeExactTarget(response.events, sessionId, targetEventId)
            : response.events
        ).map((event) => withHumanText(event, human));
        const restoring = !query && Boolean(info.value?.query);
        const previous = restoring ? untrack(baselineEvents) : (info.value ?? EMPTY_TRANSCRIPT);
        const preservePages =
          (info.refetching || restoring) &&
          previous.sessionId === sessionId &&
          previous.query === query &&
          previous.humanOnly === human &&
          (previous.count > TRANSCRIPT_PAGE_LIMIT ||
            (arrivals.length > 0 &&
              !previous.nextBefore &&
              previous.count === TRANSCRIPT_PAGE_LIMIT)) &&
          listed.some((event) => event.id === previous.events[0]?.id);
        let recovered: AgentEvent[] = [];
        if (preservePages && arrivals.length) {
          try {
            recovered = await readTranscriptArrivals(
              arrivals,
              previous.events,
              listed,
              (before, limit) =>
                getSessionTranscript(sessionId, {
                  before,
                  limit,
                  q: query || undefined,
                  humanOnly: human || undefined,
                }),
            );
            if (currentRequest === transcriptRequest) {
              for (const arrival of arrivals) lateArrivals.delete(arrival.id);
            }
          } catch {
            // Keep the loaded window and retry unresolved notifications on the next refresh.
          }
        }
        const events = preservePages
          ? mergeSessionPages(
              [...listed, ...recovered.map((row) => withHumanText(row, human))],
              previous.events,
            )
          : listed;
        if (
          recovered.length &&
          currentRequest === transcriptRequest &&
          virtualScroll() &&
          timelinePane
        ) {
          const anchor = captureReaderAnchor(timelinePane);
          if (anchor)
            void restoreReaderAnchor(
              anchor,
              () => currentRequest === transcriptRequest && selectedId() === sessionId,
            );
        }

        return {
          ...response,
          nextBefore: preservePages ? previous.nextBefore : response.nextBefore,
          count: events.length,
          events,
          query,
          humanOnly: human,
          legacyFallback: false,
        };
      } catch {
        const recorded = await (human
          ? getSessionEvents(sessionId, 2_000, true)
          : getSessionEvents(sessionId, 2_000));
        const listed = (
          !query && targetEventId
            ? await mergeExactTarget(recorded, sessionId, targetEventId)
            : recorded
        ).map((event) => withHumanText(event, human));

        return {
          sessionId,
          available: false,
          complete: false,
          reason: null,
          limit: 2_000,
          count: listed.length,
          events: listed,
          nextBefore: null,
          query,
          humanOnly: human,
          legacyFallback: true,
        };
      }
    },
    { initialValue: EMPTY_TRANSCRIPT },
  );
  const transcriptData = createMemo<SessionTranscriptState>(() =>
    transcript.error ? EMPTY_TRANSCRIPT : transcript(),
  );
  const searchPending = createMemo(
    () =>
      transcriptQuery().trim() !== debouncedTranscriptQuery() ||
      (Boolean(debouncedTranscriptQuery()) &&
        transcriptData().query !== debouncedTranscriptQuery()),
  );
  const transcriptLoading = createMemo(() => transcript.loading || searchPending());
  const readerPending = createMemo(
    () =>
      searchPending() ||
      (transcript.loading &&
        (transcriptData().sessionId !== selectedId() ||
          transcriptData().humanOnly !== readerHumanOnly() ||
          transcriptData().query !== debouncedTranscriptQuery())),
  );
  const newestEvents = createMemo(() => {
    const data = transcriptData();

    if (!data.query) {
      return data.events;
    }

    const baseline = baselineEvents();

    return mergeSessionPages(
      baseline.sessionId === data.sessionId ? baseline.events : [],
      data.events,
    );
  });
  const timelineEvents = createMemo(() => [...newestEvents()].reverse());
  const visibleEvents = createMemo(() =>
    timelineEvents().filter(
      (event) =>
        event.id === props.targetEventId ||
        isPrimaryReaderEvent(event) ||
        (showMemoryEvents() && isMemoryEvent(event)),
    ),
  );
  const groupedPromptTurns = createMemo(() => groupPromptTurns(visibleEvents()));
  const searchResultIds = createMemo(
    () => new Set(transcriptData().query ? transcriptData().events.map((event) => event.id) : []),
  );
  const promptTurns = createMemo(() => {
    const turns = groupedPromptTurns();

    if (!transcriptData().query) {
      return turns;
    }

    if (transcriptData().legacyFallback) {
      return filterSessionTranscriptTurns(turns, transcriptData().query);
    }

    const matchingIds = searchResultIds();

    return turns.filter(
      (turn) =>
        turn.events.some((event) => matchingIds.has(event.id)) ||
        filterSessionTranscriptTurns([turn], transcriptData().query).length > 0,
    );
  });
  const matchingPromptTurns = createMemo(() => (transcriptData().query ? promptTurns() : []));
  const displayedPromptTurns = createMemo(() => promptTurns());
  const virtualMode = createMemo(() => {
    const visible = displayedPromptTurns().reduce((count, turn) => count + turn.events.length, 0);

    return (
      typeof ResizeObserver !== "undefined" &&
      visible > VIRTUAL_READER_THRESHOLD &&
      Math.max(visible, selectedSession()?.eventCount ?? 0) > 64
    );
  });
  const readerRows = createMemo<ReaderGroup[]>(() =>
    displayedPromptTurns().flatMap((turn) => {
      const missingResponse =
        Boolean(turn.prompt) &&
        !readerHumanOnly() &&
        !turn.events.some((event) => conversationRole(event) === "assistant");
      const base = { turnId: turn.id, preamble: !turn.prompt };

      if (!virtualMode()) {
        return [
          { ...base, id: turn.events[0].id, events: turn.events, first: true, missingResponse },
        ];
      }

      return turn.events.map((event, index) => ({
        ...base,
        id: event.id,
        events: [event],
        first: index === 0,
        missingResponse: missingResponse && index === turn.events.length - 1,
      }));
    }),
  );
  const commands = createMemo(() => {
    if (!commandsMode()) {
      return [];
    }

    const rows = sessionCommands(timelineEvents());
    const query = transcriptData().query;

    if (!query) {
      return rows;
    }

    const ids = searchResultIds();

    return rows.filter((row) => {
      if (
        !transcriptData().legacyFallback &&
        (ids.has(row.id) || (row.result && ids.has(row.result.id)))
      ) {
        return true;
      }

      const events =
        row.result && row.result !== row.source ? [row.source, row.result] : [row.source];

      return filterSessionTranscriptTurns([{ events }], query).length > 0;
    });
  });
  const timing = createMemo(() => commandTiming(commands()));
  const matches = createMemo(() => (commandsMode() ? commands() : matchingPromptTurns()));
  const matchLabel = () => (commandsMode() ? "command" : "turn");
  const memoryEventCount = createMemo(() => timelineEvents().filter(isMemoryEvent).length);
  const transcriptStatusNote = createMemo(() => {
    if (transcript.error) {
      return "Session events could not be loaded.";
    }

    const data = transcriptData();
    const reason = data.reason?.trim() ? ` (${data.reason.trim()})` : "";

    if (data.legacyFallback) {
      return "Full transcript service could not be reached; showing recorded events.";
    }

    if (!data.available && data.reason === "not-recorded") {
      return "Showing recorded events. No source transcript was recorded for this session.";
    }

    if (!data.available) {
      return `Source transcript unavailable; showing recorded events${reason}.`;
    }

    if (!data.complete) {
      return `Source transcript may be incomplete${reason}.`;
    }

    return "";
  });
  const activeSearchPosition = createMemo(() =>
    matches().findIndex((row) => row.id === activeSearchTurnId()),
  );
  const navigatorTurns = createMemo<ConversationNavigatorTurn[]>(() =>
    displayedPromptTurns().flatMap((turn) =>
      turn.prompt
        ? [
            {
              id: turn.id,
              prompt: turn.prompt,
              responses: turn.events.filter((event) => conversationRole(event) === "assistant"),
            },
          ]
        : [],
    ),
  );

  createEffect(() => {
    const query = transcriptQuery().trim();
    const timer = window.setTimeout(
      () => setDebouncedTranscriptQuery(query),
      TRANSCRIPT_SEARCH_DEBOUNCE_MS,
    );

    onCleanup(() => window.clearTimeout(timer));
  });

  createEffect(() => {
    const data = transcriptData();

    if (
      !transcript.loading &&
      !transcript.error &&
      data.sessionId === selectedId() &&
      !data.query
    ) {
      setBaselineEvents(data);
    }
  });

  createEffect(
    on(
      () => props.targetEventId,
      (id) => {
        if (id) {
          setReaderMode("turns");
        }
      },
    ),
  );

  let searchSessionId = "";

  createEffect(() => {
    const nextSessionId = selectedId();

    if (searchSessionId && nextSessionId !== searchSessionId) {
      setReaderMode("turns");
      interruptAnchorRestore();
      readingPositions = {};
      positionsBeforeSearch = undefined;
      setPendingSearchRestore(undefined);
      setExpandedCommands(new Set<string>());
      setTranscriptQuery("");
      setDebouncedTranscriptQuery("");
      setActiveSearchTurnId("");
      setOlderEventsError("");
    }

    searchSessionId = nextSessionId;
  });

  createEffect(
    on([selectedId, debouncedTranscriptQuery, readerHumanOnly], () => {
      // A previous reader's response/finally must not own the new reader's page controls.
      lateArrivals.clear();
      transcriptGeneration++;
      setOlderEventsLoading(false);
      setOlderEventsError("");
    }),
  );

  function refreshReader() {
    void refetchSessions();
    void refetchProjectSessions();
    void refetchRequestedSession();
    void refetchEvents();
    void refetchChildCounts();
    void refetchLineageDag();
  }

  createEffect(() => {
    if (!live) {
      return;
    }

    let refetchTimer: number | undefined;

    const schedule = () => {
      if (refetchTimer !== undefined) {
        return;
      }

      refetchTimer = window.setTimeout(() => {
        refetchTimer = undefined;
        void refetchEvents();
        void refetchChildCounts();
        void refetchLineageDag();
      }, 180);
    };

    const stopSessions = live.onSessionUpdated((update) =>
      untrack(() => {
        if (update.sessionId === selectedId()) {
          schedule();
        }
      }),
    );
    // Replay contains event.appended frames; it need not repeat transient session.updated frames.
    const stopEvents = live.onEventAppended((event) =>
      untrack(() => {
        if (event.sessionId === selectedId()) {
          const loaded = transcriptData();
          if (
            loaded.sessionId === event.sessionId &&
            insideLoadedHistory(event, loaded.events, loaded.nextBefore, TRANSCRIPT_PAGE_LIMIT)
          ) {
            lateArrivals.set(event.id, { id: event.id, observedAt: event.observedAt });
          }
          schedule();
        }
      }),
    );
    const stopReset = live.onReset?.(() => {
      lateArrivals.clear();
      transcriptGeneration++;
      batch(() => {
        setBaselineEvents(EMPTY_TRANSCRIPT);
        mutateTranscript({ ...EMPTY_TRANSCRIPT });
        setOlderEventsLoading(false);
        setOlderEventsError("");
        setActiveSearchTurnId("");
        refreshReader();
      });
    });

    onCleanup(() => {
      window.clearTimeout(refetchTimer);
      stopSessions();
      stopEvents();
      stopReset?.();
    });
  });
  createEffect(
    on(
      () => live?.status(),
      (status, previous) => {
        if (status === "live" && previous === "down") {
          refreshReader();
        }
      },
      { defer: true },
    ),
  );

  const linkedTarget = createMemo(() => ({
    sessionId: selectedId(),
    eventId: props.targetEventId,
  }));
  let revealedTarget: ReturnType<typeof linkedTarget> | undefined;

  createEffect(() => {
    const initialTarget = linkedTarget();
    const id = initialTarget.eventId;

    if (
      !id ||
      initialTarget === revealedTarget ||
      commandsMode() ||
      transcript.loading ||
      (compactReader() && (chooserVisible() || detailsOpen()))
    ) {
      return;
    }

    const scroll = virtualScroll();
    const index = readerRows().findIndex((row) => row.events.some((event) => event.id === id));

    if (index < 0) {
      return;
    }

    let active = true;

    onCleanup(() => {
      active = false;
    });

    const reveal = () => {
      const element = document.getElementById(`event-${id}`);

      if (!active || !element) {
        return;
      }

      if (compactReader()) {
        // Scroll only the reader so the mobile controls remain accessible.
        const pane = element.closest<HTMLElement>(".timeline-pane");

        if (pane) {
          const rect = element.getBoundingClientRect();
          const bounds = pane.getBoundingClientRect();

          pane.scrollTop +=
            rect.top - bounds.top - Math.max(0, (pane.clientHeight - rect.height) / 2);
        }

        element.focus({ preventScroll: true });
      } else {
        element.scrollIntoView?.({ block: "center" });
      }

      // A live append must preserve where the reader went after following this link.
      revealedTarget = initialTarget;
    };

    if (scroll) {
      scroll(index, "center");
      requestAnimationFrame(reveal);
    } else {
      queueMicrotask(reveal);
    }
  });

  function renderCommand(row: SessionCommand) {
    // Either half can arrive first as cursor pages and live completions populate a command.
    const expanded = () =>
      expandedCommands().has(row.id) ||
      Boolean(row.result && expandedCommands().has(row.result.id));

    const toggle = () => {
      const wasExpanded = expanded();
      const next = new Set(expandedCommands());

      for (const id of [row.id, row.result?.id]) {
        if (!id) {
          continue;
        }

        if (wasExpanded) {
          next.delete(id);
        } else {
          next.add(id);
        }
      }

      setExpandedCommands(next);
    };

    return (
      <CommandRow
        row={row}
        expanded={expanded()}
        current={activeSearchTurnId() === row.id}
        onToggle={toggle}
      />
    );
  }

  function scrollToTurn(id: string, align: "start" | "center") {
    interruptAnchorRestore();
    const scroll = virtualScroll();

    if (scroll) {
      const index = readerRows().findIndex((row) => row.turnId === id);

      if (index >= 0) {
        scroll(index, align);
      }
    } else {
      document.getElementById(id)?.scrollIntoView?.({
        block: align,
        behavior: prefersReducedMotion() ? "auto" : "smooth",
      });
    }
  }

  function selectSession(id: string) {
    if (compactReader()) {
      setChooserOpen(false);
      setDetailsOpen(false);
      queueMicrotask(() => readerHeading?.focus({ preventScroll: true }));
    }

    if (props.onSelectSession) {
      props.onSelectSession(id);

      return;
    }

    navigate(`/sessions/${encodeURIComponent(id)}`);
  }

  function updateTranscriptQuery(value: string) {
    const mode = readerMode();

    if (value.trim()) {
      if (!transcriptQuery().trim()) {
        positionsBeforeSearch = {
          ...readingPositions,
          [mode]: (timelinePane && captureReaderAnchor(timelinePane)) || undefined,
        };
      }

      readingPositions = {};
      setPendingSearchRestore(undefined);
    } else if (positionsBeforeSearch) {
      readingPositions = positionsBeforeSearch;
      positionsBeforeSearch = undefined;
      const anchor = readingPositions[mode];

      if (anchor) {
        setPendingSearchRestore({ anchor, mode, interaction: readerInteraction });
      }
    }

    setTranscriptQuery(value);
    setActiveSearchTurnId("");
    setOlderEventsError("");
  }

  createEffect(() => {
    const initialRestore = pendingSearchRestore();

    if (!initialRestore || readerPending() || transcriptQuery().trim() || transcriptData().query) {
      return;
    }

    const active = () =>
      readerMode() === initialRestore.mode &&
      !transcriptQuery().trim() &&
      readerInteraction === initialRestore.interaction;

    setPendingSearchRestore(undefined);

    if (active()) {
      void restoreReaderAnchor(initialRestore.anchor, active);
    }
  });

  function moveTranscriptSearch(direction: -1 | 1) {
    const turns = matches();

    if (transcriptLoading() || !transcriptQuery().trim() || !turns.length) {
      return;
    }

    const current = activeSearchPosition();
    const next =
      current < 0
        ? direction > 0
          ? 0
          : turns.length - 1
        : (current + direction + turns.length) % turns.length;
    const turn = turns[next];

    setActiveSearchTurnId(turn.id);
    queueMicrotask(() => {
      if (!commandsMode()) {
        scrollToTurn(turn.id, "center");
      } else if (virtualScroll()) {
        virtualScroll()?.(next, "center");
      } else {
        document.getElementById(`command-${turn.id}`)?.scrollIntoView?.({ block: "center" });
      }
    });
  }

  async function restoreReaderAnchor(anchor: ReaderAnchor, active: () => boolean) {
    // Measured rows may have very different heights from their estimates. Retain the exact
    // reading line after the virtualizer lays out a prepended page and measures its neighbors.
    const interaction = readerInteraction;

    for (let frame = 0; frame < 4 && active(); frame++) {
      await new Promise<void>((resolve) => requestAnimationFrame(() => resolve()));

      if (!active() || readerInteraction !== interaction) {
        return;
      }

      const element = document.getElementById(anchor.id);

      if (!element) {
        const index = commandsMode()
          ? commands().findIndex((row) => `command-${row.id}` === anchor.id)
          : readerRows().findIndex((row) => `event-${row.id}` === anchor.id);

        if (index >= 0) {
          virtualScroll()?.(index, "start");
        }
      } else {
        const delta =
          element.getBoundingClientRect().top -
          timelinePane.getBoundingClientRect().top -
          anchor.top;

        if (Math.abs(delta) < 1) {
          return;
        }

        timelinePane.scrollBy({ top: delta, behavior: "instant" });
      }
    }
  }

  async function loadOlderTranscriptEvents() {
    const current = transcriptData();
    const before = current.nextBefore;

    if (!before || olderEventsLoading() || transcriptLoading()) {
      return;
    }

    const generation = ++transcriptGeneration;
    const sessionId = current.sessionId;
    const query = current.query;
    const human = current.humanOnly;

    setOlderEventsLoading(true);
    setOlderEventsError("");

    try {
      const response = await getSessionTranscript(sessionId, {
        limit:
          current.count >= TRANSCRIPT_PAGE_LIMIT * 2 ? OLDER_PAGE_LIMIT : TRANSCRIPT_PAGE_LIMIT,
        before,
        q: query || undefined,
        humanOnly: human || undefined,
      });

      if (
        generation !== transcriptGeneration ||
        selectedId() !== sessionId ||
        debouncedTranscriptQuery() !== query
      ) {
        return;
      }

      const olderEvents = response.events.map((event) => withHumanText(event, human));
      const anchor = virtualScroll() && captureReaderAnchor(timelinePane);

      mutateTranscript((latest) => {
        if (
          latest.sessionId !== sessionId ||
          latest.query !== query ||
          latest.humanOnly !== human ||
          latest.nextBefore !== before
        ) {
          return latest;
        }

        const merged = mergeSessionPages(latest.events, olderEvents);

        return {
          ...latest,
          available: latest.available && response.available,
          complete: latest.complete && response.complete,
          reason: latest.reason ?? response.reason,
          limit: response.limit,
          count: merged.length,
          events: merged,
          nextBefore: response.nextBefore,
        };
      });

      if (anchor) {
        const stillCurrent = () =>
          generation === transcriptGeneration && selectedId() === sessionId;

        await restoreReaderAnchor(anchor, stillCurrent);
      }
    } catch {
      if (
        generation === transcriptGeneration &&
        selectedId() === sessionId &&
        debouncedTranscriptQuery() === query &&
        transcriptData().nextBefore === before
      ) {
        setOlderEventsError("Older transcript events could not be loaded. Try again.");
      }
    } finally {
      if (generation === transcriptGeneration) {
        setOlderEventsLoading(false);
      }
    }
  }

  function renderGroup(row: ReaderGroup) {
    return (
      <section
        id={row.first ? row.turnId : undefined}
        classList={{
          "prompt-turn": true,
          "conversation-turn": true,
          "prompt-turn--start": row.first,
          "prompt-turn--preamble": row.preamble,
          "prompt-turn--search-active": activeSearchTurnId() === row.turnId,
        }}
      >
        <For each={row.events}>
          {(event) => (
            <ReaderEvent
              event={event}
              target={props.targetEventId === event.id}
              humanOnly={readerHumanOnly()}
            />
          )}
        </For>
        <Show when={row.missingResponse}>
          <p class="conversation-response-missing">Agent response not captured for this turn.</p>
        </Show>
      </section>
    );
  }

  return (
    <>
      <Show
        when={props.indexMount && selectedSession() && !transcriptLoading() && !compactReader()}
      >
        <EventIndex
          mount={props.indexMount}
          events={displayedPromptTurns().flatMap((turn) => turn.events)}
          onJump={(id) => {
            const row = document.getElementById(`event-${id}`);

            row?.focus({ preventScroll: true });
            row?.scrollIntoView({ block: "center" });
          }}
        />
      </Show>
      <section class="sessions-page" ref={pageElement} onKeyDown={handleDisclosureEscape}>
        <div class="session-mobile-controls" hidden={!compactReader()}>
          <button
            type="button"
            ref={chooserButton}
            aria-controls={chooserId}
            aria-expanded={chooserVisible()}
            disabled={!selectedSession() && !revealLinkedSession()}
            onClick={toggleChooser}
          >
            Sessions <span>{sessions().length.toLocaleString()}</span>
          </button>
          <button
            type="button"
            ref={detailsButton}
            aria-controls={`${titleDetailsId} ${summaryDetailsId}`}
            aria-expanded={detailsOpen()}
            disabled={!selectedSession() || chooserVisible()}
            onClick={() => setDetailsOpen((open) => !open)}
          >
            Session details
          </button>
        </div>
        <aside
          id={chooserId}
          class="session-list-pane"
          aria-label="Session chooser"
          hidden={!chooserVisible()}
        >
          <div class="pane-head">
            <span class="eyebrow">
              <ActivityGlyph name="sessions" />
              Sessions
            </span>
            <span>
              {filteredSessions().length.toLocaleString()} / {sessions().length.toLocaleString()}
            </span>
          </div>
          <div class="session-filter-bar">
            <label for="session-filter">Find sessions</label>
            <div class="session-filter-row">
              <input
                id="session-filter"
                ref={sessionSearch}
                onFocus={() => {
                  if (compactReader()) {
                    setChooserOpen(true);
                  }
                }}
                value={sessionFilter()}
                onInput={(event) => setSessionFilter(event.currentTarget.value)}
                placeholder="Find by prompt, source or project"
                title="Try source:codex project:example or a phrase"
                autocomplete="off"
              />
              <button
                type="button"
                aria-label="Clear session filters"
                disabled={!sessionFilter().trim()}
                onClick={() => setSessionFilter("")}
              >
                Clear
              </button>
            </div>
          </div>
          <Show when={sessionListFailed()}>
            <p class="empty-state" role="status">
              Session list unavailable. Reload to sign in or try again.
            </p>
          </Show>
          <Show
            when={filteredSessions().length || sessionListFailed()}
            fallback={
              <p class="empty-state session-list-empty">
                <Show when={compactReader() && !allSessions.loading && !projectSessions.loading}>
                  <svg aria-hidden="true" viewBox="0 0 480 300">
                    <use href="/instruments.svg#activity" />
                  </svg>
                </Show>
                {allSessions.loading || projectSessions.loading
                  ? "Loading sessions..."
                  : sessionFilter().trim() || sourceFilter.key() || props.project
                    ? "No sessions match the active filters."
                    : humanOnly()
                      ? "No sessions with human turns recorded yet."
                      : "No sessions recorded yet."}
              </p>
            }
          >
            <div class="session-rows">
              <For each={filteredSessions()}>
                {(session) => (
                  <div class="session-row-block">
                    <div class="session-row-line">
                      <button
                        type="button"
                        classList={{
                          "session-row": true,
                          "session-row--active": session.id === selectedId(),
                        }}
                        aria-current={session.id === selectedId() ? "true" : undefined}
                        onClick={() => selectSession(session.id)}
                      >
                        <SourceDot
                          source={session.source}
                          glyph={<ActivityGlyph name={sourceGlyph(session.source)} />}
                        />
                        <span class="session-row-main">
                          <strong>
                            {leadLine(session.firstHumanTurn) ||
                              session.title ||
                              session.clientSessionId}
                          </strong>
                          <Show
                            when={
                              leadLine(session.firstHumanTurn) &&
                              distinctTitle(session.title, session.firstHumanTurn)
                            }
                          >
                            {(secondary) => (
                              <span class="session-row-title-secondary">{secondary()}</span>
                            )}
                          </Show>
                          <Show when={revealLinkedSession() && session.id === requestedSessionId()}>
                            <span class="session-linked-badge">Linked</span>
                          </Show>
                          <small>
                            <span class="session-event-total">
                              {session.eventCount.toLocaleString()}{" "}
                              {session.eventCount === 1 ? "event" : "events"}
                            </span>
                            <span class="session-row-cwd" title={session.cwd ?? undefined}>
                              {truncatePath(session.cwd)}
                            </span>
                            <time datetime={session.lastSeenAt}>{timeAgo(session.lastSeenAt)}</time>
                          </small>
                        </span>
                      </button>
                      <Show when={(childCountsData()[session.id] ?? 0) > 0}>
                        <button
                          type="button"
                          class="session-expander"
                          aria-expanded={isExpanded(session.id)}
                          aria-label={`Toggle ${childCountsData()[session.id]} subagent sessions`}
                          onClick={() => toggleExpanded(session.id)}
                        >
                          <span aria-hidden="true">{isExpanded(session.id) ? "−" : "+"}</span>
                          {childCountsData()[session.id]}
                        </button>
                      </Show>
                    </div>
                    <Show when={isExpanded(session.id)}>
                      <SessionChildRows parentId={session.id} onSelect={selectSession} />
                    </Show>
                  </div>
                )}
              </For>
            </div>
          </Show>
        </aside>

        <section class="session-detail-pane" hidden={compactReader() && chooserVisible()}>
          <Show
            when={selectedSession()}
            fallback={
              <div class="empty-detail">
                <Show
                  when={revealLinkedSession()}
                  fallback={
                    <Show
                      when={!allSessions.loading && !projectSessions.loading}
                      fallback={<p>Loading sessions…</p>}
                    >
                      <EmptyState
                        art="activity"
                        title={sessions().length ? "Select a session" : "Session history"}
                      >
                        <Show
                          when={sessions().length}
                          fallback={
                            <p>
                              Recorded turns, tool calls and decisions appear here when a session is
                              available.
                            </p>
                          }
                        >
                          <p>Use the list or ⌘K to jump into a recorded trace.</p>
                          <button
                            class="secondary-action"
                            type="button"
                            onClick={() => sessionSearch?.focus()}
                          >
                            Search sessions
                          </button>
                        </Show>
                      </EmptyState>
                    </Show>
                  }
                >
                  <h1>
                    {requestedSession.loading
                      ? "Loading linked session…"
                      : "Linked session unavailable"}
                  </h1>
                  <Show when={!requestedSession.loading}>
                    <p>This linked session could not be loaded.</p>
                    <button
                      type="button"
                      class="secondary-action"
                      onClick={() => void refetchRequestedSession()}
                    >
                      Retry linked session
                    </button>
                  </Show>
                </Show>
              </div>
            }
          >
            {(session) => (
              <>
                <header
                  class="detail-header"
                  style={{ "--reader-source": sourceColor(session().source) }}
                >
                  <div class="detail-title-block">
                    <div class="detail-kicker">
                      <SourceDot
                        source={session().source}
                        label
                        glyph={<ActivityGlyph name={sourceGlyph(session().source)} />}
                      />
                      <span>{session().eventCount.toLocaleString()} recorded</span>
                      <span class="detail-last-seen" title={formatDate(session().lastSeenAt)}>
                        {timeAgo(session().lastSeenAt)}
                      </span>
                      <div class="session-view-switch" role="group" aria-label="Transcript view">
                        <For each={["turns", "commands"] as const}>
                          {(mode) => (
                            <button
                              type="button"
                              aria-pressed={readerMode() === mode}
                              onClick={() => switchReaderMode(mode)}
                            >
                              {mode === "turns" ? "Turns" : "Commands"}
                            </button>
                          )}
                        </For>
                      </div>
                    </div>
                    <h1
                      ref={readerHeading}
                      tabIndex={-1}
                      title={session().title || session().clientSessionId}
                    >
                      {session().title || session().clientSessionId}
                    </h1>
                    <div
                      id={titleDetailsId}
                      class="session-title-extra"
                      hidden={compactReader() && !detailsOpen()}
                    >
                      <p>{truncatePath(session().cwd)}</p>
                      <Show
                        when={
                          (compactReader() ||
                            (session().firstHumanTurn?.length ?? 0) > 64 ||
                            session().firstHumanTurn?.trim() !== session().title?.trim()) &&
                          session().firstHumanTurn?.trim()
                        }
                      >
                        {(turn) => <FirstTurnLead text={turn()} />}
                      </Show>
                    </div>
                  </div>
                  <div class="detail-summary">
                    <div
                      id={summaryDetailsId}
                      class="session-summary-content"
                      hidden={compactReader() && !detailsOpen()}
                    >
                      <Show when={session().summary}>
                        <span class="eyebrow">summary</span>
                      </Show>
                      <p>{session().summary || "No summary captured yet."}</p>
                      <small>
                        {formatDate(session().startedAt)} → {formatDate(session().lastSeenAt)}
                      </small>
                    </div>
                    <Show when={!commandsMode() && memoryEventCount() > 0}>
                      <label class="reading-toggle">
                        <input
                          type="checkbox"
                          checked={showMemoryEvents()}
                          onChange={(event) => setShowMemoryEvents(event.currentTarget.checked)}
                        />
                        <span>Show memory events</span>
                        <span aria-hidden="true" class="reading-toggle-count">
                          {memoryEventCount().toLocaleString()}
                        </span>
                      </label>
                    </Show>
                  </div>
                </header>

                <Show when={lineageDagData()}>
                  {(dag) => (
                    <SessionLineage
                      dag={dag()}
                      currentSessionId={selectedId()}
                      onSelectSession={selectSession}
                    />
                  )}
                </Show>

                <div
                  class="session-transcript-search"
                  role="search"
                  aria-label="Search this session transcript"
                >
                  <label for="session-transcript-search">
                    <span>Find in session</span>
                    <input
                      id="session-transcript-search"
                      type="search"
                      value={transcriptQuery()}
                      placeholder="Messages, tools, inputs, outputs"
                      autocomplete="off"
                      onInput={(event) => updateTranscriptQuery(event.currentTarget.value)}
                      onKeyDown={(event) => {
                        if (event.key === "Enter") {
                          event.preventDefault();
                          moveTranscriptSearch(event.shiftKey ? -1 : 1);
                        } else if (event.key === "Escape" && transcriptQuery()) {
                          event.preventDefault();
                          updateTranscriptQuery("");
                        }
                      }}
                    />
                  </label>
                  <output for="session-transcript-search" aria-live="polite">
                    <Show
                      when={transcriptQuery().trim()}
                      fallback={
                        commandsMode() ? (
                          ""
                        ) : (
                          <span class="session-search-shortcuts">
                            <kbd>Enter</kbd> Next <kbd>Shift ↵</kbd> Previous
                          </span>
                        )
                      }
                    >
                      <Show when={!transcriptLoading()} fallback="Searching…">
                        <Show when={matches().length} fallback={`No matching ${matchLabel()}s`}>
                          {activeSearchPosition() >= 0
                            ? `${activeSearchPosition() + 1} of ${matches().length} matching ${matches().length === 1 ? matchLabel() : matchLabel() + "s"}`
                            : `${matches().length} matching ${matches().length === 1 ? matchLabel() : matchLabel() + "s"}`}
                        </Show>
                      </Show>
                    </Show>
                  </output>
                  <div class="session-transcript-search-actions">
                    <button
                      type="button"
                      aria-label="Previous transcript match"
                      disabled={
                        transcriptLoading() || !transcriptQuery().trim() || !matches().length
                      }
                      onClick={() => moveTranscriptSearch(-1)}
                    >
                      ↑
                    </button>
                    <button
                      type="button"
                      aria-label="Next transcript match"
                      disabled={
                        transcriptLoading() || !transcriptQuery().trim() || !matches().length
                      }
                      onClick={() => moveTranscriptSearch(1)}
                    >
                      ↓
                    </button>
                    <button
                      type="button"
                      aria-label="Clear transcript search"
                      disabled={!transcriptQuery()}
                      onClick={() => updateTranscriptQuery("")}
                    >
                      Clear
                    </button>
                  </div>
                </div>

                <Show when={commandsMode() && !readerPending() && commands().length}>
                  <div class="command-time-summary" role="group" aria-label="Command timing">
                    <Show
                      when={timing().timed}
                      fallback={
                        <span>
                          No recorded durations for {commands().length.toLocaleString()}{" "}
                          {transcriptQuery().trim() ? "matching" : "loaded"}{" "}
                          {commands().length === 1 ? "command" : "commands"}.
                        </span>
                      }
                    >
                      <strong>{formatCommandDuration(timing().totalMs)} total recorded time</strong>
                      <span>
                        {timing().timed.toLocaleString()} of {commands().length.toLocaleString()}{" "}
                        {transcriptQuery().trim() ? "matching" : "loaded"}{" "}
                        {commands().length === 1 ? "command" : "commands"} timed
                      </span>
                    </Show>
                  </div>
                  <CommandDurationDistribution commands={commands()} />
                </Show>

                <Show when={transcriptStatusNote()}>
                  {(note) => (
                    <p class="session-transcript-status" role="status">
                      {note()}
                    </p>
                  )}
                </Show>

                <div class="detail-body" classList={{ "detail-body--commands": commandsMode() }}>
                  <div
                    class="timeline-pane"
                    onWheel={interruptAnchorRestore}
                    onPointerDown={interruptAnchorRestore}
                    onKeyDown={interruptAnchorRestore}
                    ref={timelinePane}
                    tabIndex={0}
                    aria-label="Session timeline"
                  >
                    <Show when={!readerPending()}>
                      <Show
                        when={
                          transcriptData().nextBefore &&
                          transcriptData().query === debouncedTranscriptQuery()
                        }
                      >
                        <div class="transcript-page-controls">
                          <button
                            type="button"
                            disabled={olderEventsLoading()}
                            onClick={() => void loadOlderTranscriptEvents()}
                          >
                            {olderEventsLoading()
                              ? "Loading older…"
                              : transcriptData().query
                                ? "Load older matches"
                                : "Load older events"}
                          </button>
                          <span>{transcriptData().events.length.toLocaleString()} loaded</span>
                        </div>
                      </Show>
                      <Show when={olderEventsError()}>
                        {(message) => (
                          <p class="transcript-page-error" role="status">
                            {message()}
                          </p>
                        )}
                      </Show>
                    </Show>
                    <Show when={revealLinkedSession()}>
                      <p class="session-transcript-status" role="status">
                        Showing this linked session in full. Saved Browse filters are unchanged.
                      </p>
                    </Show>
                    <Show
                      when={!readerPending()}
                      fallback={<p class="empty-state">Loading transcript…</p>}
                    >
                      <Show
                        when={!commandsMode()}
                        fallback={
                          <Show
                            when={commands().length}
                            fallback={
                              <p class="empty-state">
                                {transcriptQuery().trim()
                                  ? "No matching commands."
                                  : "No shell commands on the loaded pages."}
                              </p>
                            }
                          >
                            <Show
                              when={
                                commands().length > VIRTUAL_READER_THRESHOLD &&
                                typeof ResizeObserver !== "undefined"
                              }
                              fallback={<For each={commands()}>{renderCommand}</For>}
                            >
                              <VirtualReaderList
                                items={commands()}
                                pane={timelinePane}
                                estimate={28}
                                onReady={(scroll) => setVirtualScroll(() => scroll)}
                              >
                                {renderCommand}
                              </VirtualReaderList>
                            </Show>
                          </Show>
                        }
                      >
                        <Show
                          when={displayedPromptTurns().length}
                          fallback={
                            <Show
                              when={transcriptQuery().trim()}
                              fallback={
                                <Show
                                  when={!showMemoryEvents() && memoryEventCount() > 0}
                                  fallback={
                                    <EmptyState
                                      art="activity"
                                      title="No readable transcript events were captured."
                                    >
                                      <p>Choose another session to read its recorded turns.</p>
                                    </EmptyState>
                                  }
                                >
                                  <EmptyState art="activity" title="Memory events are hidden">
                                    <p>There are no messages or tool calls in this view.</p>
                                    <button
                                      type="button"
                                      class="secondary-action"
                                      onClick={() => {
                                        setShowMemoryEvents(true);
                                        readerHeading?.focus();
                                      }}
                                    >
                                      Show memory events
                                    </button>
                                  </EmptyState>
                                </Show>
                              }
                            >
                              <EmptyState art="lens" title="No transcript turns match this search.">
                                <button
                                  type="button"
                                  class="secondary-action"
                                  onClick={() => updateTranscriptQuery("")}
                                >
                                  Show all turns
                                </button>
                              </EmptyState>
                            </Show>
                          }
                        >
                          <Show
                            when={virtualMode()}
                            fallback={<For each={readerRows()}>{renderGroup}</For>}
                          >
                            <VirtualReaderList
                              items={readerRows()}
                              pane={timelinePane}
                              onReady={(scroll) => setVirtualScroll(() => scroll)}
                              onVisible={(row) => setVisibleTurn(row.turnId)}
                            >
                              {renderGroup}
                            </VirtualReaderList>
                          </Show>
                        </Show>
                      </Show>
                    </Show>
                  </div>
                  <Show when={!commandsMode()}>
                    <ConversationNavigator
                      turns={navigatorTurns()}
                      virtualActive={virtualScroll() ? visibleTurn() : undefined}
                      onSelect={(id) => scrollToTurn(id, "start")}
                    />
                  </Show>
                </div>
              </>
            )}
          </Show>
        </section>
      </section>
    </>
  );
}

async function mergeExactTarget(
  events: AgentEvent[],
  sessionId: string,
  targetEventId: string,
): Promise<AgentEvent[]> {
  if (events.some((event) => event.id === targetEventId)) {
    return events;
  }

  try {
    const target = await getEvent(targetEventId);

    return target.sessionId === sessionId ? mergeSessionPages([target], events) : events;
  } catch {
    return events;
  }
}

function SessionChildRows(props: { parentId: string; onSelect: (id: string) => void }) {
  const [links] = createResource(
    () => props.parentId,
    async (parentId) => (await getSessionLinks(parentId)).children,
    { initialValue: [] as SessionLink[] },
  );

  return (
    <div class="session-children" role="group" aria-label="Subagent sessions">
      <Show
        when={!links.loading}
        fallback={<p class="session-children-loading">Loading subagents…</p>}
      >
        <Show when={links.error}>
          <p role="status">Subagent sessions unavailable.</p>
        </Show>
        <For each={links.error ? [] : links()}>
          {(link) => (
            <button
              type="button"
              class="session-row session-row--child"
              onClick={() => props.onSelect(link.session.id)}
            >
              <SourceDot source={link.session.source} />
              <span class="session-row-main">
                <strong>
                  {leadLine(link.session.firstHumanTurn) ||
                    link.session.title.trim() ||
                    link.session.id}
                </strong>
                <Show
                  when={
                    leadLine(link.session.firstHumanTurn) &&
                    distinctTitle(link.session.title, link.session.firstHumanTurn)
                  }
                >
                  {(secondary) => <span class="session-row-title-secondary">{secondary()}</span>}
                </Show>
                <small>
                  <span class="agent-type-badge">{agentTypeLabel(link)}</span>
                </small>
              </span>
            </button>
          )}
        </For>
      </Show>
    </div>
  );
}

function FirstTurnLead(props: { text: string }) {
  const [expanded, setExpanded] = createSignal(false);
  const textId = createUniqueId();
  const preview = createMemo(() => readerTextPreview(props.text, { chars: 280, nonemptyLines: 4 }));

  return (
    <blockquote class="detail-first-turn">
      <span class="detail-first-turn-label">First turn</span>
      <p
        id={textId}
        classList={{
          "detail-first-turn-text": true,
          "detail-first-turn-text--clamped": preview().truncated && !expanded(),
        }}
      >
        {expanded() ? props.text : preview().text}
      </p>
      <Show when={preview().truncated}>
        <button
          type="button"
          class="detail-first-turn-toggle"
          aria-expanded={expanded()}
          aria-controls={textId}
          onClick={() => setExpanded((open) => !open)}
        >
          {expanded() ? "Show less" : "Show all"}
        </button>
      </Show>
    </blockquote>
  );
}

function agentTypeLabel(link: SessionLink): string {
  return link.session.title.trim() || "subagent";
}

function filterSessions<
  T extends {
    source: string;
    title?: string | null;
    firstHumanTurn?: string | null;
    clientSessionId: string;
    cwd?: string | null;
  },
>(sessions: T[], query: string): T[] {
  const parsed = parseQuery(query);
  const lower = (values: string[] | undefined) =>
    (values ?? []).map((value) => value.toLowerCase());
  const sourceFacets = lower(parsed.facets.source);
  const projectFacets = lower(parsed.facets.project);
  const excludedSourceFacets = lower(parsed.excludeFacets.source);
  const excludedProjectFacets = lower(parsed.excludeFacets.project);
  const textTerms = parsed.freeTerms.map((term) => term.toLowerCase());

  return sessions.filter((session) => {
    const source = normalizeSessionText(session.source);
    const cwd = normalizeSessionText(session.cwd);

    if (sourceFacets.length && !sourceFacets.some((facet) => source.includes(facet))) {
      return false;
    }

    if (excludedSourceFacets.some((facet) => source.includes(facet))) {
      return false;
    }

    if (projectFacets.length && !projectFacets.some((facet) => cwd.includes(facet))) {
      return false;
    }

    if (excludedProjectFacets.some((facet) => cwd.includes(facet))) {
      return false;
    }

    if (!textTerms.length) {
      return true;
    }

    const haystack = [
      session.title,
      session.firstHumanTurn,
      session.clientSessionId,
      session.cwd,
      session.source,
    ]
      .map(normalizeSessionText)
      .join(" ");

    return textTerms.every((term) => haystack.includes(term));
  });
}

function normalizeSessionText(value: unknown): string {
  return String(value ?? "").toLowerCase();
}

function ConversationMessage(props: {
  event: AgentEvent;
  role: "user" | "assistant";
  humanOnly: boolean;
}) {
  const author = () => (props.role === "user" ? "You" : sourceLabel(props.event.source));

  return (
    <article
      class={`conversation-message conversation-message--${props.role}`}
      style={{ "--conversation-source": sourceColor(props.event.source) }}
    >
      <header class="conversation-message-header">
        <span class="conversation-message-author">
          <Show
            when={props.role === "assistant"}
            fallback={
              <span class="conversation-message-you" aria-hidden="true">
                <ActivityGlyph name="user" />
                <span>Y</span>
              </span>
            }
          >
            <SourceDot
              source={props.event.source}
              glyph={<ActivityGlyph name={sourceGlyph(props.event.source)} />}
            />
          </Show>
          <strong>{author()}</strong>
          <small>{props.role === "user" ? "prompt" : "agent response"}</small>
        </span>
        <time datetime={props.event.observedAt} title={formatDate(props.event.observedAt)}>
          {timeAgo(props.event.observedAt)}
        </time>
      </header>
      <Show
        when={props.event.text?.trim()}
        fallback={<p class="conversation-message-empty">Message text was not captured.</p>}
      >
        {(text) =>
          props.humanOnly && props.event.humanText ? (
            <div class="human-verbatim">
              <ReaderText text={text()} />
            </div>
          ) : (
            <ReaderText text={text()} />
          )
        }
      </Show>
    </article>
  );
}

function captureReaderAnchor(pane: HTMLElement) {
  const bounds = pane.getBoundingClientRect();
  const row = [...pane.querySelectorAll(".event-flow-row, .command-row")].find(
    (element) => element.getBoundingClientRect().bottom > bounds.top + 2,
  );

  return row ? { id: row.id, top: row.getBoundingClientRect().top - bounds.top } : null;
}

function ReaderEvent(props: { event: AgentEvent; target: boolean; humanOnly: boolean }) {
  return (
    <div
      id={`event-${props.event.id}`}
      tabIndex={-1}
      classList={{ "event-flow-row": true, "event-flow-row--target": props.target }}
    >
      <Show when={conversationRole(props.event)} fallback={<EventRenderer event={props.event} />}>
        {(role) => (
          <ConversationMessage event={props.event} role={role()} humanOnly={props.humanOnly} />
        )}
      </Show>
    </div>
  );
}

function groupPromptTurns(events: AgentEvent[]): PromptTurn[] {
  const turns: PromptTurn[] = [];
  const seen = new Set<string>();

  for (const event of events) {
    if (seen.has(event.id)) {
      continue;
    }

    seen.add(event.id);

    if (conversationRole(event) === "user") {
      const current = turns[turns.length - 1];

      if (current && isDuplicatePrompt(current, event)) {
        continue;
      }

      turns.push({ id: `prompt-${event.id}`, prompt: event, events: [event] });
      continue;
    }

    const current = turns[turns.length - 1];

    if (current) {
      current.events.push(event);
    } else {
      turns.push({ id: `prompt-preamble-${event.id}`, prompt: null, events: [event] });
    }
  }

  return turns;
}

function isDuplicatePrompt(turn: PromptTurn, event: AgentEvent): boolean {
  const prompt = turn.prompt;

  if (!prompt || turn.events.some((candidate) => conversationRole(candidate) === "assistant")) {
    return false;
  }

  const promptText = normalizedConversationText(prompt.text);
  const eventText = normalizedConversationText(event.text);

  if (!promptText || promptText !== eventText) {
    return false;
  }

  const promptTurnId = prompt.turnId?.trim();
  const eventTurnId = event.turnId?.trim();

  if (promptTurnId && eventTurnId && promptTurnId === eventTurnId) {
    return true;
  }

  const promptTime = Date.parse(prompt.observedAt);
  const eventTime = Date.parse(event.observedAt);

  return (
    Number.isFinite(promptTime) &&
    Number.isFinite(eventTime) &&
    Math.abs(eventTime - promptTime) <= DUPLICATE_PROMPT_WINDOW_MS
  );
}

function normalizedConversationText(value: string | null | undefined): string {
  return String(value ?? "")
    .replace(/\s+/g, " ")
    .trim()
    .toLowerCase();
}

function formatDate(iso: string | null | undefined): string {
  if (!iso) {
    return "Unknown time";
  }

  const date = new Date(iso);

  if (Number.isNaN(date.valueOf())) {
    return "Unknown time";
  }

  return new Intl.DateTimeFormat(undefined, {
    month: "short",
    day: "numeric",
    hour: "numeric",
    minute: "2-digit",
  }).format(date);
}

function prefersReducedMotion(): boolean {
  return (
    typeof window !== "undefined" &&
    typeof window.matchMedia === "function" &&
    window.matchMedia("(prefers-reduced-motion: reduce)").matches
  );
}
