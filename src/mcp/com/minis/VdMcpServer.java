package com.minis;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.system.Os;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Single-file zero-dependency headless Android MCP Server (Streamable HTTP JSON-RPC 2.0).
 *
 * Launch on rooted Android:
 *   CLASSPATH=/data/local/minis/vd-mcp.jar app_process /system/bin com.minis.VdMcpServer 8765
 *
 * Architecture:
 *   - Main process stays UID 0: serves MCP HTTP on 127.0.0.1:8765/mcp and runs android_shell / am / input.
 *   - Child daemon (--display-daemon) drops to UID 1000: owns ColorOS-safe hidden VirtualDisplay + ImageReader.
 */
public final class VdMcpServer {

    private static final int VD_W = 720;
    private static final int VD_H = 1280;
    private static final int VD_DPI = 240;
    private static final int FLAG_DESTROY_ON_REMOVAL = 1 << 8;

    private static final Pattern DANGEROUS_CMD = Pattern.compile(
            "(^|[;&|\\s])(rm\\s+-[a-zA-Z]*r[a-zA-Z]*f\\s+/(\\s|$|\\*)|mkfs|dd\\s+.*of=/dev/block|reboot|shutdown|poweroff|flash_image|fastboot)(\\s|$|;|\\|)",
            Pattern.CASE_INSENSITIVE);

    private static final String SESSION_ID = UUID.randomUUID().toString();
    private static final Object VD_LOCK = new Object();
    private static int vdPort = -1;
    private static int vdDisplayId = -1;

    public static void main(String[] args) throws Exception {
        if (args.length >= 2 && "--display-daemon".equals(args[0])) {
            runDisplayDaemon(Integer.parseInt(args[1]));
            return;
        }
        int port = args.length >= 1 ? Integer.parseInt(args[0]) : 8765;
        runMcpServer(port);
    }

    // ======================== MODE 1: UID 1000 VIRTUAL DISPLAY DAEMON ========================

    private static final Object READER_LOCK = new Object();
    private static volatile long lastActivity = System.currentTimeMillis();
    private static volatile byte[] cachedJpeg = null;

