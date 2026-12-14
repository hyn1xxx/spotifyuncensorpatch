"""Incremental JSON mapping cache with source fingerprint validation and atomic writes."""

from __future__ import annotations

from dataclasses import dataclass
import json
import os
from pathlib import Path
import tempfile
from typing import Any

from .models import FkCensorTrack, utc_now_iso


@dataclass(frozen=True)
class CachedTrackMapping:
    """Cached Spotify + offset mapping for a single FkCensor source track."""

    yandex_id: str
    fingerprint: dict[str, Any]
    spotify_id: str
    isrc: str | None
    explicit_id: str | None
    offset_ms: int
    duration_ms: int
    needs_offset_review: bool
    offset_confidence: float = 0.0
    match_method: str = "metadata"
    updated_at: str = ""

    def to_dict(self) -> dict[str, Any]:
        """Serialize cache entry to JSON-compatible dict."""
        return {
            "fingerprint": dict(self.fingerprint),
            "spotify_id": self.spotify_id,
            "isrc": self.isrc,
            "explicit_id": self.explicit_id,
            "offset_ms": int(self.offset_ms),
            "duration_ms": int(self.duration_ms),
            "needs_offset_review": bool(self.needs_offset_review),
            "offset_confidence": float(self.offset_confidence),
            "match_method": self.match_method,
            "updated_at": self.updated_at or utc_now_iso(),
        }

    @classmethod
    def from_dict(cls, yandex_id: str, raw: dict[str, Any]) -> CachedTrackMapping | None:
        """Deserialize cache entry, returning ``None`` if malformed."""
        if not isinstance(raw, dict):
            return None
        fp = raw.get("fingerprint")
        spotify_id = raw.get("spotify_id")
        if not isinstance(fp, dict) or not isinstance(spotify_id, str) or not spotify_id:
            return None
        try:
            duration_ms = int(raw.get("duration_ms") or 0)
            offset_ms = int(raw.get("offset_ms") or 0)
            needs_review = bool(raw.get("needs_offset_review", False))
            confidence = float(raw.get("offset_confidence", 0.0))
        except (TypeError, ValueError):
            return None

        return cls(
            yandex_id=yandex_id,
            fingerprint={
                "v": fp.get("v"),
                "file": fp.get("file"),
                "duration_ms": fp.get("duration_ms"),
            },
            spotify_id=spotify_id,
            isrc=raw.get("isrc"),
            explicit_id=raw.get("explicit_id"),
            offset_ms=offset_ms,
            duration_ms=duration_ms,
            needs_offset_review=needs_review,
            offset_confidence=confidence,
            match_method=str(raw.get("match_method", "metadata")),
            updated_at=str(raw.get("updated_at", "")),
        )


class MappingCache:
    """Persistent incremental cache keyed by Yandex track ID and source fingerprint."""

    SCHEMA_VERSION = 1

    def __init__(self, path: Path) -> None:
        self._path = Path(path)
        self._entries: dict[str, CachedTrackMapping] = {}
        self._dirty = False

    @property
    def path(self) -> Path:
        return self._path

    @property
    def is_dirty(self) -> bool:
        return self._dirty

    def __len__(self) -> int:
        return len(self._entries)

    def load(self) -> None:
        """Load cache from disk; falls back to an empty cache if missing or corrupt."""
        self._entries.clear()
        self._dirty = False
        if not self._path.is_file():
            return
        try:
            payload = json.loads(self._path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return

        if not isinstance(payload, dict) or payload.get("schema_version") != self.SCHEMA_VERSION:
            return

        raw_entries = payload.get("entries")
        if not isinstance(raw_entries, dict):
            return

        for yandex_id, raw in raw_entries.items():
            entry = CachedTrackMapping.from_dict(str(yandex_id), raw)
            if entry is not None:
                self._entries[str(yandex_id)] = entry

    def get(self, track: FkCensorTrack) -> CachedTrackMapping | None:
        """Return cached mapping only when ``(v, file, duration_ms)`` matches exactly."""
        entry = self._entries.get(track.yandex_id)
        if entry is None:
            return None
        if entry.fingerprint != track.fingerprint():
            return None
        return entry

    def put(self, entry: CachedTrackMapping) -> None:
        """Insert or update a cached mapping entry."""
        self._entries[entry.yandex_id] = entry
        self._dirty = True

    def invalidate(self, yandex_id: str) -> bool:
        """Remove an entry by Yandex ID, returning True if it existed."""
        if yandex_id in self._entries:
            del self._entries[yandex_id]
            self._dirty = True
            return True
        return False

    def save(self, *, force: bool = False) -> None:
        """Atomically persist cache JSON using temporary file + ``os.replace``."""
        if not self._dirty and not force and self._path.exists():
            return

        self._path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "schema_version": self.SCHEMA_VERSION,
            "entries": {
                k: self._entries[k].to_dict()
                for k in sorted(self._entries.keys(), key=lambda x: (int(x) if x.isdigit() else 0, x))
            },
        }
        serialized = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"

        fd, tmp_name = tempfile.mkstemp(
            dir=str(self._path.parent),
            prefix=f".{self._path.name}.",
            suffix=".tmp",
        )
        tmp_path = Path(tmp_name)
        try:
            with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
                handle.write(serialized)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(tmp_path, self._path)
            self._dirty = False
        except Exception:
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass
            raise
