package com.minis;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Looper;
import android.system.Os;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ultra-minimal headless Android Main-Screen MCP Server (Streamable HTTP JSON-RPC 2.0).
 * Supports UTF-8 Chinese/English input (via UID 1000 ClipboardManager + KEYCODE_PASTE),
 * exact UI coordinate extraction (via uiautomator dump), JPEG screenshots, and reliable sleep.
 *
 * Launch on rooted Android:
 *   CLASSPATH=/data/local/minis/android-mcp.jar app_process /system/bin com.minis.AndroidMcp 8765
 */
public final class AndroidMcp {

    private static final Pattern DANGEROUS_CMD = Pattern.compile(
            "(^|[;&|\\s])(rm\\s+-[a-zA-Z]*r[a-zA-Z]*f\\s+/(\\s|$|\\*)|mkfs|dd\\s+.*of=/dev/block|reboot|shutdown|poweroff|flash_image|fastboot)(\\s|$|;|\\|)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern NODE_PATTERN = Pattern.compile("<node\\s+([^>]+?)/?>");
    private static final Pattern BOUNDS_PATTERN = Pattern.compile("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]");

    private static final String SESSION_ID = UUID.randomUUID().toString();
    private static String authToken = "";

    public static void main(String[] args) throws Exception {
        if (args.length >= 2 && "--set-clip".equals(args[0])) {
            setClipboardUid1000(new String(Base64.decode(args[1], Base64.DEFAULT), StandardCharsets.UTF_8));
            return;
        }
        int port = args.length >= 1 ? Integer.parseInt(args[0]) : 8765;
        authToken = args.length >= 2 ? args[1] : System.getenv("MCP_TOKEN");
        if (authToken == null) authToken = "";
        ExecutorService pool = Executors.newCachedThreadPool();
        ServerSocket server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
        System.out.println("[minis-mcp] listening on http://127.0.0.1:" + port + "/mcp (auth=" + (!authToken.isEmpty()) + ")");
        while (true) {
            Socket client = server.accept();
            pool.execute(() -> handleHttp(client));
        }
    }

    /** Drops to UID 1000 so ActivityThread.systemMain().getSystemContext() can write system clipboard (UTF-8). */
    private static void setClipboardUid1000(String text) {
        try {
            try {
                Os.setgid(1000);
                Os.setuid(1000);
            } catch (Throwable ignored) {}
            Looper.prepareMainLooper();
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);
            ClipboardManager cm = (ClipboardManager) sysCtx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("minis", text));
            System.out.println("CLIP_OK");
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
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
            String rawUri = parts[1];
            String path = rawUri.split("\\?")[0];
            String query = rawUri.contains("?") ? rawUri.substring(rawUri.indexOf('?') + 1) : "";

            int contentLength = 0;
            String authHeader = "";
            String header;
            while ((header = readLine(in)) != null && !header.isEmpty()) {
                int colon = header.indexOf(':');
                if (colon > 0) {
                    String hk = header.substring(0, colon).trim();
                    String hv = header.substring(colon + 1).trim();
                    if (hk.equalsIgnoreCase("Content-Length")) contentLength = Integer.parseInt(hv);
                    else if (hk.equalsIgnoreCase("Authorization")) authHeader = hv;
                }
            }

            if ("OPTIONS".equals(method)) {
                writeHttp(out, 204, "No Content", "");
                return;
            }
            if ("GET".equals(method) && "/health".equals(path)) {
                writeHttp(out, 200, "OK", "{\"ok\":true,\"mode\":\"main_screen\",\"version\":\"2.2.0\",\"auth\":" + (!authToken.isEmpty()) + "}");
                return;
            }
            if (!authToken.isEmpty() && !isAuthorized(authHeader, query)) {
                writeHttp(out, 401, "Unauthorized", "{\"error\":\"unauthorized\"}");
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
            JSONObject req = new JSONObject(new String(bodyBytes, 0, off, StandardCharsets.UTF_8).trim());
            Object id = req.has("id") ? req.get("id") : null;
            String rpcMethod = req.optString("method", "");
            JSONObject params = req.optJSONObject("params");
            if (params == null) params = new JSONObject();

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
                                        .put("version", "2.1.0")));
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
                content.put(textBlock(execText(cmd, timeout)));
            }
        } else if ("android_screen".equals(name)) {
            String action = optStrFlex(args, "action", "screenshot").toLowerCase();
            boolean needShot = true;
            String msg;

            if (!"sleep".equals(action)) ensureScreenOn();

            switch (action) {
                case "launch": {
                    String pkg = optStrFlex(args, "package_name", "");
                    String comp = execText("cmd package resolve-activity --brief " + pkg + " | tail -n 1", 5).trim();
                    if (comp.isEmpty() || !comp.contains("/")) {
                        msg = "Failed to resolve launcher for " + pkg + ": " + comp;
                        isError = true;
                        needShot = false;
                    } else {
                        msg = execText("am start --user 0 -n " + comp, 10);
                        Thread.sleep(1000);
                    }
                    break;
                }
                case "tap":
                    msg = execText("input tap " + optIntFlex(args, "x", 540) + " " + optIntFlex(args, "y", 1200), 5);
                    Thread.sleep(600);
                    break;
                case "swipe":
                    msg = execText("input swipe "
                            + optIntFlex(args, "x", 540) + " " + optIntFlex(args, "y", 1600) + " "
                            + optIntFlex(args, "to_x", 540) + " " + optIntFlex(args, "to_y", 600) + " "
                            + Math.max(50, optIntFlex(args, "duration_ms", 300)), 5);
                    Thread.sleep(600);
                    break;
                case "type": {
                    String text = optStrFlex(args, "text", "");
                    msg = typeUtf8ViaClipboard(text);
                    Thread.sleep(500);
                    break;
                }
                case "ui_tree":
                    msg = dumpUiTree();
                    needShot = false;
                    break;
                case "back":
                    msg = execText("input keyevent 4", 5);
                    Thread.sleep(500);
                    break;
                case "home":
                    msg = execText("input keyevent 3", 5);
                    Thread.sleep(500);
                    break;
                case "enter":
                    msg = execText("input keyevent 66", 5);
                    Thread.sleep(500);
                    break;
                case "sleep":
                    msg = turnScreenOff();
                    needShot = false;
                    break;
                case "screenshot":
                default:
                    msg = "Captured main screen (" + execText("wm size", 3).trim() + ")";
                    break;
            }
            content.put(textBlock(msg));
            if (needShot) {
                String b64 = captureJpegBase64();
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

    /** Sets UTF-8 text into Android clipboard via UID 1000 helper, then sends KEYCODE_PASTE (279). */
    private static String typeUtf8ViaClipboard(String text) {
        if (text == null || text.isEmpty()) return "text is empty";
        String cp = System.getProperty("java.class.path");
        String b64 = Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String clipRes = execText("CLASSPATH=" + cp + " app_process /system/bin "
                + AndroidMcp.class.getName() + " --set-clip " + b64, 8);
        if (!clipRes.contains("CLIP_OK")) {
            return "Clipboard write failed: " + clipRes;
        }
        String pasteRes = execText("input keyevent 279", 5);
        return "Pasted UTF-8 text (" + text.length() + " chars): " + pasteRes;
    }

    /** Dumps current UI hierarchy via uiautomator and extracts compact [class/text/desc @ (cx,cy)] lines. */
    private static String dumpUiTree() {
        String dumpRes = execText("uiautomator dump /data/local/tmp/ui.xml", 10);
        File f = new File("/data/local/tmp/ui.xml");
        if (!f.exists()) return "uiautomator dump failed: " + dumpRes;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] data = new byte[(int) Math.min(f.length(), 512_000)];
            int n = fis.read(data);
            if (n <= 0) return "ui.xml empty";
            String xml = new String(data, 0, n, StandardCharsets.UTF_8);
            StringBuilder sb = new StringBuilder();
            Matcher m = NODE_PATTERN.matcher(xml);
            int count = 0;
            while (m.find() && count < 120) {
                String attrs = m.group(1);
                String text = xmlAttr(attrs, "text");
                String desc = xmlAttr(attrs, "content-desc");
                String cls = xmlAttr(attrs, "class");
                String id = xmlAttr(attrs, "resource-id");
                boolean clickable = "true".equals(xmlAttr(attrs, "clickable"));
                boolean editable = cls.contains("EditText");
                if (text.isEmpty() && desc.isEmpty() && !editable && !(clickable && !id.isEmpty())) continue;

                String bounds = xmlAttr(attrs, "bounds");
                Matcher bm = BOUNDS_PATTERN.matcher(bounds);
                if (!bm.find()) continue;
                int x1 = Integer.parseInt(bm.group(1)), y1 = Integer.parseInt(bm.group(2));
                int x2 = Integer.parseInt(bm.group(3)), y2 = Integer.parseInt(bm.group(4));
                if (x2 <= x1 || y2 <= y1) continue;
                int cx = (x1 + x2) / 2, cy = (y1 + y2) / 2;

                String shortCls = cls.contains(".") ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
                String shortId = id.contains("/") ? id.substring(id.lastIndexOf('/') + 1) : id;
                sb.append('[').append(shortCls).append(']');
                if (!text.isEmpty()) sb.append(" \"").append(text).append('"');
                if (!desc.isEmpty() && !desc.equals(text)) sb.append(" desc=\"").append(desc).append('"');
                if (!shortId.isEmpty()) sb.append(" id=").append(shortId);
                if (clickable) sb.append(" clickable");
                sb.append(" @ (").append(cx).append(',').append(cy).append(")\n");
                count++;
            }
            return sb.length() > 0 ? sb.toString().trim() : "(no interactive UI nodes found)";
        } catch (Throwable t) {
            return "Failed to parse ui.xml: " + t.getMessage();
        }
    }

    private static String xmlAttr(String attrs, String name) {
        String key = name + "=\"";
        int idx = attrs.indexOf(key);
        if (idx < 0) return "";
        int start = idx + key.length();
        int end = attrs.indexOf('"', start);
        if (end < 0) return "";
        return attrs.substring(start, end)
                .replace("&quot;", "\"")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">");
    }

    private static void ensureScreenOn() {
        String wake = execText("dumpsys power | grep -m1 mWakefulness=", 3);
        if (!wake.contains("Awake")) {
            execText("input keyevent 224 && wm dismiss-keyguard && settings put system screen_brightness 1", 5);
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
        }
    }

    private static String turnScreenOff() {
        execText("input keyevent 223", 5);
        try { Thread.sleep(300); } catch (InterruptedException ignored) {}
        String wake = execText("dumpsys power | grep -m1 mWakefulness=", 3);
        if (wake.contains("Awake")) {
            execText("input keyevent 26", 5);
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            wake = execText("dumpsys power | grep -m1 mWakefulness=", 3);
        }
        return "Screen off (" + wake.trim() + ")";
    }

    private static String captureJpegBase64() {
        try {
            Process p = new ProcessBuilder("/system/bin/screencap", "-p").start();
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            try (InputStream is = p.getInputStream()) {
                while ((n = is.read(buf)) > 0) raw.write(buf, 0, n);
            }
            p.waitFor(8, TimeUnit.SECONDS);
            byte[] png = raw.toByteArray();
            if (png.length < 100) return null;

            Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (bmp == null) return null;
            int w = bmp.getWidth(), h = bmp.getHeight();
            Bitmap outBmp = bmp;
            if (h > 1280) {
                int nw = Math.round(w * (1280f / h));
                outBmp = Bitmap.createScaledBitmap(bmp, nw, 1280, true);
                bmp.recycle();
            }
            ByteArrayOutputStream jpg = new ByteArrayOutputStream();
            outBmp.compress(Bitmap.CompressFormat.JPEG, 70, jpg);
            outBmp.recycle();
            return Base64.encodeToString(jpg.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String execText(String cmd, int timeoutSec) {
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            Thread t = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (out.length() < 16_000) out.append(line).append('\n');
                    }
                } catch (Throwable ignored) {}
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

    private static JSONArray buildToolsList() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(new JSONObject()
                .put("name", "android_screen")
                .put("description", "Operate the Android main screen (UTF-8 Chinese/English type via clipboard paste, exact UI coordinates via ui_tree, JPEG screenshot, auto-wake & sleep)")
                .put("inputSchema", new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("action", prop("string", "launch|screenshot|ui_tree|tap|swipe|type|back|home|enter|sleep"))
                                .put("package_name", prop("string", "Android package name for launch"))
                                .put("x", prop("integer", "Screen X coordinate (physical px from wm size or ui_tree)"))
                                .put("y", prop("integer", "Screen Y coordinate (physical px from wm size or ui_tree)"))
                                .put("to_x", prop("integer", "Swipe target X"))
                                .put("to_y", prop("integer", "Swipe target Y"))
                                .put("duration_ms", prop("integer", "Swipe duration ms"))
                                .put("text", prop("string", "UTF-8 text (Chinese/English/emoji) to paste into focused input")))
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

    private static boolean isAuthorized(String authHeader, String query) {
        if (authHeader != null && authHeader.equals("Bearer " + authToken)) return true;
        if (query != null && !query.isEmpty()) {
            for (String kv : query.split("&")) {
                if (kv.equals("token=" + authToken)) return true;
            }
        }
        return false;
    }

    private static void writeHttp(OutputStream out, int code, String reason, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Headers: Content-Type, Authorization, Mcp-Session-Id\r\n"
                + "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n"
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
