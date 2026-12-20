package com.cardesk.xiaoka.ai;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

/**
 * Native Day/Night-adaptive on-car configuration panel (WindowManager overlay, zero WebView).
 * Automatically starts LanConfigServer while open and shuts it down immediately on close.
 * Also provides injectSettingsEntry() to add a native-looking row into SettingHomeFragment.
 */
public final class AiConfigPanel {
    private static final String TAG = "XiaokaAI.Panel";
    private static final String ENTRY_TAG = "xiaoka_ai_settings_entry";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static View sRootView;
    private static WindowManager sWm;
    private static EditText sUrlEt, sKeyEt, sModelEt, sWuwEt;
    private static DropdownField sAsrModeDd, sTtsModeDd;
    private static LinearLayout sCloudAsrGroup, sCloudTtsGroup;
    private static EditText sAsrUrlEt, sAsrModelEt;
    private static EditText sTtsUrlEt, sTtsModelEt, sTtsVoiceEt;
    private static TextView sStatusTv;

    private static final String[] ASR_VALUES = new String[]{"stock", "cloud"};
    private static final String[] ASR_LABELS = new String[]{
            "本地原厂识别 (Nuance/OneCloud，零流量)",
            "云端高精度 ASR 接管 (断网自动回落)"
    };
    private static final String[] TTS_VALUES = new String[]{"stock", "cloud_stream"};
    private static final String[] TTS_LABELS = new String[]{
            "本地原厂离线语音 (XCTtsService)",
            "云端流式自然人声 (断网自动回落)"
    };

    private interface OnSelectionChanged {
        void onChanged(String value);
    }

    /**
     * Lightweight inline dropdown selector safe for TYPE_APPLICATION_OVERLAY without WindowToken/Theme issues.
     */
    private static final class DropdownField {
        final String[] values;
        final String[] labels;
        final TextView valueTv;
        final TextView arrowTv;
        final LinearLayout listBox;
        final TextView[] optionTvs;
        final Palette pal;
        final OnSelectionChanged listener;
        int selectedIndex = 0;
        boolean expanded = false;

        DropdownField(Context ctx, LinearLayout parent, Palette pal, String title,
                      String[] values, String[] labels, OnSelectionChanged listener) {
            this.values = values;
            this.labels = labels;
            this.pal = pal;
            this.listener = listener;

            TextView tv = new TextView(ctx);
            tv.setText(title);
            tv.setTextColor(Color.parseColor(pal.labelText));
            tv.setTextSize(13);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = 12;
            parent.addView(tv, lp);

            LinearLayout header = new LinearLayout(ctx);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(16, 12, 16, 12);
            header.setBackground(roundedRect(pal.inputBg, pal.inputBorder, 10));

            valueTv = new TextView(ctx);
            valueTv.setTextColor(Color.parseColor(pal.inputText));
            valueTv.setTextSize(15);
            valueTv.setSingleLine(true);
            header.addView(valueTv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            arrowTv = new TextView(ctx);
            arrowTv.setText("▼");
            arrowTv.setTextColor(Color.parseColor(pal.subText));
            arrowTv.setTextSize(13);
            arrowTv.setPadding(12, 0, 4, 0);
            header.addView(arrowTv);

            LinearLayout.LayoutParams hdrLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hdrLp.topMargin = 4;
            parent.addView(header, hdrLp);

            listBox = new LinearLayout(ctx);
            listBox.setOrientation(LinearLayout.VERTICAL);
            listBox.setPadding(6, 6, 6, 6);
            listBox.setBackground(roundedRect(pal.cardBg, pal.cardBorder, 10));
            listBox.setVisibility(View.GONE);

            optionTvs = new TextView[values.length];
            for (int i = 0; i < values.length; i++) {
                final int idx = i;
                TextView opt = new TextView(ctx);
                opt.setTextSize(14);
                opt.setPadding(14, 12, 14, 12);
                opt.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        setSelectedIndex(idx, true);
                        setExpanded(false);
                    }
                });
                LinearLayout.LayoutParams optLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (i > 0) optLp.topMargin = 4;
                listBox.addView(opt, optLp);
                optionTvs[i] = opt;
            }

            LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            listLp.topMargin = 4;
            parent.addView(listBox, listLp);

            header.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setExpanded(!expanded);
                }
            });

            renderOptions();
        }

        void setExpanded(boolean exp) {
            expanded = exp;
            listBox.setVisibility(exp ? View.VISIBLE : View.GONE);
            arrowTv.setText(exp ? "▲" : "▼");
        }

        void setValue(String val) {
            int found = 0;
            if (val != null) {
                for (int i = 0; i < values.length; i++) {
                    if (values[i].equalsIgnoreCase(val.trim())) {
                        found = i;
                        break;
                    }
                }
            }
            setSelectedIndex(found, true);
        }

        void setSelectedIndex(int idx, boolean notify) {
            if (idx < 0 || idx >= values.length) idx = 0;
            selectedIndex = idx;
            renderOptions();
            if (notify && listener != null) {
                listener.onChanged(values[selectedIndex]);
            }
        }

        String getValue() {
            return values[selectedIndex];
        }

        private void renderOptions() {
            valueTv.setText(labels[selectedIndex]);
            for (int i = 0; i < optionTvs.length; i++) {
                boolean sel = (i == selectedIndex);
                TextView opt = optionTvs[i];
                opt.setText((sel ? "✓  " : "    ") + labels[i]);
                opt.setTextColor(Color.parseColor(sel ? pal.testText : pal.inputText));
                opt.setBackground(sel ? roundedRect(pal.testBg, null, 8) : null);
            }
        }
    }

    private static final class Palette {
        final boolean night;
        final String rootBg, rootBorder;
        final String cardBg, cardBorder;
        final String inputBg, inputBorder, inputText, inputHint;
        final String titleText, labelText, subText, urlText;
        final String presetBg, presetText;
        final String testBg, testText;
        final String saveBg, saveText;
        final String closeBg, closeText;
        final String okText, errText, warnText;
        final float dimAmount;

        Palette(boolean night) {
            this.night = night;
            if (night) {
                rootBg = "#141B24"; rootBorder = "#2B3A4E";
                cardBg = "#1E293B"; cardBorder = "#334155";
                inputBg = "#0F172A"; inputBorder = "#334155"; inputText = "#FFFFFF"; inputHint = "#64748B";
                titleText = "#FFFFFF"; labelText = "#94A3B8"; subText = "#94A3B8"; urlText = "#38BDF8";
                presetBg = "#243244"; presetText = "#E2E8F0";
                testBg = "#1E3A5F"; testText = "#E0F2FE";
                saveBg = "#10B981"; saveText = "#052E1F";
                closeBg = "#374151"; closeText = "#F3F4F6";
                okText = "#34D399"; errText = "#F87171"; warnText = "#FBBF24";
                dimAmount = 0.65f;
            } else {
                rootBg = "#F4F6F9"; rootBorder = "#D1D9E6";
                cardBg = "#FFFFFF"; cardBorder = "#DCE3EC";
                inputBg = "#FFFFFF"; inputBorder = "#CBD5E1"; inputText = "#0F172A"; inputHint = "#94A3B8";
                titleText = "#0F172A"; labelText = "#475569"; subText = "#64748B"; urlText = "#0284C7";
                presetBg = "#E2E8F0"; presetText = "#1E293B";
                testBg = "#E0F2FE"; testText = "#0369A1";
                saveBg = "#0D9488"; saveText = "#FFFFFF";
                closeBg = "#E2E8F0"; closeText = "#334155";
                okText = "#059669"; errText = "#DC2626"; warnText = "#D97706";
                dimAmount = 0.42f;
            }
        }
    }

    public static boolean isNightMode(Context ctx) {
        if (ctx == null) return true;
        int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    public static void show(Context ctx) {
        show(ctx, null);
    }

    /**
     * @param forceTheme optional "day" or "night"; null follows system uiMode automatically.
     */
    public static void show(final Context ctx, final String forceTheme) {
        if (ctx == null) return;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                if (sRootView != null) {
                    dismissSync();
                }
                StockBridge.closeFlowWindow();
                try {
                    Context appCtx = ctx.getApplicationContext();
                    WindowManager wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
                    if (wm == null) return;
                    sWm = wm;

                    boolean night = "night".equalsIgnoreCase(forceTheme)
                            || (!"day".equalsIgnoreCase(forceTheme) && isNightMode(ctx));
                    final Palette pal = new Palette(night);

                    String lanUrl = LanConfigServer.start(new Runnable() {
                        @Override
                        public void run() {
                            MAIN.post(new Runnable() {
                                @Override
                                public void run() {
                                    refreshFieldsFromConfig();
                                    if (sStatusTv != null) {
                                        sStatusTv.setText("已从手机网页同步保存并热生效 ✓");
                                        sStatusTv.setTextColor(Color.parseColor(pal.okText));
                                    }
                                }
                            });
                        }
                    });

                    View panel = buildPanelView(appCtx, lanUrl, pal);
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
                    lp.dimAmount = pal.dimAmount;
                    lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN;

                    wm.addView(panel, lp);
                    sRootView = panel;
                    Log.i(TAG, "AiConfigPanel shown (night=" + night + "), LAN URL=" + lanUrl);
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
                dismissSync();
            }
        });
    }

    private static void dismissSync() {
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
        sAsrModeDd = null;
        sTtsModeDd = null;
        sCloudAsrGroup = null;
        sCloudTtsGroup = null;
        sAsrUrlEt = null;
        sAsrModelEt = null;
        sTtsUrlEt = null;
        sTtsModelEt = null;
        sTtsVoiceEt = null;
        sStatusTv = null;
        Log.i(TAG, "AiConfigPanel dismissed & LAN server stopped");
    }

    /**
     * Inject a native Day/Night-adaptive "小咔 AI 大模型与唤醒词配置" row into SettingHomeFragment.
     */
    public static void injectSettingsEntry(View root) {
        if (root == null) return;
        try {
            if (root.findViewWithTag(ENTRY_TAG) != null) return;
            final Context ctx = root.getContext();
            int anchorId = root.getResources().getIdentifier("ll_wakeup_word", "id", ctx.getPackageName());
            View anchor = anchorId != 0 ? root.findViewById(anchorId) : null;
            ViewGroup container = null;
            int insertIdx = 0;
            if (anchor != null && anchor.getParent() instanceof ViewGroup) {
                container = (ViewGroup) anchor.getParent();
                insertIdx = Math.max(0, container.indexOfChild(anchor));
            } else if (root instanceof ViewGroup) {
                container = (ViewGroup) root;
                insertIdx = 0;
            }
            if (container == null) return;

            boolean night = isNightMode(ctx);
            AiConfig cfg = AiConfig.get();

            LinearLayout row = new LinearLayout(ctx);
            row.setTag(ENTRY_TAG);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(32, 22, 32, 22);
            row.setBackground(roundedRect(
                    night ? "#1C2A3A" : "#E8F4F2",
                    night ? "#2D4A63" : "#99D5CD",
                    16));

            LinearLayout leftCol = new LinearLayout(ctx);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            TextView title = new TextView(ctx);
            title.setText("小咔 AI 大模型与唤醒词配置");
            title.setTextColor(Color.parseColor(night ? "#FFFFFF" : "#0F172A"));
            title.setTextSize(22);
            leftCol.addView(title);

            TextView sub = new TextView(ctx);
            sub.setText("云端大模型预设 · 自定义唤醒词 · 手机扫码配 Key");
            sub.setTextColor(Color.parseColor(night ? "#94A3B8" : "#475569"));
            sub.setTextSize(15);
            leftCol.addView(sub);
            row.addView(leftCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView badge = new TextView(ctx);
            String statusText = cfg.isLlmReady()
                    ? (cfg.model + " · 已就绪  >")
                    : "点击配置 / 扫码  >";
            badge.setText(statusText);
            badge.setTextColor(Color.parseColor(night ? "#34D399" : "#0D9488"));
            badge.setTextSize(18);
            row.addView(badge);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    show(ctx);
                }
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(24, 16, 24, 16);
            container.addView(row, insertIdx, lp);
            Log.i(TAG, "Injected AI settings entry into SettingHomeFragment (night=" + night + ")");
        } catch (Throwable t) {
            Log.w(TAG, "injectSettingsEntry failed: " + t.getMessage());
        }
    }

    private static void refreshFieldsFromConfig() {
        AiConfig c = AiConfig.get();
        if (sUrlEt != null) sUrlEt.setText(c.apiBaseUrl);
        if (sKeyEt != null) sKeyEt.setText(c.apiKey);
        if (sModelEt != null) sModelEt.setText(c.model);
        if (sWuwEt != null) sWuwEt.setText(c.customWakeupWord);
        if (sAsrModeDd != null) sAsrModeDd.setValue(c.asrMode);
        if (sAsrUrlEt != null) sAsrUrlEt.setText(c.asrUrl);
        if (sAsrModelEt != null) sAsrModelEt.setText(c.asrModel);
        if (sTtsModeDd != null) sTtsModeDd.setValue(c.ttsMode);
        if (sTtsUrlEt != null) sTtsUrlEt.setText(c.ttsUrl);
        if (sTtsModelEt != null) sTtsModelEt.setText(c.ttsModel);
        if (sTtsVoiceEt != null) sTtsVoiceEt.setText(c.ttsVoice);
    }

    private static View buildPanelView(Context ctx, String lanUrl, final Palette pal) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(36, 28, 36, 28);
        root.setBackground(roundedRect(pal.rootBg, pal.rootBorder, 24));

        // Top title bar
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(ctx);
        String plat = StockBridge.isE03() ? "领克 E03" : "领克 820A";
        title.setText(plat + " · 小咔 AI 模型与唤醒词配置" + (pal.night ? "（夜间）" : "（日间）"));
        title.setTextColor(Color.parseColor(pal.titleText));
        title.setTextSize(22);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button closeBtn = makeBtn(ctx, "关闭", pal.closeBg, pal.closeText);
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

        LinearLayout presets = new LinearLayout(ctx);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        addSiliconFlowPresetBtn(ctx, presets, pal);
        addPresetBtn(ctx, presets, pal, "DeepSeek", "https://api.deepseek.com/v1/chat/completions", "deepseek-chat");
        addPresetBtn(ctx, presets, pal, "豆包", "https://ark.cn-beijing.volces.com/api/v3/chat/completions", "ep-你的接入点");
        addPresetBtn(ctx, presets, pal, "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions", "qwen-plus");
        addPresetBtn(ctx, presets, pal, "智谱GLM", "https://open.bigmodel.cn/api/paas/v4/chat/completions", "glm-4-flash");
        left.addView(presets);

        sUrlEt = addField(ctx, left, pal, "API 地址 (OpenAI 兼容)", false);
        sKeyEt = addField(ctx, left, pal, "API Key (推荐右侧手机扫码粘贴)", true);
        sModelEt = addField(ctx, left, pal, "模型名称 (Model)", false);
        sWuwEt = addField(ctx, left, pal, "自定义唤醒词 (2~8字，如：贾维斯)", false);

        sAsrModeDd = new DropdownField(ctx, left, pal, "ASR 语音识别模式",
                ASR_VALUES, ASR_LABELS, new OnSelectionChanged() {
            @Override
            public void onChanged(String value) {
                if (sCloudAsrGroup != null) {
                    sCloudAsrGroup.setVisibility("cloud".equalsIgnoreCase(value) ? View.VISIBLE : View.GONE);
                }
            }
        });
        sCloudAsrGroup = new LinearLayout(ctx);
        sCloudAsrGroup.setOrientation(LinearLayout.VERTICAL);
        sCloudAsrGroup.setPadding(16, 4, 0, 4);
        sAsrUrlEt = addField(ctx, sCloudAsrGroup, pal, "云端 ASR 地址 (如硅基流动 SenseVoice / Groq Whisper)", false);
        sAsrModelEt = addField(ctx, sCloudAsrGroup, pal, "云端 ASR 模型", false);
        left.addView(sCloudAsrGroup);

        sTtsModeDd = new DropdownField(ctx, left, pal, "TTS 语音播报模式",
                TTS_VALUES, TTS_LABELS, new OnSelectionChanged() {
            @Override
            public void onChanged(String value) {
                if (sCloudTtsGroup != null) {
                    sCloudTtsGroup.setVisibility("cloud_stream".equalsIgnoreCase(value) ? View.VISIBLE : View.GONE);
                }
            }
        });
        sCloudTtsGroup = new LinearLayout(ctx);
        sCloudTtsGroup.setOrientation(LinearLayout.VERTICAL);
        sCloudTtsGroup.setPadding(16, 4, 0, 4);
        LinearLayout ttsPresets = new LinearLayout(ctx);
        ttsPresets.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tpLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tpLp.topMargin = 10;
        addTtsPresetBtn(ctx, ttsPresets, pal, "硅基流动 CosyVoice2",
                "https://api.siliconflow.cn/v1/audio/speech",
                "FunAudioLLM/CosyVoice2-0.5B",
                "FunAudioLLM/CosyVoice2-0.5B:anna");
        addTtsPresetBtn(ctx, ttsPresets, pal, "OpenAI TTS",
                "https://api.openai.com/v1/audio/speech",
                "tts-1",
                "nova");
        sCloudTtsGroup.addView(ttsPresets, tpLp);
        sTtsUrlEt = addField(ctx, sCloudTtsGroup, pal, "云端 TTS 地址 (OpenAI /v1/audio/speech 兼容)", false);
        sTtsModelEt = addField(ctx, sCloudTtsGroup, pal, "云端 TTS 模型", false);
        sTtsVoiceEt = addField(ctx, sCloudTtsGroup, pal, "云端 TTS 音色 (Voice)", false);
        left.addView(sCloudTtsGroup);

        sStatusTv = new TextView(ctx);
        sStatusTv.setText("修改后点「保存并热生效」，或用右侧手机扫码配置");
        sStatusTv.setTextColor(Color.parseColor(pal.subText));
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

        Button testBtn = makeBtn(ctx, "测试连接", pal.testBg, pal.testText);
        testBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String u = sUrlEt.getText().toString().trim();
                final String k = sKeyEt.getText().toString().trim();
                final String m = sModelEt.getText().toString().trim();
                sStatusTv.setText("正在测试连接...");
                sStatusTv.setTextColor(Color.parseColor(pal.warnText));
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
                                sStatusTv.setTextColor(Color.parseColor(ok ? pal.okText : pal.errText));
                            }
                        });
                    }
                }).start();
            }
        });

        Button saveBtn = makeBtn(ctx, "保存并热生效", pal.saveBg, pal.saveText);
        saveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("api_base_url", sUrlEt.getText().toString().trim());
                    obj.put("api_key", sKeyEt.getText().toString().trim());
                    obj.put("model", sModelEt.getText().toString().trim());
                    obj.put("custom_wuw", sWuwEt.getText().toString().trim());
                    obj.put("asr_mode", sAsrModeDd != null ? sAsrModeDd.getValue() : "stock");
                    obj.put("asr_url", sAsrUrlEt.getText().toString().trim());
                    obj.put("asr_model", sAsrModelEt.getText().toString().trim());
                    obj.put("tts_mode", sTtsModeDd != null ? sTtsModeDd.getValue() : "stock");
                    obj.put("tts_url", sTtsUrlEt.getText().toString().trim());
                    obj.put("tts_model", sTtsModelEt.getText().toString().trim());
                    obj.put("tts_voice", sTtsVoiceEt.getText().toString().trim());
                    boolean ok = AiConfig.saveFromJson(obj);
                    sStatusTv.setText(ok ? "保存成功并已热生效 ✓" : "保存失败，请检查存储权限");
                    sStatusTv.setTextColor(Color.parseColor(ok ? pal.okText : pal.errText));
                } catch (Throwable t) {
                    sStatusTv.setText("保存异常: " + t.getMessage());
                    sStatusTv.setTextColor(Color.parseColor(pal.errText));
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
        right.setBackground(roundedRect(pal.cardBg, pal.cardBorder, 18));

        TextView qrTitle = new TextView(ctx);
        qrTitle.setText("手机扫码配 Key（免车机打字）");
        qrTitle.setTextColor(Color.parseColor(pal.titleText));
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
        urlTv.setTextColor(Color.parseColor(pal.urlText));
        urlTv.setTextSize(16);
        right.addView(urlTv);

        TextView tipTv = new TextView(ctx);
        tipTv.setText("1. 车机与手机连同一 Wi-Fi / 热点\n2. 手机浏览器扫码打开配置页\n3. 粘贴 API Key 点保存自动生效\n（关闭本页即自动停止局域网服务）");
        tipTv.setTextColor(Color.parseColor(pal.subText));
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

    private static void addSiliconFlowPresetBtn(Context ctx, LinearLayout row, final Palette pal) {
        Button b = makeBtn(ctx, "硅基流动模板", pal.testBg, pal.testText);
        b.setTextSize(13);
        b.setPadding(16, 8, 16, 8);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = 10;
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (sUrlEt != null) sUrlEt.setText("https://api.siliconflow.cn/v1/chat/completions");
                if (sModelEt != null) sModelEt.setText("Qwen/Qwen2.5-7B-Instruct");
                // On 820A, stock Nuance onboard ASR works smoothly without ALSA mic conflict; keep stock
                if (sAsrModeDd != null) sAsrModeDd.setValue(StockBridge.isE03() ? "cloud" : "stock");
                if (sAsrUrlEt != null) sAsrUrlEt.setText("https://api.siliconflow.cn/v1/audio/transcriptions");
                if (sAsrModelEt != null) sAsrModelEt.setText("FunAudioLLM/SenseVoiceSmall");
                if (sTtsUrlEt != null && TextUtils.isEmpty(sTtsUrlEt.getText().toString().trim())) {
                    sTtsUrlEt.setText("https://api.siliconflow.cn/v1/audio/speech");
                }
                if (sTtsModelEt != null) sTtsModelEt.setText("FunAudioLLM/CosyVoice2-0.5B");
                if (sTtsVoiceEt != null) sTtsVoiceEt.setText("FunAudioLLM/CosyVoice2-0.5B:anna");
                if (sStatusTv != null) {
                    sStatusTv.setText("已套用硅基流动模板（Qwen2.5 7B），只需填 API Key 保存即可");
                    sStatusTv.setTextColor(Color.parseColor(pal.okText));
                }
            }
        });
        row.addView(b, lp);
    }

    private static void addTtsPresetBtn(Context ctx, LinearLayout row, Palette pal, String label,
                                        final String url, final String model, final String voice) {
        Button b = makeBtn(ctx, label, pal.presetBg, pal.presetText);
        b.setTextSize(13);
        b.setPadding(16, 8, 16, 8);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = 10;
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (sTtsModeDd != null) sTtsModeDd.setValue("cloud_stream");
                if (sTtsUrlEt != null) sTtsUrlEt.setText(url);
                if (sTtsModelEt != null) sTtsModelEt.setText(model);
                if (sTtsVoiceEt != null) sTtsVoiceEt.setText(voice);
            }
        });
        row.addView(b, lp);
    }

    private static void addPresetBtn(Context ctx, LinearLayout row, Palette pal, String label, final String url, final String model) {
        Button b = makeBtn(ctx, label, pal.presetBg, pal.presetText);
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

    private static EditText addField(Context ctx, LinearLayout parent, Palette pal, String label, boolean isPassword) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(Color.parseColor(pal.labelText));
        tv.setTextSize(13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 12;
        parent.addView(tv, lp);

        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setTextColor(Color.parseColor(pal.inputText));
        et.setHintTextColor(Color.parseColor(pal.inputHint));
        et.setTextSize(15);
        et.setPadding(16, 12, 16, 12);
        et.setBackground(roundedRect(pal.inputBg, pal.inputBorder, 10));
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
