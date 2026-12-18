package app.xuan.doubaoslide;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

/**
 * 诊断接收端（跑在模块 App 进程）：接收输入法进程上报的心跳与快捷键执行结果。
 *
 * <p><b>为什么需要它。</b>libxposed 的远程配置与远程文件在注入进程里都只读，
 * 框架没有提供"注入进程 → 模块 App"的写通道（legacy 的 {@code xposedsharedprefs}
 * 共享目录已随 API 82 退役）。设置页要回答"模块此刻还能不能干活"，只能由输入法进程
 * 把运行时事实主动报回来。内容只有两行文本：心跳行与执行结果行。
 *
 * <p><b>为什么是广播而不是 ContentProvider。</b>实测（Android 16）豆包进程调
 * {@code ContentResolver.call} 访问本模块的 provider 会被包可见性过滤掉，
 * 报 {@code IllegalArgumentException: Unknown authority}——豆包的清单不在我们手里，
 * 改不了它的 {@code <queries>}。显式组件的广播不受包可见性影响。
 *
 * <p><b>为什么还要设置页先 ping。</b>实测（HyperOS / Android 16）目标 App 没在运行时，
 * 广播会被 MIUI 标成 {@code Security_WakePath Restrict} 静默跳过；目标 App 活着才
 * {@code DELIVERED}。所以设置页打开时先经远程配置写 {@link Config#KEY_DIAG_PING}，
 * 注入进程收到就让框架把这一声喊出去——那时本进程正活着，能收到。
 *
 * <p><b>安全边界。</b>广播必须显式指定组件、接收器导出才能跨 UID 到达。发送方用一次性
 * 令牌校验（{@link Config#KEY_DIAG_TOKEN}，模块 App 生成、经框架远程配置只转发给作用域内
 * 的注入进程），拿不到或对不上的一律丢弃。写入目标固定为 App 私有目录下的两个文件
 * （{@link Config#HEARTBEAT} / {@link Config#FIRE}），4KB 滚动窗口，不接受文件名。
 */
public class DiagReceiver extends BroadcastReceiver {

    private static final String TAG = "DoubaoSlideDiagReceiver";

    /** 设置页刷新回调；进程内唯一，收到一行就触发一次重读。 */
    private static volatile Runnable sListener;

    static void setListener(Runnable r) {
        sListener = r;
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!isTrustedSender(context, intent)) {
            return;
        }
        String kind = intent.getStringExtra(Config.DIAG_EXTRA_KIND);
        String line = intent.getStringExtra(Config.DIAG_EXTRA_LINE);
        if (line == null) {
            return;
        }
        if (Config.DIAG_HEARTBEAT.equals(kind)) {
            append(context, Config.HEARTBEAT, line);
        } else if (Config.DIAG_FIRE.equals(kind)) {
            append(context, Config.FIRE, line);
        }
        Runnable r = sListener;
        if (r != null) {
            r.run();
        }
    }

    /**
     * 用令牌校验发送方。令牌存在本 App 的私有 SharedPreferences 里（设置页生成），
     * 别的 App 读不到；注入进程那份是框架远程配置转发的副本。
     */
    private boolean isTrustedSender(Context ctx, Intent intent) {
        SharedPreferences local = ctx.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        String want = local.getString(Config.KEY_DIAG_TOKEN, null);
        String got = intent.getStringExtra(Config.DIAG_EXTRA_TOKEN);
        if (want == null || got == null || !want.equals(got)) {
            android.util.Log.w(TAG, "诊断广播校验失败，丢弃");
            return false;
        }
        return true;
    }

    /** 追加一行；超过 {@link Config#LOG_WINDOW} 就从头写（与读侧窗口同一个数）。 */
    private void append(Context ctx, String name, String line) {
        try {
            File file = new File(ctx.getFilesDir(), name);
            long len = file.length();
            boolean append = len > 0 && len < Config.LOG_WINDOW;
            try (Writer w = new OutputStreamWriter(
                    new FileOutputStream(file, append), StandardCharsets.UTF_8)) {
                w.write(line + "\n");
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "写诊断文件失败：" + name, t);
        }
    }
}
