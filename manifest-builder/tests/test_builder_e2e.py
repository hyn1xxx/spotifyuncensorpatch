"""End-to-end tests for ManifestBuilder, CLI, deterministic gzip, and SHA-256."""

from __future__ import annotations

import gzip
import hashlib
import io
import json
from pathlib import Path
from typing import Sequence
import wave

import numpy as np

from manifest_builder.builder import build_manifest
from manifest_builder.cli import main as cli_main
from manifest_builder.models import SpotifyTrackCandidate
from manifest_builder.spotify_mapper import SpotifyRateLimitAbort


def _make_signal(duration_s: float = 18.0, sample_rate: int = 16000, seed: int = 5) -> np.ndarray:
    rng = np.random.default_rng(seed)
    n = int(round(duration_s * sample_rate))
    t = np.arange(n, dtype=np.float64) / sample_rate
    env = np.zeros(n, dtype=np.float64)
    for _ in range(35):
        center = rng.uniform(0.5, duration_s - 0.5)
        width = rng.uniform(0.08, 0.4)
        env += rng.uniform(0.3, 1.0) * np.exp(-0.5 * ((t - center) / width) ** 2)
    sig = env * (np.sin(2.0 * np.pi * 180.0 * t) + 0.4 * rng.normal(0.0, 0.5, size=n))
    sig = 0.8 * sig / np.max(np.abs(sig))
    return sig.astype(np.float32)


def _wav_bytes(sig: np.ndarray, sr: int = 16000) -> bytes:
    pcm = np.clip(sig * 32767.0, -32768.0, 32767.0).astype("<i2")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes(pcm.tobytes())
    return buf.getvalue()


def _shift(sig: np.ndarray, ms: int, sr: int = 16000) -> np.ndarray:
    s = int(round(ms * sr / 1000.0))
    if s > 0:
        return np.concatenate([np.zeros(s, dtype=sig.dtype), sig[:-s]])
    if s < 0:
        c = abs(s)
        return np.concatenate([sig[c:], np.zeros(c, dtype=sig.dtype)])
    return sig.copy()


class _CountingSpotifyClient:
    def __init__(self, tracks: list[SpotifyTrackCandidate]) -> None:
        self._tracks = {t.id: t for t in tracks}
        self.search_calls = 0

    def search_tracks(
        self,
        query: str,
        limit: int = 10,
        market: str | None = None,
    ) -> list[SpotifyTrackCandidate]:
        self.search_calls += 1
        q = query.replace("track:", "").replace("artist:", "").lower().split()
        out = []
        for t in self._tracks.values():
            hay = f"{t.name} {' '.join(t.artists)}".lower().replace("ё", "е")
            if any(tok in hay for tok in q):
                out.append(t)
        return out[:limit]

    def search_by_isrc(self, isrc: str, market: str | None = None) -> list[SpotifyTrackCandidate]:
        return [t for t in self._tracks.values() if (t.isrc or "").upper() == isrc.upper()]

    def get_track(self, track_id: str, market: str | None = None) -> SpotifyTrackCandidate | None:
        return self._tracks.get(track_id)

    def is_track_available(self, track_id: str, markets: Sequence[str] | None = None) -> bool:
        t = self._tracks.get(track_id)
        if not t:
            return False
        if not markets:
            return bool(t.available_markets)
        return bool({m.upper() for m in markets} & {m.upper() for m in t.available_markets})


