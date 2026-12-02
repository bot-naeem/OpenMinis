#!/system/bin/sh
# Minis Headless Manager: Android Main-Screen MCP + Native Debian 13 ARM64 chroot
# Install to: /data/local/minis/minis-chroot.sh (chmod +x)

set -eu

MINIS_DIR="/data/local/minis"
ROOTFS="/data/local/linux/rootfs"
MCP_JAR="$MINIS_DIR/android-mcp.jar"
MCP_PORT="8765"
MCP_PID="$MINIS_DIR/android-mcp.pid"
MCP_LOG="$MINIS_DIR/android-mcp.log"

is_mounted() {
    grep -qs " $1 " /proc/mounts
}

mount_chroot() {
    [ -d "$ROOTFS" ] || { echo "ERROR: rootfs not found at $ROOTFS"; exit 1; }
    mkdir -p "$ROOTFS/dev" "$ROOTFS/dev/pts" "$ROOTFS/dev/shm" "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/run/sshd" "$ROOTFS/etc"

    is_mounted "$ROOTFS/dev"     || mount --bind /dev "$ROOTFS/dev"
    is_mounted "$ROOTFS/dev/pts" || mount -t devpts devpts "$ROOTFS/dev/pts" -o gid=5,mode=620
    is_mounted "$ROOTFS/dev/shm" || mount -t tmpfs tmpfs "$ROOTFS/dev/shm" -o mode=1777
    is_mounted "$ROOTFS/proc"    || mount -t proc proc "$ROOTFS/proc"
    is_mounted "$ROOTFS/sys"     || mount -t sysfs sysfs "$ROOTFS/sys"

    # Android chroot DNS (no systemd-resolved)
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
        echo "[minis] vd-mcp already running (pid $(cat "$MCP_PID"))"
        return 0
    fi
    [ -f "$MCP_JAR" ] || { echo "ERROR: $MCP_JAR not found"; exit 1; }
    nohup env CLASSPATH="$MCP_JAR" app_process /system/bin com.minis.AndroidMcp "$MCP_PORT" >"$MCP_LOG" 2>&1 &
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

start_sshd() {
    chroot "$ROOTFS" /bin/sh -c 'mkdir -p /run/sshd && (pgrep -x sshd >/dev/null || /usr/sbin/sshd)'
    echo "[minis] Debian sshd running (port 2222)"
}

stop_sshd() {
    chroot "$ROOTFS" /bin/sh -c 'pkill -x sshd 2>/dev/null || true' 2>/dev/null || true
}

show_status() {
    echo "=== vd-mcp ==="
    if [ -f "$MCP_PID" ] && kill -0 "$(cat "$MCP_PID")" 2>/dev/null; then
        echo "RUNNING pid=$(cat "$MCP_PID") port=$MCP_PORT"
    else
        echo "STOPPED"
    fi
    echo "=== chroot mounts ==="
    grep "$ROOTFS" /proc/mounts || echo "(not mounted)"
    echo "=== sshd ==="
    pgrep -a sshd || echo "STOPPED"
    echo "=== memory ==="
    free -h 2>/dev/null || head -n 3 /proc/meminfo
}

case "${1:-status}" in
    mount)  mount_chroot ;;
    umount) umount_chroot ;;
    start)
        start_mcp
        mount_chroot
        start_sshd
        ;;
    stop)
        stop_sshd
        stop_mcp
        umount_chroot
        ;;
    enter)
        mount_chroot
        USER_ARG="${2:-root}"
        if [ "$USER_ARG" = "root" ]; then
            exec chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin TERM="${TERM:-xterm-256color}" /bin/bash -l
        else
            exec chroot "$ROOTFS" /usr/bin/env -i HOME="/home/$USER_ARG" PATH=/usr/local/bin:/usr/bin:/bin TERM="${TERM:-xterm-256color}" /bin/su - "$USER_ARG"
        fi
        ;;
    status) show_status ;;
    *)
        echo "Usage: $0 {start|stop|mount|umount|enter [root|agent]|status}"
        exit 1
        ;;
esac
