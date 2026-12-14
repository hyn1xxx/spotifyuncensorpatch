"""End-to-end deterministic manifest build pipeline."""

from __future__ import annotations

from dataclasses import dataclass
import gzip
import hashlib
from pathlib import Path
import time
from typing import Callable, Sequence
import logging

import requests

from .cache import CachedTrackMapping, MappingCache
from .fkcensor_parser import parse_fkcensor_sources
from .models import (
    FkCensorTrack,
    ManifestTrack,
    OffsetResult,
    OverlayManifest,
    utc_now_iso,
)
from .offset_calculator import AudioInput, OffsetCalculator
from .spotify_mapper import SpotifyClient, SpotifyMapper, SpotifyRateLimitAbort

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class BuildArtifacts:
    """Paths and statistics produced by a manifest build run."""

    manifest: OverlayManifest
    manifest_path: Path
    gzip_path: Path
    sha256_path: Path
    total_source_tracks: int
    matched_tracks: int
    cache_hits: int
    unmatched_tracks: int
    stopped_early: bool = False
    stop_reason: str | None = None


def _register_mirrors(mirrors: list[str], mirror_index: dict[str, int], urls: Sequence[str]) -> list[int]:
    indices: list[int] = []
    for url in urls:
        norm = url if url.endswith("/") else f"{url}/"
        if norm not in mirror_index:
            mirror_index[norm] = len(mirrors)
            mirrors.append(norm)
        idx = mirror_index[norm]
        if idx not in indices:
            indices.append(idx)
    return indices


def _default_url_audio_fetcher(
    session: requests.Session,
    timeout: float = 15.0,
) -> Callable[[str], bytes | None]:
    def _fetch(url: str) -> bytes | None:
        if not url:
            return None
        try:
            resp = session.get(url, timeout=timeout)
            if resp.status_code >= 400 or not resp.content:
                return None
            return resp.content
        except requests.RequestException:
            return None

    return _fetch


