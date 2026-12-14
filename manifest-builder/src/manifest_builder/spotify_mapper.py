"""Spotify track normalization, Web API client, matching, and L0 explicit discovery."""

from __future__ import annotations

import base64
from dataclasses import dataclass
from difflib import SequenceMatcher
import html
import re
import time
from typing import Any, Callable, Protocol, Sequence, runtime_checkable
import unicodedata

import requests

from .models import FkCensorTrack, SpotifyMatchResult, SpotifyTrackCandidate

# Match parenthetical/bracketed feat/ft/prod clauses, e.g. "(feat. Artist)" or "[prod. by X]"
_BRACKET_CREDIT_RE = re.compile(
    r"[\(\[]\s*(?:feat(?:\.|\b)|ft(?:\.|\b)|featuring\b|prod\.?\s*by\b|prod\.|при\s+уч(?:\.|\b))[^\)\]]*[\)\]]",
    re.IGNORECASE,
)
# Match secondary credit clause inside parens/brackets, e.g. "(Remix; feat. Artist)"
_INNER_SEMI_CREDIT_RE = re.compile(
    r"\s*[;,]\s*(?:feat(?:\.|\b)|ft(?:\.|\b)|featuring\b|prod\.?\s*by\b|prod\.|при\s+уч(?:\.|\b))[^\)\]]*(?=[\)\]])",
    re.IGNORECASE,
)
# Match trailing inline feat/ft/prod clauses, e.g. "Song feat. Artist" or "Song - prod. by X"
_INLINE_CREDIT_RE = re.compile(
    r"(?:\s+-\s+|\s+)(?:feat(?:\.|\b)|ft(?:\.|\b)|featuring\b|prod\.?\s*by\b|при\s+уч(?:\.|\b)).*$",
    re.IGNORECASE,
)
_MD_ESCAPE_RE = re.compile(r"\\([\\`*_{}\[\]()#+\-.!|])")
_NON_WORD_PRESERVE_STAR_RE = re.compile(r"[^\w\s*]+", re.UNICODE)
_NON_WORD_STRIP_STAR_RE = re.compile(r"[^\w\s]+", re.UNICODE)
_WHITESPACE_RE = re.compile(r"\s+")


def normalize_text(text: str, *, preserve_asterisks: bool = True) -> str:
    """Normalize track or artist text for matching.

    Applies Unicode NFC normalization, converts ``ё`` to ``е``, lowercases,
    removes ``feat.`` / ``ft.`` / ``prod. by`` clauses, and collapses whitespace.
    """
    if not text:
        return ""
    cleaned = unicodedata.normalize("NFC", html.unescape(text))
    cleaned = _MD_ESCAPE_RE.sub(r"\1", cleaned)
    cleaned = cleaned.replace("ё", "е").replace("Ё", "Е").lower()
    cleaned = _BRACKET_CREDIT_RE.sub(" ", cleaned)
    cleaned = _INNER_SEMI_CREDIT_RE.sub("", cleaned)
    cleaned = _INLINE_CREDIT_RE.sub("", cleaned)
    if preserve_asterisks:
        cleaned = _NON_WORD_PRESERVE_STAR_RE.sub(" ", cleaned)
    else:
        cleaned = _NON_WORD_STRIP_STAR_RE.sub(" ", cleaned)
    cleaned = cleaned.replace("_", " ")
    return _WHITESPACE_RE.sub(" ", cleaned).strip()


def sanitize_search_query_text(text: str) -> str:
    """Prepare normalized text for Spotify search query (removes censored tokens/asterisks)."""
    norm = normalize_text(text, preserve_asterisks=True)
    tokens: list[str] = []
    for tok in norm.split():
        if re.fullmatch(r"\*+", tok):
            # Fully censored word cannot be searched literally; omit it from query
            continue
        stripped = tok.replace("*", "")
        if stripped:
            tokens.append(stripped)
    return " ".join(tokens)


