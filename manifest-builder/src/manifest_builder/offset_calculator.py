"""Pure-NumPy RMS envelope and FFT cross-correlation audio offset calculator."""

from __future__ import annotations

import io
from pathlib import Path
import shutil
import subprocess
from typing import Union
import wave

import numpy as np

from .models import OffsetResult

AudioInput = Union[Path, bytes, bytearray, np.ndarray, None]


def _next_pow2(n: int) -> int:
    if n <= 1:
        return 1
    return 1 << (n - 1).bit_length()


def _is_wav_bytes(data: bytes) -> bool:
    return len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WAVE"


def _looks_like_encoded_audio(data: bytes) -> bool:
    if len(data) < 4:
        return False
    if data[:3] == b"ID3" or data[:4] in (b"OggS", b"fLaC"):
        return True
    if data[0] == 0xFF and (data[1] & 0xE0) == 0xE0:
        return True
    if len(data) >= 8 and data[4:8] == b"ftyp":
        return True
    return False


def _decode_wav_bytes(data: bytes, max_seconds: float) -> tuple[np.ndarray, int] | None:
    try:
        with wave.open(io.BytesIO(data), "rb") as wf:
            n_channels = wf.getnchannels()
            sample_width = wf.getsampwidth()
            sample_rate = wf.getframerate()
            if n_channels <= 0 or sample_rate <= 0:
                return None
            max_frames = int(max_seconds * sample_rate)
            raw = wf.readframes(max_frames)
    except Exception:
        return None

    return _pcm_bytes_to_mono_float(raw, sample_rate, sample_width, n_channels)


