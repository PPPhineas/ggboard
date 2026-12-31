package com.google.android.inputmethod.latin.asr;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ggboard 语音输入设置页。
 *
 * 视觉参照 Gboard 18.x 的 Material 3 设置页：淡紫背景、白色大圆角卡片、
 * 深靛蓝强调色、圆润胶囊按钮和分组的偏好设置行。
 */
public final class AsrSettingsActivity extends Activity {
    private static final int REQ_MIC = 4107;

    private static final int BG = 0xFFF6F3FC;
    private static final int SURFACE = 0xFFFFFFFF;
    private static final int SURFACE_VARIANT = 0xFFF1EEF9;
    private static final int ON_SURFACE = 0xFF1D1B20;
    private static final int ON_SURFACE_VARIANT = 0xFF5C596B;
    private static final int PRIMARY = 0xFF43528C;
    private static final int PRIMARY_CONTAINER = 0xFFDDE2FF;
    private static final int ON_PRIMARY_CONTAINER = 0xFF1E2A5A;
    private static final int OUTLINE = 0xFFCAC4D9;
    private static final int OUTLINE_VARIANT = 0xFFE2DCEF;
    private static final int ERROR = 0xFFB3261E;
    private static final int SUCCESS = 0xFF166B43;

    private TextView urlLabelView;
    private EditText urlView;
    private TextView urlHelperView;
    private LinearLayout keyGroup;
    private TextView keyLabelView;
    private EditText keyView;
    private LinearLayout modelGroup;
    private EditText modelView;
    private EditText languageView;
    private EditText promptView;
    private LinearLayout headersGroup;
    private EditText headersView;
    private Spinner protocolView;
    private EditText timeoutView;
    private EditText maxRecordView;
    private EditText silenceView;
    private EditText longPressView;
    private EditText vadRmsView;
    private Switch appendSpaceView;
    private TextView statusView;
    private Button testButton;
    private TextView protocolHintView;
    private LinearLayout compatFields;
    private LinearLayout advancedContent;
    private TextView advancedToggle;
    private ScrollView scrollView;
    private final Map<String, AsrConfig.ServiceProfile> profiles = new LinkedHashMap<>();
    private String currentProtocol = AsrConfig.PROTO_DEEPSEEK;
    private boolean updatingUi;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        w.setStatusBarColor(BG);
        w.setNavigationBarColor(BG);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        setTitle("ggboard 设置");

        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setBackgroundColor(BG);
        scrollView.setClipToPadding(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(18), pad, dp(36));
        scrollView.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 大标题与说明，和 Gboard 设置页一样不使用传统 ActionBar。
        TextView title = text("ggboard 设置", 29, ON_SURFACE, true);
        root.addView(title);
        TextView subtitle = text("长按空格说话，松手结束并写入当前输入框", 14, ON_SURFACE_VARIANT, false);
        subtitle.setPadding(0, dp(6), 0, dp(20));
        root.addView(subtitle);

        AsrConfig c = AsrConfig.load(this);
        profiles.clear();
        profiles.putAll(AsrConfig.loadAllProfiles(this));
        profiles.put(c.protocol, c.toProfile());
        currentProtocol = c.protocol;

        // -------------------------------------------------------------
        // 卡片 1：识别服务
        // -------------------------------------------------------------
        LinearLayout serviceCard = card(root);
        serviceCard.addView(text("语音识别服务", 18, ON_SURFACE, true));
        TextView serviceSub = text("各服务独立记忆地址、密钥与参数，切换无需重填", 13, ON_SURFACE_VARIANT, false);
        serviceSub.setPadding(0, dp(2), 0, dp(14));
        serviceCard.addView(serviceSub);

