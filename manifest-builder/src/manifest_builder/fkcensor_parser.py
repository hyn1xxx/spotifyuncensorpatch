"""Parser for fcensor-data/FkCensorData (list_v2.json, README.md, and ID3v2 fallback)."""

from __future__ import annotations

import html
import io
import json
from pathlib import Path
import re
from typing import Any, Callable, Iterable
from urllib.parse import urlparse

from mutagen import File as MutagenFile
from mutagen.id3 import ID3, ID3NoHeaderError
from mutagen.mp3 import MP3
import requests

from .models import FkCensorTrack

_RAW_GH_RE = re.compile(
    r"^raw\.githubusercontent\.com/(?P<owner>[^/]+)/(?P<repo>[^/]+)/"
    r"(?:refs/heads/)?(?P<branch>[^/]+)/(?P<rel>.+)$"
)
_JSDELIVR_GH_RE = re.compile(
    r"^cdn\.jsdelivr\.net/gh/(?P<owner>[^/]+)/(?P<repo>[^/@]+)@(?P<branch>[^/]+)/(?P<rel>.+)$"
)
_TRACK_LINK_RE = re.compile(
    r"\[(?P<title>(?:\\.|[^\[\]]|\[[^\]]*\])*)\]"
    r"\(https?://music\.yandex\.(?:ru|com)/track/(?P<id>\d+)(?:[/?#][^)]*)?\)"
)
_ARTIST_LINK_RE = re.compile(
    r"\[(?P<name>(?:\\.|[^\[\]]|\[[^\]]*\])*)\]"
    r"\(https?://music\.yandex\.(?:ru|com)/artist/\d+(?:[/?#][^)]*)?\)"
)
_MD_ESCAPE_RE = re.compile(r"\\([\\`*_{}\[\]()#+\-.!|])")


def _unescape_markdown(text: str) -> str:
    return html.unescape(_MD_ESCAPE_RE.sub(r"\1", text)).strip()


def _split_markdown_row(line: str) -> list[str]:
    stripped = line.strip()
    if stripped.startswith("|"):
        stripped = stripped[1:]
    if stripped.endswith("|") and not stripped.endswith(r"\|"):
        stripped = stripped[:-1]
    return re.split(r"(?<!\\)\|", stripped)


def _opt_int(value: Any) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def _parse_artists_override(raw_artists: Any) -> tuple[str, ...]:
    if not raw_artists:
        return ()
    names: list[str] = []
    if isinstance(raw_artists, str):
        parts = [p.strip() for p in re.split(r"[,;]", raw_artists) if p.strip()]
        return tuple(parts)
    if isinstance(raw_artists, Iterable):
        for item in raw_artists:
            if isinstance(item, dict):
                name = str(item.get("name", "")).strip()
            elif isinstance(item, str):
                name = item.strip()
            else:
                name = ""
            if name and name not in names:
                names.append(name)
    return tuple(names)


def normalize_url_template(url_template: str) -> tuple[tuple[str, ...], str, str]:
    """Normalize a FkCensorData ``urlTemplate`` into mirror bases, file template, and shard name.

    Example:
        ``raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%``
        -> (
             (
               "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/",
               "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/",
             ),
             "tracks/%%",
             "FkCensorData_01",
           )
    """
    raw = url_template.strip()
    if not raw:
        raise ValueError("urlTemplate must not be empty")

    scheme = "https"
    no_scheme = raw
    if raw.startswith("http://"):
        scheme = "http"
        no_scheme = raw[len("http://") :]
    elif raw.startswith("https://"):
        no_scheme = raw[len("https://") :]

    gh_match = _RAW_GH_RE.match(no_scheme) or _JSDELIVR_GH_RE.match(no_scheme)
    if gh_match:
        owner = gh_match.group("owner")
        repo = gh_match.group("repo")
        branch = gh_match.group("branch")
        rel = gh_match.group("rel").lstrip("/")
        raw_base = f"https://raw.githubusercontent.com/{owner}/{repo}/{branch}/"
        cdn_base = f"https://cdn.jsdelivr.net/gh/{owner}/{repo}@{branch}/"
        return (raw_base, cdn_base), rel, repo

    parsed = urlparse(f"{scheme}://{no_scheme}")
    path = parsed.path.lstrip("/")
    if "tracks/" in path:
        idx = path.index("tracks/")
        prefix = path[:idx]
        rel = path[idx:]
    elif "/" in path:
        prefix, rel = path.rsplit("/", 1)
        prefix = f"{prefix}/" if prefix else ""
    else:
        prefix = ""
        rel = path

    base = f"{parsed.scheme}://{parsed.netloc}/{prefix}"
    if not base.endswith("/"):
        base += "/"
    return (base,), rel, ""