def _token_matches_wildcard(pattern_tok: str, plain_tok: str) -> bool:
    if "*" not in pattern_tok:
        return pattern_tok == plain_tok
    if re.fullmatch(r"\*+", pattern_tok):
        return bool(plain_tok)
    escaped_parts = [re.escape(part) for part in pattern_tok.split("*")]
    regex = "^" + ".*".join(escaped_parts) + "$"
    if not re.match(regex, plain_tok):
        return False
    # Guard against wildcards matching hugely unrelated lengths when few chars remain
    literal_len = len(pattern_tok.replace("*", ""))
    if literal_len == 0:
        return True
    return len(plain_tok) <= len(pattern_tok) + 6


def _tokens_match_with_censorship(tok_a: str, tok_b: str) -> float:
    if tok_a == tok_b:
        return 1.0
    if "*" in tok_a and "*" not in tok_b:
        return 0.96 if _token_matches_wildcard(tok_a, tok_b) else 0.0
    if "*" in tok_b and "*" not in tok_a:
        return 0.96 if _token_matches_wildcard(tok_b, tok_a) else 0.0
    return SequenceMatcher(None, tok_a, tok_b).ratio()


def score_text_similarity(source: str, target: str) -> float:
    """Compute similarity in ``[0.0, 1.0]`` handling NFC, ``ё->е``, and censored ``*``."""
    norm_a = normalize_text(source, preserve_asterisks=True)
    norm_b = normalize_text(target, preserve_asterisks=True)
    if not norm_a or not norm_b:
        return 0.0
    if norm_a == norm_b:
        return 1.0

    tokens_a = norm_a.split()
    tokens_b = norm_b.split()

    if len(tokens_a) == len(tokens_b) and ("*" in norm_a or "*" in norm_b):
        pair_scores = [_tokens_match_with_censorship(a, b) for a, b in zip(tokens_a, tokens_b)]
        if all(s >= 0.8 for s in pair_scores):
            return sum(pair_scores) / len(pair_scores)

    # Order-independent token best match blended with sequence ratio
    plain_a = normalize_text(source, preserve_asterisks=False)
    plain_b = normalize_text(target, preserve_asterisks=False)
    seq_ratio = SequenceMatcher(None, plain_a, plain_b).ratio()

    if tokens_a and tokens_b:
        best_per_a = [max(_tokens_match_with_censorship(a, b) for b in tokens_b) for a in tokens_a]
        best_per_b = [max(_tokens_match_with_censorship(a, b) for a in tokens_a) for b in tokens_b]
        token_sym = 0.5 * (sum(best_per_a) / len(best_per_a) + sum(best_per_b) / len(best_per_b))
    else:
        token_sym = seq_ratio

    return max(seq_ratio, 0.7 * token_sym + 0.3 * seq_ratio)


def score_artists_similarity(source_artists: Sequence[str], target_artists: Sequence[str]) -> float:
    """Compare two artist lists by best normalized pairwise match."""
    src = [normalize_text(a, preserve_asterisks=True) for a in source_artists if normalize_text(a)]
    tgt = [normalize_text(a, preserve_asterisks=True) for a in target_artists if normalize_text(a)]
    if not src or not tgt:
        return 0.0
    scores = [max(score_text_similarity(s, t) for t in tgt) for s in src]
    return sum(scores) / len(scores)


def score_duration_similarity(source_ms: int | None, target_ms: int | None) -> float | None:
    """Score duration closeness in ``[0.0, 1.0]``, or ``None`` if duration is unknown."""
    if source_ms is None or target_ms is None or source_ms <= 0 or target_ms <= 0:
        return None
    diff = abs(source_ms - target_ms)
    if diff <= 1500:
        return 1.0
    if diff <= 3500:
        return 0.9
    if diff <= 8000:
        return 0.7
    if diff <= 15000:
        return 0.45
    if diff <= 30000:
        return 0.15
    return 0.0


