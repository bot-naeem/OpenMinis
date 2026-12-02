# OpenMinis — 24/7 Headless Android AI Agent Server

Turn any rooted Android ARM64 phone into an always-on, ultra-lightweight personal AI assistant server powered by **Debian 13 ARM64 (`chroot`) + OpenCode Web + an 8.3 KB zero-dependency Android MCP Server**.

## Architecture

- **Android Host (`src/mcp/com/minis/AndroidMcp.java` → `8.3 KB android-mcp.jar`)**:
  - Zero third-party dependencies, zero APK/UI, zero hidden APIs.
  - Exposes standard **MCP Streamable HTTP** at `http://127.0.0.1:8765/mcp`:
    - `android_screen`: auto-wakes main screen at minimum brightness, captures compressed JPEG via `screencap -p`, performs `launch` / `tap` / `swipe` / `type` / `back` / `home` / `enter`, and `sleep` to turn off the display when done.
    - `android_shell`: guarded Android host Root shell (`pm`, `am`, `dumpsys`, `settings`).
- **Native Debian 13 ARM64 `chroot` (`deploy/`)**:
  - **OpenCode Web (`:4096`)**: browser UI + multi-provider model switcher (NVIDIA NIM, DeepSeek, Zhipu GLM, Kimi, OpenRouter, Custom) + CLI (`opencode run`).
  - **Self-Evolving Skills (`AGENTS.md` + `_self-learn`)**: automatically records verified multi-step workflows into Git-versioned `~/.config/opencode/skills/`.
  - **`sshd` (`:2222`)**: key-only SSH for remote bots & terminals over Tailscale, with `aid_inet` (GID 3003) networking fix for non-root `agent`.
  - **Magisk Auto-Start (`service.d-minis.sh`)**: boots cleanly into 24/7 operation with Doze whitelisting.

## Build & Deploy

1. Build `android-mcp.jar` (`8.3 KB`):
   ```bash
   ./src/mcp/build.sh
   ```
2. Follow the full step-by-step deployment guide in [deploy/README.md](deploy/README.md).
