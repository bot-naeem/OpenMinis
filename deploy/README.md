# Minis Headless — 24/7 Android 13 AI Agent Server

- **Android 侧**：仅 1 个 **8.3 KB** 无头 `android-mcp.jar`（零依赖 Java 17，无虚拟屏、无隐藏 API），通过标准 **MCP Streamable HTTP (`http://127.0.0.1:8765/mcp`)** 暴露：
  - `android_screen`：直接操作主屏（自动最低亮度亮屏、解锁、`screencap -p` 压缩 JPEG 截屏、点击/滑动/输入，任务结束可调用 `sleep` 息屏，100% App 兼容）。
  - `android_shell`：宿主机 Root Shell（带高危命令拦截）。
- **Linux 侧**：原生 **Debian 13 ARM64 `chroot`** + **Claude Code CLI** + **`sshd` (port 2222)**，通过现有 Android Tailscale IP 直连。

## 部署步骤（约 10 分钟）

### 1. 在电脑上准备 Debian 13 ARM64 minimal rootfs
```bash
sudo apt update && sudo apt install -y debootstrap qemu-user-static
sudo debootstrap --arch=arm64 --variant=minbase trixie ./debian-root https://deb.debian.org/debian
sudo tar -czf debian13-arm64.tar.gz -C ./debian-root .
```

### 2. 推送文件到手机
```bash
adb shell "su -c 'mkdir -p /data/local/minis /data/local/linux/rootfs'"
adb push android-mcp.jar deploy/minis-chroot.sh deploy/setup-debian.sh deploy/service.d-minis.sh /sdcard/Download/
adb push debian13-arm64.tar.gz /sdcard/Download/

adb shell "su -c '
  cp /sdcard/Download/android-mcp.jar /data/local/minis/
  cp /sdcard/Download/minis-chroot.sh /data/local/minis/
  chmod +x /data/local/minis/minis-chroot.sh
  cp /sdcard/Download/service.d-minis.sh /data/adb/service.d/minis.sh
  chmod +x /data/adb/service.d/minis.sh
  tar -xzf /sdcard/Download/debian13-arm64.tar.gz -C /data/local/linux/rootfs
  cp /sdcard/Download/setup-debian.sh /data/local/linux/rootfs/root/
'"
```

### 3. 首次初始化 Debian 13 & Claude Code
```bash
adb shell "su -c '/data/local/minis/minis-chroot.sh enter root'"
# 进入 Debian 后执行：
bash /root/setup-debian.sh
# 写入你的 SSH 公钥：
echo "ssh-ed25519 AAAA... your-key" > /home/agent/.ssh/authorized_keys
chmod 600 /home/agent/.ssh/authorized_keys && chown agent:agent /home/agent/.ssh/authorized_keys
exit
```

### 4. 启动服务并从电脑/其他机器人 SSH 调用
```bash
adb shell "su -c '/data/local/minis/minis-chroot.sh start'"
adb shell "su -c '/data/local/minis/minis-chroot.sh status'"

# 电脑或外部 Bot 通过 Tailscale 直连：
ssh -p 2222 agent@100.84.221.100 "claude -p '打开微信并截一张虚拟屏截图' --dangerously-skip-permissions"
```

### 5. 24 小时插电保护建议
在 Magisk 中安装 **ACC (Advanced Charging Controller)**，设置充电上限 `65%`、恢复阈值 `55%`，防止长期插电电池鼓包。
