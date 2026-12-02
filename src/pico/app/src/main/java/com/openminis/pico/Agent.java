package com.openminis.pico;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agent loop + 3 orthogonal tools (shell, screen, schedule) + multi-session JSON persistence.
 */
public final class Agent {

    private static final int MAX_STEPS = 25;
    private static final String SYSTEM_PROMPT =
            "You are Minis Pico, an Android Root agent. "
            + "You have 3 tools: shell (Root bash), screen (720x1280 hidden VirtualDisplay with visual screenshots), "
            + "and schedule (AlarmManager delayed tasks). "
            + "All UI actions run strictly on the hidden VirtualDisplay (720x1280); never ask the user to manually switch apps. "
            + "Be concise and reply in the user's language.";

    public static final class Msg {
        public String role;      // user, assistant, tool
        public String content;
        public String reasoning;
        public String toolName;

        public Msg(String role, String content, String reasoning, String toolName) {
            this.role = role;
            this.content = content == null ? "" : content;
            this.reasoning = reasoning == null ? "" : reasoning;
            this.toolName = toolName == null ? "" : toolName;
        }
    }

    public static final class Session {
        public String id;
        public String title;
        public String effort; // defaults to MAX
        public long updatedAt;
        public final List<Msg> messages = new ArrayList<>();
    }

    public interface Callback {
        void onStreamReasoning(String fullReasoning);
        void onStreamContent(String fullContent);
        void onToolStatus(String status);
        void onMessageAdded(Msg msg);
        void onError(String err);
        void onDone();
    }

    // ======================== MULTI-SESSION STORE ========================

