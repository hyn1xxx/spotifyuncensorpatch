"""Tests for pure-NumPy RMS envelope + FFT cross-correlation offset calculator."""

from __future__ import annotations

import io
from pathlib import Path
from types import SimpleNamespace
import wave

import numpy as np
import pytest

from manifest_builder.offset_calculator import OffsetCalculator


def _make_rich_signal(duration_s: float = 22.0, sample_rate: int = 16000, seed: int = 42) -> np.ndarray:
    """Generate a non-periodic musical-like audio signal with varied rhythmic/envelope structure."""
    rng = np.random.default_rng(seed)
    n = int(round(duration_s * sample_rate))
    t = np.arange(n, dtype=np.float64) / sample_rate

    # Slowly varying non-periodic envelope built from random smooth bursts
    env = np.zeros(n, dtype=np.float64)
    for _ in range(45):
        center = rng.uniform(0.5, duration_s - 0.5)
        width = rng.uniform(0.08, 0.45)
        amp = rng.uniform(0.2, 1.0)
        env += amp * np.exp(-0.5 * ((t - center) / width) ** 2)

    carrier = np.sin(2.0 * np.pi * 220.0 * t) + 0.5 * rng.normal(0.0, 0.5, size=n)
    sig = env * carrier
    peak = np.max(np.abs(sig))
    if peak > 0:
        sig = 0.8 * sig / peak
    return sig.astype(np.float32)


def _shift_signal(sig: np.ndarray, shift_ms: int, sample_rate: int = 16000) -> np.ndarray:
    """Shift signal in time: positive shift_ms pads leading samples (delayed exo start)."""
    shift_samples = int(round(shift_ms * sample_rate / 1000.0))
    if shift_samples > 0:
        pad = np.zeros(shift_samples, dtype=sig.dtype)
        return np.concatenate([pad, sig[:-shift_samples]])
    if shift_samples < 0:
        cut = abs(shift_samples)
        tail = np.zeros(cut, dtype=sig.dtype)
        return np.concatenate([sig[cut:], tail])
    return sig.copy()


def _to_wav_bytes(samples: np.ndarray, sample_rate: int = 16000, channels: int = 1) -> bytes:
    pcm = np.clip(samples * 32767.0, -32768.0, 32767.0).astype("<i2")
    if channels == 2:
        pcm = np.column_stack([pcm, pcm]).reshape(-1)
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(channels)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(pcm.tobytes())
    return buf.getvalue()


def test_offset_zero_shift() -> None:
    calc = OffsetCalculator()
    sp = _make_rich_signal(duration_s=22.0, seed=1)
    ex = sp * 0.6  # Different overall gain must not bias Pearson correlation

    res = calc.compute(sp, ex)
    assert res.needs_manual_review is False
    assert abs(res.offset_ms) <= 2
    assert res.confidence >= 0.85


def test_offset_positive_shift_sign_convention() -> None:
    """exo_pos_ms = spotify_pos_ms + offset_ms -> delayed exo produces positive offset_ms."""
    calc = OffsetCalculator()
    sp = _make_rich_signal(duration_s=24.0, seed=7)
    ex = _shift_signal(sp, shift_ms=+420, sample_rate=16000)

    res = calc.compute(_to_wav_bytes(sp), _to_wav_bytes(ex))
    assert res.needs_manual_review is False
    assert abs(res.offset_ms - 420) <= 10
    assert res.confidence >= 0.75


def test_offset_negative_shift_sign_convention() -> None:
    """exo starting earlier than spotify produces negative offset_ms."""
    calc = OffsetCalculator()
    sp = _make_rich_signal(duration_s=24.0, seed=13)
    ex = _shift_signal(sp, shift_ms=-350, sample_rate=16000)

    res = calc.compute(sp, ex)
    assert res.needs_manual_review is False
    assert abs(res.offset_ms - (-350)) <= 10
    assert res.confidence >= 0.75


def test_offset_resamples_stereo_44100hz_wav_and_raw_pcm(tmp_path: Path) -> None:
    calc = OffsetCalculator()
    sp_44k = _make_rich_signal(duration_s=20.0, sample_rate=44100, seed=21)
    sp_wav = tmp_path / "spotify.wav"
    sp_wav.write_bytes(_to_wav_bytes(sp_44k, sample_rate=44100, channels=2))

    # Build exo at 16 kHz shifted by +215 ms as raw PCM bytes
    sp_16k = np.interp(
        np.linspace(0.0, 1.0, int(20.0 * 16000), endpoint=False),
        np.linspace(0.0, 1.0, sp_44k.size, endpoint=False),
        sp_44k,
    ).astype(np.float32)
    ex_16k = _shift_signal(sp_16k, shift_ms=+215, sample_rate=16000)
    raw_pcm = np.clip(ex_16k * 32767.0, -32768.0, 32767.0).astype("<i2").tobytes()

    res = calc.compute(sp_wav, raw_pcm, is_raw_pcm=True, exo_sample_rate=16000)
    assert res.needs_manual_review is False
    assert abs(res.offset_ms - 215) <= 15


