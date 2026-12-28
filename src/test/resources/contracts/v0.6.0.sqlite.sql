-- Synthetic database written by the offline v0.6.0 JAR (4d65bd67), before loop ids existed.
-- Table definitions and rows exported from SQLite, without disposable search indexes or statistics.
-- Keep this release input independent of the current schema and capture code.
CREATE TABLE agent_sessions ( id TEXT PRIMARY KEY, source TEXT NOT NULL, client_session_id TEXT NOT NULL, title TEXT NOT NULL, title_rank INTEGER NOT NULL DEFAULT 1, cwd TEXT, summary TEXT, started_at TEXT NOT NULL, last_seen_at TEXT NOT NULL, event_count INTEGER NOT NULL DEFAULT 0, spawned_by TEXT, first_human_turn TEXT, summary_source TEXT, UNIQUE (source, client_session_id) );
INSERT INTO agent_sessions VALUES('bb06afdf-a9ff-4655-a556-4bdd04b5e45a','fixture','first','After midnight — 你好',3,'/example/demo',NULL,'2025-03-29T15:15:00Z','2026-12-28T14:11:34.460660Z',4,NULL,NULL,NULL);
INSERT INTO agent_sessions VALUES('ae774d37-3d81-4500-817a-71d806ac0fa4','other','second','Check restored data',5,'/example/demo',NULL,'2026-12-28T14:11:34.466973Z','2026-12-28T14:11:34.466973Z',1,NULL,'Check restored data',NULL);
CREATE TABLE project_aliases ( id TEXT PRIMARY KEY, alias_key TEXT NOT NULL UNIQUE, canonical_key TEXT NOT NULL, source TEXT NOT NULL, created_at TEXT NOT NULL, CHECK (alias_key <> canonical_key) );
CREATE TABLE agent_events ( id TEXT PRIMARY KEY, session_id TEXT NOT NULL, source TEXT NOT NULL, client_session_id TEXT NOT NULL, turn_id TEXT, event_type TEXT NOT NULL, role TEXT, text TEXT, tool_name TEXT, tool_input_json TEXT, tool_output_json TEXT, metadata_json TEXT, observed_at TEXT NOT NULL, human_text TEXT, FOREIGN KEY (session_id) REFERENCES agent_sessions(id) );
INSERT INTO agent_events VALUES('bbe80698-36e7-4a64-a4a5-5ea1604cb7e7','bb06afdf-a9ff-4655-a556-4bdd04b5e45a','fixture','first',NULL,'Observation',NULL,'After midnight — 你好',NULL,NULL,NULL,'{"kind":"observation"}','2025-03-29T15:15:00Z',NULL);
INSERT INTO agent_events VALUES('d16ccbe8-e4dc-442b-ba0b-71dfd1e45ddb','bb06afdf-a9ff-4655-a556-4bdd04b5e45a','fixture','first',NULL,'Decision','assistant','Prefer offline storage

Why: Keep data local

Considered: Cloud

Confidence: 0.9',NULL,NULL,NULL,'{"kind":"decision","decision":"Prefer offline storage","rationale":"Keep data local","alternatives":["Cloud"],"confidence":0.9,"repo":"/example/demo"}','2026-12-28T14:11:34.440466Z',NULL);
INSERT INTO agent_events VALUES('cd4f6cd6-1863-4d34-b392-3b8a1176f6be','bb06afdf-a9ff-4655-a556-4bdd04b5e45a','fixture','first',NULL,'PostToolUse','tool',NULL,'Read','{"file":"sample.txt"}','{"text":"Résumé"}','{}','2026-12-28T14:11:34.450645Z',NULL);
INSERT INTO agent_events VALUES('195f3e3b-57ed-4254-be77-5f15a098e381','bb06afdf-a9ff-4655-a556-4bdd04b5e45a','fixture','first',NULL,'Handoff','assistant','Handoff to next: Storage tested

Open loops: Check 東京 restore; Reopen after restart

Next: Read snapshot',NULL,NULL,NULL,'{"kind":"handoff","contextSummary":"Storage tested","toAgent":"next","openLoops":["Check 東京 restore","Reopen after restart"],"nextAction":"Read snapshot","branch":"example","repo":"/example/demo"}','2026-12-28T14:11:34.460660Z',NULL);
INSERT INTO agent_events VALUES('7de90b56-3b82-451e-9ac9-52b8b6a2ce54','ae774d37-3d81-4500-817a-71d806ac0fa4','other','second',NULL,'UserPromptSubmit','user','Check restored data',NULL,NULL,NULL,'{}','2026-12-28T14:11:34.466973Z','Check restored data');
CREATE TABLE human_turn_state ( id INTEGER PRIMARY KEY, version INTEGER NOT NULL, updated_at TEXT NOT NULL );
INSERT INTO human_turn_state VALUES(1,1,'2026-12-28T14:11:33.745172Z');
CREATE TABLE event_capture_receipts ( source TEXT NOT NULL, client_session_id TEXT NOT NULL, capture_id TEXT NOT NULL, request_hash TEXT NOT NULL, event_id TEXT UNIQUE, PRIMARY KEY (source, client_session_id, capture_id), FOREIGN KEY (event_id) REFERENCES agent_events(id) ON DELETE RESTRICT );
INSERT INTO event_capture_receipts VALUES('fixture','first','00000000-0000-4000-8000-000000000123','354012d700b9f3ab2ee4cdf6e39ca32d78514beb792e5e0f4108e560c207b197','bbe80698-36e7-4a64-a4a5-5ea1604cb7e7');
CREATE TABLE decision_replacements ( superseded_event_id TEXT PRIMARY KEY REFERENCES agent_events(id), superseding_event_id TEXT UNIQUE REFERENCES agent_events(id), created_at TEXT NOT NULL, CHECK (superseded_event_id <> superseding_event_id) );
CREATE TABLE event_judgments ( event_id TEXT PRIMARY KEY REFERENCES agent_events(id), session_id TEXT NOT NULL, beat_id TEXT NOT NULL, judge TEXT NOT NULL, model TEXT, version TEXT NOT NULL, answers_json TEXT NOT NULL, judged_at TEXT NOT NULL );
CREATE TABLE memory_embeddings ( target_kind TEXT NOT NULL, target_id TEXT NOT NULL, model TEXT NOT NULL, dimensions INTEGER NOT NULL, vector BLOB NOT NULL, content_hash TEXT NOT NULL, embedded_at TEXT NOT NULL, PRIMARY KEY (target_kind, target_id) );
CREATE TABLE session_melds ( id TEXT PRIMARY KEY, project_key TEXT, artifact_kind TEXT NOT NULL DEFAULT 'meld', title TEXT NOT NULL, body TEXT NOT NULL, provider TEXT NOT NULL, model TEXT NOT NULL, prompt_version TEXT NOT NULL, execution_mode TEXT NOT NULL, saved_from_preview INTEGER NOT NULL, metadata_json TEXT, created_at TEXT NOT NULL, CONSTRAINT ck_session_melds_ownership CHECK (artifact_kind IN ('meld', 'braid') AND (project_key IS NOT NULL OR artifact_kind = 'braid')) );
CREATE TABLE session_meld_inputs ( meld_id TEXT NOT NULL, session_id TEXT NOT NULL, input_order INTEGER NOT NULL, included_summary INTEGER NOT NULL, metadata_json TEXT, PRIMARY KEY (meld_id, session_id) );
CREATE TABLE session_links ( id TEXT PRIMARY KEY, parent_session_id TEXT NOT NULL, child_session_id TEXT NOT NULL, link_type TEXT NOT NULL, created_at TEXT NOT NULL, UNIQUE (parent_session_id, child_session_id, link_type) );
INSERT INTO session_links VALUES('4c969197-a378-4706-8a48-495a44ecac09','bb06afdf-a9ff-4655-a556-4bdd04b5e45a','ae774d37-3d81-4500-817a-71d806ac0fa4','continued','2026-12-28T14:11:34.473567Z');
CREATE TABLE event_stream_state ( id INTEGER PRIMARY KEY CHECK (id = 1), generation TEXT NOT NULL, last_position BIGINT NOT NULL CHECK (last_position >= 0) );
INSERT INTO event_stream_state VALUES(1,'79c3d42f-c743-4992-8d2d-112c0506ee38',5);
CREATE TABLE event_stream_positions ( position BIGINT PRIMARY KEY CHECK (position > 0), event_id TEXT NOT NULL UNIQUE );
INSERT INTO event_stream_positions VALUES(1,'bbe80698-36e7-4a64-a4a5-5ea1604cb7e7');
INSERT INTO event_stream_positions VALUES(2,'d16ccbe8-e4dc-442b-ba0b-71dfd1e45ddb');
INSERT INTO event_stream_positions VALUES(3,'cd4f6cd6-1863-4d34-b392-3b8a1176f6be');
INSERT INTO event_stream_positions VALUES(4,'195f3e3b-57ed-4254-be77-5f15a098e381');
INSERT INTO event_stream_positions VALUES(5,'7de90b56-3b82-451e-9ac9-52b8b6a2ce54');
CREATE TABLE project_broadcasts ( id TEXT PRIMARY KEY, project_scope TEXT NOT NULL, broadcast_key TEXT NOT NULL, kind TEXT NOT NULL CHECK (kind IN ('hazard', 'invariant', 'tentacle')), message TEXT NOT NULL, severity TEXT NOT NULL CHECK (severity IN ('info', 'warn', 'blocker')), source TEXT NOT NULL, client_session_id TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, expires_at TEXT, ttl_explicit BOOLEAN, follow_up_at TEXT, cleared_at TEXT, cleared_by TEXT, clear_reason TEXT, opening_source TEXT, opening_client_session_id TEXT, clearing_source TEXT, clearing_client_session_id TEXT, closure_method TEXT );
INSERT INTO project_broadcasts VALUES('fd6a2990-b0e7-4047-a148-92bbf7919391','/example/demo','fixture-key','invariant','Snapshot ready','info','fixture','first','2026-12-28T14:11:34.483Z','2026-12-28T14:11:34.483Z',NULL,0,NULL,NULL,NULL,NULL,'fixture','first',NULL,NULL,NULL);
CREATE TABLE branch_handoffs ( event_id TEXT PRIMARY KEY REFERENCES agent_events(id) ON DELETE CASCADE, project_scope TEXT NOT NULL, branch TEXT NOT NULL, observed_key TEXT NOT NULL, stream_position BIGINT NOT NULL );
INSERT INTO branch_handoffs VALUES('195f3e3b-57ed-4254-be77-5f15a098e381','/example/demo','example','1000002026-12-28T14:11:34.460660000',4);
CREATE TABLE memory_embedding_windows ( generation TEXT NOT NULL, start_position BIGINT NOT NULL, after_position BIGINT NOT NULL, end_position BIGINT, provider_retry_at BIGINT NOT NULL DEFAULT 0, PRIMARY KEY (generation, start_position), CHECK ( after_position >= start_position AND ( end_position IS NULL OR end_position >= after_position ) ) );
CREATE TABLE memory_embedding_retries ( generation TEXT NOT NULL, position BIGINT NOT NULL, event_id TEXT NOT NULL, attempts INTEGER NOT NULL CHECK (attempts BETWEEN 1 AND 5), retry_at BIGINT NOT NULL, PRIMARY KEY (generation, position) );
CREATE TABLE event_vector_index_state (
    id INTEGER PRIMARY KEY CHECK (id = 1), revision INTEGER NOT NULL
);
INSERT INTO event_vector_index_state VALUES(1,0);
CREATE TABLE project_alias_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    revision BIGINT NOT NULL
);
INSERT INTO project_alias_state VALUES(1,0);
CREATE TABLE event_payload_trims (
    event_id TEXT PRIMARY KEY REFERENCES agent_events(id) ON DELETE CASCADE,
    trimmed_at TEXT NOT NULL,
    pointer_json TEXT,
    clips_json TEXT NOT NULL
);
CREATE TABLE tool_output_retention_state (
    id TEXT PRIMARY KEY,
    last_rowid BIGINT NOT NULL,
    updated_at TEXT NOT NULL
);
