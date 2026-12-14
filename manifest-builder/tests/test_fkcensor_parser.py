"""Tests for FkCensorData list_v2.json, README.md, and ID3v2 parser."""

from __future__ import annotations

import io
from pathlib import Path

from mutagen.id3 import ID3, TIT2, TPE1, TSRC
import pytest

from manifest_builder.fkcensor_parser import (
    extract_id3_metadata,
    normalize_url_template,
    parse_fkcensor_sources,
    parse_list_v2,
    parse_readme_table,
)


def _make_id3_mp3_bytes(title: str, artists: list[str], isrc: str | None = None) -> bytes:
    """Create minimal valid extensionless MP3 bytes with ID3v2 tags."""
    # MPEG1 Layer III, 128 kbps, 44100 Hz, mono/joint, frame size = 417 bytes (~26.12 ms/frame)
    frame = b"\xff\xfb\x90\x00" + (b"\x00" * 413)
    mp3_audio = frame * 40  # ~1.045 seconds

    tags = ID3()
    tags.add(TIT2(encoding=3, text=title))
    tags.add(TPE1(encoding=3, text=artists))
    if isrc:
        tags.add(TSRC(encoding=3, text=isrc))

    buf = io.BytesIO(mp3_audio)
    tags.save(buf)
    return buf.getvalue()


def test_normalize_url_template_github_variants() -> None:
    mirrors, rel, shard = normalize_url_template(
        "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%"
    )
    assert mirrors == (
        "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/",
        "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/",
    )
    assert rel == "tracks/%%"
    assert shard == "FkCensorData_01"

    mirrors2, rel2, shard2 = normalize_url_template(
        "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_07@main/tracks/%%"
    )
    assert mirrors2 == (
        "https://raw.githubusercontent.com/fcensor-data/FkCensorData_07/main/",
        "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_07@main/",
    )
    assert rel2 == "tracks/%%"
    assert shard2 == "FkCensorData_07"


def test_normalize_url_template_custom_mirror() -> None:
    mirrors, rel, shard = normalize_url_template("https://mirror.example.org/assets/tracks/%%")
    assert mirrors == ("https://mirror.example.org/assets/",)
    assert rel == "tracks/%%"
    assert shard == ""

    with pytest.raises(ValueError):
        normalize_url_template("   ")


def test_parse_list_v2_storages_and_overrides() -> None:
    payload = {
        "sources": [
            {
                "tracks": {
                    "25168291": {
                        "__fckCensor": {
                            "lyrics": "raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/lyrics/25168291.lrc?v=1"
                        }
                    },
                    "110945082": {
                        "title": "Override Title",
                        "artists": [{"id": 1, "name": "CUPSIZE"}, {"id": 2, "name": "Guest"}],
                        "durationMs": 185500,
                        "isrc": "ruab99887766",
                    },
                },
                "tracksStorages": [
                    {
                        "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                        "trackIds": [
                            {"id": 25168291, "durationMs": 225492, "v": 2},
                            25319594,
                        ],
                    },
                    {
                        "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_02/refs/heads/main/tracks/%%",
                        "trackIds": [
                            {"id": 110945082, "durationMs": 180000, "v": 5},
                        ],
                    },
                ],
            }
        ]
    }

    tracks = parse_list_v2(payload)
    assert len(tracks) == 3

    by_id = {t.yandex_id: t for t in tracks}
    t1 = by_id["25168291"]
    assert t1.file == "tracks/25168291"
    assert t1.duration_ms == 225492
    assert t1.version == 2
    assert t1.title is None
    assert t1.mirror_urls[0] == "https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/"
    assert t1.mirror_urls[1] == "https://cdn.jsdelivr.net/gh/fcensor-data/FkCensorData_01@main/"

    t2 = by_id["25319594"]
    assert t2.file == "tracks/25319594"
    assert t2.duration_ms is None
    assert t2.version is None

    t3 = by_id["110945082"]
    assert t3.title == "Override Title"
    assert t3.artists == ("CUPSIZE", "Guest")
    assert t3.duration_ms == 185500
    assert t3.version == 5
    assert t3.isrc == "RUAB99887766"
    assert t3.mirror_urls[0] == "https://raw.githubusercontent.com/fcensor-data/FkCensorData_02/main/"


