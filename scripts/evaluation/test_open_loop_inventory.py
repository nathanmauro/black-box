import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import patch

from open_loop_inventory import (
    AGE,
    WINDOW,
    authorize_read,
    declared_actor,
    instant,
    inventory,
    report,
    utc,
)

AS_OF = instant("2026-06-01T00:00:00Z")
DELTA = timedelta(milliseconds=1)


def row(
    *,
    kind="tentacle",
    updated=None,
    follow=None,
    expires=None,
    explicit=None,
    closed=None,
    created=None,
    actor="unknown",
    opener="unknown",
    predicate="unknown",
):
    updated = updated or AS_OF - AGE
    created = created or updated
    return (
        kind,
        utc(created),
        utc(updated),
        utc(expires) if expires else None,
        utc(follow) if follow else None,
        explicit,
        utc(closed) if closed else None,
        actor,
        opener,
        predicate,
    )


class InventoryTest(unittest.TestCase):
    def test_sqlite_refuses_prose_or_unrelated_data_at_the_read_boundary(self):
        with closing(sqlite3.connect(":memory:")) as db:
            db.execute("CREATE TABLE project_broadcasts (kind, message, clear_reason)")
            db.execute("CREATE TABLE agent_events (text)")
            db.set_authorizer(authorize_read)
            db.execute("SELECT kind FROM project_broadcasts").fetchall()
            for sql in [
                "SELECT message FROM project_broadcasts",
                "SELECT clear_reason FROM project_broadcasts",
                "SELECT text FROM agent_events",
            ]:
                with self.assertRaises(sqlite3.DatabaseError):
                    db.execute(sql)

    def test_expiry_followup_implicit_age_and_explicit_sticky_at_the_boundary(self):
        measures = report(
            [
                row(),
                row(updated=AS_OF - AGE + DELTA),
                row(explicit=True),
                row(follow=AS_OF + DELTA),
                row(follow=AS_OF),
                row(explicit=True, expires=AS_OF),
                row(expires=AS_OF + DELTA),
                row(expires=AS_OF, follow=AS_OF + DELTA),
                row(kind="invariant"),
                row(kind="hazard", expires=AS_OF),
                row(explicit=False),
            ],
            AS_OF,
        )
        self.assertEqual(9, measures["known_open_tentacles"])
        self.assertEqual(
            {"confirmed": 5, "unknown": 0, "denominator": 11, "percent_bounds": [45.455, 45.455]},
            measures["stale_tentacle_share_of_all_uncleared"],
        )

    def test_window_edges_and_future_revisions_leave_only_provable_share(self):
        start = AS_OF - WINDOW
        measures = report(
            [
                row(created=start - AGE, updated=start - AGE, closed=start),
                row(
                    created=start - AGE,
                    updated=start - AGE,
                    closed=start + DELTA,
                    actor="different",
                ),
                row(closed=AS_OF, actor="same"),
                row(closed=AS_OF + DELTA),
                row(created=AS_OF, updated=AS_OF + DELTA, kind="hazard"),
                row(created=AS_OF + DELTA, updated=AS_OF + DELTA),
            ],
            AS_OF,
        )
        self.assertEqual(2, measures["closed_in_window"])
        self.assertEqual(
            {"same": 1, "different": 1, "unknown": 0}, measures["latest_setter_vs_reported_clearer"]
        )
        self.assertEqual(1, measures["open_rows_with_later_revision"])
        self.assertEqual(
            [50, 100], measures["stale_tentacle_share_of_all_uncleared"]["percent_bounds"]
        )
        for name in ["predicate_closed_share", "closed_by_different_opening_session_share"]:
            self.assertEqual(
                {"confirmed": 0, "denominator": 2, "unknown": 2, "percent_bounds": [0, 100]},
                measures[name],
            )

    def test_no_records_preserve_empty_denominators(self):
        measures = report([], AS_OF)
        self.assertIsNone(measures["predicate_closed_share"]["percent_bounds"])
        self.assertIsNone(measures["stale_tentacle_share_of_all_uncleared"]["percent_bounds"])

    def test_actor_ambiguity_and_full_source_session_namespace(self):
        self.assertEqual("unknown", declared_actor("agent", "abc", "agent:abc"))
        self.assertEqual("unknown", declared_actor("agent", "abc", "manual"))
        self.assertEqual("unknown", declared_actor("agent", None, "agent:ABC"))
        self.assertEqual("same", declared_actor("agent", "ABC", "agent:ABC"))
        self.assertEqual("different", declared_actor("agent", "ABC", "other:ABC"))
        self.assertEqual("unknown", declared_actor("one:two", "ABC", "one:two:ABC"))
        self.assertEqual("same", declared_actor("agent", "a" * 40, "agent:" + "a" * 40))

    def test_real_schema_and_prior_schema_are_read_only_and_export_only_counts(self):
        schema_path = Path(__file__).resolve().parents[2] / "src/main/resources/schema.sql"
        statement = next(
            part
            for part in schema_path.read_text().split(";")
            if "CREATE TABLE IF NOT EXISTS project_broadcasts (" in part
        )
        statement = statement[statement.index("CREATE TABLE IF NOT EXISTS project_broadcasts (") :]
        with tempfile.TemporaryDirectory() as directory:
            for schema in ["legacy_ttl", "explicit_ttl"]:
                path = Path(directory) / (schema + ".db")
                with closing(sqlite3.connect(path)) as db, db:
                    db.execute(statement)
                    if schema == "legacy_ttl":
                        db.execute("ALTER TABLE project_broadcasts DROP COLUMN ttl_explicit")
                    db.execute(
                        """INSERT INTO project_broadcasts
                           (id, project_scope, broadcast_key, kind, message, severity, source,
                            client_session_id, created_at, updated_at, cleared_at, cleared_by, clear_reason)
                           VALUES ('private-identifier','private-project','private-key','tentacle',
                                   'private-body','info','fixture','private-session',?,?,?,?, 'private-reason')""",
                        (
                            utc(AS_OF - AGE),
                            utc(AS_OF - AGE),
                            utc(AS_OF),
                            "fixture:PrivateDifferent",
                        ),
                    )
                before = path.read_bytes()
                result = inventory(path, snapshot_at=AS_OF, tracking_since=AS_OF - WINDOW)
                self.assertEqual(schema, result["schema"])
                self.assertEqual("operator_attested", result["thirty_day_coverage"])
                self.assertEqual(
                    1, result["measures"]["latest_setter_vs_reported_clearer"]["different"]
                )
                self.assertNotIn("private", json.dumps(result).lower())
                self.assertEqual(before, path.read_bytes())

    def test_missing_unsupported_and_unsealed_schemas(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.db"
            with closing(sqlite3.connect(path)) as db, db:
                db.execute("CREATE TABLE other (id)")
            absent = inventory(path, snapshot_at=AS_OF)
            self.assertIsNone(absent["measures"])
            self.assertEqual("broadcast_table_absent", absent["schema"])
            with closing(sqlite3.connect(path)) as db, db:
                db.execute("CREATE TABLE project_broadcasts (id)")
            self.assertEqual(
                "unsupported_broadcast_schema", inventory(path, snapshot_at=AS_OF)["schema"]
            )
            with self.assertRaises(ValueError):
                inventory(path, snapshot_at=AS_OF, as_of=AS_OF + DELTA)
            with self.assertRaises(ValueError):
                inventory(path, snapshot_at=AS_OF, live=True)
            Path(str(path) + "-wal").touch()
            with self.assertRaises(ValueError):
                inventory(path, snapshot_at=AS_OF)

    def test_live_wal_reads_committed_rows_without_the_uncommitted_change(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "wal.db"
            with closing(sqlite3.connect(path)) as writer, writer:
                writer.execute("PRAGMA journal_mode=WAL")
                writer.execute("""CREATE TABLE project_broadcasts
                    (kind, created_at, updated_at, expires_at, follow_up_at, cleared_at)""")
                writer.commit()
                captured = datetime.now(timezone.utc) - timedelta(minutes=1)
                sample = ("invariant", utc(captured), utc(captured), None, None, None)
                writer.execute("INSERT INTO project_broadcasts VALUES (?,?,?,?,?,?)", sample)
                writer.commit()
                writer.execute("INSERT INTO project_broadcasts VALUES (?,?,?,?,?,?)", sample)
                result = inventory(path, live=True, as_of=captured, tracking_since=captured - AGE)
                self.assertEqual(1, result["measures"]["open_uncleared"])
                self.assertEqual("shorter_than_30_days", result["thirty_day_coverage"])
                writer.rollback()

    def test_row_cap_fails_instead_of_reporting_partial_rates(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "many.db"
            with closing(sqlite3.connect(path)) as db, db:
                db.execute("""CREATE TABLE project_broadcasts
                    (kind, created_at, updated_at, expires_at, follow_up_at, cleared_at)""")
                db.executemany(
                    "INSERT INTO project_broadcasts VALUES (?,?,?,?,?,?)",
                    [("invariant", utc(AS_OF), utc(AS_OF), None, None, None)] * 2,
                )
            with patch("open_loop_inventory.MAX_ROWS", 1), self.assertRaises(ValueError):
                inventory(path, snapshot_at=AS_OF)

    def test_declared_actors_and_only_a_matching_completed_proof_classify_closures(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "evidence.db"
            with closing(sqlite3.connect(path)) as db, db:
                db.execute("""CREATE TABLE project_broadcasts
                    (id, project_scope, kind, created_at, updated_at, expires_at, follow_up_at,
                    cleared_at, cleared_by, opening_source, opening_client_session_id,
                    clearing_source, clearing_client_session_id, closure_method)""")
                db.execute("""CREATE TABLE broadcast_local_ref_proofs
                    (broadcast_id, project_scope, broadcast_version, resolved_at, observed_tip)""")
                version, closed = utc(AS_OF - AGE), utc(AS_OF)
                for identifier, method, actors in [
                    ("requested", "requested", ("a:b", "c", "a", "b:c")),
                    ("review", "review", ("a", "b", "a", "b")),
                    ("proved", "local-ref", ("a", "b", "a", "c")),
                    ("legacy-proof", None, (None,) * 4),
                    ("armed", "local-ref", (None,) * 4),
                    ("wrong-version", "local-ref", (None,) * 4),
                    ("wrong-project", "local-ref", (None,) * 4),
                    ("wrong-time", "local-ref", (None,) * 4),
                    ("legacy-clear", None, (None,) * 4),
                ]:
                    db.execute(
                        "INSERT INTO project_broadcasts VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (
                            identifier,
                            "private-project",
                            "tentacle",
                            version,
                            version,
                            None,
                            None,
                            closed,
                            "local-ref",
                            *actors,
                            method,
                        ),
                    )
                for identifier, scope, ver, timestamp, tip in [
                    ("proved", "private-project", version, closed, "a" * 40),
                    ("legacy-proof", "private-project", version, closed, "a" * 40),
                    ("armed", "private-project", version, None, None),
                    ("wrong-version", "private-project", closed, closed, "a" * 40),
                    ("wrong-project", "other", version, closed, "a" * 40),
                    ("wrong-time", "private-project", version, version, "a" * 40),
                ]:
                    db.execute(
                        "INSERT INTO broadcast_local_ref_proofs VALUES (?,?,?,?,?)",
                        (identifier, scope, ver, timestamp, tip),
                    )
            result = inventory(path, snapshot_at=AS_OF)
            self.assertTrue(result["declared_actor_fields"])
            self.assertTrue(result["local_ref_proof_fields"])
            self.assertNotIn("private", json.dumps(result))
            closure = result["measures"]
            self.assertEqual(9, closure["closed_in_window"])
            self.assertEqual(2, closure["predicate_closed_share"]["confirmed"])
            self.assertEqual(5, closure["predicate_closed_share"]["unknown"])
            self.assertEqual(2, closure["closed_by_different_opening_session_share"]["confirmed"])
            self.assertEqual(6, closure["closed_by_different_opening_session_share"]["unknown"])
