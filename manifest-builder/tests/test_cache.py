"""Tests for incremental MappingCache hit, invalidation, and atomic writes."""

from __future__ import annotations

from pathlib import Path

from manifest_builder.cache import CachedTrackMapping, MappingCache
from manifest_builder.models import FkCensorTrack


def _make_track(
    *,
    yandex_id: str = "105355119",
    version: int | None = 1,
    file: str = "tracks/105355119",
    duration_ms: int | None = 194200,
) -> FkCensorTrack:
    return FkCensorTrack(
        yandex_id=yandex_id,
        file=file,
        mirror_urls=("https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/",),
        title="Track",
        artists=("Artist",),
        duration_ms=duration_ms,
        version=version,
    )


def test_cache_roundtrip_hit_and_invalidation(tmp_path: Path) -> None:
    cache_file = tmp_path / ".cache" / "mapping_cache.json"
    cache = MappingCache(cache_file)
    cache.load()
    assert len(cache) == 0

    t_orig = _make_track(version=1, file="tracks/105355119", duration_ms=194200)
    entry = CachedTrackMapping(
        yandex_id=t_orig.yandex_id,
        fingerprint=t_orig.fingerprint(),
        spotify_id="4cOdK2wGLETKBW3PvgPWqT",
        isrc="RUAB12345678",
        explicit_id="7ouMYWpwJ422jRcDASZB7P",
        offset_ms=140,
        duration_ms=194200,
        needs_offset_review=False,
        offset_confidence=0.95,
        match_method="metadata",
        updated_at="2026-12-14T00:00:00Z",
    )
    cache.put(entry)
    cache.save()

    assert cache_file.is_file()
    assert list(cache_file.parent.glob("*.tmp")) == []

    reloaded = MappingCache(cache_file)
    reloaded.load()
    assert len(reloaded) == 1

    # Exact fingerprint matches -> cache hit
    hit = reloaded.get(t_orig)
    assert hit is not None
    assert hit.spotify_id == "4cOdK2wGLETKBW3PvgPWqT"
    assert hit.offset_ms == 140

    # Any fingerprint component change invalidates cache
    assert reloaded.get(_make_track(version=2, file="tracks/105355119", duration_ms=194200)) is None
    assert reloaded.get(_make_track(version=1, file="tracks/other/105355119", duration_ms=194200)) is None
    assert reloaded.get(_make_track(version=1, file="tracks/105355119", duration_ms=195000)) is None


def test_cache_handles_corrupt_json_gracefully(tmp_path: Path) -> None:
    cache_file = tmp_path / "mapping_cache.json"
    cache_file.write_text("{broken json", encoding="utf-8")

    cache = MappingCache(cache_file)
    cache.load()
    assert len(cache) == 0
