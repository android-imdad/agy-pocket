# agy-pocket

Answer your Mac's `agy` (Google Antigravity CLI) sessions from an Android
phone.

A Rust menu-bar helper on the Mac runs the unmodified `agy` in a PTY, mirrors
it to your terminal, watches the screen for prompts, and sends them to paired
phones over a pinned-TLS WebSocket. The phone shows the prompt and a live
mirror of the terminal, and sends your answer back as keystrokes.

Status: Phase 0. The toolchain is set up, and a spike recorded how agy 1.5.20
asks for input. No helper or app code yet.

| Path | Contents |
| --- | --- |
| `mac/` | Rust helper (Phase 1), plus `tools/capture` (the Phase 0 PTY capture tool) and `fixtures/agy-1.5.20` (recorded agy sessions) |
| `android/` | Kotlin + Jetpack Compose app (Phase 1). Only the Gradle 8.14.3 wrapper for now |
| `protocol/` | helper-to-phone message format (Phase 1) |
| `docs/` | [`toolchain.md`](docs/toolchain.md), [`spike-agy-prompts.md`](docs/spike-agy-prompts.md) |

License: MIT.
