package com.minis;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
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
import java.util.regex.Pattern;

/**
 * Ultra-minimal headless Android Main-Screen MCP Server (Streamable HTTP JSON-RPC 2.0).
 * Zero VirtualDisplay, zero hidden APIs, zero third-party dependencies.
 *
 * Launch on rooted Android:
 *   CLASSPATH=/data/local/minis/android-mcp.jar app_process /system/bin com.minis.AndroidMcp 8765
 */
public final class AndroidMcp {

    private static final Pattern DANGEROUS_CMD = Pattern.compile(
            "(^|[;&|\\s])(rm\\s+-[a-zA-Z]*r[a-zA-Z]*f\\s+/(\\s|$|\\*)|mkfs|dd\\s+.*of=/dev/block|reboot|shutdown|poweroff|flash_image|fastboot)(\\s|$|;|\\|)",
            Pattern.CASE_INSENSITIVE);

    private static final String SESSION_ID = UUID.randomUUID().toString();

    public static void main(String[] args) throws Exception {
        int port = args.length >= 1 ? Integer.parseInt(args[0]) : 8765;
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
                writeHttp(out, 200, "OK", "{\"ok\":true,\"mode\":\"main_screen\"}");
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
                                        .put("version", "2.0.0")));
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
                    String text = optStrFlex(args, "text", "").replace("'", "'\\''").replace(" ", "%s");
                    msg = execText("input text '" + text + "'", 5);
                    Thread.sleep(400);
                    break;
                }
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
                    msg = execText("input keyevent 223", 5);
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

    private static void ensureScreenOn() {
        String wake = execText("dumpsys power | grep -m1 mWakefulness=", 3);
        if (!wake.contains("Awake")) {
            execText("input keyevent 224 && wm dismiss-keyguard && settings put system screen_brightness 1", 5);
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
        }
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
                .put("description", "Operate the Android main screen (auto-wakes at min brightness, returns JPEG screenshot; call sleep when done)")
                .put("inputSchema", new JSONObject()
                        .put("type", "object")
                        .put("properties", new JSONObject()
                                .put("action", prop("string", "launch|screenshot|tap|swipe|type|back|home|enter|sleep"))
                                .put("package_name", prop("string", "Android package name for launch"))
                                .put("x", prop("integer", "Screen X coordinate (physical px from wm size)"))
                                .put("y", prop("integer", "Screen Y coordinate (physical px from wm size)"))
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