def test_end_to_end_build_gzip_sha256_and_incremental_cache(tmp_path: Path) -> None:
    list_v2 = {
        "sources": [
            {
                "tracks": {
                    "105355119": {"title": "Огонь", "artists": [{"name": "Артист Один"}]},
                },
                "tracksStorages": [
                    {
                        "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                        "trackIds": [
                            {"id": 105355119, "durationMs": 194200, "v": 1},
                        ],
                    },
                    {
                        "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_02/refs/heads/main/tracks/%%",
                        "trackIds": [
                            {"id": 222222222, "durationMs": 180000, "v": 1},
                        ],
                    },
                ],
            }
        ]
    }
    readme = """
| | Название | Исполнители |
|---|---|---|
| | [С\\*кси Трек (feat. Гость)](https://music.yandex.ru/track/222222222) | [Артист Два](https://music.yandex.ru/artist/77) |
"""

    sp_1_clean = SpotifyTrackCandidate(
        id="4cOdK2wGLETKBW3PvgPWqT",
        name="Огонь",
        artists=("Артист Один",),
        duration_ms=194200,
        explicit=False,
        isrc="RUAB12345678",
        available_markets=("RU",),
        preview_url="https://preview.local/1",
    )
    sp_1_explicit = SpotifyTrackCandidate(
        id="7ouMYWpwJ422jRcDASZB7P",
        name="Огонь",
        artists=("Артист Один",),
        duration_ms=194200,
        explicit=True,
        isrc="RUAB12345678",
        available_markets=("US", "DE"),
    )
    sp_2_explicit = SpotifyTrackCandidate(
        id="2xtrackNoPreview123456",
        name="Секси Трек",
        artists=("Артист Два",),
        duration_ms=180000,
        explicit=True,
        isrc=None,
        available_markets=("RU", "US"),
        preview_url=None,  # Missing preview -> offset 0, needs_offset_review=True
    )
    client = _CountingSpotifyClient([sp_1_clean, sp_1_explicit, sp_2_explicit])

    base_sig = _make_signal(duration_s=20.0, seed=99)
    sp_wav = _wav_bytes(base_sig)
    ex_wav = _wav_bytes(_shift(base_sig, ms=+250))

    previews = {"https://preview.local/1": sp_wav}
    sources = {"105355119": ex_wav}

    out_dir = tmp_path / "dist"
    cache_file = tmp_path / "cache" / "mapping_cache.json"

    res1 = build_manifest(
        list_v2_source=list_v2,
        readme_markdown=readme,
        spotify_client=client,
        output_dir=out_dir,
        cache_path=cache_file,
        generated_at="2026-12-14T00:00:00Z",
        preview_fetcher=previews.get,
        source_audio_fetcher=lambda tr: sources.get(tr.yandex_id),
    )

    assert res1.total_source_tracks == 2
    assert res1.matched_tracks == 2
    assert res1.cache_hits == 0
    assert res1.unmatched_tracks == 0
    assert client.search_calls > 0

    manifest_bytes = res1.manifest_path.read_bytes()
    gz_bytes = res1.gzip_path.read_bytes()
    assert gz_bytes[:2] == b"\x1f\x8b"
    assert gzip.decompress(gz_bytes) == manifest_bytes

    sha_lines = res1.sha256_path.read_text(encoding="utf-8").splitlines()
    assert sha_lines[0] == f"{hashlib.sha256(manifest_bytes).hexdigest()}  manifest.json"
    assert sha_lines[1] == f"{hashlib.sha256(gz_bytes).hexdigest()}  manifest.json.gz"

    doc = json.loads(manifest_bytes.decode("utf-8"))
    assert doc["version"] == 1
    assert doc["generated_at"] == "2026-12-14T00:00:00Z"
    assert doc["mirrors"] == [
        "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/",
        "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/",
        "https://raw.githubusercontent.com/fcensor-data/FkCensorData_02/main/",
        "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_02@main/",
    ]

    by_id = {t["id"]: t for t in doc["tracks"]}
    t1 = by_id["4cOdK2wGLETKBW3PvgPWqT"]
    assert t1["isrc"] == "RUAB12345678"
    assert t1["explicit_id"] == "7ouMYWpwJ422jRcDASZB7P"
    assert t1["mirror_indices"] == [0, 1]
    assert t1["file"] == "tracks/105355119"
    assert abs(t1["offset_ms"] - 250) <= 10
    assert t1["duration_ms"] == 194200
    assert t1["needs_offset_review"] is False
    assert t1["title"] == "Огонь"
    assert t1["artists"] == ["Артист Один"]

    t2 = by_id["2xtrackNoPreview123456"]
    assert t2["isrc"] is None
    assert t2["explicit_id"] is None
    assert t2["mirror_indices"] == [2, 3]
    assert t2["file"] == "tracks/222222222"
    assert t2["offset_ms"] == 0
    assert t2["needs_offset_review"] is True
    assert t2["title"] == "С*кси Трек (feat. Гость)"
    assert t2["artists"] == ["Артист Два"]

    # Second run with identical source -> 100% cache hits, deterministic byte-for-byte gzip
    calls_before = client.search_calls
    out_dir2 = tmp_path / "dist2"
    res2 = build_manifest(
        list_v2_source=list_v2,
        readme_markdown=readme,
        spotify_client=client,
        output_dir=out_dir2,
        cache_path=cache_file,
        generated_at="2026-12-14T00:00:00Z",
        preview_fetcher=previews.get,
        source_audio_fetcher=lambda tr: sources.get(tr.yandex_id),
    )
    assert res2.cache_hits == 2
    assert client.search_calls == calls_before
    assert res2.manifest_path.read_bytes() == manifest_bytes
    assert res2.gzip_path.read_bytes() == gz_bytes

    # Bump version of track 222222222 -> only 1 cache hit, 1 recomputed
    list_v2["sources"][0]["tracksStorages"][1]["trackIds"][0]["v"] = 2
    res3 = build_manifest(
        list_v2_source=list_v2,
        readme_markdown=readme,
        spotify_client=client,
        output_dir=tmp_path / "dist3",
        cache_path=cache_file,
        generated_at="2026-12-14T00:00:00Z",
        preview_fetcher=previews.get,
        source_audio_fetcher=lambda tr: sources.get(tr.yandex_id),
    )
    assert res3.cache_hits == 1
    assert client.search_calls > calls_before


