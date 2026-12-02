#!/system/bin/sh
# Minis Headless Manager: Android Main-Screen MCP + Debian 13 chroot + sshd + OpenCode Web
# Install to: /data/local/minis/minis-chroot.sh (chmod +x)

set -eu

MINIS_DIR="/data/local/minis"
ROOTFS="/data/local/linux/rootfs"
MCP_JAR="$MINIS_DIR/android-mcp.jar"
MCP_PORT="8765"
MCP_TOKEN="121300"
MCP_PID="$MINIS_DIR/android-mcp.pid"
MCP_LOG="$MINIS_DIR/android-mcp.log"
OPENCODE_PORT="4096"

is_mounted() {
    grep -qs " $1 " /proc/mounts
}

mount_chroot() {
    [ -d "$ROOTFS" ] || { echo "ERROR: rootfs not found at $ROOTFS"; exit 1; }
    mkdir -p "$ROOTFS/dev" "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/run/sshd" "$ROOTFS/etc"

    is_mounted "$ROOTFS/dev"     || mount --bind /dev "$ROOTFS/dev"
    mkdir -p "$ROOTFS/dev/pts" "$ROOTFS/dev/shm"
    is_mounted "$ROOTFS/dev/pts" || mount -t devpts devpts "$ROOTFS/dev/pts" -o gid=5,mode=620
    is_mounted "$ROOTFS/dev/shm" || mount -t tmpfs tmpfs "$ROOTFS/dev/shm" -o mode=1777
    is_mounted "$ROOTFS/proc"    || mount -t proc proc "$ROOTFS/proc"
    is_mounted "$ROOTFS/sys"     || mount -t sysfs sysfs "$ROOTFS/sys"

    rm -f "$ROOTFS/etc/resolv.conf"
    cat > "$ROOTFS/etc/resolv.conf" << 'EOF'
nameserver 223.5.5.5
nameserver 8.8.8.8
EOF
    echo "[minis] chroot mounted at $ROOTFS"
}

umount_chroot() {
    for p in "$ROOTFS/dev/pts" "$ROOTFS/dev/shm" "$ROOTFS/dev" "$ROOTFS/proc" "$ROOTFS/sys"; do
        is_mounted "$p" && umount -l "$p" || true
    done
    echo "[minis] chroot unmounted"
}

start_mcp() {
    if [ -f "$MCP_PID" ] && kill -0 "$(cat "$MCP_PID")" 2>/dev/null; then
        echo "[minis] android-mcp already running (pid $(cat "$MCP_PID"))"
        return 0
    fi
    [ -f "$MCP_JAR" ] || { echo "ERROR: $MCP_JAR not found"; exit 1; }
    nohup env CLASSPATH="$MCP_JAR" MCP_TOKEN="$MCP_TOKEN" app_process /system/bin com.minis.AndroidMcp "$MCP_PORT" "$MCP_TOKEN" >"$MCP_LOG" 2>&1 &
    echo $! > "$MCP_PID"
    sleep 1
    echo "[minis] android-mcp started on http://127.0.0.1:$MCP_PORT/mcp (pid $(cat "$MCP_PID"))"
}

stop_mcp() {
    if [ -f "$MCP_PID" ]; then
        kill "$(cat "$MCP_PID")" 2>/dev/null || true
        rm -f "$MCP_PID"
    fi
    pkill -f "com.minis.AndroidMcp" 2>/dev/null || true
    echo "[minis] android-mcp stopped"
}

