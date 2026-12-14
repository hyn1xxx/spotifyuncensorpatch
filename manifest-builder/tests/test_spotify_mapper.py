"""Tests for Spotify normalization, ISRC/metadata matching, L0 explicit discovery, and Web API client."""

from __future__ import annotations

from typing import Any, Sequence
import unicodedata

from manifest_builder.models import FkCensorTrack, SpotifyTrackCandidate
from manifest_builder.spotify_mapper import (
    SpotifyMapper,
    SpotifyRateLimitAbort,
    SpotifyWebApiClient,
    normalize_text,
    sanitize_search_query_text,
    score_text_similarity,
)
import pytest


class FakeSpotifyClient:
    """Deterministic in-memory SpotifyClient implementation for unit tests."""

    def __init__(self, tracks: list[SpotifyTrackCandidate]) -> None:
        self.tracks = {t.id: t for t in tracks}
        self.queries: list[str] = []
        self.isrc_queries: list[str] = []

    def search_tracks(
        self,
        query: str,
        limit: int = 10,
        market: str | None = None,
    ) -> list[SpotifyTrackCandidate]:
        self.queries.append(query)
        q_clean = query.replace("track:", "").replace("artist:", "").lower().split()
        results: list[SpotifyTrackCandidate] = []
        for tr in self.tracks.values():
            haystack = f"{tr.name} {' '.join(tr.artists)}".lower().replace("ё", "е")
            if any(tok in haystack for tok in q_clean):
                results.append(tr)
        return results[:limit]

    def search_by_isrc(
        self,
        isrc: str,
        market: str | None = None,
    ) -> list[SpotifyTrackCandidate]:
        self.isrc_queries.append(isrc)
        target = isrc.upper()
        return [tr for tr in self.tracks.values() if (tr.isrc or "").upper() == target]

    def get_track(
        self,
        track_id: str,
        market: str | None = None,
    ) -> SpotifyTrackCandidate | None:
        return self.tracks.get(track_id)

    def is_track_available(
        self,
        track_id: str,
        markets: Sequence[str] | None = None,
    ) -> bool:
        tr = self.tracks.get(track_id)
        if tr is None:
            return False
        if not markets:
            return bool(tr.available_markets)
        wanted = {m.upper() for m in markets}
        return bool(wanted & {m.upper() for m in tr.available_markets})


def test_normalize_text_nfc_yo_credits_and_asterisks() -> None:
    # Decomposed Cyrillic 'е' (\u0435) + combining diaeresis (\u0308) -> NFC 'ё' -> 'е'
    assert normalize_text("Довез\u0435\u0308т") == "довезет"
    assert normalize_text("e\u0301") == unicodedata.normalize("NFC", "e\u0301")
    assert normalize_text("Я тот, кто довезёт") == "я тот кто довезет"
    assert normalize_text("ДУРАЧЬЁ") == "дурачье"
    assert normalize_text("ПОТАЁННЫЕ ЖЕЛАНИЯ (prod. by OUTCASTPEACE)") == "потаенные желания"
    assert normalize_text("КОПЕР (feat. qurt)") == "копер"
    assert normalize_text("Безумие (Remix; feat. Oxxxymiron)") == "безумие remix"
    assert normalize_text("Сакура (prod.by prodbylakes, diorblessed66)") == "сакура"
    assert normalize_text("Восап [ft. Someone]") == "восап"
    assert normalize_text("Аутруха (prod. by lorenz, zaza)") == "аутруха"
    assert normalize_text("Track Name feat. Guest Artist") == "track name"
    assert normalize_text(r"С\*кси Брюнетка") == "с*кси брюнетка"
    assert sanitize_search_query_text("С*кси Брюнетка") == "скси брюнетка"
    assert sanitize_search_query_text("Эй *** тут") == "эй тут"


def test_censored_asterisk_similarity() -> None:
    assert score_text_similarity("С*кси Брюнетка", "Секси Брюнетка") >= 0.9
    assert score_text_similarity("F**k Love", "Fuck Love") >= 0.9
    assert score_text_similarity("Эй ***", "Эй бля") >= 0.9
    assert score_text_similarity("Totally Different", "Another Song") < 0.4


