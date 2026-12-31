# 0001: yt-dlp's updates live in Prism's data folder; QuickJS is updated only with Prism

Status: accepted by the owner on 2026-12-31. Settles what D-018 left open, and replaces its "the runtime is updated by the same signed updater".

## Decision

- An updated yt-dlp lives in `%LOCALAPPDATA%\Prism Desktop\yt-dlp`, a folder for each version. The one that came with Prism, beside the program, is never changed and is the last way back. mpv still loads only from beside the program.
- QuickJS-NG stays pinned by its SHA-256 in `fetch-deps.ps1`, and a newer one comes with a newer Prism. Its releases have no signature, no signed checksums and no attestation (looked for on v0.18.0 and v0.19.0).
- A song that yt-dlp can't get keeps loading while Prism looks for a newer yt-dlp, about a minute at most, and then plays with a short note. With nothing newer it fails as before.

## Why

An update there outlives a new portable folder, and works where the program's folder can't be written to. It is a program that Prism runs, not a library loaded into it, and it is used only once its checksums are found signed with yt-dlp's key.

## Consequences

- If yt-dlp changes its signing key, updates stop until a new Prism pins the new one.
- If a new yt-dlp needs a newer QuickJS, songs that need it fail until a new Prism.
