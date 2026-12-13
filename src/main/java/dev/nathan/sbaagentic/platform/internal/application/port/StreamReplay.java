package dev.nathan.sbaagentic.platform.internal.application.port;

import dev.nathan.sbaagentic.platform.internal.application.StreamEventSnapshot;
import java.time.Instant;
import java.util.List;

/** Read committed stream positions and event snapshots for a reconnecting subscriber. */
public interface StreamReplay {
    record Start(String cursor, boolean reset) {}

    record Entry(String cursor, StreamEventSnapshot event) {}

    record Page(List<Entry> entries, boolean more, String resetCursor) {}

    Start start(String cursor, Instant since);

    Page page(String cursor, Instant since, int limit);
}