def fetch_text(
    source: str | Path,
    session: requests.Session | None = None,
    timeout: float = 30.0,
) -> str:
    """Load UTF-8 text from a local file path or HTTP(S) URL."""
    if isinstance(source, Path):
        return source.read_text(encoding="utf-8")
    if source.startswith(("http://", "https://")):
        http = session or requests.Session()
        resp = http.get(source, timeout=timeout)
        resp.raise_for_status()
        resp.encoding = resp.encoding or "utf-8"
        return resp.text
    return Path(source).read_text(encoding="utf-8")


def parse_readme_table(markdown: str) -> dict[str, tuple[str, tuple[str, ...]]]:
    """Parse FkCensorData ``README.md`` track table.

    Returns a mapping ``yandex_id -> (title, artists_tuple)``.
    """
    entries: dict[str, tuple[str, tuple[str, ...]]] = {}
    for line in markdown.splitlines():
        stripped = line.strip()
        if not stripped.startswith("|"):
            continue
        track_match = _TRACK_LINK_RE.search(stripped)
        if not track_match:
            continue

        yandex_id = track_match.group("id")
        title = _unescape_markdown(track_match.group("title"))
        cells = _split_markdown_row(stripped)

        artists: tuple[str, ...] = ()
        if len(cells) >= 3:
            artist_cell = cells[-1].strip()
            linked = [_unescape_markdown(m.group("name")) for m in _ARTIST_LINK_RE.finditer(artist_cell)]
            linked = [a for a in linked if a]
            if linked:
                artists = tuple(dict.fromkeys(linked))
            elif artist_cell and not artist_cell.startswith("http"):
                plain = [_unescape_markdown(p) for p in re.split(r"[,;]", artist_cell)]
                artists = tuple(p for p in plain if p)

        if yandex_id and title:
            entries[yandex_id] = (title, artists)

    return entries


def extract_id3_metadata(
    audio_source: Path | bytes,
) -> tuple[str | None, tuple[str, ...], int | None, str | None]:
    """Extract ``(title, artists, duration_ms, isrc)`` from extensionless MP3/ID3v2 audio.

    Gracefully returns ``(None, (), None, None)`` if tags or valid MP3 frames are absent.
    """
    title: str | None = None
    artists: tuple[str, ...] = ()
    duration_ms: int | None = None
    isrc: str | None = None

    try:
        if isinstance(audio_source, Path):
            audio = MP3(audio_source)
            tags = audio.tags
        else:
            if not audio_source:
                return None, (), None, None
            buf = io.BytesIO(audio_source)
            try:
                audio = MP3(buf)
                tags = audio.tags
            except Exception:
                audio = None
                buf.seek(0)
                try:
                    tags = ID3(buf)
                except ID3NoHeaderError:
                    buf.seek(0)
                    generic = MutagenFile(buf)
                    tags = getattr(generic, "tags", None) if generic else None
                    audio = generic

        if audio is not None and getattr(audio, "info", None) is not None:
            length = getattr(audio.info, "length", 0.0) or 0.0
            if length > 0:
                duration_ms = int(round(float(length) * 1000.0))

        if tags is not None:
            tit2 = tags.get("TIT2")
            if tit2 and getattr(tit2, "text", None):
                raw_title = str(tit2.text[0]).strip()
                if raw_title:
                    title = raw_title

            tpe1 = tags.get("TPE1")
            if tpe1 and getattr(tpe1, "text", None):
                extracted: list[str] = []
                for val in tpe1.text:
                    for part in re.split(r"\s*[/;]\s*", str(val).strip()):
                        if part and part not in extracted:
                            extracted.append(part)
                artists = tuple(extracted)

            tsrc = tags.get("TSRC")
            if tsrc and getattr(tsrc, "text", None):
                raw_isrc = str(tsrc.text[0]).strip().upper()
                if raw_isrc:
                    isrc = raw_isrc
    except Exception:
        return None, (), None, None

    return title, artists, duration_ms, isrc


def _load_json_payload(data: dict[str, Any] | str | Path) -> dict[str, Any]:
    if isinstance(data, dict):
        return data
    if isinstance(data, Path):
        return json.loads(data.read_text(encoding="utf-8"))
    stripped = data.lstrip()
    if stripped.startswith("{"):
        return json.loads(data)
    return json.loads(Path(data).read_text(encoding="utf-8"))


