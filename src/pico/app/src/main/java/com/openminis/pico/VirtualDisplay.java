package com.openminis.pico;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.system.Os;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * All-in-one Root Shell + Hidden VirtualDisplay Server (UID 1000) + Client + Floating Preview.
 * Zero fallback to Display 0. Zero AccessibilityService required.
 */
public final class VirtualDisplay {

    private static final int VD_WIDTH = 720;
    private static final int VD_HEIGHT = 1280;
    private static final int VD_DPI = 240;
    private static final int FLAG_DESTROY_ON_REMOVAL = 1 << 8;

    private static final Pattern DANGEROUS_CMD = Pattern.compile(
        "(^|[;&|\\s])(rm\\s+-[a-zA-Z]*r[a-zA-Z]*f\\s+/(\\s|$|\\*)|mkfs|dd\\s+.*of=/dev/block|reboot|shutdown|poweroff|flash_image|fastboot)(\\s|$|;|\\|)",
        Pattern.CASE_INSENSITIVE
    );

    // ======================== SERVER ENTRY (Root app_process -> UID 1000) ========================

    private static final Object READER_LOCK = new Object();
    private static volatile long lastActivity = System.currentTimeMillis();
    private static volatile byte[] cachedJpeg = null;

    public static void main(String[] args) {
        try {
            int port = args.length > 0 ? Integer.parseInt(args[0]) : 39812;
            int w = args.length > 1 ? Integer.parseInt(args[1]) : VD_WIDTH;
            int h = args.length > 2 ? Integer.parseInt(args[2]) : VD_HEIGHT;
            int dpi = args.length > 3 ? Integer.parseInt(args[3]) : VD_DPI;

            // Drop from UID 0 to UID 1000 (system) so Binder opPackageName "android" matches UID.
            try {
                Os.setgid(1000);
                Os.setuid(1000);
            } catch (Throwable ignored) {
            }

            Looper.prepareMainLooper();
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);

            HandlerThread ht = new HandlerThread("vd-img");
            ht.start();
            ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(r -> {
                synchronized (READER_LOCK) {
                    byte[] jpg = grabJpeg(r, w, h);
                    if (jpg != null) cachedJpeg = jpg;
                }
            }, new Handler(ht.getLooper()));

            DisplayManager dm = (DisplayManager) sysCtx.getSystemService(Context.DISPLAY_SERVICE);
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | FLAG_DESTROY_ON_REMOVAL;
            android.hardware.display.VirtualDisplay vd = dm.createVirtualDisplay(
                    "minis_pico_vd", w, h, dpi, reader.getSurface(), flags);
            int displayId = vd.getDisplay().getDisplayId();

            ServerSocket server = new ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"));

            // Idle watchdog (5 min) — safe under Android 13 hidepid=2.
            new Thread(() -> {
                while (true) {
                    try {
                        Thread.sleep(15_000);
                    } catch (InterruptedException ignored) {
                    }
                    if (System.currentTimeMillis() - lastActivity > 300_000) {
                        try { vd.release(); } catch (Throwable ignored) {}
                        try { server.close(); } catch (Throwable ignored) {}
                        System.exit(0);
                    }
                }
            }, "vd-watchdog").start();

            while (!server.isClosed()) {
                try (Socket s = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                     PrintWriter out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true)) {
                    lastActivity = System.currentTimeMillis();
                    String cmd = in.readLine();
                    if (cmd == null) continue;
                    switch (cmd.trim()) {
                        case "PING":
                            out.println("PONG");
                            break;
                        case "ID":
                            out.println("ID:" + displayId);
                            break;
                        case "SHOT":
                            byte[] jpg;
                            synchronized (READER_LOCK) {
                                byte[] fresh = grabJpeg(reader, w, h);
                                if (fresh != null) cachedJpeg = fresh;
                                jpg = cachedJpeg;
                            }
                            if (jpg != null) {
                                out.println("OK:" + Base64.encodeToString(jpg, Base64.NO_WRAP));
                            } else {
                                out.println("ERR:no_frame");
                            }
                            break;
                        case "STOP":
                            out.println("BYE");
                            vd.release();
                            server.close();
                            System.exit(0);
                            break;
                        default:
                            out.println("ERR:unknown");
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static byte[] grabJpeg(ImageReader reader, int w, int h) {
        try (Image img = reader.acquireLatestImage()) {
            if (img == null) return null;
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * w;
            Bitmap full = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buf);
            Bitmap cropped = (rowPadding > 0) ? Bitmap.createBitmap(full, 0, 0, w, h) : full;
            if (cropped != full) full.recycle();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            cropped.compress(Bitmap.CompressFormat.JPEG, 72, baos);
            cropped.recycle();
            return baos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ======================== ROOT SHELL ========================

    public static String checkShellGuard(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return "空命令";
        if (DANGEROUS_CMD.matcher(cmd).find()) return "已拦截高危命令: " + cmd;
        return null;
    }

    public static String execRoot(String cmd, int timeoutSec) {
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (out.length() < 16_000) out.append(line).append('\n');
                    }
                } catch (Throwable ignored) {
                }
            });
            reader.start();
            boolean finished = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return "[timeout after " + timeoutSec + "s]\n" + out.toString().trim();
            }
            reader.join(500);
            int code = p.exitValue();
            String res = out.toString().trim();
            return code == 0 ? (res.isEmpty() ? "(ok)" : res) : "[exit " + code + "] " + res;
        } catch (Throwable t) {
            return "[root error] " + t.getMessage();
        }
    }

    // ======================== CLIENT + FLOATING PREVIEW ========================

    private static VirtualDisplay instance;

    public static synchronized VirtualDisplay get(Context ctx) {
        if (instance == null) instance = new VirtualDisplay(ctx.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private int port = -1;
    private int displayId = -1;
    private volatile byte[] lastFrameBytes = null;

    private View previewRoot;
    private ImageView previewImg;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable previewTicker = new Runnable() {
        @Override public void run() {
            if (previewRoot == null) return;
            new Thread(() -> {
                if (port > 0 && displayId > 0) {
                    String b64 = send("SHOT");
                    if (b64 != null && b64.startsWith("OK:")) {
                        byte[] bytes = Base64.decode(b64.substring(3), Base64.DEFAULT);
                        lastFrameBytes = bytes;
                        updatePreviewBitmap(bytes);
                    }
                }
            }).start();
            mainHandler.postDelayed(this, 1500);
        }
    };

    private VirtualDisplay(Context ctx) {
        this.ctx = ctx;
    }

    public synchronized int ensureRunning() throws Exception {
        if (port > 0 && displayId > 0 && "PONG".equals(send("PING"))) {
            return displayId;
        }
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = tmp.getLocalPort();
        }
        String apkPath = ctx.getApplicationInfo().sourceDir;
        String launchCmd = "CLASSPATH=" + apkPath + " app_process /system/bin "
                + VirtualDisplay.class.getName() + " " + port + " " + VD_WIDTH + " " + VD_HEIGHT + " " + VD_DPI
                + " >/dev/null 2>&1 &";
        execRoot(launchCmd, 5);

        for (int i = 0; i < 30; i++) {
            Thread.sleep(250);
            String res = send("ID");
            if (res != null && res.startsWith("ID:")) {
                displayId = Integer.parseInt(res.substring(3).trim());
                return displayId;
            }
        }
        throw new IllegalStateException("虚拟屏启动超时（请确认设备已授予 Root 权限）");
    }

    public String launchApp(String pkg) throws Exception {
        int id = ensureRunning();
        String resolved = execRoot("cmd package resolve-activity --brief " + pkg + " | tail -n 1", 5).trim();
        if (resolved.isEmpty() || !resolved.contains("/")) {
            return "无法解析应用入口: " + pkg + " (" + resolved + ")";
        }
        String r = execRoot("am start --user 0 --display " + id + " -f 0x18000000 -n " + resolved, 10);
        Thread.sleep(1000);
        return "已启动 " + resolved + " (display " + id + "): " + r;
    }

    public String tap(int x, int y) throws Exception {
        int id = ensureRunning();
        return execRoot("input -d " + id + " tap " + x + " " + y, 5);
    }

    public String swipe(int x1, int y1, int x2, int y2, int ms) throws Exception {
        int id = ensureRunning();
        return execRoot("input -d " + id + " swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + Math.max(50, ms), 5);
    }

    public String typeText(String text) throws Exception {
        int id = ensureRunning();
        String safe = text.replace("'", "'\\''").replace(" ", "%s");
        return execRoot("input -d " + id + " text '" + safe + "'", 5);
    }

    public String keyEvent(int code) throws Exception {
        if (code == 3 || code == 187) return "虚拟屏已禁用 HOME/RECENTS 按键以防弹回主屏";
        int id = ensureRunning();
        return execRoot("input -d " + id + " keyevent " + code, 5);
    }

    public String screenshotBase64() throws Exception {
        ensureRunning();
        for (int i = 0; i < 6; i++) {
            String res = send("SHOT");
            if (res != null && res.startsWith("OK:")) {
                String b64 = res.substring(3);
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                lastFrameBytes = bytes;
                updatePreviewBitmap(bytes);
                return b64;
            }
            Thread.sleep(300);
        }
        return null;
    }

    public synchronized void close() {
        if (port > 0) send("STOP");
        port = -1;
        displayId = -1;
    }

    private String send(String cmd) {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(4000);
            PrintWriter out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out.println(cmd);
            return in.readLine();
        } catch (Throwable t) {
            return null;
        }
    }

    public boolean isPreviewVisible() {
        return previewRoot != null;
    }

    public String togglePreview() {
        if (previewRoot != null) {
            hidePreview();
            return "已关闭虚拟屏预览";
        }
        if (!Settings.canDrawOverlays(ctx)) {
            return "请先授予「悬浮窗权限」后再打开预览";
        }
        mainHandler.post(this::showPreviewOnMain);
        return "已打开虚拟屏预览";
    }

    private void showPreviewOnMain() {
        if (previewRoot != null) return;
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        int pw = (int) (ctx.getResources().getDisplayMetrics().density * 150);
        int ph = (int) (pw * 16f / 9f);

        FrameLayout box = new FrameLayout(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xEE181A20);
        bg.setCornerRadius(24f);
        bg.setStroke(2, 0xFF3A7AFE);
        box.setBackground(bg);

        ImageView img = new ImageView(ctx);
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.addView(img, new FrameLayout.LayoutParams(pw, ph));

        TextView close = new TextView(ctx);
        close.setText("×");
        close.setTextColor(Color.WHITE);
        close.setTextSize(16f);
        close.setPadding(16, 4, 16, 4);
        close.setBackgroundColor(0x88000000);
        close.setOnClickListener(v -> hidePreview());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        box.addView(close, clp);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                pw, ph,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 32;
        lp.y = 180;

        box.setOnTouchListener(new View.OnTouchListener() {
            int ix, iy; float tx, ty;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    ix = lp.x; iy = lp.y; tx = e.getRawX(); ty = e.getRawY();
                    return true;
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    lp.x = ix + (int) (e.getRawX() - tx);
                    lp.y = iy + (int) (e.getRawY() - ty);
                    wm.updateViewLayout(box, lp);
                    return true;
                }
                return false;
            }
        });

        wm.addView(box, lp);
        previewRoot = box;
        previewImg = img;
        if (lastFrameBytes != null) updatePreviewBitmap(lastFrameBytes);
        mainHandler.post(previewTicker);
    }

    private void hidePreview() {
        mainHandler.removeCallbacks(previewTicker);
        mainHandler.post(() -> {
            if (previewRoot != null) {
                try {
                    WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                    wm.removeView(previewRoot);
                } catch (Throwable ignored) {
                }
                previewRoot = null;
                previewImg = null;
            }
        });
    }

    private void updatePreviewBitmap(byte[] bytes) {
        if (previewImg == null || bytes == null) return;
        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bmp != null) {
            mainHandler.post(() -> {
                if (previewImg != null) previewImg.setImageBitmap(bmp);
            });
        }
    }
}
