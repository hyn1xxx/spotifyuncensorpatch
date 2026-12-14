"""Data models and deterministic JSON serializers for manifest-builder."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone
import json
from typing import Any


def utc_now_iso() -> str:
    """Return current UTC timestamp formatted as ISO-8601 with trailing Z."""
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


@dataclass(frozen=True)
class FkCensorTrack:
    """Normalized track record parsed from FkCensorData sources."""

    yandex_id: str
    file: str
    mirror_urls: tuple[str, ...]
    title: str | None = None
    artists: tuple[str, ...] = ()
    duration_ms: int | None = None
    version: int | None = None
    isrc: str | None = None
    source_shard: str = ""

    def fingerprint(self) -> dict[str, Any]:
        """Return cache-invalidation fingerprint for this source track."""
        return {
            "v": self.version,
            "file": self.file,
            "duration_ms": self.duration_ms,
        }


@dataclass(frozen=True)
class SpotifyTrackCandidate:
    """Candidate Spotify track returned by Spotify Web API or fake test client."""

    id: str
    name: str
    artists: tuple[str, ...]
    duration_ms: int
    explicit: bool
    isrc: str | None = None
    available_markets: tuple[str, ...] = ()
    preview_url: str | None = None
    album_id: str | None = None
    album_name: str | None = None


@dataclass(frozen=True)
class SpotifyMatchResult:
    """Resolved Spotify mapping for a FkCensor track, including optional L0 twin."""

    spotify_track: SpotifyTrackCandidate
    explicit_id: str | None = None
    match_method: str = "metadata"
    confidence: float = 1.0


@dataclass(frozen=True)
class OffsetResult:
    """Audio alignment result between Spotify preview and FkCensor audio.

    Sign convention: ``exo_pos_ms = spotify_pos_ms + offset_ms``.
    """

    offset_ms: int
    confidence: float
    needs_manual_review: bool


@dataclass(frozen=True)
class ManifestTrack:
    """Single track entry in the published ``manifest.json`` contract."""

    id: str
    isrc: str | None
    explicit_id: str | None
    mirror_indices: list[int]
    file: str
    offset_ms: int
    duration_ms: int
    needs_offset_review: bool
    title: str | None = None
    artists: tuple[str, ...] = ()

    def to_dict(self) -> dict[str, Any]:
        """Serialize to JSON-compatible dictionary matching overlay-core schema."""
        payload: dict[str, Any] = {
            "id": self.id,
            "isrc": self.isrc,
            "explicit_id": self.explicit_id,
            "mirror_indices": list(self.mirror_indices),
            "file": self.file,
            "offset_ms": int(self.offset_ms),
            "duration_ms": int(self.duration_ms),
            "needs_offset_review": bool(self.needs_offset_review),
        }
        clean_title = self.title.strip() if isinstance(self.title, str) else ""
        if clean_title:
            payload["title"] = clean_title
        clean_artists = [a.strip() for a in self.artists if isinstance(a, str) and a.strip()]
        if clean_artists:
            payload["artists"] = clean_artists
        return payload


@dataclass
class OverlayManifest:
    """Top-level ``manifest.json`` document consumed by ``overlay-core``."""

    version: int = 1
    generated_at: str = field(default_factory=utc_now_iso)
    mirrors: list[str] = field(default_factory=list)
    tracks: list[ManifestTrack] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        """Serialize manifest to a deterministic dictionary."""
        return {
            "version": int(self.version),
            "generated_at": self.generated_at,
            "mirrors": list(self.mirrors),
            "tracks": [track.to_dict() for track in self.tracks],
        }

    def to_json(self, indent: int | None = 2) -> str:
        """Serialize manifest to UTF-8 JSON string."""
        return json.dumps(self.to_dict(), ensure_ascii=False, indent=indent) + "\n"
