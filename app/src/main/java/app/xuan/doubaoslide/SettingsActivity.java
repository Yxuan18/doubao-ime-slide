package app.xuan.doubaoslide;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.concurrent.CopyOnWriteArraySet;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * 设置页：一个运行时开关 + 一屏诊断。
 *
 * <p><b>界面原则</b>：整页只在回答两件事——「怎么设」和「现在成不成」。上半是开关，
 * 一条线之后是状态句与详情。状态句排在第一个：这一页真正的问题是"注入成功了吗"，
 * 不该埋在版本号和路径后面。
 *
 * <p>颜色跟系统主题走，不自己发明配色；全页只有一个彩色元素（开关轨道）。
 * 规则线只画在"换了一件事说"的地方，不逐行画。等宽字体只给需要字符对齐的数据
 * （路径、pid、时间），版本号和大白话用系统字族。
 *
 * <p>这个 Activity 跑在**模块自己的进程**里，不在豆包进程里。设置写的是框架的
 * 远程配置（{@link XposedService#getRemotePreferences(String)}，libxposed API 102），
 * 由 LSPosed 转发给输入法进程；诊断文件由 {@link DiagReceiver} 落进本进程私有目录。
 * 打开本页时会经远程配置 ping 一次，让输入法进程当场回报当前状态（见 {@link #requestStatus}）。
 */
public class SettingsActivity extends Activity {

    /** 本 Activity 跑在模块自己的进程里、不是注入进程，没有 libxposed 日志出口，用系统日志。 */
    private static final String TAG = "DoubaoSlideSettings";

    // ------------------------------------------------------------------ 框架服务

    /** LSPosed 服务；未绑定或已断开时为 null。 */
    private static volatile XposedService sService;

    /** 远程配置（null = 还没取到 / 服务未连接 / 框架不支持）。 */
    private static volatile SharedPreferences sRemotePrefs;

    private static boolean sServiceListenerRegistered;

    /** 当前存活的设置页（一般只有一个）；服务状态变化时逐个通知。 */
    private static final CopyOnWriteArraySet<SettingsActivity> sWatchers =
            new CopyOnWriteArraySet<SettingsActivity>();

    /**
     * 注册 LSPosed 服务监听（每个进程只注册一次）。
     *
     * <p>LSPosed 在模块 App 进程启动时会经 {@code XposedProvider} 把服务 binder 送进来，
     * 可能早于也可能晚于这里注册：早到的那份由 {@code XposedServiceHelper} 缓存在内部，
     * {@code registerListener} 会立刻回放。
     */
    private static void registerServiceListenerOnce() {
        synchronized (SettingsActivity.class) {
            if (sServiceListenerRegistered) {
                return;
            }
            sServiceListenerRegistered = true;
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService service) {
                    synchronized (SettingsActivity.class) {
                        sService = service;
                        sRemotePrefs = null;
                    }
                    notifyServiceChanged();
                }

                @Override
                public void onServiceDied(XposedService service) {
                    synchronized (SettingsActivity.class) {
                        if (sService == service) {
                            sService = null;
                            sRemotePrefs = null;
                        }
                    }
                    notifyServiceChanged();
                }
            });
        }
    }

    private static void notifyServiceChanged() {
        for (final SettingsActivity activity : sWatchers) {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    activity.onServiceChanged();
                }
            });
        }
    }

    /** 远程配置；服务未连接 / 框架不支持时返回 null。 */
    private static SharedPreferences remotePrefs() {
        XposedService service = sService;
        if (service == null) {
            return null;
        }
        SharedPreferences p = sRemotePrefs;
        if (p != null) {
            return p;
        }
        synchronized (SettingsActivity.class) {
            if (sRemotePrefs != null) {
                return sRemotePrefs;
            }
            try {
                if ((service.getFrameworkProperties() & XposedService.PROP_CAP_REMOTE) == 0) {
                    android.util.Log.w(TAG, "框架不支持远程配置（PROP_CAP_REMOTE 缺失）");
                    return null;
                }
                p = service.getRemotePreferences(Config.PREFS);
                sRemotePrefs = p;
                return p;
            } catch (Throwable t) {
                android.util.Log.w(TAG, "取远程配置失败：" + t);
                return null;
            }
        }
    }

    // ------------------------------------------------------------------ 界面

    private int colorAccent;
    private int colorPrimary;
    private int colorSecondary;
    private int colorDivider;

    private Switch debugSwitch;
    private TextView statusView;
    private LinearLayout detailRows;

    /** 程序化 setChecked 会触发监听器，用这个标记把「回填」和「用户操作」分开。 */
    private boolean binding;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        registerServiceListenerOnce();
        resolveThemeColors();
        setContentView(buildUi());
    }

    @Override
    protected void onStart() {
        super.onStart();
        sWatchers.add(this);
        // 诊断广播到达时立刻重读（DiagReceiver 与这里同进程）；只在页面可见时挂。
        DiagReceiver.setListener(new Runnable() {
            @Override
            public void run() {
                refreshDiagnostics();
            }
        });
        onServiceChanged();
    }

    @Override
    protected void onStop() {
        DiagReceiver.setListener(null);
        sWatchers.remove(this);
        super.onStop();
    }

    /** 服务状态或设置值变化后，把开关和诊断区一起刷新。 */
    private void onServiceChanged() {
        if (debugSwitch == null) {
            return;
        }
        SharedPreferences p = remotePrefs();
        binding = true;
        debugSwitch.setEnabled(p != null);
        debugSwitch.setChecked(p != null
                ? p.getBoolean(Config.KEY_DEBUG, Config.DEFAULT_DEBUG)
                : Config.DEFAULT_DEBUG);
        binding = false;
        refreshDiagnostics();
        // 刚打开页面 / 服务刚连上：向注入进程要一次最新状态。
        if (p != null) {
            requestStatus(p);
        }
    }

    // ------------------------------------------------------------------ 诊断查询

    /**
     * 诊断令牌：存在本 App 私有目录里，发给注入进程随广播带回（见 {@link DiagReceiver}）。
     * 第一次打开设置页时生成。
     */
    private String ensureDiagToken() {
        SharedPreferences local = getSharedPreferences(Config.PREFS, MODE_PRIVATE);
        String token = local.getString(Config.KEY_DIAG_TOKEN, null);
        if (token == null) {
            token = java.util.UUID.randomUUID().toString();
            local.edit().putString(Config.KEY_DIAG_TOKEN, token).apply();
        }
        return token;
    }

    /**
     * 让注入进程立刻回报一次当前状态。
     *
     * <p>为什么不让注入进程自己推送：HyperOS 上目标 App 没在运行时，显式广播会被
     * {@code Security_WakePath Restrict} 静默跳过（dumpsys 里可见），只有本页进程活着
     * 才收得到。所以由本页写远程配置的 {@link Config#KEY_DIAG_PING}，框架转发给注入进程，
     * 注入进程再广播回来——那一刻本进程正活着，能送达。
     */
    private void requestStatus(SharedPreferences p) {
        try {
            String token = ensureDiagToken();
            SharedPreferences.Editor e = p.edit()
                    .putLong(Config.KEY_DIAG_PING, System.currentTimeMillis());
            if (!token.equals(p.getString(Config.KEY_DIAG_TOKEN, null))) {
                // 注入进程的远程配置里还没有令牌：和 ping 同一次提交带过去。
                e.putString(Config.KEY_DIAG_TOKEN, token);
            }
            if (!e.commit()) {
                android.util.Log.w(TAG, "发送状态查询失败（框架服务不可达）");
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "发送状态查询异常：" + t);
        }
    }

    // ------------------------------------------------------------------ 主题

    private void resolveThemeColors() {
        colorPrimary = themeColor(android.R.attr.textColorPrimary, 0xFF1A1A1A);
        // 不用 ?android:attr/colorAccent：本机 MIUI 把 DeviceDefault 的强调色改成了灰，
        // 开关"开"和"关"就只差拨杆位置。用自己定的赭石色。
        colorAccent = getResources().getColor(R.color.accent, getTheme());
        colorSecondary = themeColor(android.R.attr.textColorSecondary, 0xFF6B6B6B);
        // 分割线用正文色的 10% 透明度，深浅色下都自然
        colorDivider = (colorPrimary & 0x00FFFFFF) | 0x1A000000;
    }

    private int themeColor(int attr, int fallback) {
        TypedValue tv = new TypedValue();
        if (!getTheme().resolveAttribute(attr, tv, true)) {
            return fallback;
        }
        if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
            return tv.data;
        }
        if (tv.resourceId != 0) {
            return getResources().getColor(tv.resourceId, getTheme());
        }
        return fallback;
    }

    // ------------------------------------------------------------------ 布局

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int side = dp(24);
        root.setPadding(side, dp(28), side, dp(36));

        TextView title = text(getString(R.string.app_name), 24, colorPrimary);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        root.addView(title);

        TextView subtitle = text("按住字母下滑，执行复制、粘贴、剪切、全选、撤销。", 14, colorSecondary);
        subtitle.setLineSpacing(dp(2), 1f);
        root.addView(subtitle, paramsTop(dp(8)));

        root.addView(buildSwitchRow(), paramsTop(dp(22)));

        // 这条线分开两件事：上面是"怎么设"，下面是"现在怎么样"。
        root.addView(hairline(), hairlineParams(dp(18), 0));

        // 状态句。整页真正的问题是"注入成功了吗"，所以它排在第一个。
        statusView = text("", 15, colorPrimary);
        statusView.setLineSpacing(dp(5), 1f);
        root.addView(statusView, paramsTop(dp(18)));

        detailRows = new LinearLayout(this);
        detailRows.setOrientation(LinearLayout.VERTICAL);
        root.addView(detailRows, paramsTop(dp(10)));

        root.addView(hairline(), hairlineParams(dp(22), 0));
        TextView note = text(
                "这些值由输入法进程上报，打开本页时会主动查询一次，仅供排障。设置经 LSPosed 的"
                        + "远程配置下发给输入法进程；「设置通道」显示未连接时，开关改了传不过去。",
                12, colorSecondary);
        note.setLineSpacing(dp(3), 1f);
        root.addView(note, paramsTop(dp(12)));

        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private View buildSwitchRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        row.setMinimumHeight(dp(52));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text("详细日志", 15, colorPrimary));

        TextView desc = text("每次按键都写入 LSPosed 日志。改完立刻生效，不用重启输入法。",
                13, colorSecondary);
        desc.setLineSpacing(dp(2), 1f);
        col.addView(desc, paramsTop(dp(3)));

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        debugSwitch = new Switch(this);
        debugSwitch.setShowText(false);            // 文字放在左边，开关只要拨杆
        // 平台默认的轨道在深浅两套主题里都是灰的，"开"和"关"只靠拨杆位置区分，
        // 一瞥之下容易读错。接系统强调色，状态就一眼可辨。
        // 轨道与拨杆用同一套状态色：开=赭石底+白拨杆，关=浅灰底+灰拨杆。
        // 只上轨道的话，MIUI 默认的蓝色拨杆会跟赭石撞色。
        debugSwitch.setTrackTintList(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{colorAccent, (colorPrimary & 0x00FFFFFF) | 0x33000000}));
        // 拨杆始终是白的：状态只由轨道颜色和拨杆位置表达，少一个变量。
        // （不设的话 MIUI 会给一个系统蓝的拨杆，跟赭石撞色。）
        debugSwitch.setThumbTintList(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{0xFFFFFFFF, 0xFFFFFFFF}));
        SharedPreferences p = remotePrefs();
        debugSwitch.setChecked(p != null
                ? p.getBoolean(Config.KEY_DEBUG, Config.DEFAULT_DEBUG)
                : Config.DEFAULT_DEBUG);
        debugSwitch.setEnabled(p != null);
        debugSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton button, boolean checked) {
                if (binding) {
                    return;
                }
                apply(checked);
            }
        });
        LinearLayout.LayoutParams sw = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sw.leftMargin = dp(16);
        row.addView(debugSwitch, sw);

        // 整行可点，不只靠那个小拨杆
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (debugSwitch.isEnabled()) {
                    debugSwitch.toggle();
                }
            }
        });
        return row;
    }

    /** 发丝线。高度必须是固定值——用 WRAP_CONTENT 会被撑满整屏。 */
    private View hairline() {
        View v = new View(this);
        v.setBackgroundColor(colorDivider);
        return v;
    }

    private LinearLayout.LayoutParams hairlineParams(int topMarginDp, int insetLeftDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
        lp.topMargin = topMarginDp;
        lp.leftMargin = insetLeftDp;
        return lp;
    }

    private TextView text(String s, int sp, int color) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setGravity(Gravity.START);
        return tv;
    }

    private LinearLayout.LayoutParams paramsTop(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMarginDp;
        return lp;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    // ------------------------------------------------------------------ 写入

    private void apply(boolean value) {
        SharedPreferences p = remotePrefs();
        if (p == null) {
            // 没有设置通道：把开关拨回去，不要把用户的选择悄悄吞掉。
            onServiceChanged();
            return;
        }
        try {
            // commit 而不是 apply：框架服务要立刻收到更新，紧接着还要按新值刷新本页。
            boolean ok = p.edit().putBoolean(Config.KEY_DEBUG, value).commit();
            if (!ok) {
                android.util.Log.w(TAG, "写远程配置失败（框架服务不可达）");
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "写远程配置异常：" + t);
        }
        refreshDiagnostics();
    }

    // ------------------------------------------------------------------ 诊断

    private void refreshDiagnostics() {
        if (detailRows == null || statusView == null) {
            return;
        }
        detailRows.removeAllViews();

        SharedPreferences p = remotePrefs();
        Diagnostics.Snapshot hb = Diagnostics.read(getFilesDir());

        statusView.setText(statusSentence(hb, p != null));
        // 没注入时这句要弱下来，别让人以为出现了错误；注入成功才是正文色。
        statusView.setTextColor(hb.found ? colorPrimary : colorSecondary);

        String self = versionOf(getPackageName());
        addRow("模块", self == null ? "读取失败" : self, false);
        String ime = versionOf(Diagnostics.IME_PKG);
        addRow("豆包输入法", ime == null ? "未安装或读取失败" : ime, false);
        String current;
        if (p == null) {
            current = sService != null ? "远程配置不可用" : "设置通道未连接";
        } else if (p.contains(Config.KEY_DEBUG)) {
            current = p.getBoolean(Config.KEY_DEBUG, Config.DEFAULT_DEBUG)
                    ? "开，已保存" : "关，已保存";
        } else {
            current = "还没写入过，用的是默认值";
        }
        addRow("当前值", current, false);
        addRow("最近快捷键", hb.fireText == null ? "还没有执行过" : hb.fireText, true);
        addRow("设置通道", channelState(p), true);
        addRow("键盘进程", hb.detail, true);
    }

    /**
     * 页面最上面那句话：模块此刻**能不能干活**。
     *
     * <p>不拿版本号当判据——版本是代理信号，豆包每发一个小版本就误报，
     * 而手势未必真的坏了。这里只用输入法进程报上来的运行时事实：
     * 钩子挂上没、动作通道接上没、上一次快捷键执行到了哪一步。
     *
     * <p>四种失败各说各的话，因为修法完全不同：
     * 没注入要去 LSPosed 里开；钩子没挂上说明豆包改了钩子目标；
     * 动作通道没接上说明 ImeService 变了；执行失败说明调用链断了。
     */
    private String statusSentence(Diagnostics.Snapshot hb, boolean settingsReady) {
        if (!hb.found) {
            return "还没有记录到模块注入键盘进程。在 LSPosed 里启用本模块、"
                    + "作用域勾上「豆包输入法」，然后重启一次输入法。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("模块已注入键盘进程，最后一次是 ").append(hb.ageText).append("。");
        if (!settingsReady) {
            sb.append("\n但设置通道未连接——开关改了也传不过去。");
        }
        // 钩子没挂上：进程在、手势不在，而"注入成功"这句话会把人往错的方向引。
        if (hb.hookedKnown && !hb.hooked) {
            sb.append("\n但手势钩子没挂上——豆包输入法的触摸接口变了，"
                    + "模块抓不到按键，下滑不会触发。");
        } else if (hb.svcKnown && !hb.svc) {
            // 钩子挂上了但动作通道没接上：手势判得出来，快捷键执行不了。
            sb.append("\n但动作通道没接上——手势能判出来，快捷键不会执行。");
        } else if (isBrokenFire(hb.fireResult)) {
            // 运行时证据：上一次快捷键确实执行失败了，且失败在模块这一侧。
            sb.append("\n上一次快捷键没执行成功（").append(hb.fireText)
                    .append("）——动作通道可能已经不通了。");
        }
        return sb.toString();
    }

    /**
     * 执行结果里哪些属于"模块坏了"。
     *
     * <p>{@code ok} 正常；{@code editor} 是编辑器自己拒绝（没选区时复制、空撤销栈时撤销），
     * 日常就会发生，**不能报警**——把它当故障和拿版本号当判据是同一个错误。
     */
    private static boolean isBrokenFire(String result) {
        return "nochannel".equals(result) || "noresid".equals(result)
                || "exception".equals(result);
    }

    /** 设置通道的状态行：服务连没连上、框架支不支持远程配置。 */
    private String channelState(SharedPreferences p) {
        XposedService service = sService;
        if (service == null) {
            return "未连接 LSPosed 服务（在 LSPosed 里启用本模块后重开此页）";
        }
        if (p == null) {
            return "已连接，但框架不支持远程配置";
        }
        try {
            return "已连接 LSPosed 服务（API " + service.getApiVersion() + "）";
        } catch (Throwable t) {
            return "已连接 LSPosed 服务（读取版本失败：" + t + "）";
        }
    }

    private void addRow(String label, String value, boolean mono) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(7), 0, dp(7));

        TextView l = text(label, 13, colorSecondary);
        l.setWidth(dp(88));
        l.setPadding(0, dp(1), dp(8), 0);
        row.addView(l);

        TextView v = text(value, mono ? 12 : 13, mono ? colorSecondary : colorPrimary);
        if (mono) {
            v.setTypeface(Typeface.MONOSPACE);
            v.setTextIsSelectable(true);
        }
        v.setLineSpacing(dp(3), 1f);
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        detailRows.addView(row);
    }

    /**
     * 读已安装包的版本号。
     *
     * @return 版本号；**没装**返回 {@code null}；读取出异常也返回 {@code null}，
     *         但会记一行日志——区分"没装"和"读不到"靠日志，不靠往返回值里塞哨兵字符串
     *         （哨兵和真版本号混在同一个通道里，调用方迟早会把"读取失败"当成版本号用）。
     */
    private String versionOf(String pkg) {
        try {
            return getPackageManager().getPackageInfo(pkg, 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            android.util.Log.i(TAG, pkg + " 未安装");
            return null;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "读取 " + pkg + " 版本号失败：" + t);
            return null;
        }
    }
}
