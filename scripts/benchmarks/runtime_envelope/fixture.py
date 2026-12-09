"""Deterministic synthetic data and a loopback embedding fixture for the JVM envelope workload."""

import array
import datetime as dt
import json
import math
import random
import sqlite3
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MODEL = "fixture-envelope"
DIMENSIONS = 768
EVENT_VECTORS = 4512
SUMMARY_VECTORS = 13739
GRAPH = "/fixture/envelope/graph"
VECTORS = "/fixture/envelope/evidence"
LONG_SESSION = "envelope-long-session"


def vector(randomness, topic):
    values = [randomness.uniform(-0.025, 0.025) for _ in range(DIMENSIONS)]
    values[topic] += 1.0
    norm = math.sqrt(sum(v * v for v in values))
    binary = array.array("f", (v / norm for v in values))
    if sys.byteorder != "little":
        binary.byteswap()
    return binary.tobytes()


def populate(db):
    """Populate only an empty database created by the packaged fixture runner."""
    stamp = (dt.datetime.now(dt.timezone.utc) - dt.timedelta(hours=12)).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )
    with sqlite3.connect(db) as cx:
        if cx.execute("SELECT count(*) FROM agent_sessions").fetchone() != (0,):
            raise ValueError("fixture requires a new, empty session catalog")
        insert_session = """
            INSERT INTO agent_sessions(id,source,client_session_id,title,cwd,started_at,last_seen_at,
                                       event_count,summary)
            VALUES(?,'manual',?,?,?, ?,?,?,?)
        """
        cx.executemany(
            insert_session,
            [
                (name, name, name, cwd, stamp, stamp, count, None)
                for name, cwd, count in [
                    ("envelope-graph", GRAPH, 6000),
                    ("envelope-evidence", VECTORS, EVENT_VECTORS),
                    (LONG_SESSION, "/fixture/envelope/transcript", 16000),
                ]
            ],
        )
        cx.executemany(
            insert_session,
            (
                (
                    f"summary-{i}",
                    f"summary-{i}",
                    "Archived fixture",
                    "/fixture/envelope/archive",
                    stamp,
                    stamp,
                    0,
                    f"Synthetic archived summary {i}",
                )
                for i in range(SUMMARY_VECTORS)
            ),
        )
        cx.execute(
            """
            WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n<16000)
            INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,role,text,
                                     tool_name,tool_input_json,tool_output_json,observed_at)
            SELECT 'reader-'||n,:session,'manual',:session,
                   CASE n%4 WHEN 1 THEN 'UserPromptSubmit' WHEN 3 THEN 'AssistantMessage'
                       ELSE 'PostToolUse' END,
                   CASE n%4 WHEN 1 THEN 'user' WHEN 3 THEN 'assistant' ELSE 'tool' END,
                   CASE n%4 WHEN 1 THEN 'Fixture prompt '||n WHEN 3 THEN 'Fixture answer '||n END,
                   CASE WHEN n%2=0 THEN 'Bash' END,
                   CASE WHEN n%2=0 THEN json_object('command','echo fixture-'||n) END,
                   CASE WHEN n%2=0 THEN json_object('output','Fixture output '||n,'exit_code',0) END,
                   strftime('%Y-%m-%dT%H:%M:%SZ',:stamp,'+'||n||' seconds') FROM seq
        """,
            {"session": LONG_SESSION, "stamp": stamp},
        )
        cx.execute(
            """
            WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n<6000)
            INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,role,text,
                                     metadata_json,observed_at)
            SELECT 'graph-'||n,'envelope-graph','manual','envelope-graph',
                   CASE WHEN n%4=0 THEN 'Decision' ELSE 'PostToolUse' END,'assistant',
                   'Synthetic graph evidence '||n,
                   CASE WHEN n%4=0 THEN json_object('kind','decision','decision','Choice '||n) END,
                   strftime('%Y-%m-%dT%H:%M:%SZ',:stamp,'+'||n||' seconds') FROM seq
        """,
            {"stamp": stamp},
        )
        cx.execute(
            """
            WITH RECURSIVE seq(n) AS (VALUES(0) UNION ALL SELECT n+1 FROM seq WHERE n+1<:events)
            INSERT INTO agent_events(id,session_id,source,client_session_id,event_type,role,text,
                                     metadata_json,observed_at)
            SELECT 'evidence-'||n,'envelope-evidence','manual','envelope-evidence','Observation',
                   'assistant','Synthetic observation '||n,
                   json_object('kind','observation','observation','Fixture note '||n),
                   strftime('%Y-%m-%dT%H:%M:%SZ',:stamp,'+'||n||' seconds') FROM seq
        """,
            {"stamp": stamp, "events": EVENT_VECTORS},
        )
        rng = random.Random(768)
        for kind, prefix, count in [
            ("event", "evidence", EVENT_VECTORS),
            ("session_summary", "summary", SUMMARY_VECTORS),
        ]:
            cx.executemany(
                """
                INSERT INTO memory_embeddings(target_kind,target_id,model,dimensions,vector,
                                              content_hash,embedded_at) VALUES(?,?,?,?,?,?,?)
            """,
                (
                    (
                        kind,
                        f"{prefix}-{i}",
                        MODEL,
                        DIMENSIONS,
                        vector(rng, i % 16),
                        f"hash-{i}",
                        stamp,
                    )
                    for i in range(count)
                ),
            )
        cx.commit()
        return dict(
            cx.execute("SELECT target_kind,count(*) FROM memory_embeddings GROUP BY target_kind")
        )


class Embedder(BaseHTTPRequestHandler):
    def send_json(self, payload):
        body = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        self.send_json({"models": [{"name": MODEL}]})

    def do_POST(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            while True:
                size = int(self.rfile.readline().split(b";", 1)[0].strip(), 16)
                if size == 0:
                    self.rfile.readline()
                    break
                self.rfile.read(size)
                self.rfile.readline()
        else:
            self.rfile.read(int(self.headers["Content-Length"]))
        self.send_json({"embedding": [1.0] + [0.0] * (DIMENSIONS - 1)})

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Embedder).serve_forever()