    private static void runDisplayDaemon(int port) {
        try {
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
            ImageReader reader = ImageReader.newInstance(VD_W, VD_H, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(r -> {
                synchronized (READER_LOCK) {
                    byte[] jpg = grabJpeg(r);
                    if (jpg != null) cachedJpeg = jpg;
                }
            }, new Handler(ht.getLooper()));

            DisplayManager dm = (DisplayManager) sysCtx.getSystemService(Context.DISPLAY_SERVICE);
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | FLAG_DESTROY_ON_REMOVAL;
            VirtualDisplay vd = dm.createVirtualDisplay(
                    "minis_mcp_vd", VD_W, VD_H, VD_DPI, reader.getSurface(), flags);
            int displayId = vd.getDisplay().getDisplayId();

            ServerSocket server = new ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"));

            // 5-minute idle watchdog (safe under Android 13 hidepid=2)
            new Thread(() -> {
                while (true) {
                    try { Thread.sleep(15_000); } catch (InterruptedException ignored) {}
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
                                byte[] fresh = grabJpeg(reader);
                                if (fresh != null) cachedJpeg = fresh;
                                jpg = cachedJpeg;
                            }
                            out.println(jpg != null
                                    ? ("OK:" + Base64.encodeToString(jpg, Base64.NO_WRAP))
                                    : "ERR:no_frame");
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

    private static byte[] grabJpeg(ImageReader reader) {
        try (Image img = reader.acquireLatestImage()) {
            if (img == null) return null;
            Image.Plane p = img.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            int ps = p.getPixelStride();
            int rs = p.getRowStride();
            int pad = rs - ps * VD_W;
            Bitmap full = Bitmap.createBitmap(VD_W + pad / ps, VD_H, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buf);
            Bitmap bmp = pad > 0 ? Bitmap.createBitmap(full, 0, 0, VD_W, VD_H) : full;
            if (bmp != full) full.recycle();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 72, baos);
            bmp.recycle();
            return baos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ======================== MODE 2: UID 0 MCP STREAMABLE HTTP SERVER ========================

    private static void runMcpServer(int port) throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        ServerSocket server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
        System.out.println("[minis-mcp] listening on http://127.0.0.1:" + port + "/mcp");
        while (true) {
            Socket client = server.accept();
            pool.execute(() -> handleHttp(client));
        }
    }

    private static void handleHttp(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(30_000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String path = parts[1].split("\\?")[0];

            int contentLength = 0;
            String header;
            while ((header = readLine(in)) != null && !header.isEmpty()) {
                int colon = header.indexOf(':');
                if (colon > 0 && header.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                    contentLength = Integer.parseInt(header.substring(colon + 1).trim());
                }
            }

            if ("GET".equals(method) && "/health".equals(path)) {
                writeHttp(out, 200, "OK", "{\"ok\":true,\"displayId\":" + vdDisplayId + "}");
                return;
            }
            if ("DELETE".equals(method) && "/mcp".equals(path)) {
                writeHttp(out, 200, "OK", "{}");
                return;
            }
            if (!"POST".equals(method) || !"/mcp".equals(path)) {
                writeHttp(out, 404, "Not Found", "{\"error\":\"not_found\"}");
                return;
            }

            byte[] bodyBytes = new byte[contentLength];
            int off = 0;
            while (off < contentLength) {
                int r = in.read(bodyBytes, off, contentLength - off);
                if (r < 0) break;
                off += r;
            }
            String body = new String(bodyBytes, 0, off, StandardCharsets.UTF_8).trim();
            JSONObject req = new JSONObject(body);
            Object id = req.has("id") ? req.get("id") : null;
            String rpcMethod = req.optString("method", "");
            JSONObject params = req.optJSONObject("params");
            if (params == null) params = new JSONObject();

            // JSON-RPC notifications (no id) -> 202 Accepted
            if (id == null || rpcMethod.startsWith("notifications/")) {
                writeHttp(out, 202, "Accepted", "");
                return;
            }

            JSONObject resp = new JSONObject().put("jsonrpc", "2.0").put("id", id);
            try {
                switch (rpcMethod) {
                    case "initialize":
                        resp.put("result", new JSONObject()
                                .put("protocolVersion", "2025-03-26")
                                .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                                .put("serverInfo", new JSONObject()
                                        .put("name", "minis-android")
                                        .put("version", "1.0.0")));
                        break;
                    case "ping":
                        resp.put("result", new JSONObject());
                        break;
                    case "tools/list":
                        resp.put("result", new JSONObject().put("tools", buildToolsList()));
                        break;
                    case "tools/call":
                        resp.put("result", handleToolCall(
                                params.optString("name", ""),
                                params.optJSONObject("arguments")));
                        break;
                    default:
                        resp.put("error", new JSONObject()
                                .put("code", -32601)
                                .put("message", "Method not found: " + rpcMethod));
                }
            } catch (Throwable t) {
                resp.put("error", new JSONObject()
                        .put("code", -32000)
                        .put("message", t.getMessage() != null ? t.getMessage() : t.toString()));
            }
            writeHttp(out, 200, "OK", resp.toString());
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject handleToolCall(String name, JSONObject args) throws Exception {
        if (args == null) args = new JSONObject();
        JSONArray content = new JSONArray();
        boolean isError = false;

        if ("android_shell".equals(name)) {
            String cmd = optStrFlex(args, "command", "");
            if (cmd.trim().isEmpty()) {
                content.put(textBlock("command is empty"));
                isError = true;
            } else if (DANGEROUS_CMD.matcher(cmd).find()) {
                content.put(textBlock("Blocked dangerous command: " + cmd));
                isError = true;
            } else {
                int timeout = Math.min(60, Math.max(3, optIntFlex(args, "timeout_sec", 20)));
                content.put(textBlock(execHost(cmd, timeout)));
            }
        } else if ("android_screen".equals(name)) {
            String action = optStrFlex(args, "action", "screenshot").toLowerCase();
            boolean needShot = true;
            String msg;
            switch (action) {
                case "launch": {
                    int id = ensureDisplay();
                    String pkg = optStrFlex(args, "package_name", "");
                    String comp = execHost("cmd package resolve-activity --brief " + pkg + " | tail -n 1", 5).trim();
                    if (comp.isEmpty() || !comp.contains("/")) {
                        msg = "Failed to resolve launcher for " + pkg + ": " + comp;
                        isError = true;
                        needShot = false;
                    } else {
                        String r = execHost("am start --user 0 --display " + id + " -f 0x18000000 -n " + comp, 10);
                        Thread.sleep(1000);
                        msg = "Launched " + comp + " on display " + id + ": " + r;
                    }
                    break;
                }
                case "tap": {
                    int id = ensureDisplay();
                    int x = optIntFlex(args, "x", 360);
                    int y = optIntFlex(args, "y", 640);
                    msg = execHost("input -d " + id + " tap " + x + " " + y, 5);
                    Thread.sleep(600);
                    break;
                }
                case "swipe": {
                    int id = ensureDisplay();
                    int x1 = optIntFlex(args, "x", 360), y1 = optIntFlex(args, "y", 900);
                    int x2 = optIntFlex(args, "to_x", 360), y2 = optIntFlex(args, "to_y", 300);
                    int ms = Math.max(50, optIntFlex(args, "duration_ms", 300));
                    msg = execHost("input -d " + id + " swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + ms, 5);
                    Thread.sleep(600);
                    break;
                }
                case "type": {
                    int id = ensureDisplay();
                    String text = optStrFlex(args, "text", "").replace("'", "'\\''").replace(" ", "%s");
                    msg = execHost("input -d " + id + " text '" + text + "'", 5);
                    Thread.sleep(400);
                    break;
                }
                case "back": {
                    int id = ensureDisplay();
                    msg = execHost("input -d " + id + " keyevent 4", 5);
                    Thread.sleep(500);
                    break;
                }
                case "enter": {
                    int id = ensureDisplay();
                    msg = execHost("input -d " + id + " keyevent 66", 5);
                    Thread.sleep(500);
                    break;
                }
                case "close": {
                    closeDisplay();
                    msg = "VirtualDisplay closed";
                    needShot = false;
                    break;
                }
                case "screenshot":
                default:
                    ensureDisplay();
                    msg = "Captured 720x1280 VirtualDisplay screenshot (display " + vdDisplayId + ")";
                    break;
            }
            content.put(textBlock(msg));
            if (needShot) {
                String b64 = takeScreenshot();
                if (b64 != null) {
                    content.put(new JSONObject()
                            .put("type", "image")
                            .put("data", b64)
                            .put("mimeType", "image/jpeg"));
                }
            }
        } else {
            content.put(textBlock("Unknown tool: " + name));
            isError = true;
        }
        return new JSONObject().put("content", content).put("isError", isError);
    }

    // ======================== VIRTUAL DISPLAY CLIENT & HOST EXEC ========================

    private static int ensureDisplay() throws Exception {
        synchronized (VD_LOCK) {
            if (vdPort > 0 && vdDisplayId > 0 && "PONG".equals(sendVd("PING"))) {
                return vdDisplayId;
            }
            try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                vdPort = tmp.getLocalPort();
            }
            String cp = System.getProperty("java.class.path");
            new ProcessBuilder("/system/bin/sh", "-c",
                    "CLASSPATH=" + cp + " app_process /system/bin " + VdMcpServer.class.getName()
                            + " --display-daemon " + vdPort + " >/dev/null 2>&1 &").start();

            for (int i = 0; i < 30; i++) {
                Thread.sleep(250);
                String res = sendVd("ID");
                if (res != null && res.startsWith("ID:")) {
                    vdDisplayId = Integer.parseInt(res.substring(3).trim());
                    return vdDisplayId;
                }
            }
            throw new IllegalStateException("VirtualDisplay daemon startup timed out");
        }
    }

    private static String takeScreenshot() throws Exception {
        for (int i = 0; i < 6; i++) {
            String res = sendVd("SHOT");
            if (res != null && res.startsWith("OK:")) return res.substring(3);
            Thread.sleep(300);
        }
        return null;
    }

    private static void closeDisplay() {
        synchronized (VD_LOCK) {
            if (vdPort > 0) sendVd("STOP");
            vdPort = -1;
            vdDisplayId = -1;
        }
    }

    private static String sendVd(String cmd) {
        try (Socket s = new Socket("127.0.0.1", vdPort)) {
            s.setSoTimeout(4000);
            PrintWriter out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out.println(cmd);
            return in.readLine();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String execHost(String cmd, int timeoutSec) {
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            Thread t = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (out.length() < 16_000) out.append(line).append('\n');
                    }
                } catch (Throwable ignored) {
                }
            });
            t.start();
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "[timeout " + timeoutSec + "s]\n" + out.toString().trim();
            }
            t.join(500);
            int code = p.exitValue();
            String s = out.toString().trim();
            return code == 0 ? (s.isEmpty() ? "(ok)" : s) : "[exit " + code + "] " + s;
        } catch (Throwable e) {
            return "[exec error] " + e.getMessage();
        }
    }

    // ======================== HELPERS ========================

    private static JSONArray buildToolsList() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(new JSONObject()
                .put("name", "android_screen")
                .put("description", "Operate an Android app on a 720x1280 hidden VirtualDisplay and return a JPEG screenshot")
                .put("inputSchema", new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("action", prop("string", "launch|screenshot|tap|swipe|type|back|enter|close"))
                                .put("package_name", prop("string", "Android package name for launch"))
                                .put("x", prop("integer", "X coordinate (0-720)"))
                                .put("y", prop("integer", "Y coordinate (0-1280)"))
                                .put("to_x", prop("integer", "Swipe target X"))
                                .put("to_y", prop("integer", "Swipe target Y"))
                                .put("duration_ms", prop("integer", "Swipe duration ms"))
                                .put("text", prop("string", "ASCII text to type")))
                        .put("required", new JSONArray().put("action"))));

        tools.put(new JSONObject()
                .put("name", "android_shell")
                .put("description", "Run an Android host Root command (pm, am, dumpsys, settings, etc.)")
                .put("inputSchema", new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("command", prop("string", "Android host shell command"))
                                .put("timeout_sec", prop("integer", "Timeout in seconds (default 20)")))
                        .put("required", new JSONArray().put("command"))));
        return tools;
    }