def parse_list_v2(data: dict[str, Any] | str | Path) -> list[FkCensorTrack]:
    """Parse ``list_v2.json`` storages and ``tracks`` metadata overrides."""
    payload = _load_json_payload(data)
    sources = payload.get("sources") or []
    if not isinstance(sources, list):
        raise ValueError("Invalid list_v2.json: 'sources' must be a list")

    tracks_by_id: dict[str, FkCensorTrack] = {}

    for source in sources:
        if not isinstance(source, dict):
            continue

        overrides_map = source.get("tracks") or {}
        if not isinstance(overrides_map, dict):
            overrides_map = {}

        storages = source.get("tracksStorages") or []
        if not isinstance(storages, list):
            continue

        for storage in storages:
            if not isinstance(storage, dict):
                continue
            url_template = str(storage.get("urlTemplate", "")).strip()
            if not url_template:
                continue

            mirror_urls, rel_template, shard_name = normalize_url_template(url_template)
            track_ids = storage.get("trackIds") or []

            for raw_entry in track_ids:
                if isinstance(raw_entry, dict):
                    raw_id = raw_entry.get("id")
                    if raw_id is None:
                        continue
                    yandex_id = str(raw_id).strip()
                    duration_ms = _opt_int(raw_entry.get("durationMs"))
                    version = _opt_int(raw_entry.get("v"))
                elif isinstance(raw_entry, (int, str)) and not isinstance(raw_entry, bool):
                    yandex_id = str(raw_entry).strip()
                    duration_ms = None
                    version = None
                else:
                    continue

                if not yandex_id:
                    continue

                if "%%" in rel_template:
                    rel_file = rel_template.replace("%%", yandex_id)
                else:
                    rel_file = f"{rel_template.rstrip('/')}/{yandex_id}"

                override = overrides_map.get(yandex_id)
                title: str | None = None
                artists: tuple[str, ...] = ()
                isrc: str | None = None

                if isinstance(override, dict):
                    raw_title = override.get("title")
                    if isinstance(raw_title, str) and raw_title.strip():
                        title = raw_title.strip()
                    artists = _parse_artists_override(override.get("artists"))
                    ov_duration = _opt_int(override.get("durationMs"))
                    if ov_duration is not None and ov_duration > 0:
                        duration_ms = ov_duration
                    raw_isrc = override.get("isrc")
                    if isinstance(raw_isrc, str) and raw_isrc.strip():
                        isrc = raw_isrc.strip().upper()

                existing = tracks_by_id.get(yandex_id)
                if existing is not None:
                    merged_mirrors = tuple(dict.fromkeys([*existing.mirror_urls, *mirror_urls]))
                    tracks_by_id[yandex_id] = FkCensorTrack(
                        yandex_id=yandex_id,
                        file=existing.file or rel_file,
                        mirror_urls=merged_mirrors,
                        title=title or existing.title,
                        artists=artists or existing.artists,
                        duration_ms=duration_ms if duration_ms is not None else existing.duration_ms,
                        version=version if version is not None else existing.version,
                        isrc=isrc or existing.isrc,
                        source_shard=existing.source_shard or shard_name,
                    )
                else:
                    tracks_by_id[yandex_id] = FkCensorTrack(
                        yandex_id=yandex_id,
                        file=rel_file,
                        mirror_urls=mirror_urls,
                        title=title,
                        artists=artists,
                        duration_ms=duration_ms,
                        version=version,
                        isrc=isrc,
                        source_shard=shard_name,
                    )

    return list(tracks_by_id.values())


def parse_fkcensor_sources(
    list_v2_source: dict[str, Any] | str | Path,
    readme_markdown: str | Path | None = None,
    audio_lookup: Callable[[FkCensorTrack], Path | bytes | None] | None = None,
) -> list[FkCensorTrack]:
    """Parse ``list_v2.json``, enrich with ``README.md`` table and optional ID3v2 fallback.

    Metadata precedence for ``title`` and ``artists``:
        ``list_v2.json`` ``tracks`` override > ``README.md`` table > ``mutagen`` ID3v2 tags.
    """
    tracks = parse_list_v2(list_v2_source)

    readme_meta: dict[str, tuple[str, tuple[str, ...]]] = {}
    if readme_markdown is not None:
        if isinstance(readme_markdown, Path):
            md_text = readme_markdown.read_text(encoding="utf-8")
        elif "\n" not in readme_markdown and len(readme_markdown) < 512 and Path(readme_markdown).is_file():
            md_text = Path(readme_markdown).read_text(encoding="utf-8")
        else:
            md_text = readme_markdown
        readme_meta = parse_readme_table(md_text)

    enriched: list[FkCensorTrack] = []
    for track in tracks:
        title = track.title
        artists = track.artists
        duration_ms = track.duration_ms
        isrc = track.isrc

        if track.yandex_id in readme_meta:
            md_title, md_artists = readme_meta[track.yandex_id]
            if not title and md_title:
                title = md_title
            if not artists and md_artists:
                artists = md_artists

        if audio_lookup is not None and (not title or not artists or duration_ms is None):
            audio_data = audio_lookup(track)
            if audio_data is not None:
                id3_title, id3_artists, id3_duration_ms, id3_isrc = extract_id3_metadata(audio_data)
                if not title and id3_title:
                    title = id3_title
                if not artists and id3_artists:
                    artists = id3_artists
                if duration_ms is None and id3_duration_ms is not None:
                    duration_ms = id3_duration_ms
                if isrc is None and id3_isrc:
                    isrc = id3_isrc

        enriched.append(
            FkCensorTrack(
                yandex_id=track.yandex_id,
                file=track.file,
                mirror_urls=track.mirror_urls,
                title=title,
                artists=artists,
                duration_ms=duration_ms,
                version=track.version,
                isrc=isrc,
                source_shard=track.source_shard,
            )
        )

    return enriched