@runtime_checkable
class SpotifyClient(Protocol):
    """Protocol for Spotify track search and regional availability lookup."""

    def search_tracks(
        self,
        query: str,
        limit: int = 10,
        market: str | None = None,
    ) -> list[SpotifyTrackCandidate]:
        """Search tracks using a Spotify query string."""

    def search_by_isrc(
        self,
        isrc: str,
        market: str | None = None,
    ) -> list[SpotifyTrackCandidate]:
        """Search tracks by ISRC code."""

    def get_track(
        self,
        track_id: str,
        market: str | None = None,
    ) -> SpotifyTrackCandidate | None:
        """Fetch a single track by Spotify ID."""

    def is_track_available(
        self,
        track_id: str,
        markets: Sequence[str] | None = None,
    ) -> bool:
        """Return whether ``track_id`` is playable in at least one target market."""


@dataclass
class SpotifyApiError(RuntimeError):
    """Raised when Spotify Web API fails after retries."""

    status_code: int
    message: str

    def __str__(self) -> str:
        return f"Spotify API error {self.status_code}: {self.message}"


class SpotifyRateLimitAbort(SpotifyApiError):
    """Raised when Spotify Web API imposes a long 429 cooldown or exhausts rate-limit retries."""


def _parse_spotify_track(raw: dict[str, Any]) -> SpotifyTrackCandidate:
    external_ids = raw.get("external_ids") or {}
    raw_isrc = external_ids.get("isrc")
    isrc = str(raw_isrc).strip().upper() if raw_isrc else None
    album = raw.get("album") or {}
    artists_raw = raw.get("artists") or []
    artists = tuple(
        str(a.get("name", "")).strip()
        for a in artists_raw
        if isinstance(a, dict) and str(a.get("name", "")).strip()
    )
    markets_raw = raw.get("available_markets") or []
    markets = tuple(str(m).upper() for m in markets_raw if m)
    return SpotifyTrackCandidate(
        id=str(raw["id"]),
        name=str(raw.get("name", "")),
        artists=artists,
        duration_ms=int(raw.get("duration_ms") or 0),
        explicit=bool(raw.get("explicit", False)),
        isrc=isrc,
        available_markets=markets,
        preview_url=raw.get("preview_url"),
        album_id=album.get("id"),
        album_name=album.get("name"),
    )