    private static JSONObject prop(String type, String desc) throws Exception {
        return new JSONObject().put("type", type).put("description", desc);
    }

    private static JSONObject textBlock(String text) throws Exception {
        return new JSONObject().put("type", "text").put("text", text == null ? "" : text);
    }

    private static void writeHttp(OutputStream out, int code, String reason, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Mcp-Session-Id: " + SESSION_ID + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.UTF_8));
        if (bytes.length > 0) out.write(bytes);
        out.flush();
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        return (b == -1 && baos.size() == 0) ? null : baos.toString(StandardCharsets.UTF_8);
    }

    private static int optIntFlex(JSONObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return def;
        Object v = obj.opt(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof JSONArray && ((JSONArray) v).length() > 0) {
            v = ((JSONArray) v).opt(0);
            if (v instanceof Number) return ((Number) v).intValue();
        }
        if (v != null) {
            String s = v.toString().replaceAll("[\\[\\]\\s\"']", "");
            int c = s.indexOf(',');
            if (c > 0) s = s.substring(0, c);
            try { return (int) Math.round(Double.parseDouble(s)); } catch (Exception ignored) {}
        }
        return def;
    }

    private static String optStrFlex(JSONObject obj, String key, String def) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return def;
        Object v = obj.opt(key);
        if (v instanceof JSONArray && ((JSONArray) v).length() > 0) v = ((JSONArray) v).opt(0);
        return v == null ? def : v.toString();
    }
}
