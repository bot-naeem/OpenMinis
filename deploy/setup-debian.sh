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

# 4. Install OpenCode globally via China npmmirror (reliable without proxy)
npm install -g opencode-ai --registry=https://registry.npmmirror.com

# 5. Unified .env for API keys (sourced automatically in .bashrc & opencode web)
ENV_FILE="/home/agent/.config/opencode/.env"
if [ ! -f "$ENV_FILE" ]; then
cat > "$ENV_FILE" << 'EOF'
# Fill any API keys you use, then restart opencode web:
export NVIDIA_API_KEY=""
export DEEPSEEK_API_KEY=""
export ZHIPU_API_KEY=""
export MOONSHOT_API_KEY=""
export OPENROUTER_API_KEY=""
export CUSTOM_API_KEY=""
EOF
chmod 600 "$ENV_FILE"
chown agent:agent "$ENV_FILE"
fi

grep -qs '.config/opencode/.env' /home/agent/.bashrc || \
    echo '[ -f "$HOME/.config/opencode/.env" ] && . "$HOME/.config/opencode/.env"' >> /home/agent/.bashrc
grep -qs '.opencode/bin' /home/agent/.bashrc || \
    echo 'export PATH="$HOME/.opencode/bin:$PATH"' >> /home/agent/.bashrc

# 6. Pre-wire 6 mainstream OpenAI-compatible providers + Android Main-Screen MCP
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
    "nvidia": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "NVIDIA NIM",
      "options": {
        "baseURL": "https://integrate.api.nvidia.com/v1",
        "apiKey": "{env:NVIDIA_API_KEY}"
      },
      "models": {
        "moonshotai/kimi-k2.5": { "name": "Kimi K2.5 (Vision)" },
        "deepseek-ai/deepseek-r1": { "name": "DeepSeek R1" }
      }
    },
    "deepseek": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "DeepSeek",
      "options": {
        "baseURL": "https://api.deepseek.com/v1",
        "apiKey": "{env:DEEPSEEK_API_KEY}"
      },
      "models": {
        "deepseek-reasoner": { "name": "DeepSeek Reasoner" },
        "deepseek-chat": { "name": "DeepSeek Chat" }
      }
    },
    "zhipu": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "智谱 GLM",
      "options": {
        "baseURL": "https://open.bigmodel.cn/api/paas/v4",
        "apiKey": "{env:ZHIPU_API_KEY}"
      },
      "models": {
        "glm-4.5": { "name": "GLM-4.5" },
        "glm-4.5v": { "name": "GLM-4.5V (Vision)" }
      }
    },
    "moonshot": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "Kimi (Moonshot)",
      "options": {
        "baseURL": "https://api.moonshot.cn/v1",
        "apiKey": "{env:MOONSHOT_API_KEY}"
      },
      "models": {
        "kimi-k2.5": { "name": "Kimi K2.5" }
      }
    },
    "openrouter": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "OpenRouter",
      "options": {
        "baseURL": "https://openrouter.ai/api/v1",
        "apiKey": "{env:OPENROUTER_API_KEY}"
      },
      "models": {
        "anthropic/claude-sonnet-4": { "name": "Claude Sonnet 4" }
      }
    },
    "custom": {
      "npm": "@ai-sdk/openai-compatible",
      "name": "Custom / Local Proxy (e.g. free-claude-code)",
      "options": {
        "baseURL": "http://127.0.0.1:8082/v1",
        "apiKey": "{env:CUSTOM_API_KEY}"
      },
      "models": {
        "default": { "name": "Default Model" }
      }
    }
  }
}
EOF
chown agent:agent "$CONFIG_FILE"
fi

# 7. Install AGENTS.md + _self-learn meta-skill and initialize skills Git repo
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

echo "=== Debian 13 + OpenCode + 6 Providers + Skills setup complete! ==="
