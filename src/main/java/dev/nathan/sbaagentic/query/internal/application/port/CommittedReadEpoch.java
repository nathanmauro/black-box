package dev.nathan.sbaagentic.query.internal.application.port;

import java.util.OptionalLong;

public interface CommittedReadEpoch {

    /** Empty when this data source cannot verify a snapshot's freshness. */
    OptionalLong current();
}
