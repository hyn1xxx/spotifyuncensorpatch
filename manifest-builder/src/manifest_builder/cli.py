"""Command-line entrypoint for manifest-builder."""

from __future__ import annotations

import argparse
import json
import logging
import os
from pathlib import Path
import sys
from typing import Sequence

import requests

from .builder import build_manifest
from .fkcensor_parser import fetch_text
from .spotify_mapper import SpotifyWebApiClient

DEFAULT_LIST_V2_URL = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/main/list_v2.json"
DEFAULT_README_URL = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/main/README.md"


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="manifest-builder",
        description="Build deterministic Spotify Uncensor manifest.json, .gz, and .sha256.",
    )
    parser.add_argument(
        "--list-json",
        default=DEFAULT_LIST_V2_URL,
        help="Path or URL to FkCensorData list_v2.json",
    )
    parser.add_argument(
        "--readme",
        default=DEFAULT_README_URL,
        help="Path or URL to FkCensorData README.md (pass empty string to skip)",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("dist"),
        help="Output directory for manifest.json, manifest.json.gz, and manifest.json.sha256",
    )
    parser.add_argument(
        "--cache-file",
        type=Path,
        default=Path(".cache/mapping_cache.json"),
        help="Path to incremental JSON mapping cache",
    )
    parser.add_argument(
        "--generated-at",
        default=None,
        help="Optional fixed ISO-8601 UTC timestamp (e.g. 2026-12-14T00:00:00Z)",
    )
    parser.add_argument(
        "--explicit-markets",
        default=os.environ.get("SPOTIFY_EXPLICIT_MARKETS", "US,GB,DE"),
        help="Comma-separated ISO country codes for L0 explicit twin availability checks",
    )
    parser.add_argument(
        "--skip-offset",
        action="store_true",
        help="Skip preview/source audio fetching and offset cross-correlation",
    )
    parser.add_argument(
        "--max-tracks",
        type=int,
        default=None,
        help="Optional limit on number of source tracks to process",
    )
    parser.add_argument(
        "--require-spotify",
        action="store_true",
        help="Fail immediately if SPOTIFY_CLIENT_ID / SPOTIFY_CLIENT_SECRET are unset",
    )
    parser.add_argument(
        "--verbose",
        action="store_true",
        help="Enable debug logging",
    )
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(levelname)s %(name)s: %(message)s",
    )

    client_id = os.environ.get("SPOTIFY_CLIENT_ID", "").strip()
    client_secret = os.environ.get("SPOTIFY_CLIENT_SECRET", "").strip()

    session = requests.Session()
    spotify_client = None
    if client_id and client_secret:
        spotify_client = SpotifyWebApiClient(client_id, client_secret, session=session)
    elif args.require_spotify:
        print(
            "Error: SPOTIFY_CLIENT_ID and SPOTIFY_CLIENT_SECRET environment variables are required.",
            file=sys.stderr,
        )
        return 2
    else:
        logging.warning(
            "SPOTIFY_CLIENT_ID / SPOTIFY_CLIENT_SECRET not set; building from cache only."
        )

    list_text = fetch_text(args.list_json, session=session)
    list_payload = json.loads(list_text)
    readme_text = fetch_text(args.readme, session=session) if args.readme else None
    markets = [m.strip().upper() for m in args.explicit_markets.split(",") if m.strip()]

    artifacts = build_manifest(
        list_v2_source=list_payload,
        readme_markdown=readme_text,
        spotify_client=spotify_client,
        output_dir=args.output_dir,
        cache_path=args.cache_file,
        generated_at=args.generated_at,
        explicit_markets=markets or ("US", "GB", "DE"),
        compute_offsets=not args.skip_offset,
        max_tracks=args.max_tracks,
        http_session=session,
    )

    print(
        f"Built {artifacts.manifest_path} "
        f"(total={artifacts.total_source_tracks}, matched={artifacts.matched_tracks}, "
        f"cache_hits={artifacts.cache_hits}, unmatched={artifacts.unmatched_tracks})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