start_debian_services() {
    chroot "$ROOTFS" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        /bin/sh -c 'mkdir -p /run/sshd && (pgrep -x sshd >/dev/null || /usr/sbin/sshd)'
    echo "[minis] Debian sshd running (port 2222)"

    chroot "$ROOTFS" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        /bin/sh -c '
            if [ -x /usr/bin/phtunnel ] && ! pgrep -x phtunnel >/dev/null 2>&1; then
                mkdir -p /var/log/phddns
                nohup /usr/bin/phtunnel -l /var/log/phddns/phtunnel.log -c /etc/phtunnel.json -r -i 11431 -k 9bb2a2e255c5fd80 -e "client-ua:HSKEMD/5.1.0/Raspi/20060501;vendor:Oray" </dev/null >/dev/null 2>&1 &
                echo "[minis] phtunnel (Oray) started"
            fi
        '

    chroot "$ROOTFS" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        /bin/su - agent -c "
        [ -f \"\$HOME/.config/opencode/.env\" ] && . \"\$HOME/.config/opencode/.env\"
        export PATH=\"\$HOME/.opencode/bin:\$PATH\"
        PIDF=\"\$HOME/opencode-web.pid\"
        if command -v opencode >/dev/null 2>&1; then
            if [ -f \"\$PIDF\" ] && kill -0 \"\$(cat \"\$PIDF\")\" 2>/dev/null; then
                echo \"[minis] opencode web already running (pid \$(cat \"\$PIDF\"))\"
            else
                cd /workspace
                nohup opencode serve --hostname 0.0.0.0 --port $OPENCODE_PORT >\"\$HOME/opencode-web.log\" 2>&1 &
                echo \$! > \"\$PIDF\"
                echo \"[minis] opencode serve (v2) started on port $OPENCODE_PORT (pid \$(cat \"\$PIDF\"))\"
            fi
        fi
    "
}

stop_debian_services() {
    chroot "$ROOTFS" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
        /bin/sh -c '
            if [ -f /home/agent/opencode-web.pid ]; then
                kill "$(cat /home/agent/opencode-web.pid)" 2>/dev/null || true
                rm -f /home/agent/opencode-web.pid
            fi
            pkill -x sshd 2>/dev/null || true
        ' 2>/dev/null || true
}

show_status() {
    echo "=== android-mcp (:$MCP_PORT) ==="
    if [ -f "$MCP_PID" ] && kill -0 "$(cat "$MCP_PID")" 2>/dev/null; then
        echo "RUNNING pid=$(cat "$MCP_PID")"
    else
        echo "STOPPED"
    fi
    echo "=== opencode web (:$OPENCODE_PORT) ==="
    if [ -f "$ROOTFS/home/agent/opencode-web.pid" ] && kill -0 "$(cat "$ROOTFS/home/agent/opencode-web.pid")" 2>/dev/null; then
        echo "RUNNING pid=$(cat "$ROOTFS/home/agent/opencode-web.pid")"
    else
        echo "STOPPED"
    fi
    echo "=== sshd (:2222) ==="
    pgrep -a sshd || echo "STOPPED"
    echo "=== chroot mounts ==="
    grep "$ROOTFS" /proc/mounts || echo "(not mounted)"
    echo "=== memory ==="
    free -h 2>/dev/null || head -n 3 /proc/meminfo
}

enable_24x7_awake() {
    # Disable Android Doze, keep Wi-Fi always on, whitelist Tailscale, hold kernel wakelock
    dumpsys deviceidle disable >/dev/null 2>&1 || true
    dumpsys deviceidle whitelist +com.tailscale.ipn >/dev/null 2>&1 || true
    cmd appops set com.tailscale.ipn RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
    cmd appops set com.tailscale.ipn RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
    settings put global wifi_sleep_policy 2 >/dev/null 2>&1 || true
    echo minis_24x7 > /sys/power/wake_lock 2>/dev/null || true
    echo "[minis] 24/7 anti-sleep enabled (Doze disabled + Wi-Fi always on + wakelock)"
}

disable_24x7_awake() {
    echo minis_24x7 > /sys/power/wake_unlock 2>/dev/null || true
}

case "${1:-status}" in
    mount)  mount_chroot ;;
    umount) umount_chroot ;;
    start)
        enable_24x7_awake
        start_mcp
        mount_chroot
        start_debian_services
        ;;
    stop)
        stop_debian_services
        stop_mcp
        umount_chroot
        disable_24x7_awake
        ;;
    enter)
        mount_chroot
        USER_ARG="${2:-root}"
        if [ "$USER_ARG" = "root" ]; then
            exec chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin TERM="${TERM:-xterm-256color}" /bin/bash -l
        else
            exec chroot "$ROOTFS" /usr/bin/env -i HOME="/home/$USER_ARG" PATH="/home/$USER_ARG/.opencode/bin:/usr/local/bin:/usr/bin:/bin" TERM="${TERM:-xterm-256color}" /bin/su - "$USER_ARG"
        fi
        ;;
    status) show_status ;;
    *)
        echo "Usage: $0 {start|stop|mount|umount|enter [root|agent]|status}"
        exit 1
        ;;
esac