def build_manifest(
    *,
    list_v2_source: dict | str | Path,
    readme_markdown: str | Path | None = None,
    spotify_client: SpotifyClient | None = None,
    output_dir: Path,
    cache_path: Path | None = None,
    generated_at: str | None = None,
    explicit_markets: Sequence[str] = ("US", "GB", "DE"),
    compute_offsets: bool = True,
    offset_calculator: OffsetCalculator | None = None,
    preview_fetcher: Callable[[str], AudioInput] | None = None,
    source_audio_fetcher: Callable[[FkCensorTrack], AudioInput] | None = None,
    id3_audio_lookup: Callable[[FkCensorTrack], Path | bytes | None] | None = None,
    max_tracks: int | None = None,
    http_session: requests.Session | None = None,
    time_budget_seconds: float | None = None,
    checkpoint_every: int = 25,
    monotonic_fn: Callable[[], float] = time.monotonic,
) -> BuildArtifacts:
    """Parse FkCensorData, map to Spotify, compute offsets, and write manifest artifacts."""
    source_tracks = parse_fkcensor_sources(
        list_v2_source,
        readme_markdown=readme_markdown,
        audio_lookup=id3_audio_lookup,
    )
    source_tracks.sort(key=lambda t: (int(t.yandex_id) if t.yandex_id.isdigit() else 0, t.yandex_id))
    if max_tracks is not None and max_tracks >= 0:
        source_tracks = source_tracks[:max_tracks]

    mirrors: list[str] = []
    mirror_index: dict[str, int] = {}
    for track in source_tracks:
        _register_mirrors(mirrors, mirror_index, track.mirror_urls)

    cache = MappingCache(cache_path) if cache_path is not None else None
    if cache is not None:
        cache.load()

    mapper = (
        SpotifyMapper(spotify_client, explicit_markets=explicit_markets)
        if spotify_client is not None
        else None
    )
    calc = offset_calculator or OffsetCalculator()

    session = http_session or requests.Session()
    url_fetcher = _default_url_audio_fetcher(session)

    if compute_offsets and preview_fetcher is None:
        preview_fetcher = url_fetcher

    if compute_offsets and source_audio_fetcher is None:
        def _default_source_audio(track: FkCensorTrack) -> bytes | None:
            for base in track.mirror_urls:
                base_norm = base if base.endswith("/") else f"{base}/"
                data = url_fetcher(f"{base_norm}{track.file.lstrip('/')}")
                if data:
                    return data
            return None

        source_audio_fetcher = _default_source_audio

    manifest_tracks: list[ManifestTrack] = []
    cache_hits = 0
    unmatched = 0
    processed_new = 0
    stopped_early = False
    stop_reason: str | None = None
    started_at = monotonic_fn()
    effective_checkpoint = max(1, int(checkpoint_every))

    try:
        for idx, track in enumerate(source_tracks, start=1):
            indices = _register_mirrors(mirrors, mirror_index, track.mirror_urls)
            cached = cache.get(track) if cache is not None else None

            if cached is not None:
                cache_hits += 1
                manifest_tracks.append(
                    ManifestTrack(
                        id=cached.spotify_id,
                        isrc=cached.isrc,
                        explicit_id=cached.explicit_id,
                        mirror_indices=indices,
                        file=track.file,
                        offset_ms=cached.offset_ms,
                        duration_ms=cached.duration_ms,
                        needs_offset_review=cached.needs_offset_review,
                    )
                )
                continue

            if time_budget_seconds is not None and time_budget_seconds > 0:
                elapsed = monotonic_fn() - started_at
                if elapsed >= time_budget_seconds:
                    stopped_early = True
                    stop_reason = f"time_budget_seconds={time_budget_seconds:.1f}s reached"
                    logger.warning(
                        "Stopping track scan early at %d/%d (%s); publishing %d matched tracks.",
                        idx - 1,
                        len(source_tracks),
                        stop_reason,
                        len(manifest_tracks),
                    )
                    break

            if mapper is None:
                unmatched += 1
                continue

            try:
                match = mapper.match_track(track)
            except SpotifyRateLimitAbort as exc:
                stopped_early = True
                stop_reason = str(exc)
                logger.warning(
                    "Stopping track scan early at %d/%d due to Spotify rate limit (%s); publishing %d matched tracks.",
                    idx - 1,
                    len(source_tracks),
                    stop_reason,
                    len(manifest_tracks),
                )
                break

            processed_new += 1
            if match is None:
                unmatched += 1
                logger.debug("Unmatched FkCensor track %s (%s)", track.yandex_id, track.title)
            else:
                sp = match.spotify_track
                duration_ms = track.duration_ms or sp.duration_ms

                offset_res = OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)
                if compute_offsets:
                    sp_audio = preview_fetcher(sp.preview_url) if (preview_fetcher and sp.preview_url) else None
                    ex_audio = (
                        source_audio_fetcher(track)
                        if (sp_audio is not None and source_audio_fetcher is not None)
                        else None
                    )
                    if sp_audio is not None and ex_audio is not None:
                        offset_res = calc.compute(sp_audio, ex_audio)

                manifest_track = ManifestTrack(
                    id=sp.id,
                    isrc=sp.isrc or track.isrc,
                    explicit_id=match.explicit_id if match.explicit_id != sp.id else None,
                    mirror_indices=indices,
                    file=track.file,
                    offset_ms=offset_res.offset_ms,
                    duration_ms=duration_ms,
                    needs_offset_review=offset_res.needs_manual_review,
                )
                manifest_tracks.append(manifest_track)

                if cache is not None:
                    cache.put(
                        CachedTrackMapping(
                            yandex_id=track.yandex_id,
                            fingerprint=track.fingerprint(),
                            spotify_id=manifest_track.id,
                            isrc=manifest_track.isrc,
                            explicit_id=manifest_track.explicit_id,
                            offset_ms=manifest_track.offset_ms,
                            duration_ms=manifest_track.duration_ms,
                            needs_offset_review=manifest_track.needs_offset_review,
                            offset_confidence=offset_res.confidence,
                            match_method=match.match_method,
                            updated_at=generated_at or utc_now_iso(),
                        )
                    )

            if processed_new % effective_checkpoint == 0:
                if cache is not None:
                    cache.save()
                logger.info(
                    "Manifest progress: %d/%d tracks scanned (matched=%d, cache_hits=%d, unmatched=%d)",
                    idx,
                    len(source_tracks),
                    len(manifest_tracks),
                    cache_hits,
                    unmatched,
                )
    finally:
        if cache is not None:
            cache.save()

    # Sort tracks deterministically for reproducible manifest.json & .sha256
    manifest_tracks.sort(key=lambda t: (t.id, t.file))

    manifest = OverlayManifest(
        version=1,
        generated_at=generated_at or utc_now_iso(),
        mirrors=mirrors,
        tracks=manifest_tracks,
    )

    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = output_dir / "manifest.json"
    gzip_path = output_dir / "manifest.json.gz"
    sha256_path = output_dir / "manifest.json.sha256"

    json_bytes = manifest.to_json(indent=2).encode("utf-8")
    manifest_path.write_bytes(json_bytes)

    with gzip_path.open("wb") as raw_gz:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw_gz, mtime=0) as gz:
            gz.write(json_bytes)

    manifest_hash = hashlib.sha256(json_bytes).hexdigest()
    gzip_hash = hashlib.sha256(gzip_path.read_bytes()).hexdigest()
    sha256_text = f"{manifest_hash}  manifest.json\n{gzip_hash}  manifest.json.gz\n"
    sha256_path.write_text(sha256_text, encoding="utf-8")

    return BuildArtifacts(
        manifest=manifest,
        manifest_path=manifest_path,
        gzip_path=gzip_path,
        sha256_path=sha256_path,
        total_source_tracks=len(source_tracks),
        matched_tracks=len(manifest_tracks),
        cache_hits=cache_hits,
        unmatched_tracks=unmatched,
        stopped_early=stopped_early,
        stop_reason=stop_reason,
    )
