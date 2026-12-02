package com.openminis.pico;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-dependency OpenAI-compatible SSE client + presets + tolerant JSON helpers.
 */
public final class Llm {

    public static final String[][] PRESETS = {
        {"NVIDIA NIM", "https://integrate.api.nvidia.com/v1", "moonshotai/kimi-k2.5"},
        {"DeepSeek", "https://api.deepseek.com/v1", "deepseek-reasoner"},
        {"OpenAI", "https://api.openai.com/v1", "gpt-4o"},
        {"OpenRouter", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4"},
        {"智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4.5"},
        {"Custom", "https://api.openai.com/v1", "gpt-4o"}
    };

    public static final String[] EFFORTS = {"MAX", "HIGH", "MEDIUM", "LOW", "OFF"};

    public static final class Config {
        public String baseUrl;
        public String apiKey;
        public String model;
        public String effort; // default MAX

        public static Config load(Context ctx) {
            SharedPreferences sp = ctx.getSharedPreferences("minis_pico", Context.MODE_PRIVATE);
            Config c = new Config();
            c.baseUrl = sp.getString("base_url", PRESETS[0][1]);
            c.apiKey = sp.getString("api_key", "");
            c.model = sp.getString("model", PRESETS[0][2]);
            c.effort = sp.getString("effort", "MAX");
            return c;
        }

        public void save(Context ctx) {
            ctx.getSharedPreferences("minis_pico", Context.MODE_PRIVATE).edit()
                .putString("base_url", baseUrl == null ? "" : baseUrl.trim())
                .putString("api_key", apiKey == null ? "" : apiKey.trim())
                .putString("model", model == null ? "" : model.trim())
                .putString("effort", effort == null ? "MAX" : effort)
                .apply();
        }
    }

    public static final class ToolCall {
        public String id;
        public String name;
        public final StringBuilder args = new StringBuilder();
    }

    public static final class Response {
        public final String content;
        public final String reasoning;
        public final List<ToolCall> toolCalls;

        public Response(String content, String reasoning, List<ToolCall> toolCalls) {
            this.content = content;
            this.reasoning = reasoning;
            this.toolCalls = toolCalls;
        }
    }

    public interface Listener {
        void onReasoning(String delta);
        void onContent(String delta);
    }

    public static Response streamChat(
            Config cfg,
            JSONArray messages,
            JSONArray tools,
            String effort,
            AtomicBoolean cancelled,
            Listener listener
    ) throws Exception {
        if (cfg.apiKey == null || cfg.apiKey.isEmpty()) {
            throw new IllegalStateException("请先在「设置」中填写 API Key");
        }
        String base = cfg.baseUrl.replaceAll("/+$", "");
        URL url = new URL(base + "/chat/completions");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(20_000);
        conn.setReadTimeout(120_000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + cfg.apiKey);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "text/event-stream");

        JSONObject body = new JSONObject();
        body.put("model", cfg.model);
        body.put("messages", messages);
        body.put("stream", true);
        if (tools != null && tools.length() > 0) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }
        String eff = (effort == null || effort.isEmpty()) ? "MAX" : effort;
        if (!"OFF".equals(eff)) {
            String mapped = ("MAX".equals(eff) || "HIGH".equals(eff)) ? "high"
                    : "MEDIUM".equals(eff) ? "medium" : "low";
            body.put("reasoning_effort", mapped);
            if (base.contains("nvidia.com")) {
                body.put("chat_template_kwargs", new JSONObject().put("thinking", true));
            }
        } else if (base.contains("nvidia.com")) {
            body.put("chat_template_kwargs", new JSONObject().put("thinking", false));
        }

        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        if (code < 200 || code >= 300) {
            String err = readAll(is);
            conn.disconnect();
            throw new RuntimeException("HTTP " + code + ": " + err);
        }

        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        Map<Integer, ToolCall> calls = new LinkedHashMap<>();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (cancelled != null && cancelled.get()) {
                    conn.disconnect();
                    break;
                }
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) break;

                JSONObject chunk;
                try {
                    chunk = new JSONObject(data);
                } catch (Exception ignored) {
                    continue;
                }
                JSONArray choices = chunk.optJSONArray("choices");
                if (choices == null || choices.length() == 0) continue;
                JSONObject delta = choices.optJSONObject(0).optJSONObject("delta");
                if (delta == null) continue;

                String r = delta.optString("reasoning_content", "");
                if (r.isEmpty()) r = delta.optString("reasoning", "");
                if (!r.isEmpty() && !"null".equals(r)) {
                    reasoning.append(r);
                    if (listener != null) listener.onReasoning(r);
                }

                String c = delta.optString("content", "");
                if (!c.isEmpty() && !"null".equals(c)) {
                    content.append(c);
                    if (listener != null) listener.onContent(c);
                }

                JSONArray tcs = delta.optJSONArray("tool_calls");
                if (tcs != null) {
                    for (int i = 0; i < tcs.length(); i++) {
                        JSONObject tc = tcs.optJSONObject(i);
                        if (tc == null) continue;
                        int idx = tc.optInt("index", i);
                        ToolCall acc = calls.get(idx);
                        if (acc == null) {
                            acc = new ToolCall();
                            calls.put(idx, acc);
                        }
                        String id = tc.optString("id", "");
                        if (!id.isEmpty()) acc.id = id;
                        JSONObject fn = tc.optJSONObject("function");
                        if (fn != null) {
                            String name = fn.optString("name", "");
                            if (!name.isEmpty()) acc.name = name;
                            String a = fn.optString("arguments", "");
                            if (!a.isEmpty()) acc.args.append(a);
                        }
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
        return new Response(content.toString(), reasoning.toString(), new ArrayList<>(calls.values()));
    }

    private static String readAll(InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            return sb.toString().trim();
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    /** Tolerant int parser: handles 500, 500.0, "500", "[500]", [500] without throwing. */
    public static int optIntFlex(JSONObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return def;
        Object v = obj.opt(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof JSONArray && ((JSONArray) v).length() > 0) {
            v = ((JSONArray) v).opt(0);
            if (v instanceof Number) return ((Number) v).intValue();
        }
        if (v != null) {
            String s = v.toString().replaceAll("[\\[\\]\\s\"']", "");
            int comma = s.indexOf(',');
            if (comma > 0) s = s.substring(0, comma);
            try {
                return (int) Math.round(Double.parseDouble(s));
            } catch (Exception ignored) {
            }
        }
        return def;
    }

    public static String optStrFlex(JSONObject obj, String key, String def) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return def;
        Object v = obj.opt(key);
        if (v instanceof JSONArray && ((JSONArray) v).length() > 0) v = ((JSONArray) v).opt(0);
        return v == null ? def : v.toString();
    }
}
