#!/usr/bin/env bash
# Run ONCE inside Debian 13 ARM64 chroot as root:
#   /data/local/minis/minis-chroot.sh enter root
#   bash /root/setup-debian.sh

set -euo pipefail

# 0. Switch APT to Tsinghua TUNA mirror for fast downloads in China mainland
cat > /etc/apt/sources.list << 'EOF'
deb https://mirrors.tuna.tsinghua.edu.cn/debian/ trixie main contrib non-free non-free-firmware
deb https://mirrors.tuna.tsinghua.edu.cn/debian/ trixie-updates main contrib non-free non-free-firmware
deb https://mirrors.tuna.tsinghua.edu.cn/debian-security trixie-security main contrib non-free non-free-firmware
EOF

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y \
    ca-certificates curl wget git vim tmux htop procps \
    ripgrep jq python3 python3-venv python3-pip \
    openssh-server sudo unzip xz-utils nodejs npm

# 1. Fix Android CONFIG_ANDROID_PARANOID_NETWORK so non-root user can access sockets
groupadd -f -g 3003 aid_inet
groupadd -f -g 3004 aid_net_raw

# 2. Create non-root 'agent' user (required for Claude Code --dangerously-skip-permissions)
if ! id -u agent >/dev/null 2>&1; then
    useradd -m -s /bin/bash -G aid_inet,aid_net_raw agent
else
    usermod -aG aid_inet,aid_net_raw agent
fi

mkdir -p /home/agent/.ssh /home/agent/.claude/skills/_self-learn /workspace
chown -R agent:agent /home/agent/.ssh /home/agent/.claude /workspace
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

# 4. Install Claude Code CLI via China npmmirror
npm install -g @anthropic-ai/claude-code --registry=https://registry.npmmirror.com

# 5. Install uv + free-claude-code (:8082 local model proxy + Admin UI)
pip3 install --break-system-packages -q uv -i https://pypi.tuna.tsinghua.edu.cn/simple
su - agent -c '
  if [ ! -d ~/free-claude-code ]; then
    git clone --depth 1 https://github.com/Alishahryar1/free-claude-code.git ~/free-claude-code || \
    git clone --depth 1 https://ghfast.top/https://github.com/Alishahryar1/free-claude-code.git ~/free-claude-code
  fi
  cd ~/free-claude-code
  UV_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple uv sync
'

# 6. Install CLAUDE.md + _self-learn meta-skill + Git-backed skills repo + settings.json
[ -f /root/AGENTS.md ] && sed 's|~/.config/opencode/skills|~/.claude/skills|g' /root/AGENTS.md > /home/agent/.claude/CLAUDE.md
[ -f /root/self-learn-SKILL.md ] && sed 's|~/.config/opencode/skills|~/.claude/skills|g' /root/self-learn-SKILL.md > /home/agent/.claude/skills/_self-learn/SKILL.md

cat > /home/agent/.claude/settings.json << 'EOF'
{
  "env": {
    "ANTHROPIC_BASE_URL": "http://127.0.0.1:8082",
    "ANTHROPIC_AUTH_TOKEN": "freecc",
    "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC": "1"
  }
}
EOF
chown -R agent:agent /home/agent/.claude

su - agent -c '
  grep -qs "ANTHROPIC_BASE_URL" ~/.bashrc || cat >> ~/.bashrc << "BEOF"
export ANTHROPIC_BASE_URL="http://127.0.0.1:8082"
export ANTHROPIC_AUTH_TOKEN="freecc"
export CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1
BEOF
  cd ~/.claude/skills
  if [ ! -d .git ]; then
    git init -q
    git config user.name "Minis Agent"
    git config user.email "agent@minis.local"
    git add -A && git commit -q -m "init: _self-learn meta-skill"
  fi
  claude mcp remove android -s user >/dev/null 2>&1 || true
  claude mcp add --transport http --scope user android http://127.0.0.1:8765/mcp
'

echo "=== Debian 13 + Claude Code + free-claude-code (:8082) + Android MCP (:8765) ready! ==="
