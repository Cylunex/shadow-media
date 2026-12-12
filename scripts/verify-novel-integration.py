#!/usr/bin/env python3
"""Test Media against a sibling Shadow Novel checkout using a disposable, loopback-only library."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import time

import httpx
import uvicorn

MEDIA = Path(__file__).resolve().parents[1]


def create_library(novel, root):
    if not (novel / "app/main.py").is_file():
        raise SystemExit("Pass --novel pointing to a Shadow Novel checkout")
    books = root / "books"
    books.mkdir()
    chapters = "".join(
        f"第{n}章 海上来信\n" + f"在第{n}个清晨，我们看见了新的航标。小船从岛边经过，惊起一群白鹭。\n" * 36 + "\n"
        for n in "一二三四五六七八九十"
    )
    (books / "潮汐来信.txt").write_text("潮汐来信\n作者：初夏\n\n" + chapters, encoding="utf-8")
    config = root / "config.json"
    config.write_text(json.dumps(dict(books_path="books", data_path="data",
                                      scan_on_startup=False, worker_enabled=False)), encoding="utf-8")
    # Novel resolves settings on import. Never inherit an existing library or start a worker.
    sys.path.insert(0, str(novel.resolve()))
    sys.argv = [sys.argv[0], "--config", str(config)]
    from app.config import settings
    if settings.data_path.resolve() != root / "data" or settings.books_path.resolve() != books or settings.extra_books_paths:
        raise SystemExit("Expected a fresh, isolated Novel library")
    from app.db import init_db
    from app.main import app
    from app.scanner.service import ScanService
    settings.data_path.mkdir(exist_ok=True)
    settings.covers_path.mkdir(exist_ok=True)
    init_db()
    ScanService().full_scan()
    return app


@contextmanager
def serve(app):
    with socket.socket(socket.AF_INET) as listener:
        listener.bind(("127.0.0.1", 0))
        host, port = listener.getsockname()
        server = uvicorn.Server(uvicorn.Config(app, lifespan="off", access_log=False, log_level="warning"))
        thread = Thread(target=server.run, kwargs={"sockets": [listener]}, daemon=True)
        thread.start()
        try:
            deadline = time.monotonic() + 10
            while not server.started:
                if not thread.is_alive() or time.monotonic() >= deadline:
                    raise RuntimeError("Isolated Novel did not start")
                time.sleep(0.05)
            yield f"http://{host}:{port}/"
        finally:
            server.should_exit = True
            thread.join(timeout=10)


def validate(client, url, root, args):
    def get(path, **params):
        return client.get(path, params=params).raise_for_status().json()

    work, = get("works", view="search")["items"]
    wid = work["id"]
    prefix = f"works/{wid}/"
    manifest = get(prefix + "reading-manifest", limit=10)
    version = manifest["version_id"]
    chapters = [row["id"] for row in manifest["items"] if row["readable"]]
    progress = f"me/progress/{wid}"
    # The older receipt points to a different chapter. Keep the current position at chapter one.
    for revision, chapter in enumerate([chapters[1], chapters[0]]):
        client.put(progress, json=dict(
            version_id=version, chapter_id=chapter, ratio=0.27 + revision * 0.19, anchor={},
            expected_revision=revision, client_id="test-media", client_seq=revision + 1,
            mutation_id=f"test-save-{revision}",
        )).raise_for_status()
    before = get(progress)
    visits = get("me/reading-calendar")["items"]
    if [row["chapter_id"] for row in visits] != chapters[:2]:
        raise RuntimeError("Missing test receipts")
    window = root / "window.epub"
    response = client.get(prefix + "publication.epub", params=dict(version_id=version, offset=2, limit=3))
    window.write_bytes(response.raise_for_status().content)
    env = dict(os.environ, NOVEL_VALIDATION_URL=url, NOVEL_VALIDATION_TARGETS=f"{wid}:{version}",
               NOVEL_VALIDATION_PACKAGES=str(window))
    if args.full:
        tasks = ["test", "lintDebug", ":app:compileBenchmarkKotlin", ":benchmark:compileBenchmarkKotlin",
                 ":core:database:compileDebugAndroidTestKotlin", ":experience:reading:compileDebugAndroidTestKotlin",
                 ":app:writeRuntimeInventory"]
    else:
        tasks = [f":{module}:test{variant}UnitTest" for module in ("core:library", "experience:reading")
                 for variant in ("Debug", "Release")]
    if args.offline:
        tasks.append("--offline")
    result = subprocess.run(["./gradlew", *tasks, "--continue"], cwd=MEDIA, env=env)
    if get(progress) != before:
        raise RuntimeError("Reading tests changed the server position")
    result.check_returncode()
    print("PASS: Media opened Novel packages and revisited both receipts without changing server progress.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--novel", type=Path, default=MEDIA.parent / "shadow-novel")
    parser.add_argument("--offline", action="store_true", help="Use the local Gradle dependency cache")
    parser.add_argument("--full", action="store_true", help="Also run all unit tests, lint and compile checks")
    args = parser.parse_args()
    with TemporaryDirectory(prefix="media-novel-") as directory:
        root = Path(directory).resolve()
        with serve(create_library(args.novel, root)) as url:
            with httpx.Client(base_url=url + "api/v1/", trust_env=False, timeout=20) as client:
                validate(client, url, root, args)


if __name__ == "__main__":
    main()