def test_isrc_first_matching_wins_over_ambiguous_title() -> None:
    sp_isrc = SpotifyTrackCandidate(
        id="sp_isrc_hit",
        name="Different Localized Title",
        artists=("Artist X",),
        duration_ms=200000,
        explicit=True,
        isrc="RUAB12345678",
        available_markets=("US", "RU"),
    )
    sp_cover = SpotifyTrackCandidate(
        id="sp_wrong_cover",
        name="My Song",
        artists=("Other Artist",),
        duration_ms=200000,
        explicit=False,
        isrc="XX0000000001",
    )
    client = FakeSpotifyClient([sp_cover, sp_isrc])
    mapper = SpotifyMapper(client)

    fk = FkCensorTrack(
        yandex_id="101",
        file="tracks/101",
        mirror_urls=("https://raw.githubusercontent.com/fcensor-data/FkCensorData_01/main/",),
        title="My Song",
        artists=("Artist X",),
        duration_ms=200100,
        isrc="RUAB12345678",
    )
    res = mapper.match_track(fk)
    assert res is not None
    assert res.spotify_track.id == "sp_isrc_hit"
    assert res.match_method == "isrc"
    assert res.explicit_id is None  # Already explicit; must never self-redirect
    assert client.isrc_queries == ["RUAB12345678"]


def test_l0_explicit_twin_discovery_and_market_guard() -> None:
    clean = SpotifyTrackCandidate(
        id="clean_id_1",
        name="Северный Ветер",
        artists=("104",),
        duration_ms=180000,
        explicit=False,
        isrc="RU111",
        available_markets=("RU", "KZ"),
    )
    explicit_us = SpotifyTrackCandidate(
        id="explicit_id_1",
        name="Северный Ветер",
        artists=("104",),
        duration_ms=180200,
        explicit=True,
        isrc="RU111",
        available_markets=("US", "GB"),
    )
    client = FakeSpotifyClient([clean, explicit_us])
    fk = FkCensorTrack(
        yandex_id="500",
        file="tracks/500",
        mirror_urls=("https://example.org/",),
        title="Северный Ветер (feat. Guest)",
        artists=("104",),
        duration_ms=180000,
    )

    # Available in US/GB -> explicit_id populated and distinct from id
    mapper_ok = SpotifyMapper(client, explicit_markets=("US", "DE"))
    res_ok = mapper_ok.match_track(fk)
    assert res_ok is not None
    assert res_ok.spotify_track.id == "clean_id_1"
    assert res_ok.explicit_id == "explicit_id_1"
    assert res_ok.explicit_id != res_ok.spotify_track.id

    # Unavailable in JP -> explicit_id is None
    mapper_no_market = SpotifyMapper(client, explicit_markets=("JP",))
    res_no_market = mapper_no_market.match_track(fk)
    assert res_no_market is not None
    assert res_no_market.spotify_track.id == "clean_id_1"
    assert res_no_market.explicit_id is None


def test_metadata_matching_rejects_wrong_artist_or_duration() -> None:
    wrong_dur = SpotifyTrackCandidate(
        id="wrong_dur",
        name="Backwoods",
        artists=("104",),
        duration_ms=60000,
        explicit=False,
    )
    wrong_artist = SpotifyTrackCandidate(
        id="wrong_artist",
        name="Backwoods",
        artists=("Completely Different",),
        duration_ms=190000,
        explicit=False,
    )
    client = FakeSpotifyClient([wrong_dur, wrong_artist])
    mapper = SpotifyMapper(client)
    fk = FkCensorTrack(
        yandex_id="62804776",
        file="tracks/62804776",
        mirror_urls=("https://example.org/",),
        title="Backwoods",
        artists=("104",),
        duration_ms=190000,
    )
    assert mapper.match_track(fk) is None


class _MockResponse:
    def __init__(self, status_code: int, json_data: Any = None, headers: dict[str, str] | None = None, text: str = "") -> None:
        self.status_code = status_code
        self._json = json_data
        self.headers = headers or {}
        self.text = text

    def json(self) -> Any:
        return self._json


