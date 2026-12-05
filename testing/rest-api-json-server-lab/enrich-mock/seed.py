#!/usr/bin/env python3
"""Create real source profiles on disk without loading the dataset into RAM."""
import argparse
import os
import shutil
import sqlite3
import time
from pathlib import Path


def seed(path, rows=1_000_000, batch_size=50_000, progress=print):
    path = Path(path)
    temporary = Path(str(path) + ".building")
    if rows < 1 or batch_size < 1:
        raise ValueError("rows and batch_size must be positive")
    if path.exists() or temporary.exists():
        raise FileExistsError(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    if shutil.disk_usage(path.parent).free < rows * 512 + 1024**3:
        raise OSError("Insufficient free disk for generation and host reserve")
    started = time.monotonic()
    with sqlite3.connect(temporary) as db:
        db.executescript("""
            PRAGMA journal_mode=DELETE;
            PRAGMA synchronous=NORMAL;
            PRAGMA cache_size=-8192;
            PRAGMA temp_store=FILE;
            CREATE TABLE sources (
                sequence INTEGER PRIMARY KEY,
                source_type INTEGER NOT NULL,
                actor_id TEXT NOT NULL,
                actor_username TEXT NOT NULL,
                url TEXT NOT NULL UNIQUE,
                domain TEXT NOT NULL,
                is_social INTEGER NOT NULL,
                type TEXT NOT NULL,
                platform TEXT NOT NULL,
                platform_alias TEXT NOT NULL
            );
            CREATE TABLE metadata (name TEXT PRIMARY KEY, value INTEGER NOT NULL);
        """)
        for first in range(1, rows + 1, batch_size):
            last = min(first + batch_size - 1, rows)
            db.execute("""
                WITH RECURSIVE seq(i) AS (
                    SELECT ? UNION ALL SELECT i+1 FROM seq WHERE i < ?
                ), profiles AS (
                    SELECT i, CASE WHEN i=1 THEN 'sangnv' ELSE 'user' || printf('%07d', i) END username FROM seq
                )
                INSERT INTO sources
                SELECT i, 1, CAST(100001614198875+i AS TEXT), username,
                       'https://facebook.com/' || username, 'facebook.com', 1,
                       'user', 'facebook', 'facebook.com' FROM profiles
            """, (first, last))
            db.commit()
            progress(f"sources: {last:,}/{rows:,}; elapsed {time.monotonic() - started:.1f}s", flush=True)
        actual = db.execute("SELECT count(*) FROM sources").fetchone()[0]
        if actual != rows or db.execute("PRAGMA quick_check").fetchone()[0] != "ok":
            raise RuntimeError("Dataset verification failed")
        db.execute("INSERT INTO metadata VALUES ('rows', ?)", (actual,))
        db.commit()
    os.chmod(temporary, 0o644)
    temporary.rename(path)
    progress(f"Completed {path}: {path.stat().st_size:,} bytes", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--database", required=True)
    parser.add_argument("--rows", type=int, default=1_000_000)
    args = parser.parse_args()
    seed(args.database, args.rows)
