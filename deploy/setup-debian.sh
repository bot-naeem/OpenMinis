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
    openssh-server sudo nodejs npm

# 1. Fix Android CONFIG_ANDROID_PARANOID_NETWORK so non-root user can access sockets
groupadd -f -g 3003 aid_inet
groupadd -f -g 3004 aid_net_raw

# 2. Create non-root 'agent' user (required for Claude Code --dangerously-skip-permissions)
if ! id -u agent >/dev/null 2>&1; then
    useradd -m -s /bin/bash -G aid_inet,aid_net_raw agent
else
    usermod -aG aid_inet,aid_net_raw agent
fi

mkdir -p /home/agent/.ssh /workspace
chown -R agent:agent /home/agent/.ssh /workspace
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

# 4. Install Claude Code CLI
npm install -g @anthropic-ai/claude-code

# 5. Register Android VirtualDisplay MCP server for 'agent'
su - agent -c 'claude mcp add --transport http --scope user android http://127.0.0.1:8765/mcp' || true

echo ""
echo "=========================================================="
echo "Debian 13 + Claude Code setup complete!"
echo "Next steps:"
echo "  1. Add your PC/bot SSH public key to:"
echo "       /home/agent/.ssh/authorized_keys"
echo "     and run: chmod 600 /home/agent/.ssh/authorized_keys && chown agent:agent /home/agent/.ssh/authorized_keys"
echo "  2. Start services from Android root shell:"
echo "       /data/local/minis/minis-chroot.sh start"
echo "  3. Connect from your PC / bot via Tailscale:"
echo "       ssh -p 2222 agent@<tailscale-ip>"
echo "  4. Inside SSH, test Claude Code + Android MCP:"
echo "       claude mcp list"
echo "       claude -p '截一张虚拟屏截图并告诉我当前画面' --dangerously-skip-permissions"
echo "=========================================================="