    private static File sessionsDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "sessions");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static Session newSession() {
        Session s = new Session();
        s.id = String.valueOf(System.currentTimeMillis());
        s.title = "新对话";
        s.effort = "MAX";
        s.updatedAt = System.currentTimeMillis();
        return s;
    }

    public static List<Session> listSessions(Context ctx) {
        File[] files = sessionsDir(ctx).listFiles((d, n) -> n.endsWith(".json"));
        List<Session> list = new ArrayList<>();
        if (files == null) return list;
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : files) {
            Session s = loadSession(ctx, f.getName().replace(".json", ""));
            if (s != null) list.add(s);
        }
        return list;
    }

    public static Session loadSession(Context ctx, String id) {
        File f = new File(sessionsDir(ctx), id + ".json");
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int read = fis.read(buf);
            if (read <= 0) return null;
            JSONObject obj = new JSONObject(new String(buf, 0, read, StandardCharsets.UTF_8));
            Session s = new Session();
            s.id = obj.optString("id", id);
            s.title = obj.optString("title", "新对话");
            s.effort = obj.optString("effort", "MAX");
            s.updatedAt = obj.optLong("updatedAt", f.lastModified());
            JSONArray arr = obj.optJSONArray("messages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject m = arr.optJSONObject(i);
                    if (m != null) {
                        s.messages.add(new Msg(
                                m.optString("role", "user"),
                                m.optString("content", ""),
                                m.optString("reasoning", ""),
                                m.optString("toolName", "")));
                    }
                }
            }
            return s;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void saveSession(Context ctx, Session s) {
        s.updatedAt = System.currentTimeMillis();
        try {
            JSONObject obj = new JSONObject();
            obj.put("id", s.id);
            obj.put("title", s.title);
            obj.put("effort", s.effort == null ? "MAX" : s.effort);
            obj.put("updatedAt", s.updatedAt);
            JSONArray arr = new JSONArray();
            for (Msg m : s.messages) {
                arr.put(new JSONObject()
                        .put("role", m.role)
                        .put("content", m.content)
                        .put("reasoning", m.reasoning)
                        .put("toolName", m.toolName));
            }
            obj.put("messages", arr);
            File f = new File(sessionsDir(ctx), s.id + ".json");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    public static void deleteSession(Context ctx, String id) {
        new File(sessionsDir(ctx), id + ".json").delete();
    }

    // ======================== AGENT LOOP ========================

    public static void run(Context ctx, Session session, String prompt, AtomicBoolean cancelled, Callback cb) {
        try {
            if (session.messages.isEmpty()) {
                session.title = prompt.length() > 18 ? prompt.substring(0, 18) + "…" : prompt;
            }
            Msg userMsg = new Msg("user", prompt, "", "");
            session.messages.add(userMsg);
            saveSession(ctx, session);

            Llm.Config cfg = Llm.Config.load(ctx);
            JSONArray wire = buildInitialWire(session);
            JSONArray tools = buildToolsSchema();

            for (int step = 0; step < MAX_STEPS && !cancelled.get(); step++) {
                StringBuilder curReason = new StringBuilder();
                StringBuilder curContent = new StringBuilder();

                Llm.Response resp = Llm.streamChat(cfg, wire, tools, session.effort, cancelled, new Llm.Listener() {
                    @Override public void onReasoning(String d) {
                        curReason.append(d);
                        cb.onStreamReasoning(curReason.toString());
                    }
                    @Override public void onContent(String d) {
                        curContent.append(d);
                        cb.onStreamContent(curContent.toString());
                    }
                });

                if (cancelled.get()) break;

                if (resp.toolCalls.isEmpty()) {
                    Msg aMsg = new Msg("assistant", resp.content, resp.reasoning, "");
                    session.messages.add(aMsg);
                    saveSession(ctx, session);
                    cb.onMessageAdded(aMsg);
                    break;
                }

                // Append assistant message with tool_calls to wire
                JSONObject assistantWire = new JSONObject().put("role", "assistant");
                if (!resp.content.isEmpty()) assistantWire.put("content", resp.content);
                JSONArray tcArr = new JSONArray();
                for (Llm.ToolCall tc : resp.toolCalls) {
                    String tcId = (tc.id == null || tc.id.isEmpty()) ? ("call_" + step + "_" + tcArr.length()) : tc.id;
                    tc.id = tcId;
                    tcArr.put(new JSONObject()
                            .put("id", tcId)
                            .put("type", "function")
                            .put("function", new JSONObject()
                                    .put("name", tc.name)
                                    .put("arguments", tc.args.toString())));
                }
                assistantWire.put("tool_calls", tcArr);
                wire.put(assistantWire);

                if (!resp.content.isEmpty() || !resp.reasoning.isEmpty()) {
                    Msg interim = new Msg("assistant", resp.content, resp.reasoning, "");
                    session.messages.add(interim);
                    cb.onMessageAdded(interim);
                }

                String latestImageB64 = null;
                for (Llm.ToolCall tc : resp.toolCalls) {
                    if (cancelled.get()) break;
                    cb.onToolStatus("执行工具: " + tc.name + " ...");
                    ToolResult tr = execTool(ctx, tc.name, tc.args.toString());
                    if (tr.imageBase64 != null) latestImageB64 = tr.imageBase64;

                    wire.put(new JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", tc.id)
                            .put("content", tr.text));

                    Msg tMsg = new Msg("tool", tr.text, "", tc.name);
                    session.messages.add(tMsg);
                    cb.onMessageAdded(tMsg);
                }

                // Attach latest virtual display screenshot as a vision turn for multimodal models
                if (latestImageB64 != null) {
                    JSONArray parts = new JSONArray()
                            .put(new JSONObject().put("type", "text").put("text", "当前 720x1280 虚拟屏截图："))
                            .put(new JSONObject().put("type", "image_url").put("image_url",
                                    new JSONObject().put("url", "data:image/jpeg;base64," + latestImageB64)));
                    wire.put(new JSONObject().put("role", "user").put("content", parts));
                }
                saveSession(ctx, session);
            }
        } catch (Throwable t) {
            cb.onError(t.getMessage() != null ? t.getMessage() : t.toString());
        } finally {
            cb.onDone();
        }
    }

    private static JSONArray buildInitialWire(Session s) throws Exception {
        JSONArray wire = new JSONArray();
        wire.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
        int start = Math.max(0, s.messages.size() - 24);
        for (int i = start; i < s.messages.size(); i++) {
            Msg m = s.messages.get(i);
            if ("user".equals(m.role) || "assistant".equals(m.role)) {
                wire.put(new JSONObject().put("role", m.role).put("content", m.content));
            }
        }
        return wire;
    }

    // ======================== 3 ORTHOGONAL TOOLS ========================

    private static final class ToolResult {
        final String text;
        final String imageBase64;
        ToolResult(String text, String imageBase64) {
            this.text = text;
            this.imageBase64 = imageBase64;
        }
    }

    private static ToolResult execTool(Context ctx, String name, String rawArgs) {
        JSONObject args;
        try {
            args = (rawArgs == null || rawArgs.trim().isEmpty()) ? new JSONObject() : new JSONObject(rawArgs);
        } catch (Exception e) {
            return new ToolResult("参数 JSON 解析失败: " + e.getMessage(), null);
        }
        try {
            switch (name) {
                case "shell": {
                    String cmd = Llm.optStrFlex(args, "command", "");
                    String blocked = VirtualDisplay.checkShellGuard(cmd);
                    if (blocked != null) return new ToolResult(blocked, null);
                    int timeout = Math.min(60, Math.max(3, Llm.optIntFlex(args, "timeout_sec", 20)));
                    return new ToolResult(VirtualDisplay.execRoot(cmd, timeout), null);
                }
                case "screen": {
                    VirtualDisplay vd = VirtualDisplay.get(ctx);
                    String action = Llm.optStrFlex(args, "action", "screenshot").toLowerCase();
                    String res;
                    boolean needShot = true;
                    switch (action) {
                        case "launch":
                            res = vd.launchApp(Llm.optStrFlex(args, "package_name", ""));
                            break;
                        case "tap":
                            res = vd.tap(Llm.optIntFlex(args, "x", 360), Llm.optIntFlex(args, "y", 640));
                            Thread.sleep(600);
                            break;
                        case "swipe":
                            res = vd.swipe(
                                    Llm.optIntFlex(args, "x", 360), Llm.optIntFlex(args, "y", 900),
                                    Llm.optIntFlex(args, "to_x", 360), Llm.optIntFlex(args, "to_y", 300),
                                    Llm.optIntFlex(args, "duration_ms", 300));
                            Thread.sleep(600);
                            break;
                        case "type":
                            res = vd.typeText(Llm.optStrFlex(args, "text", ""));
                            Thread.sleep(400);
                            break;
                        case "back":
                            res = vd.keyEvent(4);
                            Thread.sleep(500);
                            break;
                        case "enter":
                            res = vd.keyEvent(66);
                            Thread.sleep(500);
                            break;
                        case "close":
                            vd.close();
                            res = "虚拟屏已关闭";
                            needShot = false;
                            break;
                        case "screenshot":
                        default:
                            res = "已截取虚拟屏画面 (720x1280)";
                            break;
                    }
                    String shot = needShot ? vd.screenshotBase64() : null;
                    return new ToolResult(res, shot);
                }
                case "schedule":
                    return new ToolResult(execSchedule(ctx, args), null);
                default:
                    return new ToolResult("未知工具: " + name, null);
            }
        } catch (Throwable t) {
            return new ToolResult("工具异常: " + t.getMessage(), null);
        }
    }

    private static String execSchedule(Context ctx, JSONObject args) {
        SharedPreferences sp = ctx.getSharedPreferences("minis_alarms", Context.MODE_PRIVATE);
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        String action = Llm.optStrFlex(args, "action", "list").toLowerCase();

        if ("add".equals(action)) {
            int delaySec = Math.max(5, Llm.optIntFlex(args, "delay_seconds", 60));
            String prompt = Llm.optStrFlex(args, "prompt", "");
            if (prompt.isEmpty()) return "prompt 不能为空";
            int id = (int) (System.currentTimeMillis() & 0x7FFFFFFF);
            long triggerAt = System.currentTimeMillis() + delaySec * 1000L;

            Intent i = new Intent(ctx, AgentService.AlarmReceiver.class)
                    .putExtra("task_id", id)
                    .putExtra("prompt", prompt);
            PendingIntent pi = PendingIntent.getBroadcast(
                    ctx, id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
            sp.edit().putString(String.valueOf(id), triggerAt + "|" + prompt).apply();
            return "已创建定时任务 #" + id + "（" + delaySec + " 秒后执行）：" + prompt;
        } else if ("cancel".equals(action)) {
            int id = Llm.optIntFlex(args, "task_id", -1);
            Intent i = new Intent(ctx, AgentService.AlarmReceiver.class);
            PendingIntent pi = PendingIntent.getBroadcast(
                    ctx, id, i, PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (pi != null) am.cancel(pi);
            sp.edit().remove(String.valueOf(id)).apply();
            return "已取消定时任务 #" + id;
        } else {
            Map<String, ?> all = sp.getAll();
            if (all.isEmpty()) return "当前无定时任务";
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                sb.append("#").append(e.getKey()).append(" -> ").append(e.getValue()).append('\n');
            }
            return sb.toString().trim();
        }
    }

    private static JSONArray buildToolsSchema() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(tool("shell", "Execute a Root shell command on Android", new JSONObject()
                .put("command", prop("string", "Bash command to run as root"))
                .put("timeout_sec", prop("integer", "Timeout seconds (default 20)")),
                Collections.singletonList("command")));

        tools.put(tool("screen", "Operate the 720x1280 hidden VirtualDisplay and capture screenshots", new JSONObject()
                .put("action", prop("string", "launch|screenshot|tap|swipe|type|back|enter|close"))
                .put("package_name", prop("string", "Android package name for launch"))
                .put("x", prop("integer", "X coordinate (0-720)"))
                .put("y", prop("integer", "Y coordinate (0-1280)"))
                .put("to_x", prop("integer", "Swipe target X"))
                .put("to_y", prop("integer", "Swipe target Y"))
                .put("duration_ms", prop("integer", "Swipe duration ms"))
                .put("text", prop("string", "Text for type action")),
                Collections.singletonList("action")));

        tools.put(tool("schedule", "Manage delayed AlarmManager tasks", new JSONObject()
                .put("action", prop("string", "add|list|cancel"))
                .put("delay_seconds", prop("integer", "Delay in seconds for add"))
                .put("prompt", prop("string", "Prompt to execute when alarm fires"))
                .put("task_id", prop("integer", "Task ID to cancel")),
                Collections.singletonList("action")));
        return tools;
    }

    private static JSONObject tool(String name, String desc, JSONObject props, List<String> req) throws Exception {
        return new JSONObject()
                .put("type", "function")
                .put("function", new JSONObject()
                        .put("name", name)
                        .put("description", desc)
                        .put("parameters", new JSONObject()
                                .put("type", "object")
                                .put("properties", props)
                                .put("required", new JSONArray(req))));
    }

    private static JSONObject prop(String type, String desc) throws Exception {
        return new JSONObject().put("type", type).put("description", desc);
    }
}
