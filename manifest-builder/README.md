# manifest-builder

Offline/CI pipeline that parses `fcensor-data/FkCensorData` (`list_v2.json` and `README.md`), maps censored tracks to Spotify tracks (including L0 explicit twins and ISRC matching), computes pure-NumPy FFT cross-correlation audio offsets (`exo_pos_ms = spotify_pos_ms + offset_ms`), and outputs deterministic `manifest.json`, `manifest.json.gz`, and `manifest.json.sha256`.

## Setup (Windows PowerShell 5.1)

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
```

Optional system dependency:
- `ffmpeg` on `PATH` for decoding MP3/OGG previews and FkCensorData MP3 files during offset calculation. If `ffmpeg` or an audio preview is unavailable, offset calculation degrades gracefully (`offset_ms=0`, `needs_offset_review=true`).

## Usage

Run unit tests:

```powershell
.\.venv\Scripts\python.exe -m pytest -v
```

Build manifest from local or remote FkCensorData sources:

```powershell
.\.venv\Scripts\python.exe -m manifest_builder.cli `
  --list-json path\to\list_v2.json `
  --readme path\to\README.md `
  --output-dir dist `
  --cache-file .cache\mapping_cache.json
```

Environment variables for live Spotify Web API matching:
- `SPOTIFY_CLIENT_ID`
- `SPOTIFY_CLIENT_SECRET`
- `SPOTIFY_EXPLICIT_MARKETS` (optional comma-separated list, defaults to `US,GB,DE`)

## Output Contract

- `manifest.json` — deterministic JSON matching `overlay-core` `ManifestParser` (`version`, `generated_at`, `mirrors`, `tracks`).
- `manifest.json.gz` — deterministic gzip archive (`mtime=0`).
- `manifest.json.sha256` — SHA-256 checksums for `manifest.json` and `manifest.json.gz`.
