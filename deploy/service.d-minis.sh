#!/system/bin/sh
# Magisk boot auto-start script
# Install to: /data/adb/service.d/minis.sh (chmod +x)

LOG="/data/local/minis/boot.log"
mkdir -p /data/local/minis

# Wait for Android boot completion
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 10

{
    echo "=== [$(date)] Minis 24/7 boot start ==="
    # Keep Tailscale out of Android Doze
    dumpsys deviceidle whitelist +com.tailscale.ipn 2>/dev/null || true
    # Start vd-mcp (127.0.0.1:8765/mcp) + mount Debian 13 chroot + start sshd (port 2222)
    /data/local/minis/minis-chroot.sh start
    echo "=== [$(date)] Minis 24/7 boot ready ==="
} >> "$LOG" 2>&1
