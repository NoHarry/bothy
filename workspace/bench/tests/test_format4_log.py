"""Unit tests for Format 4 (user_version = 2) and legacy (user_version = 1) log pruning and metrics extraction."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import sqlite3

from bothy_bench.metrics import extract_log_metrics
from bothy_bench.solvers.bothy_device import _compact_pulled_log_db, prune_sample_log_db

APPLICATION_ID = 0x41474C47
SEQ_BITS = 40


def _record_id(log: int, seq: int) -> int:
    return (log << SEQ_BITS) | seq


def _insert_thread_records(
    conn: sqlite3.Connection,
    log: int,
    thread_id: str,
    *,
    system_blob_ref: dict[str, object],
    user_blob_ref: dict[str, object],
) -> None:
    conn.execute("INSERT INTO logs (log, thread, created, deleting) VALUES (?, ?, ?, 0)", (log, thread_id, 1_000))
    rows = [
        (0, 1_000, "thread.created", None, None, "[]", 0, {"createdAt": 1_000}),
        (1, 1_010, "run.started", "s1", "t1", "[]", 0, {"model": {"provider": "deepseek", "model": "deepseek-chat"}}),
        (
            2,
            1_020,
            "request.header",
            "s1",
            "t1",
            "[]",
            0,
            {"model": "deepseek-chat", "system": [{"text": system_blob_ref}], "tools": []},
        ),
        (3, 1_030, "user.message", "s1", "t1", "[]", 0, {"text": user_blob_ref}),
        (4, 1_040, "model.request", "s1", "t1", "[]", 0, {"messages": 1, "purpose": "TURN"}),
        (
            5,
            1_240,
            "model.response",
            "s1",
            "t1",
            "[]",
            0,
            {"request": 4, "status": "COMPLETED", "usage": {"in": 1000, "cacheRead": 600, "out": 120}},
        ),
        (6, 1_300, "run.finished", "s1", "t1", "[]", 0, {"status": "COMPLETED"}),
    ]
    for seq, t, kind, span, turn, cause, ign, data in rows:
        conn.execute(
            "INSERT INTO records (id, t, type, span, turn, cause, ign, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (_record_id(log, seq), t, kind, span, turn, cause, ign, json.dumps(data)),
        )


def _create_format4_db(root: Path, *, drop_blob_size: int = 5000) -> dict[str, str]:
    db_path = root / "log.db"
    blobs_dir = root / "blobs"
    conn = sqlite3.connect(str(db_path))
    try:
        conn.execute(f"PRAGMA application_id = {APPLICATION_ID}")
        conn.execute("PRAGMA user_version = 2")
        conn.executescript(
            """
            CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0);
            CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL);
            CREATE TABLE blob_objects (sha256 BLOB PRIMARY KEY, bytes INTEGER NOT NULL, generation INTEGER NOT NULL, storage_format INTEGER NOT NULL, created INTEGER NOT NULL) WITHOUT ROWID;
            CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) WITHOUT ROWID;
            CREATE TABLE blob_gc (sha256 BLOB NOT NULL, generation INTEGER NOT NULL, queued_at INTEGER NOT NULL, PRIMARY KEY (sha256, generation)) WITHOUT ROWID;
            CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (log, projection, part)) WITHOUT ROWID;
            CREATE TABLE indexes (name TEXT NOT NULL, log INTEGER NOT NULL, seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (name, log)) WITHOUT ROWID;
            CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID;
            """
        )

        def put_blob(payload: bytes, generation: int) -> tuple[str, bytes, dict[str, object]]:
            digest = hashlib.sha256(payload).hexdigest()
            key = bytes.fromhex(digest)
            blob_file = blobs_dir / digest[:2] / digest
            blob_file.parent.mkdir(parents=True, exist_ok=True)
            blob_file.write_bytes(payload)
            conn.execute(
                "INSERT INTO blob_objects (sha256, bytes, generation, storage_format, created) VALUES (?, ?, ?, 1, 1000)",
                (key, len(payload), generation),
            )
            return digest, key, {"$blob": digest, "n": len(payload)}

        shared_hex, shared_key, shared_ref = put_blob(("shared-system-" * 400).encode("utf-8"), 1)
        keep_hex, keep_key, keep_ref = put_blob(("keep-user-msg-" * 400).encode("utf-8"), 2)
        drop_hex, drop_key, drop_ref = put_blob((b"d" * drop_blob_size), 3)

        _insert_thread_records(conn, 1, "thread-keep", system_blob_ref=shared_ref, user_blob_ref=keep_ref)
        _insert_thread_records(conn, 2, "thread-drop", system_blob_ref=shared_ref, user_blob_ref=drop_ref)

        conn.executemany(
            "INSERT INTO blob_refs (log, sha256) VALUES (?, ?)",
            [(1, shared_key), (1, keep_key), (2, shared_key), (2, drop_key)],
        )
        conn.execute("INSERT INTO blob_gc (sha256, generation, queued_at) VALUES (?, 3, 1500)", (drop_key,))
        conn.executemany(
            "INSERT INTO snapshots (log, projection, part, version, seq, from_seq, state) VALUES (?, 'hist', 0, 1, 6, 0, ?)",
            [(1, b"keep"), (2, b"drop")],
        )
        conn.executemany(
            "INSERT INTO indexes (name, log, seq, state) VALUES ('idx', ?, 6, ?)",
            [(1, b"keep"), (2, b"drop")],
        )
        conn.commit()
    finally:
        conn.close()

    # Add an orphan temp file to confirm CAS pruning removes non-referenced files and empty dirs.
    tmp_orphan = blobs_dir / ".tmp" / "stale-write"
    tmp_orphan.parent.mkdir(parents=True, exist_ok=True)
    tmp_orphan.write_bytes(b"orphan")
    return {"shared": shared_hex, "keep": keep_hex, "drop": drop_hex}


def _create_legacy_v1_db(root: Path) -> dict[str, str]:
    db_path = root / "log.db"
    conn = sqlite3.connect(str(db_path))
    try:
        conn.execute(f"PRAGMA application_id = {APPLICATION_ID}")
        conn.execute("PRAGMA user_version = 1")
        conn.executescript(
            """
            CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0);
            CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL);
            CREATE TABLE blobs (sha256 BLOB NOT NULL, part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY (sha256, part)) WITHOUT ROWID;
            CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) WITHOUT ROWID;
            CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (log, projection, part)) WITHOUT ROWID;
            """
        )

        def put_v1_blob(payload: bytes) -> tuple[str, bytes, dict[str, object]]:
            digest = hashlib.sha256(payload).hexdigest()
            key = bytes.fromhex(digest)
            conn.execute("INSERT INTO blobs (sha256, part, bytes) VALUES (?, 0, ?)", (key, payload))
            return digest, key, {"$blob": digest, "n": len(payload)}

        shared_hex, shared_key, shared_ref = put_v1_blob(("legacy-shared-" * 400).encode("utf-8"))
        keep_hex, keep_key, keep_ref = put_v1_blob(("legacy-keep-" * 400).encode("utf-8"))
        drop_hex, drop_key, drop_ref = put_v1_blob(("legacy-drop-" * 400).encode("utf-8"))

        _insert_thread_records(conn, 1, "thread-keep", system_blob_ref=shared_ref, user_blob_ref=keep_ref)
        _insert_thread_records(conn, 2, "thread-drop", system_blob_ref=shared_ref, user_blob_ref=drop_ref)

        conn.executemany(
            "INSERT INTO blob_refs (log, sha256) VALUES (?, ?)",
            [(1, shared_key), (1, keep_key), (2, shared_key), (2, drop_key)],
        )
        conn.executemany(
            "INSERT INTO snapshots (log, projection, part, version, seq, from_seq, state) VALUES (?, 'hist', 0, 1, 6, 0, ?)",
            [(1, b"keep"), (2, b"drop")],
        )
        conn.commit()
    finally:
        conn.close()
    return {"shared": shared_hex, "keep": keep_hex, "drop": drop_hex}


def test_format4_prune_cleans_db_and_cas_blobs_while_preserving_metrics(tmp_path: Path):
    shas = _create_format4_db(tmp_path)
    db_path = tmp_path / "log.db"
    blobs_dir = tmp_path / "blobs"

    before = extract_log_metrics(db_path, "thread-keep")
    assert before["model_calls"] == 1
    assert before["tokens"]["input"] == 1000
    assert before["tokens"]["cache_read"] == 600
    assert before["lifecycle"]["last_status"] == "COMPLETED"

    assert prune_sample_log_db(db_path, "thread-keep") is True

    conn = sqlite3.connect(str(db_path))
    try:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == 2
        assert conn.execute("SELECT thread FROM logs").fetchall() == [("thread-keep",)]
        assert conn.execute("SELECT DISTINCT log FROM blob_refs").fetchall() == [(1,)]
        remaining_objects = {bytes(r[0]).hex() for r in conn.execute("SELECT sha256 FROM blob_objects").fetchall()}
        assert remaining_objects == {shas["shared"], shas["keep"]}
        assert conn.execute("SELECT COUNT(*) FROM blob_gc").fetchone()[0] == 0
        assert conn.execute("SELECT DISTINCT log FROM snapshots").fetchall() == [(1,)]
        assert conn.execute("SELECT DISTINCT log FROM indexes").fetchall() == [(1,)]
    finally:
        conn.close()

    assert (blobs_dir / shas["shared"][:2] / shas["shared"]).is_file()
    assert (blobs_dir / shas["keep"][:2] / shas["keep"]).is_file()
    assert not (blobs_dir / shas["drop"][:2] / shas["drop"]).exists()
    assert not (blobs_dir / ".tmp").exists()

    after = extract_log_metrics(db_path, "thread-keep")
    assert after["model_calls"] == before["model_calls"]
    assert after["tokens"] == before["tokens"]
    assert after["lifecycle"]["last_status"] == "COMPLETED"


def test_format4_compact_counts_cas_blob_bytes_for_threshold(tmp_path: Path):
    shas = _create_format4_db(tmp_path, drop_blob_size=64 * 1024)
    db_path = tmp_path / "log.db"
    blobs_dir = tmp_path / "blobs"
    assert db_path.stat().st_size < 64 * 1024

    _compact_pulled_log_db(db_path, "thread-keep", min_bytes=64 * 1024)

    assert (blobs_dir / shas["keep"][:2] / shas["keep"]).is_file()
    assert not (blobs_dir / shas["drop"][:2] / shas["drop"]).exists()


def test_legacy_v1_prune_keeps_inline_blobs_fallback_and_metrics(tmp_path: Path):
    shas = _create_legacy_v1_db(tmp_path)
    db_path = tmp_path / "log.db"

    assert prune_sample_log_db(db_path, "thread-keep") is True

    conn = sqlite3.connect(str(db_path))
    try:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == 1
        assert conn.execute("SELECT thread FROM logs").fetchall() == [("thread-keep",)]
        remaining_blobs = {bytes(r[0]).hex() for r in conn.execute("SELECT DISTINCT sha256 FROM blobs").fetchall()}
        assert remaining_blobs == {shas["shared"], shas["keep"]}
    finally:
        conn.close()

    metrics = extract_log_metrics(db_path, "thread-keep")
    assert metrics["model_calls"] == 1
    assert metrics["tokens"]["input"] == 1000
    assert metrics["lifecycle"]["last_status"] == "COMPLETED"