def test_offset_graceful_fallbacks_missing_silence_low_confidence_no_ffmpeg(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    calc = OffsetCalculator()

    # 1. Missing inputs
    assert calc.compute(None, np.zeros(16000, dtype=np.float32)) == (
        calc.compute(None, None)
    )
    res_missing = calc.compute(None, tmp_path / "nonexistent.wav")
    assert (res_missing.offset_ms, res_missing.confidence, res_missing.needs_manual_review) == (0, 0.0, True)

    # 2. Pure silence
    silent = np.zeros(16000 * 5, dtype=np.float32)
    res_silent = calc.compute(silent, _make_rich_signal(duration_s=5.0))
    assert (res_silent.offset_ms, res_silent.confidence, res_silent.needs_manual_review) == (0, 0.0, True)

    # 3. Unrelated signals -> low confidence
    sig_a = _make_rich_signal(duration_s=20.0, seed=101)
    sig_b = _make_rich_signal(duration_s=20.0, seed=202)
    res_unrelated = calc.compute(sig_a, sig_b)
    assert (res_unrelated.offset_ms, res_unrelated.confidence, res_unrelated.needs_manual_review) == (0, 0.0, True)

    # 4. Strictly periodic signal (ambiguous alignment across periods -> manual review)
    t = np.arange(16000 * 10, dtype=np.float32) / 16000.0
    periodic_env = 0.5 + 0.5 * np.sin(2.0 * np.pi * 2.0 * t)
    periodic_sig = (periodic_env * np.sin(2.0 * np.pi * 220.0 * t)).astype(np.float32)
    res_periodic = calc.compute(periodic_sig, _shift_signal(periodic_sig, shift_ms=50))
    assert (res_periodic.offset_ms, res_periodic.confidence, res_periodic.needs_manual_review) == (0, 0.0, True)

    # 5. MP3 bytes when ffmpeg is unavailable
    monkeypatch.setattr("manifest_builder.offset_calculator.shutil.which", lambda _: None)
    fake_mp3 = b"ID3\x03\x00\x00\x00\x00\x00\x00" + b"\xff\xfb\x90\x00" * 10
    res_no_ffmpeg = calc.compute(fake_mp3, fake_mp3)
    assert (res_no_ffmpeg.offset_ms, res_no_ffmpeg.confidence, res_no_ffmpeg.needs_manual_review) == (0, 0.0, True)


def test_offset_parabolic_subbin_precision() -> None:
    """Verify parabolic peak refinement resolves offsets finer than 5 ms hop bins."""
    calc = OffsetCalculator()
    sp = _make_rich_signal(duration_s=22.0, sample_rate=16000, seed=55)
    ex = _shift_signal(sp, shift_ms=+17, sample_rate=16000)

    res = calc.compute(sp, ex)
    assert res.needs_manual_review is False
    assert abs(res.offset_ms - 17) <= 3


def test_offset_with_mocked_ffmpeg_mp3_decode(monkeypatch: pytest.MonkeyPatch) -> None:
    calc = OffsetCalculator()
    sp = _make_rich_signal(duration_s=20.0, sample_rate=16000, seed=33)
    ex = _shift_signal(sp, shift_ms=+160, sample_rate=16000)

    monkeypatch.setattr("manifest_builder.offset_calculator.shutil.which", lambda _: "ffmpeg")

    def fake_run(cmd, input=None, capture_output=False, timeout=None, check=False):
        if input == b"ID3-SP":
            return SimpleNamespace(returncode=0, stdout=sp.astype("<f4").tobytes(), stderr=b"")
        if input == b"ID3-EX":
            return SimpleNamespace(returncode=0, stdout=ex.astype("<f4").tobytes(), stderr=b"")
        return SimpleNamespace(returncode=1, stdout=b"", stderr=b"error")

    monkeypatch.setattr("manifest_builder.offset_calculator.subprocess.run", fake_run)

    res = calc.compute(b"ID3-SP", b"ID3-EX")
    assert res.needs_manual_review is False
    assert abs(res.offset_ms - 160) <= 10
