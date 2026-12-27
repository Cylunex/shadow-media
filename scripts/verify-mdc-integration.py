#!/usr/bin/env python3
"""Exercise a disposable MDC catalog using fixtures or two read-only media sources."""
import argparse
import json
from contextlib import chdir
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit
import xml.etree.ElementTree as ET

from isolated_server import serve

MEDIA = Path(__file__).resolve().parents[1]


def verify_sources(args, directory, runtime, url, mdc):
    from shadow_mdc.db.models import Library, MediaAsset, PanOfflineTask, Work
    from shadow_mdc.services.pan import PanSettings
    from shadow_mdc.services.strm_export import StrmEntry, export_source_scope, write_sidecar

    config = json.loads(args.sources.read_text())
    media = Path(config["local_file"]).resolve(strict=True)
    base = urlsplit(config["openlist_base_url"])
    remote = config["remote_path"]
    if (not media.is_file() or not base.hostname or base.scheme not in ("http", "https")
            or base.username or base.password or base.query or base.fragment
            or not remote.startswith("/") or ".." in remote.split("/")):
        raise ValueError("Expected an existing file and a clean OpenList base URL and absolute path")
    runtime.pan_service.config_store.save(PanSettings(
        strm_output_root=str(directory), pan_backend="openlist", openlist_base_url=base.geturl(),
        openlist_offline_path=remote.rpartition("/")[0] or "/",
    ))
    write_sidecar(directory, "TEST-222", [StrmEntry("Movie.strm", remote)], work_id="test-cloud",
                  source_scope=export_source_scope(runtime.pan_service.source_fingerprint()))
    with runtime.database.session() as session:
        session.add(Library(id="asset", name="Sample", root_path=str(media.parent)))
        for name in ("local", "cloud"):
            session.add(Work(id="test-" + name, title="Test " + name))
        session.flush()
        session.add(MediaAsset(id="file", work_id="test-local", library_id="asset", path=str(media),
                               size=media.stat().st_size, hints={}))
        session.add(PanOfflineTask(work_id="test-cloud", info_hash="c" * 40, directory_id="one",
                                   backend="openlist", status="done", strm_path=str(directory / "Movie.strm")))
    env = dict(os.environ, MDC_VALIDATION_URL=url, MDC_VALIDATION_RECEIPT=str(directory / "streams"))
    command = ["./gradlew", ":app:testDebugUnitTest", "--tests", "*MdcSourcesIntegrationTest"]
    if args.offline:
        command.append("--offline")
    subprocess.run(command, cwd=MEDIA, env=env, check=True)
    subprocess.run(["node", MEDIA / "scripts/verify-mdc-sources.mjs", mdc / "web/src/plugins/mdc-swipe.js"],
                   env=env, cwd=MEDIA, check=True)