def test_parse_readme_table_escapes_multi_artists_and_brackets() -> None:
    readme = """
# Список замен

| | Название | Исполнители |
|:-:|---|---|
|  | Антидепрессант |  |
| <img src="x"> | [С\\*кси Брюнетка](https://music.yandex.ru/track/137804024) | [!nnoluvv](https://music.yandex.ru/artist/23210208) |
| <img src="x"> | [Не жаль](https://music.yandex.ru/track/62804782) | [104](https://music.yandex.ru/artist/5489695), [Miyagi](https://music.yandex.ru/artist/4465783), [Скриптонит](https://music.yandex.ru/artist/3246342) |
| <img src="x"> | [Intro [Explicit]](https://music.yandex.ru/track/555111?from=serp) | Plain Artist |
| <img src="x"> | [Добро &amp; Зло (Prod. by A &amp; B)](https://music.yandex.ru/track/777888) | [Artist &amp; Co](https://music.yandex.ru/artist/99) |
| <img src="x"> | [Album Name](https://music.yandex.ru/album/999) | [104](https://music.yandex.ru/artist/5489695) |
"""
    parsed = parse_readme_table(readme)
    assert set(parsed.keys()) == {"137804024", "62804782", "555111", "777888"}
    assert parsed["137804024"] == ("С*кси Брюнетка", ("!nnoluvv",))
    assert parsed["62804782"] == ("Не жаль", ("104", "Miyagi", "Скриптонит"))
    assert parsed["555111"] == ("Intro [Explicit]", ("Plain Artist",))
    assert parsed["777888"] == ("Добро & Зло (Prod. by A & B)", ("Artist & Co",))


def test_parse_fkcensor_sources_precedence_and_id3_fallback(tmp_path: Path) -> None:
    list_v2 = {
        "sources": [
            {
                "tracks": {
                    "100": {
                        "title": "JSON Override Title",
                        "artists": [{"name": "JSON Artist"}],
                    }
                },
                "tracksStorages": [
                    {
                        "urlTemplate": "raw.githubusercontent.com/fcensor-data/FkCensorData_01/refs/heads/main/tracks/%%",
                        "trackIds": [100, 200, 300],
                    }
                ],
            }
        ]
    }
    readme = """
| | Название | Исполнители |
|---|---|---|
| | [README Ignored Title](https://music.yandex.ru/track/100) | [README Ignored](https://music.yandex.ru/artist/1) |
| | [README Track](https://music.yandex.ru/track/200) | [README Artist](https://music.yandex.ru/artist/2) |
"""
    extless_file = tmp_path / "300"
    extless_file.write_bytes(_make_id3_mp3_bytes("ID3 Track", ["ID3 Artist A", "ID3 Artist B"], "RUZZ11223344"))

    def lookup(track):
        if track.yandex_id == "300":
            return extless_file
        return None

    tracks = parse_fkcensor_sources(list_v2, readme_markdown=readme, audio_lookup=lookup)
    by_id = {t.yandex_id: t for t in tracks}

    assert by_id["100"].title == "JSON Override Title"
    assert by_id["100"].artists == ("JSON Artist",)
    assert by_id["200"].title == "README Track"
    assert by_id["200"].artists == ("README Artist",)

    assert by_id["300"].title == "ID3 Track"
    assert by_id["300"].artists == ("ID3 Artist A", "ID3 Artist B")
    assert by_id["300"].isrc == "RUZZ11223344"
    assert by_id["300"].duration_ms is not None and by_id["300"].duration_ms > 500


def test_extract_id3_metadata_graceful_on_invalid_bytes() -> None:
    assert extract_id3_metadata(b"") == (None, (), None, None)
    assert extract_id3_metadata(b"not-an-mp3-at-all") == (None, (), None, None)
    raw = _make_id3_mp3_bytes("Bytes Title", ["Artist One"])
    title, artists, duration_ms, isrc = extract_id3_metadata(raw)
    assert title == "Bytes Title"
    assert artists == ("Artist One",)
    assert duration_ms is not None and duration_ms > 0
    assert isrc is None