class SpotifyWebApiClient:
    """Spotify Web API client with Client Credentials OAuth and 429 Retry-After handling."""

    TOKEN_URL = "https://accounts.spotify.com/api/token"
    API_BASE = "https://api.spotify.com/v1"

    def __init__(
        self,
        client_id: str,
        client_secret: str,
        *,
        session: requests.Session | None = None,
        timeout: float = 15.0,
        max_retries: int = 5,
        min_request_interval: float = 0.0,
        max_retry_after: float = 60.0,
        sleep_fn: Callable[[float], None] = time.sleep,
        clock_fn: Callable[[], float] = time.monotonic,
    ) -> None:
        if not client_id or not client_secret:
            raise ValueError("Spotify client_id and client_secret are required")
        self._client_id = client_id
        self._client_secret = client_secret
        self._session = session or requests.Session()
        self._timeout = timeout
        self._max_retries = max_retries
        self._min_request_interval = max(0.0, float(min_request_interval))
        self._max_retry_after = max(0.0, float(max_retry_after))
        self._sleep = sleep_fn
        self._clock = clock_fn
        self._access_token: str | None = None
        self._token_expires_at: float = 0.0
        self._last_request_at: float | None = None

    def _fetch_access_token(self, force_refresh: bool = False) -> str:
        now = self._clock()
        if not force_refresh and self._access_token and now < (self._token_expires_at - 30.0):
            return self._access_token

        basic = base64.b64encode(f"{self._client_id}:{self._client_secret}".encode("utf-8")).decode("ascii")
        headers = {
            "Authorization": f"Basic {basic}",
            "Content-Type": "application/x-www-form-urlencoded",
        }
        for attempt in range(self._max_retries + 1):
            resp = self._session.post(
                self.TOKEN_URL,
                data={"grant_type": "client_credentials"},
                headers=headers,
                timeout=self._timeout,
            )
            if resp.status_code == 429:
                delay = self._parse_retry_after(resp.headers.get("Retry-After"), attempt)
                if delay > self._max_retry_after:
                    raise SpotifyRateLimitAbort(
                        429,
                        f"Retry-After {delay}s exceeds cap {self._max_retry_after}s fetching token",
                    )
                if attempt < self._max_retries:
                    self._sleep(delay)
                    continue
                raise SpotifyRateLimitAbort(429, "Exceeded retries fetching Spotify access token")
            if 500 <= resp.status_code < 600 and attempt < self._max_retries:
                self._sleep(float(min(2**attempt, 16)))
                continue
            if resp.status_code >= 400:
                raise SpotifyApiError(resp.status_code, resp.text)
            payload = resp.json()
            token = str(payload["access_token"])
            expires_in = float(payload.get("expires_in", 3600))
            self._access_token = token
            self._token_expires_at = self._clock() + expires_in
            return token

        raise SpotifyRateLimitAbort(429, "Exceeded retries fetching Spotify access token")

    @staticmethod
    def _parse_retry_after(header_value: str | None, attempt: int) -> float:
        if header_value is not None:
            try:
                parsed = float(header_value.strip())
                if parsed >= 0:
                    return parsed
            except ValueError:
                pass
        return float(min(2**attempt, 30))

    def _pace_request(self) -> None:
        if self._min_request_interval <= 0.0:
            return
        now = self._clock()
        if self._last_request_at is not None:
            remaining = self._min_request_interval - (now - self._last_request_at)
            if remaining > 0.0:
                self._sleep(remaining)
        self._last_request_at = self._clock()

    def _request_json(self, path: str, params: dict[str, Any] | None = None) -> dict[str, Any] | None:
        url = f"{self.API_BASE}{path}"
        refreshed = False

        for attempt in range(self._max_retries + 1):
            token = self._fetch_access_token(force_refresh=refreshed)
            self._pace_request()
            resp = self._session.get(
                url,
                params=params,
                headers={"Authorization": f"Bearer {token}"},
                timeout=self._timeout,
            )
            if resp.status_code == 401 and not refreshed:
                refreshed = True
                continue
            if resp.status_code == 404:
                return None
            if resp.status_code == 429:
                delay = self._parse_retry_after(resp.headers.get("Retry-After"), attempt)
                if delay > self._max_retry_after:
                    raise SpotifyRateLimitAbort(
                        429,
                        f"Retry-After {delay}s exceeds cap {self._max_retry_after}s for {path}",
                    )
                if attempt < self._max_retries:
                    self._sleep(delay)
                    continue
                raise SpotifyRateLimitAbort(429, f"Exceeded retries for {path}")
            if 500 <= resp.status_code < 600 and attempt < self._max_retries:
                self._sleep(float(min(2**attempt, 16)))
                continue
            if resp.status_code >= 400:
                raise SpotifyApiError(resp.status_code, resp.text)
            return resp.json()

        raise SpotifyRateLimitAbort(429, f"Exceeded retries for {path}")

    def search_tracks(
        self,
        query: str,
        limit: int = 10,
        market: str | None = None,
    ) -> list[SpotifyTrackCandidate]:
        params: dict[str, Any] = {
            "q": query,
            "type": "track",
            "limit": max(1, min(limit, 50)),
        }
        if market:
            params["market"] = market
        payload = self._request_json("/search", params=params)
        if not payload:
            return []
        items = (payload.get("tracks") or {}).get("items") or []
        return [_parse_spotify_track(item) for item in items if isinstance(item, dict) and item.get("id")]

    def search_by_isrc(
        self,
        isrc: str,
        market: str | None = None,
    ) -> list[SpotifyTrackCandidate]:
        clean_isrc = isrc.strip().upper()
        if not clean_isrc:
            return []
        return self.search_tracks(f"isrc:{clean_isrc}", limit=10, market=market)

    def get_track(
        self,
        track_id: str,
        market: str | None = None,
    ) -> SpotifyTrackCandidate | None:
        params = {"market": market} if market else None
        payload = self._request_json(f"/tracks/{track_id}", params=params)
        if not payload or not payload.get("id"):
            return None
        if market and payload.get("is_playable") is False:
            return None
        return _parse_spotify_track(payload)

    def is_track_available(
        self,
        track_id: str,
        markets: Sequence[str] | None = None,
    ) -> bool:
        track = self.get_track(track_id)
        if track is None:
            return False
        if not markets:
            return bool(track.available_markets)
        wanted = {m.strip().upper() for m in markets if m.strip()}
        if track.available_markets:
            return bool(wanted & {m.upper() for m in track.available_markets})
        # Fallback when available_markets is omitted by Spotify market-relinking responses
        return any(self.get_track(track_id, market=m) is not None for m in wanted)