def _pcm_bytes_to_mono_float(
    raw: bytes,
    sample_rate: int,
    sample_width: int,
    channels: int,
) -> tuple[np.ndarray, int] | None:
    if not raw or sample_rate <= 0 or channels <= 0:
        return None

    if sample_width == 1:
        arr = (np.frombuffer(raw, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    elif sample_width == 2:
        usable = len(raw) - (len(raw) % 2)
        arr = np.frombuffer(raw[:usable], dtype="<i2").astype(np.float32) / 32768.0
    elif sample_width == 3:
        usable = len(raw) - (len(raw) % 3)
        if usable == 0:
            return None
        b = np.frombuffer(raw[:usable], dtype=np.uint8).reshape(-1, 3).astype(np.int32)
        signed = b[:, 0] | (b[:, 1] << 8) | (b[:, 2] << 16)
        signed = np.where(signed & 0x800000, signed - 0x1000000, signed)
        arr = signed.astype(np.float32) / 8388608.0
    elif sample_width == 4:
        usable = len(raw) - (len(raw) % 4)
        arr = np.frombuffer(raw[:usable], dtype="<i4").astype(np.float32) / 2147483648.0
    else:
        return None

    if arr.size == 0:
        return None

    if channels > 1:
        usable_samples = arr.size - (arr.size % channels)
        if usable_samples == 0:
            return None
        arr = arr[:usable_samples].reshape(-1, channels).mean(axis=1)

    return arr.astype(np.float32, copy=False), sample_rate


def _resample_linear(samples: np.ndarray, src_rate: int, dst_rate: int) -> np.ndarray:
    if src_rate == dst_rate or samples.size == 0:
        return samples.astype(np.float32, copy=False)
    dst_len = int(round(samples.size * float(dst_rate) / float(src_rate)))
    if dst_len <= 1:
        return np.zeros(0, dtype=np.float32)
    x_old = np.linspace(0.0, 1.0, num=samples.size, endpoint=False)
    x_new = np.linspace(0.0, 1.0, num=dst_len, endpoint=False)
    return np.interp(x_new, x_old, samples).astype(np.float32)


def _decode_with_ffmpeg(
    source: Path | bytes,
    *,
    target_rate: int,
    max_seconds: float,
    ffmpeg_path: str | None = None,
    timeout: float = 15.0,
) -> np.ndarray | None:
    exe = ffmpeg_path or shutil.which("ffmpeg")
    if not exe:
        return None

    input_arg = str(source) if isinstance(source, Path) else "pipe:0"
    stdin_bytes = None if isinstance(source, Path) else source

    cmd = [
        exe,
        "-nostdin" if isinstance(source, Path) else "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-t",
        f"{max_seconds:.3f}",
        "-i",
        input_arg,
        "-vn",
        "-ac",
        "1",
        "-ar",
        str(target_rate),
        "-f",
        "f32le",
        "pipe:1",
    ]

    try:
        proc = subprocess.run(
            cmd,
            input=stdin_bytes,
            capture_output=True,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None

    if proc.returncode != 0 or not proc.stdout:
        return None

    usable = len(proc.stdout) - (len(proc.stdout) % 4)
    if usable <= 0:
        return None
    return np.frombuffer(proc.stdout[:usable], dtype="<f4").copy()


def load_audio_mono(
    source: AudioInput,
    *,
    sample_rate: int = 16000,
    target_sample_rate: int = 16000,
    max_seconds: float = 30.0,
    is_raw_pcm: bool = False,
    pcm_sample_width: int = 2,
    pcm_channels: int = 1,
    ffmpeg_path: str | None = None,
) -> np.ndarray | None:
    """Load audio from numpy array, WAV, raw PCM, or MP3/OGG (via optional ffmpeg)."""
    if source is None:
        return None

    if isinstance(source, np.ndarray):
        arr = np.asarray(source, dtype=np.float32)
        if arr.ndim == 2:
            arr = arr.mean(axis=1)
        elif arr.ndim != 1:
            return None
        if arr.size == 0 or sample_rate <= 0:
            return None
        if np.issubdtype(source.dtype, np.integer):
            info = np.iinfo(source.dtype)
            scale = float(max(abs(info.min), info.max))
            if scale > 0:
                arr = arr / scale
        max_samples = int(max_seconds * sample_rate)
        arr = arr[:max_samples]
        return _resample_linear(arr, sample_rate, target_sample_rate)

    if isinstance(source, Path):
        if not source.is_file():
            return None
        suffix = source.suffix.lower()
        try:
            header = source.read_bytes()[:16]
        except OSError:
            return None

        if _is_wav_bytes(header) or suffix == ".wav":
            try:
                raw_bytes = source.read_bytes()
            except OSError:
                return None
            decoded = _decode_wav_bytes(raw_bytes, max_seconds=max_seconds)
            if decoded is None:
                return None
            samples, sr = decoded
            return _resample_linear(samples, sr, target_sample_rate)

        if is_raw_pcm or suffix in (".pcm", ".raw"):
            try:
                raw_bytes = source.read_bytes()
            except OSError:
                return None
            max_bytes = int(max_seconds * sample_rate) * pcm_channels * pcm_sample_width
            decoded = _pcm_bytes_to_mono_float(
                raw_bytes[:max_bytes],
                sample_rate,
                pcm_sample_width,
                pcm_channels,
            )
            if decoded is None:
                return None
            samples, sr = decoded
            return _resample_linear(samples, sr, target_sample_rate)

        return _decode_with_ffmpeg(
            source,
            target_rate=target_sample_rate,
            max_seconds=max_seconds,
            ffmpeg_path=ffmpeg_path,
        )

    if isinstance(source, (bytes, bytearray)):
        raw = bytes(source)
        if not raw:
            return None
        if _is_wav_bytes(raw):
            decoded = _decode_wav_bytes(raw, max_seconds=max_seconds)
            if decoded is None:
                return None
            samples, sr = decoded
            return _resample_linear(samples, sr, target_sample_rate)
        if is_raw_pcm and not _looks_like_encoded_audio(raw):
            max_bytes = int(max_seconds * sample_rate) * pcm_channels * pcm_sample_width
            decoded = _pcm_bytes_to_mono_float(
                raw[:max_bytes],
                sample_rate,
                pcm_sample_width,
                pcm_channels,
            )
            if decoded is None:
                return None
            samples, sr = decoded
            return _resample_linear(samples, sr, target_sample_rate)
        return _decode_with_ffmpeg(
            raw,
            target_rate=target_sample_rate,
            max_seconds=max_seconds,
            ffmpeg_path=ffmpeg_path,
        )

    return None


def compute_rms_envelope(
    samples: np.ndarray,
    *,
    sample_rate: int = 16000,
    frame_ms: float = 20.0,
    hop_ms: float = 5.0,
) -> np.ndarray:
    """Compute RMS energy envelope purely in NumPy."""
    frame_len = max(1, int(round(sample_rate * frame_ms / 1000.0)))
    hop_len = max(1, int(round(sample_rate * hop_ms / 1000.0)))
    if samples.size < frame_len:
        return np.zeros(0, dtype=np.float64)

    windows = np.lib.stride_tricks.sliding_window_view(samples.astype(np.float64, copy=False), frame_len)[::hop_len]
    return np.sqrt(np.mean(windows * windows, axis=1))


def _parabolic_interpolation(y_left: float, y_center: float, y_right: float) -> float:
    curvature = y_left - 2.0 * y_center + y_right
    if curvature >= -1e-12:
        return 0.0
    delta = 0.5 * (y_left - y_right) / curvature
    return float(np.clip(delta, -0.5, 0.5))


class OffsetCalculator:
    """Aligns FkCensorData audio against Spotify preview audio via FFT cross-correlation.

    Sign convention:
        ``exo_pos_ms = spotify_pos_ms + offset_ms``.
        Positive ``offset_ms`` means FkCensorData audio has extra leading content/silence
        relative to Spotify (ExoPlayer must seek further ahead than Spotify).
    """

    def __init__(
        self,
        *,
        analysis_sample_rate: int = 16000,
        window_seconds: float = 30.0,
        frame_ms: float = 20.0,
        hop_ms: float = 5.0,
        max_offset_ms: int = 10000,
        confidence_threshold: float = 0.50,
        ffmpeg_path: str | None = None,
    ) -> None:
        self._sample_rate = analysis_sample_rate
        self._window_seconds = window_seconds
        self._frame_ms = frame_ms
        self._hop_ms = hop_ms
        self._max_offset_ms = max_offset_ms
        self._confidence_threshold = confidence_threshold
        self._ffmpeg_path = ffmpeg_path

    def compute(
        self,
        spotify_audio: AudioInput,
        exo_audio: AudioInput,
        *,
        spotify_sample_rate: int | None = None,
        exo_sample_rate: int | None = None,
        is_raw_pcm: bool = False,
        pcm_sample_width: int = 2,
        pcm_channels: int = 1,
    ) -> OffsetResult:
        """Compute alignment offset between ``spotify_audio`` and ``exo_audio``.

        Returns ``OffsetResult(0, 0.0, True)`` if either input is missing, cannot be
        decoded (e.g. ``ffmpeg`` unavailable for MP3/OGG), is silent, or falls below
        ``confidence_threshold``.
        """
        sp_samples = load_audio_mono(
            spotify_audio,
            sample_rate=spotify_sample_rate or self._sample_rate,
            target_sample_rate=self._sample_rate,
            max_seconds=self._window_seconds,
            is_raw_pcm=is_raw_pcm,
            pcm_sample_width=pcm_sample_width,
            pcm_channels=pcm_channels,
            ffmpeg_path=self._ffmpeg_path,
        )
        ex_samples = load_audio_mono(
            exo_audio,
            sample_rate=exo_sample_rate or self._sample_rate,
            target_sample_rate=self._sample_rate,
            max_seconds=self._window_seconds,
            is_raw_pcm=is_raw_pcm,
            pcm_sample_width=pcm_sample_width,
            pcm_channels=pcm_channels,
            ffmpeg_path=self._ffmpeg_path,
        )
        if sp_samples is None or ex_samples is None:
            return OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)

        sp_env = compute_rms_envelope(
            sp_samples,
            sample_rate=self._sample_rate,
            frame_ms=self._frame_ms,
            hop_ms=self._hop_ms,
        )
        ex_env = compute_rms_envelope(
            ex_samples,
            sample_rate=self._sample_rate,
            frame_ms=self._frame_ms,
            hop_ms=self._hop_ms,
        )
        return self.align_envelopes(sp_env, ex_env)

    def align_envelopes(self, spotify_env: np.ndarray, exo_env: np.ndarray) -> OffsetResult:
        """Compute alignment offset from precomputed RMS envelopes using pure-NumPy FFT."""
        ls = int(spotify_env.size)
        le = int(exo_env.size)
        if ls < 20 or le < 20:
            return OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)

        if float(np.std(spotify_env)) < 1e-7 or float(np.std(exo_env)) < 1e-7:
            return OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)

        n_fft = _next_pow2(ls + le - 1)
        s_fft = np.fft.rfft(spotify_env, n=n_fft)
        e_fft = np.fft.rfft(exo_env, n=n_fft)
        # Circular cross-correlation: corr_raw[k % n_fft] = sum_n exo[n + k] * spotify[n]
        corr_raw = np.fft.irfft(e_fft * np.conj(s_fft), n=n_fft)

        max_lag = min(
            int(round(self._max_offset_ms / self._hop_ms)),
            ls - 1,
            le - 1,
        )
        min_overlap = max(20, int(0.25 * min(ls, le)))
        if max_lag <= 0:
            return OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)

        lags = np.arange(-max_lag, max_lag + 1, dtype=np.int64)
        # Prefix sums (1-indexed with leading 0) for exact overlapping Pearson normalization
        cs_e = np.concatenate(([0.0], np.cumsum(exo_env)))
        cs_e2 = np.concatenate(([0.0], np.cumsum(exo_env * exo_env)))
        cs_s = np.concatenate(([0.0], np.cumsum(spotify_env)))
        cs_s2 = np.concatenate(([0.0], np.cumsum(spotify_env * spotify_env)))

        n_start = np.maximum(0, -lags)
        n_end = np.minimum(ls, le - lags)
        overlap = n_end - n_start

        valid = overlap >= min_overlap
        if not np.any(valid):
            return OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)

        ncc = np.full(lags.shape, -1.0, dtype=np.float64)
        vl = lags[valid]
        ns = n_start[valid]
        ne = n_end[valid]
        ov = overlap[valid].astype(np.float64)

        sum_xy = corr_raw[np.mod(vl, n_fft)]
        sum_x = cs_e[ne + vl] - cs_e[ns + vl]
        sum_x2 = cs_e2[ne + vl] - cs_e2[ns + vl]
        sum_y = cs_s[ne] - cs_s[ns]
        sum_y2 = cs_s2[ne] - cs_s2[ns]

        cov = sum_xy - (sum_x * sum_y) / ov
        var_x = np.maximum(0.0, sum_x2 - (sum_x * sum_x) / ov)
        var_y = np.maximum(0.0, sum_y2 - (sum_y * sum_y) / ov)
        denom = np.sqrt(var_x * var_y)

        good_denom = denom > 1e-12
        ncc_valid = np.zeros_like(cov)
        ncc_valid[good_denom] = np.clip(cov[good_denom] / denom[good_denom], -1.0, 1.0)
        ncc[valid] = ncc_valid

        best_idx = int(np.argmax(ncc))
        peak_val = float(ncc[best_idx])
        if peak_val <= 0.0:
            return OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)

        # Measure peak sharpness outside the contiguous main lobe (at least +/- 100 ms)
        min_excl = max(2, int(round(100.0 / self._hop_ms)))
        left_bound = best_idx
        while left_bound > 0 and valid[left_bound - 1] and ncc[left_bound - 1] <= ncc[left_bound] + 1e-6:
            left_bound -= 1
            if ncc[left_bound] <= 0.15 * peak_val and (best_idx - left_bound) >= min_excl:
                break
        left_bound = min(left_bound, best_idx - min_excl)

        right_bound = best_idx
        while (
            right_bound < lags.size - 1
            and valid[right_bound + 1]
            and ncc[right_bound + 1] <= ncc[right_bound] + 1e-6
        ):
            right_bound += 1
            if ncc[right_bound] <= 0.15 * peak_val and (right_bound - best_idx) >= min_excl:
                break
        right_bound = max(right_bound, best_idx + min_excl)

        idx_arr = np.arange(lags.size)
        outside_mask = valid & ((idx_arr < left_bound) | (idx_arr > right_bound))
        if np.any(outside_mask):
            sidelobe_max = max(0.0, float(np.max(ncc[outside_mask])))
        else:
            sidelobe_max = 0.0

        sharpness = float(np.clip((peak_val - sidelobe_max) / 0.25, 0.0, 1.0))
        confidence = float(np.clip(peak_val * (0.4 + 0.6 * sharpness), 0.0, 1.0))

        if confidence < self._confidence_threshold:
            return OffsetResult(offset_ms=0, confidence=0.0, needs_manual_review=True)

        delta = 0.0
        if 0 < best_idx < (lags.size - 1) and valid[best_idx - 1] and valid[best_idx + 1]:
            delta = _parabolic_interpolation(
                float(ncc[best_idx - 1]),
                float(ncc[best_idx]),
                float(ncc[best_idx + 1]),
            )

        refined_lag = float(lags[best_idx]) + delta
        offset_ms = int(round(refined_lag * self._hop_ms))
        return OffsetResult(
            offset_ms=offset_ms,
            confidence=round(confidence, 4),
            needs_manual_review=False,
        )
