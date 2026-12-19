#!/usr/bin/env python3
"""Run Media against an isolated Shadow MDC checkout with two synthetic works."""
import argparse
import json
from contextlib import chdir
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET

from isolated_server import serve

MEDIA = Path(__file__).resolve().parents[1]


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
            command = [novel / ".venv/bin/python", "scripts/verify-novel-integration.py", "--novel", novel, "--full"]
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
    print("PASS: Media read MDC pages and details and verified playlist changes, mixed sources and ranged media reads in a disposable library.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mdc", type=Path, default=MEDIA.parent / "shadow-mdc")
    parser.add_argument("--novel", type=Path, default=MEDIA.parent / "shadow-novel")
    parser.add_argument("--offline", action="store_true", help="Use the local Gradle dependency cache")
    parser.add_argument("--full", action="store_true", help="Include Novel, all unit tests, lint and compile checks")
    args = parser.parse_args()
    args.mdc, args.novel = args.mdc.resolve(), args.novel.resolve()
    with TemporaryDirectory(prefix="media-mdc-") as directory, chdir(directory):
        verify(args, Path.cwd())


if __name__ == "__main__":
    main()