class SpotifyMapper:
    """Maps ``FkCensorTrack`` entries to Spotify tracks and optional L0 explicit twins."""

    def __init__(
        self,
        client: SpotifyClient,
        *,
        explicit_markets: Sequence[str] = ("US", "GB", "DE"),
        search_market: str | None = None,
        min_match_score: float = 0.65,
    ) -> None:
        self._client = client
        self._explicit_markets = tuple(m.strip().upper() for m in explicit_markets if m.strip())
        self._search_market = search_market
        self._min_match_score = min_match_score

    def score_candidate(self, source: FkCensorTrack, candidate: SpotifyTrackCandidate) -> float:
        """Compute composite matching score in ``[0.0, 1.0]`` for a Spotify candidate."""
        title_score = score_text_similarity(source.title or "", candidate.name)
        if source.artists:
            artist_score = score_artists_similarity(source.artists, candidate.artists)
            # Reject mismatched artists early unless title is overwhelmingly close and partial overlap exists
            if artist_score < 0.35:
                return 0.0
        else:
            artist_score = 0.75 if title_score >= 0.9 else 0.0

        dur_score = score_duration_similarity(source.duration_ms, candidate.duration_ms)
        if dur_score is None:
            return 0.62 * title_score + 0.38 * artist_score

        if dur_score == 0.0:
            return 0.0
        return 0.50 * title_score + 0.32 * artist_score + 0.18 * dur_score

    def _build_queries(self, source: FkCensorTrack) -> list[str]:
        clean_title = sanitize_search_query_text(source.title or "")
        clean_artist = sanitize_search_query_text(source.artists[0]) if source.artists else ""
        queries: list[str] = []
        if clean_title and clean_artist:
            queries.append(f"track:{clean_title} artist:{clean_artist}")
            queries.append(f"{clean_artist} {clean_title}")
        elif clean_title:
            queries.append(clean_title)
        return list(dict.fromkeys(q for q in queries if q))

    def _is_candidate_available_in_target_markets(self, candidate: SpotifyTrackCandidate) -> bool:
        if candidate.available_markets:
            if not self._explicit_markets:
                return True
            wanted = set(self._explicit_markets)
            return any(m.upper() in wanted for m in candidate.available_markets)
        return self._client.is_track_available(candidate.id, markets=self._explicit_markets)

    def _pick_best_explicit_twin(
        self,
        candidates: Sequence[SpotifyTrackCandidate],
        matched: SpotifyTrackCandidate,
        ref_track: FkCensorTrack,
    ) -> str | None:
        seen_ids: set[str] = set()
        scored: list[tuple[float, SpotifyTrackCandidate]] = []

        for cand in candidates:
            if cand.id in seen_ids:
                continue
            seen_ids.add(cand.id)
            if not cand.explicit or cand.id == matched.id:
                continue
            title_sim = score_text_similarity(ref_track.title or "", cand.name)
            artist_sim = score_artists_similarity(ref_track.artists, cand.artists) if ref_track.artists else 1.0
            dur_sim = score_duration_similarity(ref_track.duration_ms, cand.duration_ms)
            if title_sim < 0.78 or artist_sim < 0.55:
                continue
            if dur_sim is not None and dur_sim < 0.45:
                continue
            combined = 0.55 * title_sim + 0.35 * artist_sim + 0.10 * (dur_sim if dur_sim is not None else 0.8)
            scored.append((combined, cand))

        scored.sort(key=lambda item: item[0], reverse=True)
        for _, cand in scored:
            if self._is_candidate_available_in_target_markets(cand):
                return cand.id
        return None

    def _discover_explicit_twin(
        self,
        matched: SpotifyTrackCandidate,
        source: FkCensorTrack,
        initial_candidates: Sequence[SpotifyTrackCandidate] = (),
    ) -> str | None:
        """Find an explicit Spotify twin ``explicit_id != matched.id`` available in target markets."""
        if matched.explicit:
            return None

        ref_track = FkCensorTrack(
            yandex_id=source.yandex_id,
            file=source.file,
            mirror_urls=source.mirror_urls,
            title=matched.name or source.title,
            artists=matched.artists or source.artists,
            duration_ms=matched.duration_ms or source.duration_ms,
        )

        # 1. Inspect candidates already returned by match_track() before issuing extra requests.
        if initial_candidates:
            hit = self._pick_best_explicit_twin(initial_candidates, matched, ref_track)
            if hit is not None:
                return hit

        # 2. Fall back to a single ISRC lookup if available (never repeat identical metadata searches).
        if matched.isrc:
            isrc_pool = self._client.search_by_isrc(matched.isrc)
            return self._pick_best_explicit_twin(isrc_pool, matched, ref_track)

        return None

    def match_track(self, source: FkCensorTrack) -> SpotifyMatchResult | None:
        """Resolve a FkCensor track via ISRC first, then metadata search, plus L0 explicit twin."""
        best_candidate: SpotifyTrackCandidate | None = None
        best_score = 0.0
        method = "metadata"
        search_pool: list[SpotifyTrackCandidate] = []

        # 1. ISRC-first matching
        if source.isrc:
            isrc_upper = source.isrc.strip().upper()
            isrc_candidates = self._client.search_by_isrc(isrc_upper, market=self._search_market)
            search_pool.extend(isrc_candidates)
            matching_isrc = [
                cand for cand in isrc_candidates if (cand.isrc or "").upper() == isrc_upper
            ] or isrc_candidates

            for cand in matching_isrc:
                if (cand.isrc or "").upper() == isrc_upper:
                    # ISRC match is authoritative; rank among multiple releases by metadata & duration
                    meta_score = self.score_candidate(source, cand) if source.title else 0.95
                    score = max(meta_score, 0.90)
                else:
                    score = self.score_candidate(source, cand)
                if score > best_score:
                    best_score = score
                    best_candidate = cand
                    method = "isrc"

        # 2. Metadata matching fallback
        if best_candidate is None or best_score < self._min_match_score:
            if not source.title:
                return None

            seen: set[str] = set()
            for query in self._build_queries(source):
                candidates = self._client.search_tracks(query, limit=10, market=self._search_market)
                search_pool.extend(candidates)
                for cand in candidates:
                    if cand.id in seen:
                        continue
                    seen.add(cand.id)
                    score = self.score_candidate(source, cand)
                    if score > best_score:
                        best_score = score
                        best_candidate = cand
                        method = "metadata"
                if best_score >= 0.92:
                    break

        if best_candidate is None or best_score < self._min_match_score:
            return None

        explicit_id = self._discover_explicit_twin(
            best_candidate,
            source,
            initial_candidates=search_pool,
        )
        return SpotifyMatchResult(
            spotify_track=best_candidate,
            explicit_id=explicit_id,
            match_method=method,
            confidence=round(best_score, 4),
        )
