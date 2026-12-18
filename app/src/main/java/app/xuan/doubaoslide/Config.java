package app.xuan.doubaoslide;

/**
 * 设置与诊断的存储契约：**模块 App 与注入进程两端必须用同一组名字**。
 *
 * <p>跨进程怎么走通的（libxposed API 102，LSPosed 2.1.0+）：
 * <ol>
 *   <li><b>配置（App → 注入）</b>：框架的远程配置。模块 App 通过
 *       {@code io.github.libxposed.service.XposedService.getRemotePreferences(group)} 写，
 *       注入进程通过 {@code XposedInterface.getRemotePreferences(group)} 只读；
 *       框架在两端之间转发变更（注入侧是内存副本 + 回调，不用每次 stat）。</li>
 *   <li><b>诊断（注入 → App）</b>：libxposed 的远程通道在注入侧只读，框架没有提供反向
 *       写通道；老办法（{@code xposedsharedprefs} 共享目录 + 0666 文件）随 legacy API 82
 *       一起退役。所以改成自建的 {@link DiagReceiver}：输入法进程发显式组件广播，
 *       App 侧校验一次性令牌后落进自己的私有目录。</li>
 *   <li><b>查询（App → 注入）</b>：广播在 MIUI 上会因「链式唤醒限制」被拦（目标 App 没在
 *       运行时静默丢弃），所以设置页打开时先经远程配置写 {@link #KEY_DIAG_PING}——框架转发
 *       给注入进程，注入进程收到后立刻回报；此时设置页进程正活着，广播能送达。</li>
 * </ol>
 */
final class Config {

    /** 模块自己的 applicationId。 */
    static final String PKG = "app.xuan.doubaoslide";

    /** 远程配置的 group 名（原 prefs 文件名）。 */
    static final String PREFS = "settings";

    static final String KEY_DEBUG = "debug";

    /** 注入进程往这个文件追加一行，设置页读它来显示「最近注入」。 */
    static final String HEARTBEAT = "heartbeat.log";

    /**
     * 每次快捷键执行的结果日志，设置页读它判断「模块还可用吗」。
     *
     * <p>为什么不比对豆包版本号：版本是个**代理信号**，豆包每发一个小版本就会误报，
     * 而手势未必真的坏了。真正要回答的是"模块此刻还能不能干活"，
     * 那只能由输入法进程里的运行时事实回答：钩子挂上没、动作通道接上没、
     * 上一次快捷键执行到了哪一步。
     */
    static final String FIRE = "fire.log";

    /** 诊断接收器的完整类名（显式广播的组件）。 */
    static final String DIAG_RECEIVER = PKG + ".DiagReceiver";

    /** 诊断广播的 extras 键。 */
    static final String DIAG_EXTRA_KIND = "kind";
    static final String DIAG_EXTRA_LINE = "line";
    static final String DIAG_EXTRA_TOKEN = "token";

    /** 两种诊断的 kind 取值。 */
    static final String DIAG_HEARTBEAT = "heartbeat";
    static final String DIAG_FIRE = "fire";

    /**
     * 诊断广播的校验令牌：设置页生成、写进远程配置，注入进程随广播带回。
     *
     * <p>为什么不用发送方 UID 校验：{@code BroadcastReceiver.getSentFromUid()} 要发送方
     * 用 {@code BroadcastOptions.setShareIdentityEnabled(true)} 才拿得到（API 34+），
     * 而令牌在所有 Android 版本上都成立。令牌只存在于模块 App 的私有目录与框架的远程
     * 配置（root 保存、只转发给作用域内的注入进程），别的 App 读不到。
     */
    static final String KEY_DIAG_TOKEN = "diag_token";

    /**
     * 设置页每次打开/恢复时写的查询时间戳。注入进程的远程配置监听器看到这个键变化，
     * 就立刻回报一次当前状态——广播只有目标 App 活着时 MIUI 才放行，所以必须由设置页发起。
     */
    static final String KEY_DIAG_PING = "diag_ping";

    /**
     * 诊断日志的滚动窗口，字节。
     *
     * <p><b>写侧与读侧必须用同一个数</b>：写侧超过它就从头写，读侧只读末尾这么多。
     * 两边不一致时读侧会切在半行上，解析出半个 {@code result=}，设置页就会误报。
     */
    static final int LOG_WINDOW = 4096;

    /**
     * 配置读不到时的默认值。
     *
     * <p><b>交付包也保持 {@code true}</b>（2026-10-28 决定）：日志留着，出问题时设置页与
     * LSPosed 日志里都有线索；嫌吵的人在设置页拨掉即可。发布清单核对的是这一行。
     */
    static final boolean DEFAULT_DEBUG = true;

    private Config() {
    }
}