class _MockSession:
    def __init__(self, post_responses: list[_MockResponse], get_responses: list[_MockResponse]) -> None:
        self.post_responses = list(post_responses)
        self.get_responses = list(get_responses)
        self.post_calls = 0
        self.get_calls: list[tuple[str, dict[str, Any] | None]] = []

    def post(self, url: str, data=None, headers=None, timeout=None) -> _MockResponse:
        self.post_calls += 1
        return self.post_responses.pop(0)

    def get(self, url: str, params=None, headers=None, timeout=None) -> _MockResponse:
        self.get_calls.append((url, params))
        return self.get_responses.pop(0)


def test_spotify_web_api_client_oauth_and_429_retry_after() -> None:
    sleeps: list[float] = []
    session = _MockSession(
        post_responses=[
            _MockResponse(200, {"access_token": "tok_1", "expires_in": 3600}),
        ],
        get_responses=[
            _MockResponse(429, headers={"Retry-After": "2.5"}, text="rate limited"),
            _MockResponse(
                200,
                {
                    "tracks": {
                        "items": [
                            {
                                "id": "sp_track_1",
                                "name": "Test Track",
                                "artists": [{"name": "Artist 1"}],
                                "duration_ms": 200000,
                                "explicit": True,
                                "external_ids": {"isrc": "USRC12345678"},
                                "available_markets": ["US", "GB"],
                                "preview_url": "https://p.scdn.co/mp3-preview/abc",
                            }
                        ]
                    }
                },
            ),
        ],
    )

    client = SpotifyWebApiClient(
        "cid",
        "csecret",
        session=session,  # type: ignore[arg-type]
        sleep_fn=sleeps.append,
        clock_fn=lambda: 100.0,
    )
    results = client.search_by_isrc("usrc12345678")
    assert len(results) == 1
    assert results[0].id == "sp_track_1"
    assert results[0].isrc == "USRC12345678"
    assert results[0].explicit is True
    assert sleeps == [2.5]
    assert session.post_calls == 1


def test_spotify_web_api_client_aborts_immediately_on_excessive_retry_after() -> None:
    sleeps: list[float] = []
    session = _MockSession(
        post_responses=[
            _MockResponse(200, {"access_token": "tok_1", "expires_in": 3600}),
        ],
        get_responses=[
            _MockResponse(429, headers={"Retry-After": "3600"}, text="long cooldown"),
        ],
    )
    client = SpotifyWebApiClient(
        "cid",
        "csecret",
        session=session,  # type: ignore[arg-type]
        max_retry_after=60.0,
        sleep_fn=sleeps.append,
        clock_fn=lambda: 100.0,
    )
    with pytest.raises(SpotifyRateLimitAbort):
        client.search_by_isrc("USRC12345678")
    assert sleeps == []


def test_explicit_twin_reuses_search_pool_and_markets_without_extra_requests() -> None:
    clean = SpotifyTrackCandidate(
        id="clean_pool_1",
        name="Track One",
        artists=("Artist Alpha",),
        duration_ms=180000,
        explicit=False,
        isrc="EG1234567890",
        available_markets=("EG",),
    )
    explicit = SpotifyTrackCandidate(
        id="explicit_pool_1",
        name="Track One",
        artists=("Artist Alpha",),
        duration_ms=180100,
        explicit=True,
        isrc="EG1234567890",
        available_markets=("EG", "US"),
    )

    class _StrictClient(FakeSpotifyClient):
        def __init__(self) -> None:
            super().__init__([clean, explicit])
            self.availability_checks = 0

        def is_track_available(self, track_id: str, markets: Sequence[str] | None = None) -> bool:
            self.availability_checks += 1
            return super().is_track_available(track_id, markets)

    client = _StrictClient()
    mapper = SpotifyMapper(client, explicit_markets=("EG",))
    fk = FkCensorTrack(
        yandex_id="900",
        file="tracks/900",
        mirror_urls=("https://example.org/",),
        title="Track One",
        artists=("Artist Alpha",),
        duration_ms=180000,
    )

    res = mapper.match_track(fk)
    assert res is not None
    assert res.spotify_track.id == "clean_pool_1"
    assert res.explicit_id == "explicit_pool_1"
    assert len(client.queries) == 1
    assert client.isrc_queries == []
    assert client.availability_checks == 0
