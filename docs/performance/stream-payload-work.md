# Stream payload work

The recorder commits before broadcasting optional live updates. Captures with no stream subscribers
previously still built both notification payloads, including two lineage reads for an ordinary
session. Durable subscribers also discarded the eager event payload and rebuilt it from committed
replay rows.

Payload suppliers now run only when the broadcaster needs their value, at most once per publication.
Durable event delivery continues to drain committed rows in order. A needed session update reads
lineage once and reuses that result for both the parent fallback and link types. No stored events,
stream cursors, authorization checks, or replay behavior change.

## Reproducible work counts

`StreamPayloadWorkTest` exercises the real listener, broadcaster, and payload factory with mocked
catalog and lineage boundaries. Its four expectations failed before this change and pass afterward:

| Scenario                              | Before                                              | After                           |
| ------------------------------------- | --------------------------------------------------- | ------------------------------- |
| 1,000 captures with no subscribers    | 2,000 payload constructions and 2,000 lineage reads | 0 of either                     |
| Capture with only durable subscribers | 1 unused eager event payload                        | 0 unused eager event payloads   |
| Session update with parent fallback   | 2 lineage reads                                     | 1 lineage read                  |
| Two transient subscribers             | 1 construction per payload type                     | 1 construction per payload type |

These are deterministic work counts, not an end-to-end latency claim. Durable replay retains its
own payload and lineage work for rows actually delivered. Run with Java 21:

```bash
mvn -Dtest=StreamPayloadWorkTest,EventStreamTest,StreamReplayOrderingTest,StreamShutdownTest,StreamAuthorizationTest,JudgmentStreamPayloadTest,AuthenticationHttpTest test
```

The HTTP tests exercise actual streaming connections against isolated databases, including replay,
heartbeat, logout, and shutdown behavior. No live service or history is required.

## Packaged JVM shutdown with active streams

At `6fb6adf4`, three loopback SQLite fixtures received SIGTERM while one, eight and eight SSE
clients were reading and four to eight capture requests could be in flight. A supervising process
recorded the JVM's exit status and enforced a five-second deadline. The three JVMs exited in
141, 134 and 198 ms. All 17 active streams reached EOF within 101 ms and Tomcat logged graceful
shutdown in each case. All six JVM runs, including the three subsequent restarts, exited with
status 143 after SIGTERM. The supervisor never needed SIGKILL.

Across the three shutdowns, all 64 acknowledged captures after the saved cursors persisted.
Each replacement JVM captured one additional marker while its observer was disconnected. Replaying
the saved cursors returned all 67 expected events and excluded the anchor events themselves.
The test used synthetic captures and the default two-second Spring shutdown phase timeout.

## Capture while one subscriber stops reading

A packaged Java 21 fixture opened a loopback SSE connection with a 4 KiB socket receive buffer,
read its initial checkpoint, then stopped reading. Eight concurrent HTTP callers sent idempotent
PostToolUse captures with 2.8 KB of synthetic output. The test ran with the unread connection
alone and with seven additional clients continuously consuming their streams.

At `e586ef65`, acknowledgement stopped at 623/900 requests in the single-client case and 620/900
in the eight-client case. Both stopped advancing for at least 1.25 seconds. Closing the unread
connection allowed all requests and all reading clients to finish.

With independent delivery workers, 1,400/1,400 requests returned HTTP 200 in each case while the
unread peer stayed connected. Acknowledgement p95 was 14 ms and 20 ms respectively. All seven
reading clients received all events within 266 ms of the last acknowledgement. A thread dump
confirmed the slow worker was waiting for servlet write readiness when SIGTERM was sent. Both
JVMs completed graceful shutdown (115 ms and 106 ms), with clean EOF on all seven readers.
Both restarted JVMs replayed all 1,400 committed event IDs from the original checkpoint.

For a deterministic regression check, run the following tests. They hold a subscriber during
publication, exercise repeated wakeups and new commits during replay, and test interruption,
expiry, capacity and completion when a socket cannot accept another write.

```shell
mvn -Dtest=SlowStreamFanoutTest,StreamOutputFilterTest,StreamShutdownTest,EventStreamTest test
```
