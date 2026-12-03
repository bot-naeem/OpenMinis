#!/system/bin/sh
# Magisk boot auto-start + 60s self-healing watchdog
# Install to: /data/adb/service.d/minis.sh (chmod +x)

LOG="/data/local/minis/boot.log"
ROOTFS="/data/local/linux/rootfs"
mkdir -p /data/local/minis

# Wait for Android boot completion
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 10

log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] $1" >> "$LOG"
}

log "=== Minis 24/7 boot start ==="
dumpsys deviceidle whitelist +com.tailscale.ipn 2>/dev/null || true
/data/local/minis/minis-chroot.sh start >> "$LOG" 2>&1
log "=== Minis 24/7 initial start complete; entering 60s watchdog ==="

# 60-second self-healing watchdog loop (recovers automatically after Wi-Fi drops / router reboots)
while true; do
    sleep 60

    # Keep log file small (< 200KB)
    if [ -f "$LOG" ] && [ "$(wc -c < "$LOG" 2>/dev/null || echo 0)" -gt 204800 ]; then
        tail -n 200 "$LOG" > "${LOG}.tmp" && mv "${LOG}.tmp" "$LOG"
    fi

    # 1. Ensure android-mcp, mounts, sshd, opencode serve are all alive
    /data/local/minis/minis-chroot.sh start >/dev/null 2>&1 || true

    # 2. Check Oray phtunnel ONLINE status; if OFFLINE while network is up, force restart phtunnel
    if [ -x "$ROOTFS/usr/bin/phtunnel" ]; then
        PH_STATUS=$(chroot "$ROOTFS" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin phddns status 2>/dev/null || true)
        if ! echo "$PH_STATUS" | grep -q "ONLINE"; then
            # Only restart if internet is actually reachable (avoid thrashing while Wi-Fi is still down)
            if chroot "$ROOTFS" /usr/bin/env -i PATH=/usr/bin:/bin curl -sI --max-time 5 https://www.baidu.com >/dev/null 2>&1; then
                log "[watchdog] phtunnel OFFLINE while internet is up -> restarting phtunnel"
                pkill -x phtunnel 2>/dev/null || true
                sleep 1
                /data/local/minis/minis-chroot.sh start >> "$LOG" 2>&1 || true
            fi
        fi
    fi
done
