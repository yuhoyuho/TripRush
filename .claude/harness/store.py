"""Worktree-local task state. All writers use a short SQLite transaction."""
import json
import os
import sqlite3
import time
from contextlib import contextmanager

from policy import BASE

TERMINAL = {"COMPLETED", "FAILED", "CANCELLED"}
AGE = 90 * 86400


def now():
    return int(time.time())


class Store:
    def __init__(self, root):
        directory = root / BASE / "state"
        if directory.resolve() != directory:
            raise ValueError("상태 디렉터리 심볼릭 링크는 지원하지 않아")
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        file = directory / "state.sqlite3"
        if file.is_symlink():
            raise ValueError("상태 DB 심볼릭 링크는 지원하지 않아")
        old_mask = os.umask(0o077)
        try:
            self.db = sqlite3.connect(file, timeout=1.5, isolation_level=None)
            self.db.execute("PRAGMA foreign_keys = ON")
            self.db.execute("""
                CREATE TABLE IF NOT EXISTS state (
                    kind TEXT, key TEXT, data TEXT NOT NULL, updated INTEGER NOT NULL,
                    PRIMARY KEY (kind, key)
                )
            """)
        finally:
            os.umask(old_mask)

    def close(self):
        self.db.close()

    @contextmanager
    def transaction(self):
        self.db.execute("BEGIN IMMEDIATE")
        try:
            yield
        except BaseException:
            self.db.rollback()
            raise
        else:
            self.db.commit()

    def save(self, kind, key, value):
        self.db.execute("INSERT OR REPLACE INTO state VALUES (?, ?, ?, ?)",
                        (kind, key, json.dumps(value, ensure_ascii=True), now()))

    def get(self, kind, key):
        row = self.db.execute("SELECT data FROM state WHERE kind=? AND key=?", (kind, key)).fetchone()
        return json.loads(row[0]) if row else None

    def all(self, kind, limit=128):
        rows = self.db.execute("SELECT data FROM state WHERE kind=? ORDER BY updated DESC, rowid DESC LIMIT ?",
                               (kind, limit)).fetchall()
        return [json.loads(row[0]) for row in rows]

    def forget(self, kind, key):
        self.db.execute("DELETE FROM state WHERE kind=? AND key=?", (kind, key))

    def trim(self):
        for kind, limit in (("task", 96), ("session", 24), ("learning", 16)):
            self.db.execute("""
                DELETE FROM state WHERE kind=? AND key NOT IN (
                    SELECT key FROM state WHERE kind=? AND updated>=?
                    ORDER BY updated DESC, rowid DESC LIMIT ?
                ) AND key!=COALESCE((SELECT json_extract(data,'$.task')
                    FROM state WHERE kind='lease' AND key='write'), '')
            """, (kind, kind, now() - AGE, limit))
