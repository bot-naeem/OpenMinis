package com.openminis.pico;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure Android Framework UI (zero Compose, zero AndroidX, ~0ms cold start).
 */
public final class MainActivity extends Activity {

    private static final int BG_DARK = 0xFF0F1117;
    private static final int BG_BAR = 0xFF181B24;
    private static final int BG_USER = 0xFF2563EB;
    private static final int BG_AI = 0xFF1E222D;
    private static final int BG_TOOL = 0xFF16202A;
    private static final int BG_THINK = 0xFF141720;

    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private Agent.Session session;
    private boolean running = false;

    private TextView titleTv;
    private Button effortBtn;
    private ScrollView scroll;
    private LinearLayout chatList;
    private EditText inputEt;
    private Button sendBtn;

    private TextView liveThinkTv;
    private TextView liveContentTv;
    private TextView liveToolTv;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG_BAR);
        getWindow().setNavigationBarColor(BG_BAR);

        List<Agent.Session> existing = Agent.listSessions(this);
        session = existing.isEmpty() ? Agent.newSession() : existing.get(0);

        setContentView(buildRootView());
        renderSession();
    }

    private View buildRootView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_DARK);

        // Top Bar
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setBackgroundColor(BG_BAR);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(8), dp(10), dp(8), dp(10));

        Button histBtn = barBtn("会话", v -> showSessionsDialog());
        top.addView(histBtn);

        titleTv = new TextView(this);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(15f);
        titleTv.setSingleLine(true);
        titleTv.setPadding(dp(8), 0, dp(4), 0);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        top.addView(titleTv, tlp);

        effortBtn = barBtn("MAX", v -> cycleEffort());
        top.addView(effortBtn);

        top.addView(barBtn("预览", v -> {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请授予悬浮窗权限以预览虚拟屏", Toast.LENGTH_SHORT).show();
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } else {
                Toast.makeText(this, VirtualDisplay.get(this).togglePreview(), Toast.LENGTH_SHORT).show();
            }
        }));
        top.addView(barBtn("设置", v -> showSettingsDialog()));
        root.addView(top);

        // Chat ScrollView
        scroll = new ScrollView(this);
        chatList = new LinearLayout(this);
        chatList.setOrientation(LinearLayout.VERTICAL);
        chatList.setPadding(dp(12), dp(10), dp(12), dp(10));
        scroll.addView(chatList, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom Input Bar
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setBackgroundColor(BG_BAR);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(10), dp(8), dp(10), dp(8));

        inputEt = new EditText(this);
        inputEt.setHint("输入指令…");
        inputEt.setHintTextColor(0xFF7B8499);
        inputEt.setTextColor(Color.WHITE);
        inputEt.setTextSize(15f);
        inputEt.setBackground(roundBg(0xFF232836, 12));
        inputEt.setPadding(dp(12), dp(10), dp(12), dp(10));
        inputEt.setMaxLines(4);
        bottom.addView(inputEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sendBtn = new Button(this);
        sendBtn.setText("发送");
        sendBtn.setTextColor(Color.WHITE);
        sendBtn.setBackground(roundBg(BG_USER, 12));
        sendBtn.setOnClickListener(v -> onSendOrStop());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(68), dp(42));
        slp.leftMargin = dp(8);
        bottom.addView(sendBtn, slp);

        root.addView(bottom);
        return root;
    }

    private void onSendOrStop() {
        if (running) {
            cancelled.set(true);
            sendBtn.setText("停止中");
            return;
        }
        String text = inputEt.getText().toString().trim();
        if (text.isEmpty()) return;
        inputEt.setText("");

        addBubble(new Agent.Msg("user", text, "", ""));
        prepareLiveViews();
        scrollToBottom();

        running = true;
        cancelled.set(false);
        sendBtn.setText("停止");
        sendBtn.setBackground(roundBg(0xFFDC2626, 12));
        AgentService.startKeepAlive(this, "处理中: " + text);

        exec.execute(() -> Agent.run(this, session, text, cancelled, new Agent.Callback() {
            @Override public void onStreamReasoning(String r) {
                ui.post(() -> {
                    liveThinkTv.setVisibility(View.VISIBLE);
                    liveThinkTv.setText("💭 思考过程：\n" + r);
                    scrollToBottom();
                });
            }
            @Override public void onStreamContent(String c) {
                ui.post(() -> {
                    liveContentTv.setVisibility(View.VISIBLE);
                    liveContentTv.setText(c);
                    scrollToBottom();
                });
            }
            @Override public void onToolStatus(String status) {
                ui.post(() -> {
                    liveToolTv.setVisibility(View.VISIBLE);
                    liveToolTv.setText("⚙ " + status);
                    scrollToBottom();
                });
            }
            @Override public void onMessageAdded(Agent.Msg msg) {
                ui.post(() -> {
                    clearLiveViews();
                    addBubble(msg);
                    prepareLiveViews();
                    titleTv.setText(session.title);
                    scrollToBottom();
                });
            }
            @Override public void onError(String err) {
                ui.post(() -> {
                    clearLiveViews();
                    addBubble(new Agent.Msg("tool", "❌ 错误: " + err, "", "error"));
                    scrollToBottom();
                });
            }
            @Override public void onDone() {
                ui.post(() -> {
                    clearLiveViews();
                    running = false;
                    sendBtn.setText("发送");
                    sendBtn.setBackground(roundBg(BG_USER, 12));
                    titleTv.setText(session.title);
                    AgentService.stopKeepAlive(MainActivity.this);
                });
            }
        }));
    }

    private void renderSession() {
        titleTv.setText(session.title);
        effortBtn.setText(session.effort == null ? "MAX" : session.effort);
        chatList.removeAllViews();
        if (session.messages.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("Minis Pico · 零依赖 Root 智能体\n\n• 虚拟屏 720×1280 后台静默操作\n• 默认最高思考 (MAX) · 强制竖屏\n• 点击右上角「设置」填写 API Key 即可使用");
            empty.setTextColor(0xFF7B8499);
            empty.setTextSize(14f);
            empty.setPadding(dp(12), dp(32), dp(12), dp(12));
            chatList.addView(empty);
        } else {
            for (Agent.Msg m : session.messages) addBubble(m);
        }
        scrollToBottom();
    }

    private void addBubble(Agent.Msg m) {
        if ("assistant".equals(m.role) && !m.reasoning.isEmpty()) {
            TextView think = makeText("💭 思考过程（点击展开/收起）", 0xFF94A3B8, 12f, BG_THINK);
            final boolean[] expanded = {false};
            think.setOnClickListener(v -> {
                expanded[0] = !expanded[0];
                think.setText(expanded[0] ? ("💭 思考过程：\n" + m.reasoning) : "💭 思考过程（点击展开/收起）");
            });
            chatList.addView(think, bubbleLp(Gravity.START));
        }
        if (m.content.isEmpty()) return;
        int bg = "user".equals(m.role) ? BG_USER : "tool".equals(m.role) ? BG_TOOL : BG_AI;
        int color = "tool".equals(m.role) ? 0xFF86EFAC : Color.WHITE;
        String prefix = "tool".equals(m.role) && !m.toolName.isEmpty() ? ("[" + m.toolName + "] ") : "";
        TextView tv = makeText(prefix + m.content, color, "tool".equals(m.role) ? 12f : 15f, bg);
        tv.setTextIsSelectable(true);
        chatList.addView(tv, bubbleLp("user".equals(m.role) ? Gravity.END : Gravity.START));
    }

    private void prepareLiveViews() {
        liveThinkTv = makeText("", 0xFF94A3B8, 12f, BG_THINK);
        liveThinkTv.setVisibility(View.GONE);
        liveToolTv = makeText("", 0xFFFBBF24, 12f, BG_TOOL);
        liveToolTv.setVisibility(View.GONE);
        liveContentTv = makeText("", Color.WHITE, 15f, BG_AI);
        liveContentTv.setVisibility(View.GONE);
        chatList.addView(liveThinkTv, bubbleLp(Gravity.START));
        chatList.addView(liveToolTv, bubbleLp(Gravity.START));
        chatList.addView(liveContentTv, bubbleLp(Gravity.START));
    }

    private void clearLiveViews() {
        if (liveThinkTv != null) chatList.removeView(liveThinkTv);
        if (liveToolTv != null) chatList.removeView(liveToolTv);
        if (liveContentTv != null) chatList.removeView(liveContentTv);
        liveThinkTv = null;
        liveToolTv = null;
        liveContentTv = null;
    }

    private void cycleEffort() {
        String cur = session.effort == null ? "MAX" : session.effort;
        int idx = 0;
        for (int i = 0; i < Llm.EFFORTS.length; i++) {
            if (Llm.EFFORTS[i].equals(cur)) { idx = (i + 1) % Llm.EFFORTS.length; break; }
        }
        session.effort = Llm.EFFORTS[idx];
        effortBtn.setText(session.effort);
        Agent.saveSession(this, session);
    }

    private void showSessionsDialog() {
        List<Agent.Session> list = Agent.listSessions(this);
        String[] items = new String[list.size() + 1];
        items[0] = "＋ 新建对话（默认最高思考）";
        for (int i = 0; i < list.size(); i++) {
            Agent.Session s = list.get(i);
            items[i + 1] = (s.id.equals(session.id) ? "● " : "") + s.title + " (" + s.messages.size() + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("会话历史")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        session = Agent.newSession();
                        renderSession();
                    } else {
                        session = list.get(which - 1);
                        renderSession();
                    }
                })
                .setNeutralButton("删除当前", (d, w) -> {
                    Agent.deleteSession(this, session.id);
                    List<Agent.Session> rest = Agent.listSessions(this);
                    session = rest.isEmpty() ? Agent.newSession() : rest.get(0);
                    renderSession();
                })
                .show();
    }

    private void showSettingsDialog() {
        Llm.Config cfg = Llm.Config.load(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(6));

        EditText urlEt = field(box, "Base URL", cfg.baseUrl, false);
        EditText keyEt = field(box, "API Key", cfg.apiKey, true);
        EditText modelEt = field(box, "Model", cfg.model, false);

        Button presetBtn = new Button(this);
        presetBtn.setText("选择供应商预设 ▾");
        presetBtn.setOnClickListener(v -> {
            String[] names = new String[Llm.PRESETS.length];
            for (int i = 0; i < Llm.PRESETS.length; i++) names[i] = Llm.PRESETS[i][0];
            new AlertDialog.Builder(this)
                    .setTitle("选择预设")
                    .setItems(names, (d, w) -> {
                        urlEt.setText(Llm.PRESETS[w][1]);
                        modelEt.setText(Llm.PRESETS[w][2]);
                    }).show();
        });
        box.addView(presetBtn, 0);

        new AlertDialog.Builder(this)
                .setTitle("模型设置")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    cfg.baseUrl = urlEt.getText().toString();
                    cfg.apiKey = keyEt.getText().toString();
                    cfg.model = modelEt.getText().toString();
                    cfg.save(this);
                    Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private EditText field(LinearLayout parent, String hint, String val, boolean secret) {
        TextView lbl = new TextView(this);
        lbl.setText(hint);
        lbl.setTextSize(12f);
        lbl.setPadding(0, dp(8), 0, dp(2));
        parent.addView(lbl);
        EditText et = new EditText(this);
        et.setText(val);
        et.setSingleLine(true);
        if (secret) et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        parent.addView(et);
        return et;
    }

    private Button barBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12f);
        b.setTextColor(Color.WHITE);
        b.setBackground(roundBg(0xFF282E3F, 8));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setMinimumHeight(0);
        b.setMinHeight(dp(32));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(4);
        b.setLayoutParams(lp);
        return b;
    }

    private TextView makeText(String text, int color, float sp, int bg) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(sp);
        tv.setBackground(roundBg(bg, 12));
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
        return tv;
    }

    private LinearLayout.LayoutParams bubbleLp(int gravity) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = gravity;
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(2);
        return lp;
    }

    private GradientDrawable roundBg(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private void scrollToBottom() {
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
