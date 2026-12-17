package com.cardesk.xiaoka.ai;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

/**
 * Native dark-mode on-car configuration panel (WindowManager overlay, zero WebView, zero XML edits).
 * Automatically starts LanConfigServer while open and shuts it down immediately on close.
 */
public final class AiConfigPanel {
    private static final String TAG = "XiaokaAI.Panel";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static View sRootView;
    private static WindowManager sWm;
    private static EditText sUrlEt, sKeyEt, sModelEt, sWuwEt, sTtsModeEt;
    private static TextView sStatusTv;

    public static void show(final Context ctx) {
        if (ctx == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                if (sRootView != null) {
                    refreshFieldsFromConfig();
                    return;
                }
                try {
                    Context appCtx = ctx.getApplicationContext();
                    WindowManager wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
                    if (wm == null) return;
                    sWm = wm;

                    String lanUrl = LanConfigServer.start(new Runnable() {
                        @Override
                        public void run() {
                            MAIN.post(new Runnable() {
                                @Override
                                public void run() {
                                    refreshFieldsFromConfig();
                                    if (sStatusTv != null) {
                                        sStatusTv.setText("已从手机网页同步保存并热生效 ✓");
                                        sStatusTv.setTextColor(Color.parseColor("#34D399"));
                                    }
                                }
                            });
                        }
                    });

                    View panel = buildPanelView(appCtx, lanUrl);
                    int type = (Build.VERSION.SDK_INT >= 26)
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT;
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            1380,
                            780,
                            type,
                            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                            PixelFormat.TRANSLUCENT);
                    lp.gravity = Gravity.CENTER;
                    lp.dimAmount = 0.65f;
                    lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN;

                    wm.addView(panel, lp);
                    sRootView = panel;
                    Log.i(TAG, "AiConfigPanel shown, LAN URL=" + lanUrl);
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to show AiConfigPanel", t);
                    LanConfigServer.stop();
                }
            }
        });
    }

    public static void dismiss() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                LanConfigServer.stop();
                if (sWm != null && sRootView != null) {
                    try {
                        sWm.removeViewImmediate(sRootView);
                    } catch (Throwable ignored) {
                    }
                }
                sRootView = null;
                sUrlEt = null;
                sKeyEt = null;
                sModelEt = null;
                sWuwEt = null;
                sTtsModeEt = null;
                sStatusTv = null;
                Log.i(TAG, "AiConfigPanel dismissed & LAN server stopped");
            }
        });
    }

    private static void refreshFieldsFromConfig() {
        AiConfig c = AiConfig.get();
        if (sUrlEt != null) sUrlEt.setText(c.apiBaseUrl);
        if (sKeyEt != null) sKeyEt.setText(c.apiKey);
        if (sModelEt != null) sModelEt.setText(c.model);
        if (sWuwEt != null) sWuwEt.setText(c.customWakeupWord);
        if (sTtsModeEt != null) sTtsModeEt.setText(c.ttsMode);
    }

    private static View buildPanelView(Context ctx, String lanUrl) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(36, 28, 36, 28);
        root.setBackground(roundedRect("#141B24", "#2B3A4E", 24));

        // Top title bar
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(ctx);
        title.setText("领克 820A · 小咔 AI 模型与唤醒词配置");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(title, titleLp);

        Button closeBtn = makeBtn(ctx, "关闭", "#374151", "#F3F4F6");
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        });
        header.addView(closeBtn);
        root.addView(header);

        // Main 2-column body
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.topMargin = 18;

        // Left column: presets + form
        ScrollView leftScroll = new ScrollView(ctx);
        LinearLayout left = new LinearLayout(ctx);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setPadding(0, 0, 28, 0);

        // Preset buttons row
        LinearLayout presets = new LinearLayout(ctx);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        addPresetBtn(ctx, presets, "DeepSeek", "https://api.deepseek.com/v1/chat/completions", "deepseek-chat");
        addPresetBtn(ctx, presets, "豆包", "https://ark.cn-beijing.volces.com/api/v3/chat/completions", "ep-你的接入点");
        addPresetBtn(ctx, presets, "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions", "qwen-plus");
        addPresetBtn(ctx, presets, "智谱GLM", "https://open.bigmodel.cn/api/paas/v4/chat/completions", "glm-4-flash");
        addPresetBtn(ctx, presets, "Gemini", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.5-flash");
        left.addView(presets);

        sUrlEt = addField(ctx, left, "API 地址 (OpenAI 兼容)", false);
        sKeyEt = addField(ctx, left, "API Key (推荐右侧手机扫码粘贴)", true);
        sModelEt = addField(ctx, left, "模型名称 (Model)", false);
        sWuwEt = addField(ctx, left, "自定义唤醒词 (2~8字，如：贾维斯)", false);
        sTtsModeEt = addField(ctx, left, "TTS 模式 (stock=原厂离线 / cloud_stream=云端流式)", false);

        sStatusTv = new TextView(ctx);
        sStatusTv.setText("修改后点「保存并生效」，或用右侧手机扫码配置");
        sStatusTv.setTextColor(Color.parseColor("#94A3B8"));
        sStatusTv.setTextSize(14);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = 14;
        left.addView(sStatusTv, stLp);

        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = 14;

        Button testBtn = makeBtn(ctx, "测试连接", "#1E3A5F", "#E0F2FE");
        testBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String u = sUrlEt.getText().toString().trim();
                final String k = sKeyEt.getText().toString().trim();
                final String m = sModelEt.getText().toString().trim();
                sStatusTv.setText("正在测试连接...");
                sStatusTv.setTextColor(Color.parseColor("#FBBF24"));
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final JSONObject res = LanConfigServer.testLlmConnection(u, k, m);
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                if (sStatusTv == null) return;
                                boolean ok = res.optBoolean("ok", false);
                                sStatusTv.setText(res.optString("message", ok ? "连接成功" : "连接失败"));
                                sStatusTv.setTextColor(Color.parseColor(ok ? "#34D399" : "#F87171"));
                            }
                        });
                    }
                }).start();
            }
        });

        Button saveBtn = makeBtn(ctx, "保存并热生效", "#10B981", "#052E1F");
        saveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("api_base_url", sUrlEt.getText().toString().trim());
                    obj.put("api_key", sKeyEt.getText().toString().trim());
                    obj.put("model", sModelEt.getText().toString().trim());
                    obj.put("custom_wuw", sWuwEt.getText().toString().trim());
                    obj.put("tts_mode", sTtsModeEt.getText().toString().trim());
                    boolean ok = AiConfig.saveFromJson(obj);
                    sStatusTv.setText(ok ? "保存成功并已热生效 ✓" : "保存失败，请检查存储权限");
                    sStatusTv.setTextColor(Color.parseColor(ok ? "#34D399" : "#F87171"));
                } catch (Throwable t) {
                    sStatusTv.setText("保存异常: " + t.getMessage());
                    sStatusTv.setTextColor(Color.parseColor("#F87171"));
                }
            }
        });

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        btnLp.rightMargin = 14;
        actions.addView(testBtn, btnLp);
        actions.addView(saveBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        left.addView(actions, actLp);

        leftScroll.addView(left);
        body.addView(leftScroll, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.55f));

        // Right column: Phone QR code card
        LinearLayout right = new LinearLayout(ctx);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.CENTER_HORIZONTAL);
        right.setPadding(24, 24, 24, 24);
        right.setBackground(roundedRect("#1E293B", "#334155", 18));

        TextView qrTitle = new TextView(ctx);
        qrTitle.setText("手机扫码配 Key（免车机打字）");
        qrTitle.setTextColor(Color.WHITE);
        qrTitle.setTextSize(17);
        right.addView(qrTitle);

        ImageView qrIv = new ImageView(ctx);
        Bitmap qrBmp = MiniQrEncoder.encodeToBitmap(lanUrl, 300);
        qrIv.setImageBitmap(qrBmp);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(300, 300);
        qrLp.topMargin = 18;
        qrLp.bottomMargin = 16;
        right.addView(qrIv, qrLp);

        TextView urlTv = new TextView(ctx);
        urlTv.setText(lanUrl);
        urlTv.setTextColor(Color.parseColor("#38BDF8"));
        urlTv.setTextSize(16);
        right.addView(urlTv);

        TextView tipTv = new TextView(ctx);
        tipTv.setText("1. 车机与手机连同一 Wi-Fi / 热点\n2. 手机浏览器扫码打开配置页\n3. 粘贴 API Key 点保存自动生效\n（关闭本页即自动停止局域网服务）");
        tipTv.setTextColor(Color.parseColor("#94A3B8"));
        tipTv.setTextSize(13);
        tipTv.setLineSpacing(6f, 1f);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = 14;
        right.addView(tipTv, tipLp);

        body.addView(right, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        root.addView(body, bodyLp);

        refreshFieldsFromConfig();
        return root;
    }

    private static void addPresetBtn(Context ctx, LinearLayout row, String label, final String url, final String model) {
        Button b = makeBtn(ctx, label, "#243244", "#E2E8F0");
        b.setTextSize(13);
        b.setPadding(16, 8, 16, 8);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = 10;
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (sUrlEt != null) sUrlEt.setText(url);
                if (sModelEt != null) sModelEt.setText(model);
            }
        });
        row.addView(b, lp);
    }

    private static EditText addField(Context ctx, LinearLayout parent, String label, boolean isPassword) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#94A3B8"));
        tv.setTextSize(13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 12;
        parent.addView(tv, lp);

        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setTextColor(Color.WHITE);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setTextSize(15);
        et.setPadding(16, 12, 16, 12);
        et.setBackground(roundedRect("#0F172A", "#334155", 10));
        if (isPassword) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        etLp.topMargin = 4;
        parent.addView(et, etLp);
        return et;
    }

    private static Button makeBtn(Context ctx, String text, String bgHex, String fgHex) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(15);
        b.setPadding(24, 12, 24, 12);
        b.setBackground(roundedRect(bgHex, null, 12));
        return b;
    }

    private static GradientDrawable roundedRect(String fillHex, String strokeHex, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(fillHex));
        d.setCornerRadius(radiusPx);
        if (strokeHex != null) {
            d.setStroke(2, Color.parseColor(strokeHex));
        }
        return d;
    }
}