def test_cli_offline_build_from_cached_mappings(tmp_path: Path, monkeypatch) -> None:
    monkeypatch.delenv("SPOTIFY_CLIENT_ID", raising=False)
    monkeypatch.delenv("SPOTIFY_CLIENT_SECRET", raising=False)

    list_path = tmp_path / "list_v2.json"
    list_path.write_text(
        json.dumps(
            {
                "sources": [
                    {
                        "tracksStorages": [
                            {
                                "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                                "trackIds": [{"id": 123, "durationMs": 150000, "v": 1}],
                            }
                        ]
                    }
                ]
            }
        ),
        encoding="utf-8",
    )
    readme_path = tmp_path / "README.md"
    readme_path.write_text("", encoding="utf-8")

    cache_path = tmp_path / "cache.json"
    cache_path.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "entries": {
                    "123": {
                        "fingerprint": {"v": 1, "file": "tracks/123", "duration_ms": 150000},
                        "spotify_id": "sp123",
                        "isrc": "RU1234567890",
                        "explicit_id": None,
                        "offset_ms": -45,
                        "duration_ms": 150000,
                        "needs_offset_review": False,
                    }
                },
            }
        ),
        encoding="utf-8",
    )

    out_dir = tmp_path / "out"
    rc = cli_main(
        [
            "--list-json",
            str(list_path),
            "--readme",
            str(readme_path),
            "--output-dir",
            str(out_dir),
            "--cache-file",
            str(cache_path),
            "--generated-at",
            "2026-12-14T00:00:00Z",
            "--skip-offset",
        ]
    )
    assert rc == 0
    doc = json.loads((out_dir / "manifest.json").read_text(encoding="utf-8"))
    assert len(doc["tracks"]) == 1
    assert doc["tracks"][0]["id"] == "sp123"
    assert doc["tracks"][0]["offset_ms"] == -45
    assert (out_dir / "manifest.json.gz").is_file()
    assert (out_dir / "manifest.json.sha256").is_file()


