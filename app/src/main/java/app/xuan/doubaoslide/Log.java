package app.xuan.doubaoslide;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Process;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * 模块日志与诊断上报。
 *
 * <p>{@link #DEBUG} 是**运行时开关**：默认取 {@link Config#DEFAULT_DEBUG}，之后由
 * {@link #refresh()} 从框架远程配置读（设置页写、框架转发、注入侧是实时更新的内存副本）。
 * 设置页改完，下一次按键就生效，不需要重启输入法。
 *
 * <p>为什么不能是 {@code static final}：编译期常量会被 javac 内联，取 {@code false} 时
 * {@code if (Log.DEBUG)} 整块被删掉，运行时就再也打开不了了。
 *
 * <p>诊断（心跳 / 执行结果）走 {@link DiagReceiver}：注入进程发显式组件广播，带回远程配置里
 * 的令牌，App 侧校验后落进私有目录。设置页打开时会写 {@link Config#KEY_DIAG_PING}，框架
 * 把它转发给注入进程，这里收到就立刻回报一次当前状态——广播在 MIUI 上会因链式唤醒限制被拦
 * （目标 App 没在运行时静默丢弃），所以必须由设置页发起，等它活着时再报。
 *
 * <p>安装成功那一行和所有异常始终输出。
 */
final class Log {

    static volatile boolean DEBUG = Config.DEFAULT_DEBUG;

    private static final String TAG = "[DoubaoSlide] ";
    private static final String TAG_NAME = "DoubaoSlide";

    /** {@link #once} 已经打过的 key。预期内的失败不该每次触摸都刷屏。 */
    private static final Set<String> ONCE = Collections.synchronizedSet(new HashSet<String>());

    /** 框架接口；为 null 表示模块还没绑定（模块 App 进程里不会绑定）。 */
    private static volatile XposedInterface module;

    /** 远程配置（注入侧只读）；为 null 表示还没取过。 */
    private static volatile SharedPreferences remotePrefs;

    /** 取远程配置失败（框架不支持 / 异常）之后不再重试。 */
    private static volatile boolean prefsUnavailable;

    /** 是否已经挂上「设置页查询」监听。 */
    private static volatile boolean listenerRegistered;

    /** 注入进程的 Context；由钩子里拿到后记下来，供广播使用。 */
    private static volatile Context appCtx;

    /** 最近一次快捷键执行行；设置页查询时重报一次，App 没在运行时漏掉的也能补上。 */
    private static volatile String lastFireLine;

    /** 诊断上报的单线程写队列：唯一一条，守护线程，进程退出时不拖住。 */
    private static final java.util.concurrent.ExecutorService WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    new java.util.concurrent.ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "doubao-slide-diag");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    /** 已排队未写完的条数。用来给写线程一个上限，别让积压无限增长。 */
    private static final java.util.concurrent.atomic.AtomicInteger PENDING =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final int MAX_PENDING = 8;

    private Log() {
    }

    /** 绑定框架接口。只能在注入进程（{@code onPackageReady}）里调。 */
    static void bind(XposedInterface xp) {
        module = xp;
    }

    /** 记下一个可用的 Context（ImeService / 键盘视图）。 */
    static void rememberContext(Context c) {
        if (c != null) {
            appCtx = c;
        }
    }

    /**
     * 取远程配置（只取一次）。
     *
     * <p>远程配置在注入侧是框架维护的内存副本，读它不产生 IPC，也不用 stat 文件。
     * 读不到就沿用当前值——设置坏了不该让键盘变哑。
     */
    private static void ensurePrefs() {
        if (remotePrefs != null || prefsUnavailable) {
            return;
        }
        XposedInterface xp = module;
        if (xp == null) {
            return;
        }
        synchronized (Log.class) {
            if (remotePrefs != null || prefsUnavailable) {
                return;
            }
            try {
                if ((xp.getFrameworkProperties() & XposedInterface.PROP_CAP_REMOTE) == 0) {
                    prefsUnavailable = true;
                    once("config-read", "框架不支持远程配置，沿用当前值 DEBUG=" + DEBUG);
                    return;
                }
                remotePrefs = xp.getRemotePreferences(Config.PREFS);
            } catch (Throwable t) {
                // 框架不支持、接口抛异常：都走这里。只打一次，不每根手指刷一行。
                prefsUnavailable = true;
                once("config-read", "读设置失败，沿用当前值 DEBUG=" + DEBUG + "：" + t);
            }
        }
    }

    /** 重新读一次设置。每根手指按下时调一次。 */
    static void refresh() {
        ensurePrefs();
        SharedPreferences p = remotePrefs;
        if (p == null) {
            return;
        }
        try {
            DEBUG = p.getBoolean(Config.KEY_DEBUG, Config.DEFAULT_DEBUG);
        } catch (Throwable t) {
            prefsUnavailable = true;
            once("config-read", "读设置失败，沿用当前值 DEBUG=" + DEBUG + "：" + t);
        }
    }

    /**
     * 挂上「设置页查询」监听：设置页写 {@link Config#KEY_DIAG_PING} 时立刻回报当前状态。
     * 装配完成后调一次。
     */
    static void attachPrefs() {
        ensurePrefs();
        final SharedPreferences p = remotePrefs;
        if (p == null || listenerRegistered) {
            return;
        }
        synchronized (Log.class) {
            if (listenerRegistered) {
                return;
            }
            try {
                p.registerOnSharedPreferenceChangeListener(
                        new SharedPreferences.OnSharedPreferenceChangeListener() {
                            @Override
                            public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                                if (Config.KEY_DIAG_PING.equals(key)) {
                                    reportStatus();
                                } else if (Config.KEY_DEBUG.equals(key)) {
                                    DEBUG = sp.getBoolean(Config.KEY_DEBUG, Config.DEFAULT_DEBUG);
                                }
                            }
                        });
                listenerRegistered = true;
            } catch (Throwable t) {
                once("config-listen", "挂设置监听失败，设置页打开时不会主动回报：" + t);
            }
        }
    }

    /**
     * 注入进程里可用的 Context：优先记下来的那个，其次 Application，最后才是 ImeService
     * 实例（它构造时还没 attach，不能当 Context 用，所以排最后）。
     */
    private static Context appContext() {
        Context c = appCtx;
        if (c != null) {
            return c;
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                appCtx = (Context) app;
                return appCtx;
            }
        } catch (Throwable t) {
            once("app-context", "取 Application 上下文失败：" + t);
        }
        c = Actions.contextOf();
        if (c != null) {
            appCtx = c;
        }
        return c;
    }

    /** 设置页打开时（框架转发 ping）立刻回报一次当前状态。 */
    private static void reportStatus() {
        Context ctx = appContext();
        if (ctx == null) {
            once("report-nocontext", "收到设置页查询但拿不到 Context，本次不回报");
            return;
        }
        heartbeat(ctx, XposedEntry.processName(), SlideHook.HOOKED, SlideHook.SERVICE_READY);
        String last = lastFireLine;
        if (last != null) {
            submit(ctx, Config.DIAG_FIRE, last,
                    "fire-log", "写执行结果失败，设置页的「最近快捷键」会不准：");
        }
    }

    /**
     * 记一行心跳，供设置页显示「最近注入」。
     *
     * <p><b>第三段是"钩子挂上了吗"。</b>前两段只说明"这个进程被注入了"，
     * 而豆包升级后 {@code nativeTouch} 签名一变，进程照常注入、键盘照常能用，
     * 只是手势没了——那是最难查的一种坏法。所以心跳要记下钩子的状态，
     * 让设置页能区分"没注入"和"注入了但钩子没挂上"。
     *
     * @param hooked 钩子是否真的挂上了（{@code nativeTouch} 找到并 hook 成功）
     * @param svc    动作通道是否接上（{@code ImeService} 的构造钩子装好）
     */
    static void heartbeat(Context ctx, String processName, boolean hooked, boolean svc) {
        if (ctx == null) {
            return;
        }
        String line = System.currentTimeMillis() + " " + processName
                + " pid=" + Process.myPid()
                + " hooked=" + hooked + " svc=" + svc;
        submit(ctx, Config.DIAG_HEARTBEAT, line,
                "heartbeat", "写心跳失败，设置页的「最近注入」会不准：");
    }

    /**
     * 记一行快捷键执行结果，供设置页判断「模块还可用吗」。
     *
     * <p>结果分类见 {@link Actions#LAST_RESULT}。写失败只影响诊断显示，不影响手势。
     */
    static void fire(final String action, final String result) {
        String line = System.currentTimeMillis() + " " + action + " result=" + result;
        lastFireLine = line;
        Context ctx = Actions.contextOf();
        if (ctx == null) {
            once("fire-log", "没有上下文，执行结果未上报：" + action + " " + result);
            return;
        }
        submit(ctx, Config.DIAG_FIRE, line,
                "fire-log", "写执行结果失败，设置页的「最近快捷键」会不准：");
    }

    /**
     * 把一行诊断丢给后台线程发给模块 App。
     *
     * <p>这条跑在输入法 UI 线程上（ImeService 创建、手势收尾），所以丢给后台线程；
     * 广播本身是异步的，发送调用很快返回。积压到上限说明队列在堵，这时宁可丢一行诊断。
     */
    private static void submit(final Context ctx, final String kind, final String line,
                               final String onceKey, final String onceMsg) {
        if (PENDING.get() >= MAX_PENDING) {
            return;
        }
        PENDING.incrementAndGet();
        try {
            WRITER.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (DEBUG) {
                            Log.i("诊断上报 " + kind + "：" + line);
                        }
                        SharedPreferences p = remotePrefs;
                        String token = p != null
                                ? p.getString(Config.KEY_DIAG_TOKEN, null) : null;
                        if (token == null) {
                            // 令牌由设置页第一次打开时生成；在那之前 App 侧也不会验过它。
                            once("diag-token", "还没有诊断令牌（打开一次设置页后生成），本次不上报 "
                                    + kind);
                            return;
                        }
                        Intent intent = new Intent();
                        intent.setClassName(Config.PKG, Config.DIAG_RECEIVER);
                        // 模块 App 刚装完 / 被强制停止时处于 stopped 状态，默认**收不到**广播
                        // （Android 3.1+ 的停止状态规则，静默丢弃、没有任何日志）。
                        // 加上这个 flag 才能把刚装好的模块叫醒接收第一条心跳。
                        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                        intent.putExtra(Config.DIAG_EXTRA_KIND, kind);
                        intent.putExtra(Config.DIAG_EXTRA_LINE, line);
                        intent.putExtra(Config.DIAG_EXTRA_TOKEN, token);
                        ctx.sendBroadcast(intent);
                    } catch (Throwable t) {
                        // 目标 App 未安装 / 广播被拦截都会走到这里：只记一次，不影响手势。
                        once(onceKey, onceMsg + t);
                    } finally {
                        PENDING.decrementAndGet();
                    }
                }
            });
        } catch (Throwable t) {
            PENDING.decrementAndGet();
            once(onceKey, onceMsg + t);
        }
    }

    static void i(String msg) {
        if (DEBUG) {
            write(android.util.Log.INFO, TAG + msg, null);
        }
    }

    /** 始终输出的生命周期行：用来确认模块真的注入了这个进程。 */
    static void always(String msg) {
        write(android.util.Log.INFO, TAG + msg, null);
    }

    static void w(String msg) {
        write(android.util.Log.WARN, TAG + "W " + msg, null);
    }

    /**
     * 只打一次的警告。
     *
     * <p>给"预期内、会反复发生"的失败用：服务未绑定、设备不支持触感、补发缓冲溢出。
     * 这类事件每次触摸都可能出现，逐次打会把日志淹掉；一次不打就是静默吞掉。
     *
     * @param key 去重键。不同来源要用不同 key，否则一个来源的失败会压掉另一个的。
     */
    static void once(String key, String msg) {
        if (ONCE.add(key)) {
            write(android.util.Log.WARN, TAG + "W " + msg, null);
        }
    }

    /**
     * 异常。消息一行，堆栈作为 Throwable 一起交给框架。
     *
     * <p>堆栈只给真异常用：拿异常兜业务分支还打堆栈是 P1 红线，日志会变成堆栈垃圾场。
     */
    static void e(String msg, Throwable t) {
        write(android.util.Log.ERROR, TAG + "E " + msg, t);
    }

    private static void write(int priority, String msg, Throwable t) {
        XposedInterface xp = module;
        if (xp == null) {
            return;
        }
        try {
            if (t != null) {
                xp.log(priority, TAG_NAME, msg, t);
            } else {
                xp.log(priority, TAG_NAME, msg);
            }
        } catch (Throwable logFail) {
            // 日志通道本身坏了（框架接口异常）：退到系统日志，不能吞掉。
            android.util.Log.e(TAG_NAME, msg, logFail);
        }
    }
}
