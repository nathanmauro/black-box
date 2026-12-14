import { createSignal, onCleanup } from "solid-js";
import { ApiError, getToolOutput, type ToolOutputResponse } from "../../lib/api";

type LoadFullOutputProps = {
  eventId: string;
  onLoaded: (loaded: ToolOutputResponse) => void;
  report: (message: string) => void;
};

/** Fetches a trimmed event's full output from its transcript, only when asked. */
export default function LoadFullOutput(props: LoadFullOutputProps) {
  const [busy, setBusy] = createSignal(false);
  const [unavailable, setUnavailable] = createSignal(false);
  let pending: AbortController | undefined;

  onCleanup(() => pending?.abort());

  async function load() {
    if (busy() || unavailable()) {
      return;
    }

    const controller = new AbortController();

    pending = controller;
    setBusy(true);
    props.report("");

    try {
      const loaded = await getToolOutput(props.eventId, controller.signal);

      if (!controller.signal.aborted && loaded.verified) {
        props.onLoaded(loaded);
      }
    } catch (error) {
      if (controller.signal.aborted) {
        return;
      }
      props.report(failureMessage(error));
      if (error instanceof ApiError && [403, 404, 410].includes(error.status)) {
        setUnavailable(true);
      }
    } finally {
      if (!controller.signal.aborted) {
        setBusy(false);
      }
    }
  }

  return (
    <button type="button" disabled={busy() || unavailable()} onClick={() => void load()}>
      {busy() ? "Loading full output…" : "Load full output"}
    </button>
  );
}

function failureMessage(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return "Could not load the full output. Try again.";
  }
  if (error.status === 410) {
    return "The transcript no longer holds this output.";
  }
  if (error.status === 403) {
    return "Full output loads only on the recorder's own machine.";
  }
  if (error.status === 404) {
    return "This output was not trimmed.";
  }

  return "Could not load the full output. Try again.";
}
