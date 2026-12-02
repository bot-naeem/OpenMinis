#!/usr/bin/env bash
# Run ONCE inside Debian 13 ARM64 chroot as root:
#   /data/local/minis/minis-chroot.sh enter root
#   bash /root/setup-debian.sh

set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y \
    ca-certificates curl wget git vim tmux htop procps \
    ripgrep jq python3 python3-venv python3-pip \
    openssh-server sudo unzip

# 1. Fix Android CONFIG_ANDROID_PARANOID_NETWORK so non-root user can access sockets
groupadd -f -g 3003 aid_inet
groupadd -f -g 3004 aid_net_raw

# 2. Create non-root 'agent' user
if ! id -u agent >/dev/null 2>&1; then
    useradd -m -s /bin/bash -G aid_inet,aid_net_raw agent
else
    usermod -aG aid_inet,aid_net_raw agent
fi

mkdir -p /home/agent/.ssh /home/agent/.config/opencode/skills/_self-learn /workspace
chown -R agent:agent /home/agent/.ssh /home/agent/.config /workspace
chmod 700 /home/agent/.ssh

# 3. Configure SSH on port 2222 (key-only auth, agent user only)
mkdir -p /etc/ssh/sshd_config.d /run/sshd
cat > /etc/ssh/sshd_config.d/minis.conf << 'EOF'
Port 2222
PermitRootLogin no
PasswordAuthentication no
PubkeyAuthentication yes
AllowUsers agent
EOF
ssh-keygen -A

# 4. Install OpenCode for 'agent' (native Linux ARM64 binary)
su - agent -c 'curl -fsSL https://opencode.ai/install | bash'

# 5. Write starter opencode.json with Android Main-Screen MCP + custom OpenAI-compatible provider template
CONFIG_FILE="/home/agent/.config/opencode/opencode.json"
if [ ! -f "$CONFIG_FILE" ]; then
cat > "$CONFIG_FILE" << 'EOF'
{
  "$schema": "https://opencode.ai/config.json",
  "mcp": {
    "android": {
      "type": "remote",
      "url": "http://127.0.0.1:8765/mcp",
      "enabled": true
    }
  },
  "provider": {
    "custom": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "Custom OpenAI-Compatible",
      "options": {
        "baseURL": "https://integrate.api.nvidia.com/v1",
        "apiKey": "{env:CUSTOM_API_KEY}"
      },
      "models": {
        "moonshotai/kimi-k2.5": {
          "name": "Kimi K2.5"
        }
      }
    }
  }
}
EOF
chown agent:agent "$CONFIG_FILE"
fi

# 6. Install AGENTS.md + _self-learn meta-skill and initialize skills Git repo
[ -f /root/AGENTS.md ] && cp /root/AGENTS.md /home/agent/.config/opencode/AGENTS.md
[ -f /root/self-learn-SKILL.md ] && cp /root/self-learn-SKILL.md /home/agent/.config/opencode/skills/_self-learn/SKILL.md
chown -R agent:agent /home/agent/.config/opencode

su - agent -c '
  cd ~/.config/opencode/skills
  if [ ! -d .git ]; then
    git init -q
    git config user.name "Minis Agent"
    git config user.email "agent@minis.local"
    git add -A && git commit -q -m "init: _self-learn meta-skill"
  fi
'

echo ""
echo "=========================================================="
echo "Debian 13 + OpenCode setup complete!"
echo "Next steps:"
echo "  1. Add your PC/bot SSH public key to /home/agent/.ssh/authorized_keys"
echo "  2. Edit /home/agent/.config/opencode/opencode.json (or set CUSTOM_API_KEY in /home/agent/.bashrc)"
echo "  3. Start all services from Android root shell:"
echo "       /data/local/minis/minis-chroot.sh start"
echo "  4. Access from any machine on your Tailnet:"
echo "       Web UI : http://<tailscale-ip>:4096"
echo "       SSH    : ssh -p 2222 agent@<tailscale-ip>"
echo "=========================================================="
