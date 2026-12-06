#!/usr/bin/env python3
"""Create real SQLite rows in bounded batches; never overwrite an existing DB."""
import argparse
import os
import shutil
import sqlite3
import time
from pathlib import Path


def seed(path, rows, batch_size=100_000, progress=print):
    path = Path(path)
    if rows < 1 or batch_size < 1:
        raise ValueError("rows and batch_size must be positive")
    if path.exists() or Path(str(path) + ".building").exists():
        raise FileExistsError(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    # Leave at least 2 GiB for the host beyond a conservative DB estimate.
    if shutil.disk_usage(path.parent).free < rows * 200 + 2 * 1024**3:
        raise OSError("Insufficient free disk for generation and host reserve")
    temporary = Path(str(path) + ".building")
    started = time.monotonic()
    with sqlite3.connect(temporary) as db:
        db.executescript("""
            PRAGMA journal_mode=DELETE;
            PRAGMA synchronous=NORMAL;
            PRAGMA cache_size=-8192;
            PRAGMA temp_store=FILE;
            CREATE TABLE posts (id INTEGER PRIMARY KEY, title TEXT NOT NULL, views INTEGER NOT NULL);
            CREATE TABLE comments (id INTEGER PRIMARY KEY, text TEXT NOT NULL, post_id INTEGER NOT NULL);
            CREATE TABLE metadata (name TEXT PRIMARY KEY, value INTEGER NOT NULL);
        """)
        sequence = "WITH RECURSIVE seq(i) AS (SELECT ? UNION ALL SELECT i+1 FROM seq WHERE i < ?) "
        for table, expression in (
            ("posts", "i, 'Post ' || i, i % 1000"),
            ("comments", "i, 'Comment ' || i, ((i - 1) / 2) + 1"),
        ):
            for first in range(1, rows + 1, batch_size):
                last = min(first + batch_size - 1, rows)
                db.execute(sequence + f"INSERT INTO {table} SELECT {expression} FROM seq", (first, last))
                db.commit()
                progress(f"{table}: {last:,}/{rows:,}, elapsed {time.monotonic() - started:.1f}s", flush=True)
        db.executescript("""
            CREATE INDEX posts_views ON posts(views);
            CREATE INDEX comments_post_id ON comments(post_id);
        """)
        for table in ("posts", "comments"):
            actual = db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
            if actual != rows:
                raise RuntimeError(f"Invalid count for {table}: {actual}")
            db.execute("INSERT INTO metadata VALUES (?, ?)", (table, actual))
        db.commit()
        if db.execute("PRAGMA quick_check").fetchone()[0] != "ok":
            raise RuntimeError("SQLite quick_check failed")
    os.chmod(temporary, 0o644)
    temporary.rename(path)
    progress(f"Completed {path}: {path.stat().st_size:,} bytes", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--database", required=True)
    parser.add_argument("--rows", type=int, default=10_000_000)
    args = parser.parse_args()
    seed(args.database, args.rows)