def verify(args, directory):
    mdc = args.mdc.resolve()
    reference = mdc / "tests/fixtures/reference-data"
    if not (mdc / "src/shadow_mdc/api.py").is_file() or not reference.is_dir():
        raise SystemExit("Pass --mdc pointing to a Shadow MDC checkout including its test fixtures")
    # Do not read the repository's .env, configured providers or user data.
    for key in list(os.environ):
        if key.startswith("SHADOW_MDC_"):
            del os.environ[key]
    os.environ["SHADOW_MDC_REFERENCE_DATA_DIR"] = str(reference)
    (directory / ".env").write_text("SHADOW_MDC_AUTO_SEED_NON_JAV_WORKS=false\nSHADOW_MDC_TRANSLATION_ENABLED=false\nSHADOW_MDC_REDIS_URL=\nSHADOW_MDC_SWIPE_UPSTREAM_URL=\n")
    sys.path.insert(0, str(mdc / "src"))
    from shadow_mdc.config import Settings
    settings = Settings()
    if (settings.data_dir.resolve() != directory / "data" or settings.database_url != "sqlite:///data/shadow-mdc.db"
            or settings.auto_seed_non_jav_works or settings.translation_enabled or settings.redis_url):
        raise RuntimeError("Expected a fresh isolated MDC database")
    from shadow_mdc.api import app
    from shadow_mdc.db.models import Library, MediaAsset, Work
    from shadow_mdc.services.media_server import MediaServerSettings

    with serve(app, lifespan="on") as url:
        runtime = app.state.runtime
        runtime.media_server_store.save(MediaServerSettings(media_client_token="REPLACE_MOBILE_TOKEN"))
        assert not runtime.swipe.tube.base
        if args.sources:
            return verify_sources(args, directory, runtime, url, mdc)
        plugin_dir = settings.data_dir / "swipe-plugins"
        plugin_dir.mkdir(exist_ok=True)
        (plugin_dir / "sample.js").write_text("""
            export const meta = {id:"sample", name:"Sample", protocol:1, version:"1"};
            export default () => ({
              feed: {list: () => ({items:[{id:"film", title:"TEST-123", entryEpisodeId:"one"}]})},
              media: {resolvePlayback: () => ({streams:[
                {url:"https://example.com/video.mp4",format:"progressive"}
              ]})}
            });
        """)
        (settings.data_dir / "playback-sites.local.json").write_text(json.dumps({
            "swipe_plugins": [{"id": "sample", "hosts": ["example.com"]}]
        }))
        media = directory / "fixture.mp4"
        media.write_bytes(b"test-range")
        media.with_suffix(".srt").write_text("1\n00:00:07,000 --> 00:00:09,000\nLighthouse\n", encoding="utf-8")
        with runtime.database.session() as session:
            session.add(Library(id="library", name="Sample", root_path=str(directory)))
            for name in ("Lighthouse", "Harbor"):
                session.add(Work(id="fixture-" + name.lower(), title=name, runtime_seconds=90,
                                 primary_code="TEST-123" if name == "Lighthouse" else None))
            session.flush()
            session.add(MediaAsset(id="local", work_id="fixture-lighthouse", library_id="library",
                                   path=str(media), size=media.stat().st_size, hints={}))
        if args.full:
            novel = args.novel.resolve()
            command = [args.novel_python or novel / ".venv/bin/python", "scripts/verify-novel-integration.py", "--novel", novel, "--full"]
        else:
            command = ["./gradlew", ":app:testDebugUnitTest", "--tests", "*MdcIntegrationTest"]
        if args.offline:
            command.append("--offline")
        subprocess.run(command, cwd=MEDIA, env=dict(os.environ, MDC_VALIDATION_URL=url), check=True)
        variants = ("Debug", "Release", "Benchmark") if args.full else ("Debug",)
        for variant in variants:
            report = MEDIA / f"app/build/test-results/test{variant}UnitTest/TEST-com.shadow.media.MdcIntegrationTest.xml"
            result = ET.parse(report).getroot()
            if int(result.attrib["tests"]) != 1 or any(int(result.attrib[k]) for k in ("skipped", "failures", "errors")):
                raise RuntimeError(f"Incomplete MDC integration test for {variant}")
    print("PASS: Media read MDC pages and details and verified playlist changes, mixed sources, revision-bound subtitles and ranged media reads in a disposable library.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mdc", type=Path, default=MEDIA.parent / "shadow-mdc")
    parser.add_argument("--novel", type=Path, default=MEDIA.parent / "shadow-novel")
    parser.add_argument("--novel-python", type=Path, help="Python with Novel dependencies for --full")
    parser.add_argument("--offline", action="store_true", help="Use the local Gradle dependency cache")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--sources", type=Path, help="Private JSON file with local_file, openlist_base_url and remote_path")
    mode.add_argument("--full", action="store_true", help="Include Novel, all unit tests, lint and compile checks")
    args = parser.parse_args()
    if args.novel_python:
        args.novel_python = args.novel_python.absolute()
    if args.sources:
        args.sources = args.sources.resolve(strict=True)
    args.mdc, args.novel = args.mdc.resolve(), args.novel.resolve()
    with TemporaryDirectory(prefix="media-mdc-") as directory, chdir(directory):
        verify(args, Path.cwd())


if __name__ == "__main__":
    main()
