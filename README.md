# OpenMinis — 24/7 Headless Android AI Agent Server

Turn any rooted Android ARM64 phone into an always-on personal AI assistant server powered by **Debian 13 ARM64 (`chroot`) + Claude Code + `free-claude-code` (`:8082`) + an 8.3 KB zero-dependency Android MCP Server (`:8765`)**.

## Architecture

- **Android Host (`src/mcp/com/minis/AndroidMcp.java` → `8.3 KB android-mcp.jar`)**:
  - Zero third-party dependencies, zero APK/UI, zero hidden APIs.
  - Exposes standard **MCP Streamable HTTP** at `http://127.0.0.1:8765/mcp`:
    - `android_screen`: auto-wakes main screen at minimum brightness, captures compressed JPEG via `screencap -p`, performs `launch` / `tap` / `swipe` / `type` / `back` / `home` / `enter`, and `sleep` when done.
    - `android_shell`: guarded Android host Root shell (`pm`, `am`, `dumpsys`, `settings`).
- **Native Debian 13 ARM64 `chroot` (`deploy/`)**:
  - **Claude Code CLI** (`claude -p "..." --dangerously-skip-permissions < /dev/null`) connected to both `android` MCP (`:8765`) and `free-claude-code` (`:8082`).
  - **`free-claude-code` (`http://127.0.0.1:8082/admin`)**: local Web Admin UI on the phone for managing free/paid OpenAI-compatible providers and switching models with 1 click.
  - **Self-Evolving Skills (`~/.claude/CLAUDE.md` + `~/.claude/skills/_self-learn/`)**: automatically records verified multi-step workflows into a Git-versioned skills repo.
  - **`sshd` (`:2222`)**: key-only SSH for remote bots & terminals over Tailscale, with `aid_inet` (GID 3003) networking fix and 24/7 anti-sleep.

## Quick Usage (from any remote machine or Bot via Tailscale)

```bash
ssh -p 2222 agent@<tailscale-ip> "claude -p '你的指令' --dangerously-skip-permissions < /dev/null"
```

## Build & Deploy

1. Build `android-mcp.jar` (`8.3 KB`):
   ```bash
   ./src/mcp/build.sh
   ```
2. See [deploy/README.md](deploy/README.md) for full deployment steps.