        fieldLabel(serviceCard, "识别服务");
        protocolView = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, new String[]{
                "DeepSeek 语音识别（推荐）",
                "本地 TinyASR（离线内置）",
                "OpenAI 兼容 multipart",
                "原始 WAV POST",
                "JSON Base64 POST"
        });
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        protocolView.setAdapter(adapter);
        protocolView.setSelection(protocolIndex(c.protocol));
        protocolView.setBackground(null);
        protocolView.setPadding(dp(14), 0, dp(40), 0);
        FrameLayout protocolWrap = new FrameLayout(this);
        protocolWrap.setBackground(rounded(SURFACE_VARIANT, 16, dp(1), OUTLINE_VARIANT));
        protocolWrap.addView(protocolView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView protocolArrow = text("▾", 20, PRIMARY, true);
        protocolArrow.setGravity(Gravity.CENTER);
        protocolArrow.setClickable(true);
        protocolArrow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { protocolView.performClick(); }
        });
        FrameLayout.LayoutParams arrowLp = new FrameLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END | Gravity.CENTER_VERTICAL);
        protocolWrap.addView(protocolArrow, arrowLp);
        serviceCard.addView(protocolWrap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        gap(serviceCard, 14);

        urlView = field(serviceCard, "服务地址", c.url,
                urlHint(c.protocol),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false,
                urlHelper(c.protocol));
        urlLabelView = lastLabelView;
        urlHelperView = lastHelperView;
        keyGroup = new LinearLayout(this);
        keyGroup.setOrientation(LinearLayout.VERTICAL);
        serviceCard.addView(keyGroup, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        keyView = field(keyGroup, keyLabel(c.protocol), c.apiKey,
                "sk-...", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, false,
                "仅保存在本机；请求时放在 Authorization: Bearer 请求头中");
        keyLabelView = lastLabelView;
        protocolHintView = text(protocolHint(protocolIndex(c.protocol)), 12, ON_SURFACE_VARIANT, false);
        protocolHintView.setPadding(dp(2), dp(2), dp(2), 0);
        protocolHintView.setLineSpacing(0, 1.18f);
        serviceCard.addView(protocolHintView);

        // -------------------------------------------------------------
        // 卡片 2：语音输入手感
        // -------------------------------------------------------------
        LinearLayout voiceCard = card(root);
        voiceCard.addView(text("语音输入", 18, ON_SURFACE, true));
        TextView voiceSub = text("长按空格开始录音，再次点按空格结束并写入当前输入框", 13, ON_SURFACE_VARIANT, false);
        voiceSub.setPadding(0, dp(2), 0, dp(8));
        voiceCard.addView(voiceSub);

        longPressView = numberRow(voiceCard, "长按触发时长", "毫秒，250–1500；越短越灵敏", c.longPressMs);
        divider(voiceCard);
        silenceView = numberRow(voiceCard, "静音自动结束", "毫秒，0 为关闭；说完停顿后自动识别", c.silenceMs);
        divider(voiceCard);
        maxRecordView = numberRow(voiceCard, "最长录音", "秒，5–120；DeepSeek 单次上限 120 秒", c.maxRecordSec);
        divider(voiceCard);

        LinearLayout switchRow = new LinearLayout(this);
        switchRow.setOrientation(LinearLayout.HORIZONTAL);
        switchRow.setGravity(Gravity.CENTER_VERTICAL);
        switchRow.setPadding(0, dp(10), 0, dp(2));
        LinearLayout switchTexts = new LinearLayout(this);
        switchTexts.setOrientation(LinearLayout.VERTICAL);
        switchTexts.addView(text("识别后追加空格", 16, ON_SURFACE, false));
        switchTexts.addView(text("在识别结果末尾补一个空格", 12, ON_SURFACE_VARIANT, false));
        switchRow.addView(switchTexts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        appendSpaceView = new Switch(this);
        appendSpaceView.setShowText(false);
        appendSpaceView.setChecked(c.appendSpace);
        appendSpaceView.setTrackTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{PRIMARY, 0xFFC9C3DA}));
        appendSpaceView.setThumbTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{0xFFFFFFFF, 0xFFFFFFFF}));
        switchRow.addView(appendSpaceView);
        voiceCard.addView(switchRow);

        // -------------------------------------------------------------
        // 卡片 3：高级设置（默认折叠）
        // -------------------------------------------------------------
        LinearLayout advancedCard = card(root);
        LinearLayout advancedHeader = new LinearLayout(this);
        advancedHeader.setOrientation(LinearLayout.HORIZONTAL);
        advancedHeader.setGravity(Gravity.CENTER_VERTICAL);
        advancedHeader.setClickable(true);
        advancedHeader.setPadding(0, dp(2), 0, dp(2));
        LinearLayout advancedTexts = new LinearLayout(this);
        advancedTexts.setOrientation(LinearLayout.VERTICAL);
        advancedTexts.addView(text("高级设置", 17, ON_SURFACE, true));
        advancedTexts.addView(text("兼容协议、提示词、请求头与超时", 12, ON_SURFACE_VARIANT, false));
        advancedHeader.addView(advancedTexts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        advancedToggle = text("展开", 14, PRIMARY, true);
        advancedToggle.setPadding(dp(12), dp(8), dp(4), dp(8));
        advancedHeader.addView(advancedToggle);
        advancedCard.addView(advancedHeader);

        advancedContent = new LinearLayout(this);
        advancedContent.setOrientation(LinearLayout.VERTICAL);
        advancedContent.setVisibility(View.GONE);
        advancedCard.addView(advancedContent);
        View.OnClickListener toggleAdvanced = new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = advancedContent.getVisibility() != View.VISIBLE;
                advancedContent.setVisibility(show ? View.VISIBLE : View.GONE);
                advancedToggle.setText(show ? "收起" : "展开");
            }
        };
        advancedHeader.setOnClickListener(toggleAdvanced);
        advancedToggle.setOnClickListener(toggleAdvanced);

        compatFields = new LinearLayout(this);
        compatFields.setOrientation(LinearLayout.VERTICAL);
        compatFields.setPadding(0, dp(12), 0, 0);
        advancedContent.addView(compatFields);
        modelGroup = new LinearLayout(this);
        modelGroup.setOrientation(LinearLayout.VERTICAL);
        compatFields.addView(modelGroup, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        modelView = field(modelGroup, "模型（兼容协议）", c.model, "whisper-1 / whisper-large-v3 ...",
                InputType.TYPE_CLASS_TEXT, false, "DeepSeek / 本地 TinyASR 模式不使用此字段");
        languageView = field(compatFields, "语言", c.language, "auto / zh / en / ru / uk ...",
                InputType.TYPE_CLASS_TEXT, false, "auto 自动识别；本地 TinyASR 支持 zh-Hans / zh-Hant / en / ru / uk");
        promptView = field(compatFields, "提示词 / 热词 Prompt", c.prompt, "可填入专有名词、人名或标点风格提示",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true, "DeepSeek 模式不使用；本地 TinyASR 用作上下文热词偏置");

        headersGroup = new LinearLayout(this);
        headersGroup.setOrientation(LinearLayout.VERTICAL);
        advancedContent.addView(headersGroup, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        headersView = field(headersGroup, "额外请求头", c.extraHeaders,
                "每行一个 Name: value，例：X-API-Key: abc",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true,
                "对 HTTP 协议都会附加；Host、Content-Length 等会被忽略");

        LinearLayout advancedNumbers = new LinearLayout(this);
        advancedNumbers.setOrientation(LinearLayout.VERTICAL);
        advancedNumbers.setPadding(0, dp(4), 0, 0);
        advancedContent.addView(advancedNumbers);
        timeoutView = numberRow(advancedNumbers, "网络超时", "秒，3–300", c.timeoutSec);
        divider(advancedNumbers);
        vadRmsView = numberRow(advancedNumbers, "语音检测阈值", "RMS，100–5000；环境噪声大可调高", c.vadRms);

        // -------------------------------------------------------------
        // 操作按钮：圆润胶囊按钮，和 Gboard 的“完成”按钮呼应
        // -------------------------------------------------------------
        LinearLayout primaryRow = new LinearLayout(this);
        primaryRow.setOrientation(LinearLayout.HORIZONTAL);
        primaryRow.setPadding(0, dp(6), 0, 0);
        root.addView(primaryRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        testButton = pillButton("测试连接", false, false);
        testButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runTest(); }
        });
        primaryRow.addView(testButton, buttonLp());
        Button save = pillButton("保存", true, false);
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (saveFields(true)) {
                    if (!isGgboardDefaultIme()) {
                        setStatus("设置已保存，但当前默认输入法不是 ggboard。请到 系统设置 > 语言和输入法 切换为 ggboard，否则长按空格不会触发语音输入。", ERROR);
                    } else {
                        setStatus("设置已保存。默认输入法为 ggboard，长按空格即可开始说话，再点一下空格结束。", SUCCESS);
                    }
                    Toast.makeText(AsrSettingsActivity.this, "已保存", Toast.LENGTH_SHORT).show();
                }
            }
        });
        primaryRow.addView(save, buttonLp());

        LinearLayout secondaryRow = new LinearLayout(this);
        secondaryRow.setOrientation(LinearLayout.HORIZONTAL);
        secondaryRow.setPadding(0, dp(6), 0, 0);
        root.addView(secondaryRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Button grant = pillButton("授予录音权限", false, true);
        grant.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    setStatus("已拥有录音权限，可以直接使用 ggboard 的语音输入。", SUCCESS);
                } else {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                }
            }
        });
        secondaryRow.addView(grant, buttonLp());
        Button reset = pillButton("恢复默认", false, false);
        reset.setTextColor(PRIMARY);
        reset.setBackground(rounded(0x00000000, 26, dp(1), OUTLINE));
        reset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String keptKey = keyView.getText().toString();
                AsrConfig.ServiceProfile defProfile = AsrConfig.ServiceProfile.defaultFor(currentProtocol);
                defProfile.apiKey = keptKey;
                profiles.put(currentProtocol, defProfile);
                AsrConfig def = new AsrConfig();
                def.protocol = currentProtocol;
                def.applyProfile(defProfile);
                fillFields(def);
                setStatus("已恢复当前服务与语音输入的默认值（已保留 API Key，其他服务配置不受影响；尚未保存）。", ON_SURFACE_VARIANT);
            }
        });
        secondaryRow.addView(reset, buttonLp());

        // 状态卡片
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(rounded(SURFACE, 20, 0, 0));
        int sp = dp(16);
        statusCard.setPadding(sp, dp(14), sp, dp(14));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.setMargins(0, dp(14), 0, 0);
        root.addView(statusCard, statusLp);
        statusCard.addView(text("状态", 12, PRIMARY, true));
        statusView = text("", 14, ON_SURFACE_VARIANT, false);
        statusView.setPadding(0, dp(4), 0, 0);
        statusView.setLineSpacing(0, 1.18f);
        statusView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusCard.addView(statusView);
        boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!isGgboardDefaultIme()) {
            setStatus("当前默认输入法不是 ggboard，请到 系统设置 > 语言和输入法 把默认输入法切到 ggboard，否则长按空格不会触发语音输入。", ERROR);
        } else {
            setStatus("当前默认输入法：ggboard · 服务：" + AsrConfig.displayName(c.protocol)
                    + " · 录音权限：" + (granted ? "已授予" : "未授予")
                    + "。各服务独立记忆配置，切换后点“保存”生效。", ON_SURFACE_VARIANT);
        }

        TextView footer = text("支持 DeepSeek ASR、OpenAI 兼容 multipart（如本地 TinyASR）、原始 WAV 与 JSON Base64；切换识别服务会自动暂存并恢复各自的地址、密钥与参数。",
                12, ON_SURFACE_VARIANT, false);
        footer.setPadding(dp(4), dp(16), dp(4), 0);
        footer.setLineSpacing(0, 1.2f);
        root.addView(footer);

        // 协议切换时自动保存当前表单到原协议，并回填目标协议已记忆的配置。
        protocolView.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (updatingUi) return;
                String nextProtocol = protocolValue(position);
                if (!nextProtocol.equals(currentProtocol)) {
                    profiles.put(currentProtocol, readProfileFromForm());
                    currentProtocol = nextProtocol;
                    AsrConfig.ServiceProfile target = profiles.get(nextProtocol);
                    if (target == null) {
                        target = AsrConfig.ServiceProfile.defaultFor(nextProtocol);
                        profiles.put(nextProtocol, target);
                    }
                    applyProfileToForm(target);
                }
                applyProtocolUi(nextProtocol);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        applyProtocolUi(currentProtocol);

        scrollView.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
                return insets;
            }
        });
        setContentView(scrollView);
    }

    // ---------------------------------------------------------------------
    // 尺寸、字体、背景小工具
    // ---------------------------------------------------------------------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, float sizeSp, int color, boolean medium) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private GradientDrawable rounded(int fill, float radiusDp, int strokeWidthPx, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp((int) radiusDp));
        if (strokeWidthPx > 0) g.setStroke(strokeWidthPx, strokeColor);
        return g;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(SURFACE, 24, 0, 0));
        int p = dp(18);
        card.setPadding(p, p, p, dp(18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(14));
        parent.addView(card, lp);
        return card;
    }

    private void gap(LinearLayout parent, int dpHeight) {
        View v = new View(this);
        parent.addView(v, new LinearLayout.LayoutParams(1, dp(dpHeight)));
    }

    private void divider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(OUTLINE_VARIANT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.setMargins(dp(2), dp(8), dp(2), dp(2));
        parent.addView(v, lp);
    }

    private TextView lastLabelView;
    private TextView lastHelperView;

    private void fieldLabel(LinearLayout parent, String label) {
        TextView tv = text(label, 13, ON_SURFACE_VARIANT, true);
        tv.setPadding(dp(2), 0, 0, dp(6));
        parent.addView(tv);
        lastLabelView = tv;
    }

    private void styleField(final EditText e) {
        e.setBackground(rounded(SURFACE_VARIANT, 16, dp(1), OUTLINE_VARIANT));
        e.setTextColor(ON_SURFACE);
        e.setHintTextColor(0xFF8E8A9E);
        e.setTextSize(15);
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        e.setFocusable(true);
        e.setFocusableInTouchMode(true);
        e.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                e.setBackground(rounded(SURFACE_VARIANT, 16, dp(hasFocus ? 2 : 1), hasFocus ? PRIMARY : OUTLINE_VARIANT));
            }
        });
    }

    private EditText field(LinearLayout parent, String label, String value, String hint, int inputType, boolean multiline, String helper) {
        fieldLabel(parent, label);
        EditText e = new EditText(this);
        e.setText(value == null ? "" : value);
        e.setHint(hint);
        e.setSingleLine(!multiline);
        e.setInputType(inputType);
        if ((inputType & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            e.setTransformationMethod(PasswordTransformationMethod.getInstance());
        }
        if (multiline) {
            e.setMinLines(2);
            e.setGravity(Gravity.TOP | Gravity.START);
            e.setMaxLines(5);
        }
        styleField(e);
        parent.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (helper != null && !helper.isEmpty()) {
            TextView h = text(helper, 12, ON_SURFACE_VARIANT, false);
            h.setPadding(dp(2), dp(5), dp(2), dp(12));
            h.setLineSpacing(0, 1.15f);
            parent.addView(h);
            lastHelperView = h;
        } else {
            lastHelperView = null;
            gap(parent, 12);
        }
        return e;
    }

    private EditText numberRow(LinearLayout parent, String title, String subtitle, int value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 16, ON_SURFACE, false));
        TextView sub = text(subtitle, 12, ON_SURFACE_VARIANT, false);
        sub.setPadding(0, dp(3), dp(8), 0);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        EditText e = new EditText(this);
        e.setText(String.valueOf(value));
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setSingleLine(true);
        e.setGravity(Gravity.CENTER);
        e.setTextSize(16);
        e.setTextColor(ON_SURFACE);
        e.setSelectAllOnFocus(true);
        styleField(e);
        e.setPadding(dp(6), dp(6), dp(6), dp(6));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(dp(86), dp(46));
        elp.setMargins(dp(8), 0, 0, 0);
        row.addView(e, elp);
        parent.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private Button pillButton(String label, boolean filled, boolean tonal) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setStateListAnimator(null);
        if (filled) {
            b.setBackground(rounded(PRIMARY, 26, 0, 0));
            b.setTextColor(0xFFFFFFFF);
        } else if (tonal) {
            b.setBackground(rounded(PRIMARY_CONTAINER, 26, 0, 0));
            b.setTextColor(ON_PRIMARY_CONTAINER);
        } else {
            b.setBackground(rounded(SURFACE, 26, dp(1), OUTLINE));
            b.setTextColor(PRIMARY);
        }
        return b;
    }

    private LinearLayout.LayoutParams buttonLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        return lp;
    }

    // ---------------------------------------------------------------------
    // 配置读写与协议映射
    // ---------------------------------------------------------------------

    private static int protocolIndex(String p) {
        if (AsrConfig.PROTO_DEEPSEEK.equals(p)) return 0;
        if (AsrConfig.PROTO_TINYASR.equals(p)) return 1;
        if (AsrConfig.PROTO_RAW.equals(p)) return 3;
        if (AsrConfig.PROTO_JSON_B64.equals(p)) return 4;
        return 2;
    }

    private static String protocolValue(int index) {
        if (index == 0) return AsrConfig.PROTO_DEEPSEEK;
        if (index == 1) return AsrConfig.PROTO_TINYASR;
        if (index == 3) return AsrConfig.PROTO_RAW;
        if (index == 4) return AsrConfig.PROTO_JSON_B64;
        return AsrConfig.PROTO_OPENAI;
    }

    private static String protocolHint(int position) {
        switch (position) {
            case 0:
                return "DeepSeek 官方接口：POST /v1/tools/asr，只发送 multipart 的 file 字段，语种自动识别；支持 16 位 PCM WAV / Ogg Opus，单次最长 120 秒、最大 8 MiB。";
            case 1:
                return "内置离线 TinyASR（JNI 直调）：运行在 ggboard 自身进程内，无需后台服务或联网，重启手机即用。支持中英混说、自动标点与热词偏置。";
            case 2:
                return "OpenAI 兼容接口：multipart 发送 file，并附带 model、language、prompt、response_format 等字段。";
            case 3:
                return "原始 WAV POST：请求体直接发送 audio/wav 字节，响应可为纯文本或含 text/transcript/result 的 JSON。";
            default:
                return "JSON Base64 POST：请求体为 {\"audio_base64\":\"...\",\"format\":\"wav\",\"model\":\"...\"}，适合自建网关。";
        }
    }

    private static String urlHint(String protocol) {
        String p = AsrConfig.normalizeProtocol(protocol);
        if (AsrConfig.PROTO_DEEPSEEK.equals(p)) return "https://api.deepseek.com/v1/tools/asr";
        if (AsrConfig.PROTO_OPENAI.equals(p)) return "http://127.0.0.1:8787/v1/audio/transcriptions";
        return "http://127.0.0.1:8787/asr";
    }

    private static String urlHelper(String protocol) {
        String p = AsrConfig.normalizeProtocol(protocol);
        if (AsrConfig.PROTO_DEEPSEEK.equals(p)) {
            return "可填服务根地址、.../v1 或完整地址，自动补全 DeepSeek ASR 路径";
        }
        if (AsrConfig.PROTO_OPENAI.equals(p)) {
            return "可填根地址、.../v1 或完整路径，自动补全 /audio/transcriptions";
        }
        if (AsrConfig.PROTO_RAW.equals(p)) {
            return "填写接收原始 audio/wav POST 的完整地址";
        }
        return "填写接收 JSON Base64 POST 的完整地址";
    }

    private static String keyLabel(String protocol) {
        return AsrConfig.PROTO_DEEPSEEK.equals(AsrConfig.normalizeProtocol(protocol))
                ? "DeepSeek API Key" : "API Key（可选）";
    }

    private void applyProtocolUi(String protocol) {
        String p = AsrConfig.normalizeProtocol(protocol);
        int pos = protocolIndex(p);
        boolean isDeepSeek = AsrConfig.PROTO_DEEPSEEK.equals(p);
        boolean isTinyAsr = AsrConfig.PROTO_TINYASR.equals(p);
        protocolHintView.setText(protocolHint(pos));
        compatFields.setVisibility(isDeepSeek ? View.GONE : View.VISIBLE);
        if (modelGroup != null) modelGroup.setVisibility(isTinyAsr ? View.GONE : View.VISIBLE);
        if (keyGroup != null) keyGroup.setVisibility(isTinyAsr ? View.GONE : View.VISIBLE);
        if (headersGroup != null) headersGroup.setVisibility(isTinyAsr ? View.GONE : View.VISIBLE);
        if (urlLabelView != null) {
            urlLabelView.setText(isTinyAsr ? "模型目录（留空使用默认）" : "服务地址");
        }
        if (urlView != null) {
            urlView.setHint(isTinyAsr ? TinyAsrNative.defaultModelsDirPath(this) : urlHint(p));
        }
        if (urlHelperView != null) {
            if (isTinyAsr) {
                urlHelperView.setText("默认目录：" + TinyAsrNative.defaultModelsDirPath(this)
                        + "（需含 zh.tzf、silero_vad.onnx；可选 en-ru-uk.tzf、tinylid.bin）");
            } else {
                urlHelperView.setText(urlHelper(p));
            }
        }
        if (keyLabelView != null) keyLabelView.setText(keyLabel(p));
    }

    private AsrConfig.ServiceProfile readProfileFromForm() {
        AsrConfig.ServiceProfile sp = new AsrConfig.ServiceProfile();
        sp.url = urlView.getText().toString().trim();
        sp.apiKey = keyView.getText().toString().trim();
        sp.model = modelView.getText().toString().trim();
        sp.language = languageView.getText().toString().trim();
        sp.prompt = promptView.getText().toString();
        sp.extraHeaders = headersView.getText().toString();
        sp.sanitize();
        return sp;
    }

    private void applyProfileToForm(AsrConfig.ServiceProfile profile) {
        AsrConfig.ServiceProfile sp = profile == null
                ? AsrConfig.ServiceProfile.defaultFor(currentProtocol) : profile;
        updatingUi = true;
        try {
            urlView.setText(sp.url);
            keyView.setText(sp.apiKey);
            modelView.setText(sp.model);
            languageView.setText(sp.language);
            promptView.setText(sp.prompt);
            headersView.setText(sp.extraHeaders);
        } finally {
            updatingUi = false;
        }
    }

    private void fillFields(AsrConfig c) {
        c.sanitize();
        updatingUi = true;
        try {
            currentProtocol = c.protocol;
            profiles.put(c.protocol, c.toProfile());
            protocolView.setSelection(protocolIndex(c.protocol));
            urlView.setText(c.url);
            keyView.setText(c.apiKey);
            modelView.setText(c.model);
            languageView.setText(c.language);
            promptView.setText(c.prompt);
            headersView.setText(c.extraHeaders);
            timeoutView.setText(String.valueOf(c.timeoutSec));
            maxRecordView.setText(String.valueOf(c.maxRecordSec));
            silenceView.setText(String.valueOf(c.silenceMs));
            longPressView.setText(String.valueOf(c.longPressMs));
            vadRmsView.setText(String.valueOf(c.vadRms));
            appendSpaceView.setChecked(c.appendSpace);
            applyProtocolUi(c.protocol);
        } finally {
            updatingUi = false;
        }
    }

    private static int parseInt(EditText e, int fallback) {
        try {
            return Integer.parseInt(e.getText().toString().trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private boolean saveFields(boolean notify) {
        AsrConfig old = AsrConfig.load(this);
        AsrConfig.ServiceProfile currentProfile = readProfileFromForm();
        profiles.put(currentProtocol, currentProfile);
        AsrConfig c = new AsrConfig();
        c.protocol = currentProtocol;
        c.applyProfile(currentProfile);
        c.timeoutSec = parseInt(timeoutView, old.timeoutSec);
        c.maxRecordSec = parseInt(maxRecordView, old.maxRecordSec);
        c.silenceMs = parseInt(silenceView, old.silenceMs);
        c.longPressMs = parseInt(longPressView, old.longPressMs);
        c.vadRms = parseInt(vadRmsView, old.vadRms);
        c.appendSpace = appendSpaceView.isChecked();
        c.sanitize();
        if (AsrConfig.PROTO_TINYASR.equals(c.protocol)) {
            // 留空表示使用默认应用目录；自定义路径不要求 http:// 前缀。
        } else {
            if (c.url.isEmpty()) {
                if (notify) setStatus("请填写服务地址。默认参考：" + urlHint(c.protocol), ERROR);
                return false;
            }
            if (!(c.url.startsWith("http://") || c.url.startsWith("https://"))) {
                if (notify) setStatus("服务地址需以 http:// 或 https:// 开头。", ERROR);
                return false;
            }
            TinyAsrNative.release();
        }
        c.saveWithProfiles(this, profiles);
        fillFields(c);
        return true;
    }

    private void setStatus(String text, int color) {
        statusView.setTextColor(color);
        statusView.setText(text);
    }

    private void scrollToStatus() {
        scrollView.post(new Runnable() {
            @Override public void run() {
                View child = scrollView.getChildAt(0);
                if (child != null) scrollView.smoothScrollTo(0, child.getHeight());
            }
        });
    }

    private boolean isGgboardDefaultIme() {
        try {
            String id = android.provider.Settings.Secure.getString(getContentResolver(),
                    android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            return id != null && id.startsWith(getPackageName() + "/");
        } catch (Throwable t) {
            return true;
        }
    }

    private void runTest() {
        if (!saveFields(true)) return;
        final AsrConfig c = AsrConfig.load(this);
        if (AsrConfig.PROTO_DEEPSEEK.equals(c.protocol) && c.apiKey.isEmpty()) {
            setStatus("请先填写 DeepSeek API Key，再测试连接。", ERROR);
            scrollToStatus();
            Toast.makeText(this, "请先填写 DeepSeek API Key", Toast.LENGTH_SHORT).show();
            keyView.requestFocus();
            return;
        }
        testButton.setEnabled(false);
        testButton.setText("测试中…");
        testButton.setAlpha(0.55f);
        final boolean isTinyAsr = AsrConfig.PROTO_TINYASR.equals(c.protocol);
        setStatus(isTinyAsr
                ? "正在加载内置 TinyASR 模型并执行静音自检…"
                : "正在发送 0.5 秒静音 WAV 到 " + AsrConfig.displayName(c.protocol) + "…",
                ON_SURFACE_VARIANT);
        scrollToStatus();
        Toast.makeText(this, isTinyAsr ? "正在检测本地 TinyASR…" : "正在测试服务连接…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    long begin = System.currentTimeMillis();
                    if (isTinyAsr) {
                        final String info = TinyAsrNative.testAndInfo(AsrSettingsActivity.this, c);
                        final long cost = System.currentTimeMillis() - begin;
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                resetTestButton();
                                String shown = info.isEmpty() ? "模型就绪" : info;
                                setStatus("✓ 本地 TinyASR 就绪（" + cost + " ms）：" + shown, SUCCESS);
                                scrollToStatus();
                                Toast.makeText(AsrSettingsActivity.this, "本地 TinyASR 就绪（" + cost + " ms）", Toast.LENGTH_LONG).show();
                            }
                        });
                        return;
                    }
                    byte[] wav = AsrHttp.buildWav(new byte[16000], 16000);
                    final String text = AsrHttp.transcribe(c, wav);
                    final long cost = System.currentTimeMillis() - begin;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            resetTestButton();
                            String shown = text.isEmpty() ? "（返回内容为空，但 HTTP 请求成功）" : AsrHttp.shorten(text, 120);
                            setStatus("✓ 测试成功（" + cost + " ms）：" + shown, SUCCESS);
                            scrollToStatus();
                            Toast.makeText(AsrSettingsActivity.this, "测试成功：" + AsrHttp.shorten(shown, 40), Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (final Throwable t) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            resetTestButton();
                            String err = AsrHttp.shorten(t.getMessage() == null ? t.toString() : t.getMessage(), 220);
                            setStatus("✗ 测试失败：" + err, ERROR);
                            scrollToStatus();
                            Toast.makeText(AsrSettingsActivity.this, "测试失败：" + AsrHttp.shorten(err, 60), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }, "ggboard-Test").start();
    }

    private void resetTestButton() {
        testButton.setEnabled(true);
        testButton.setText("测试连接");
        testButton.setAlpha(1f);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC) {
            boolean ok = grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            setStatus(ok ? "录音权限已授予。" : "录音权限被拒绝：长按空格无法录音。可到系统设置 > 应用 > ggboard > 权限中开启麦克风。",
                    ok ? SUCCESS : ERROR);
            Toast.makeText(this, ok ? "已授予录音权限" : "未授予录音权限", Toast.LENGTH_SHORT).show();
        }
    }
}
