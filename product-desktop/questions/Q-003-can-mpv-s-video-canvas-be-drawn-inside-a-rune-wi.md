# Q-003: Can mpv's video (Canvas) be drawn inside a Rune window?

| Field | Value |
|---|---|
| Status | open |
| Topic | player |
| Blocking | no |
| Raised | 2026-12-02 |
| Answered by | - |

## Context

Rune has its own wgpu renderer; libmpv's render API targets OpenGL or software frames. Unverified: whether frames can be uploaded into a Rune texture at full frame rate, or a child window is needed. Settle with a prototype before Canvas is built.

## Options

-

## Notes