def test_build_manifest_saves_partial_progress_on_rate_limit_and_time_budget(tmp_path: Path) -> None:
    list_v2 = {
        "sources": [
            {
                "tracks": {
                    "1001": {"title": "First Song", "artists": [{"name": "Artist One"}]},
                    "1002": {"title": "Second Song", "artists": [{"name": "Artist Two"}]},
                },
                "tracksStorages": [
                    {
                        "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                        "trackIds": [
                            {"id": 1001, "durationMs": 180000, "v": 1},
                            {"id": 1002, "durationMs": 190000, "v": 1},
                        ],
                    }
                ],
            }
        ]
    }

    sp1 = SpotifyTrackCandidate(
        id="sp_1001",
        name="First Song",
        artists=("Artist One",),
        duration_ms=180000,
        explicit=True,
        available_markets=("EG",),
    )

    class _RateLimitingClient(_CountingSpotifyClient):
        def search_tracks(self, query: str, limit: int = 10, market: str | None = None):
            if "second" in query.lower():
                raise SpotifyRateLimitAbort(429, "Retry-After 3600s exceeds cap")
            return super().search_tracks(query, limit=limit, market=market)

    cache_file = tmp_path / "cache.json"
    out_dir = tmp_path / "out_rl"
    res = build_manifest(
        list_v2_source=list_v2,
        spotify_client=_RateLimitingClient([sp1]),
        output_dir=out_dir,
        cache_path=cache_file,
        generated_at="2026-12-14T00:00:00Z",
        compute_offsets=False,
        checkpoint_every=1,
    )
    assert res.stopped_early is True
    assert res.matched_tracks == 1
    assert res.metadata_fallback_tracks == 1
    assert len(res.manifest.tracks) == 2
    assert res.manifest_path.is_file()
    assert res.gzip_path.is_file()
    assert cache_file.is_file()
    cache_doc = json.loads(cache_file.read_text(encoding="utf-8"))
    assert "1001" in cache_doc["entries"]
    out_doc = json.loads(res.manifest_path.read_text(encoding="utf-8"))
    by_id = {t["id"]: t for t in out_doc["tracks"]}
    assert "sp_1001" in by_id
    assert by_id["sp_1001"]["title"] == "First Song"
    assert by_id["ym:1002"]["title"] == "Second Song"
    assert by_id["ym:1002"]["artists"] == ["Artist Two"]
    assert by_id["ym:1002"]["file"] == "tracks/1002"
    assert by_id["ym:1002"]["mirror_indices"] == [0, 1]
    assert by_id["ym:1002"]["duration_ms"] == 190000
    assert by_id["ym:1002"]["needs_offset_review"] is True

    # Now test time_budget_seconds cleanly halting Spotify scan while preserving later cache hits
    list_v2_with_third = {
        "sources": [
            {
                "tracks": {
                    "1001": {"title": "First Song", "artists": [{"name": "Artist One"}]},
                    "1002": {"title": "Second Song", "artists": [{"name": "Artist Two"}]},
                    "1003": {"title": "Third Cached Song", "artists": [{"name": "Artist Three"}]},
                },
                "tracksStorages": [
                    {
                        "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                        "trackIds": [
                            {"id": 1001, "durationMs": 180000, "v": 1},
                            {"id": 1002, "durationMs": 190000, "v": 1},
                            {"id": 1003, "durationMs": 200000, "v": 1},
                        ],
                    }
                ],
            }
        ]
    }
    cache_tb = tmp_path / "cache_tb.json"
    cache_tb.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "entries": {
                    "1003": {
                        "fingerprint": {"v": 1, "file": "tracks/1003", "duration_ms": 200000},
                        "spotify_id": "sp_cached_1003",
                        "isrc": None,
                        "explicit_id": None,
                        "offset_ms": 0,
                        "duration_ms": 200000,
                        "needs_offset_review": True,
                    }
                },
            }
        ),
        encoding="utf-8",
    )
    ticks = iter([0.0, 0.5, 100.0])
    out_dir_tb = tmp_path / "out_tb"
    res_tb = build_manifest(
        list_v2_source=list_v2_with_third,
        spotify_client=_CountingSpotifyClient([sp1]),
        output_dir=out_dir_tb,
        cache_path=cache_tb,
        generated_at="2026-12-14T00:00:00Z",
        compute_offsets=False,
        time_budget_seconds=10.0,
        monotonic_fn=lambda: next(ticks),
    )
    assert res_tb.stopped_early is True
    assert res_tb.matched_tracks == 2  # sp_1001 + cached sp_cached_1003
    assert res_tb.metadata_fallback_tracks == 1  # ym:1002
    tb_ids = {t.id for t in res_tb.manifest.tracks}
    assert tb_ids == {"sp_1001", "ym:1002", "sp_cached_1003"}


def test_offline_metadata_fallback_and_spotify_only_cli_flag(tmp_path: Path, monkeypatch) -> None:
    monkeypatch.delenv("SPOTIFY_CLIENT_ID", raising=False)
    monkeypatch.delenv("SPOTIFY_CLIENT_SECRET", raising=False)

    list_path = tmp_path / "list_v2.json"
    list_path.write_text(
        json.dumps(
            {
                "sources": [
                    {
                        "tracks": {
                            "555": {"title": "Uncensored Title", "artists": [{"name": "Artist Name"}]},
                        },
                        "tracksStorages": [
                            {
                                "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                                "trackIds": [
                                    {"id": 555, "durationMs": 205000, "v": 1},
                                    {"id": 556, "durationMs": 180000, "v": 1},  # no title -> omitted
                                ],
                            }
                        ],
                    }
                ]
            }
        ),
        encoding="utf-8",
    )
    readme_path = tmp_path / "README.md"
    readme_path.write_text("", encoding="utf-8")

    out_default = tmp_path / "out_default"
    rc1 = cli_main(
        [
            "--list-json",
            str(list_path),
            "--readme",
            str(readme_path),
            "--output-dir",
            str(out_default),
            "--cache-file",
            str(tmp_path / "empty_cache.json"),
            "--skip-offset",
        ]
    )
    assert rc1 == 0
    doc1 = json.loads((out_default / "manifest.json").read_text(encoding="utf-8"))
    assert len(doc1["tracks"]) == 1
    assert doc1["tracks"][0]["id"] == "ym:555"
    assert doc1["tracks"][0]["title"] == "Uncensored Title"
    assert doc1["tracks"][0]["artists"] == ["Artist Name"]

    out_sp_only = tmp_path / "out_sp_only"
    rc2 = cli_main(
        [
            "--list-json",
            str(list_path),
            "--readme",
            str(readme_path),
            "--output-dir",
            str(out_sp_only),
            "--cache-file",
            str(tmp_path / "empty_cache2.json"),
            "--skip-offset",
            "--spotify-only",
        ]
    )
    assert rc2 == 0
    doc2 = json.loads((out_sp_only / "manifest.json").read_text(encoding="utf-8"))
    assert doc2["tracks"] == []
