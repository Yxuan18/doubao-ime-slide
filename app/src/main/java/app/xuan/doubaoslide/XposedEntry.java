package app.xuan.doubaoslide;

import android.os.Process;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * libxposed API 102 入口（{@code META-INF/xposed/java_init.list} 指向本类）。
 *
 * <p>去重：LSPosed 加载模块时一个进程可能拿到不止一次包加载回调（多包 / 同一进程里
 * 多份 ClassLoader 时静态量会各有一份、钩子会被装两遍）。这里用
 * {@code System.setProperty} 做进程级标志（System 由 boot classloader 加载，跨 ClassLoader
 * 共享）。
 */
public final class XposedEntry extends XposedModule {

    private static final String TARGET_PACKAGE = "com.bytedance.android.doubaoime";
    private static final String HOOK_FLAG = "doubao.slide.hooked";

    /** 框架接口：静态层（Log / SlideHook / BoardGuard）都靠它调 hook、log、远程配置。 */
    private static volatile XposedInterface module;

    /** {@code onModuleLoaded} 给的进程名；心跳行里用它。 */
    private static volatile String processName = "";

    static XposedInterface module() {
        return module;
    }

    static String processName() {
        return processName;
    }

    /**
     * 按名找类（替代 legacy 的 {@code XposedHelpers.findClassIfExists}）。
     *
     * @return 找不到返回 null；加载失败会记一行日志（不能静默吞掉）。
     */
    static Class<?> findClass(ClassLoader classLoader, String name) {
        if (classLoader == null) {
            return null;
        }
        try {
            return Class.forName(name, false, classLoader);
        } catch (ClassNotFoundException e) {
            return null;
        } catch (Throwable t) {
            Log.e("查找 " + name + " 失败", t);
            return null;
        }
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
        module = this;
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        module = this;
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        if (System.getProperty(HOOK_FLAG) != null) {
            if (Log.DEBUG) Log.i("本进程已注入，跳过重复注入：" + processName);
            return;
        }

        // 先占位再装配：同一进程里可能有多份 ClassLoader，装两次就会有两套静态状态
        // （手势状态、连接列表各一份），所以标志必须在装配之前立起来。
        System.setProperty(HOOK_FLAG, "1");
        Log.bind(this);
        boolean board = false;
        boolean slide = false;
        try {
            Log.always("注入 " + processName + " pid=" + Process.myPid());
            // 先把设置读进来：设置页靠它决定日志开不开。
            Log.refresh();
            ClassLoader classLoader = param.getClassLoader();
            board = BoardGuard.install(this, classLoader);
            slide = SlideHook.install(this, classLoader);
        } catch (Throwable t) {
            // 抛出说明装配还没走完（多半在找类那一步），撤掉标志允许后续重试。
            System.clearProperty(HOOK_FLAG);
            Log.e("模块初始化失败", t);
            return;
        }
        if (!board || !slide) {
            // 半装配状态。这里**不撤标志**：撤了下一份 ClassLoader 会再装一遍，
            // 钩子与静态量各有两个副本，比缺一半更难查。用一行显眼的警告记下缺哪一半，
            // 键盘本身仍然照常工作（降级方向是对的，只是要能看见）。
            Log.w("模块未完整装配：棋盘守卫=" + board + " 手势闸门=" + slide
                    + "，标志保留、不再重装");
        }
        // 挂上「设置页查询」监听：设置页写 Config.KEY_DIAG_PING，框架转发到这里，立刻回报一次
        // 当前状态（见 Log.reportStatus）。放在装配之后，回报里的 hooked / svc 才是最终值。
        Log.attachPrefs();
        // 心跳不在装配阶段写：libxposed 的远程通道在注入侧只读，心跳要经 DiagReceiver
        // 广播回模块 App，而发广播需要 Context。Context 在 ImeService 创建时才有
        // （见 SlideHook.hookImeService），那一步写下 hooked / svc 两个状态；
        // 设置页打开时也会经远程配置 ping 一次，让主进程当场再报一遍。
    }
}
