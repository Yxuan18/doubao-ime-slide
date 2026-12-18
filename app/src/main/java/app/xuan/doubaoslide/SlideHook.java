package app.xuan.doubaoslide;

import android.content.Context;
import android.view.View;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.Hooker;
import io.github.libxposed.api.XposedInterface.Invoker;

import app.xuan.doubaoslide.GestureGate.Verdict;

import static app.xuan.doubaoslide.GestureGate.ACTION_CANCEL;
import static app.xuan.doubaoslide.GestureGate.ACTION_DOWN;
import static app.xuan.doubaoslide.GestureGate.ACTION_LEAVE;
import static app.xuan.doubaoslide.GestureGate.ACTION_POINTER_DOWN;
import static app.xuan.doubaoslide.GestureGate.ACTION_UP;

/**
 * 下滑快捷键的核心：在 {@code KeyboardView.nativeTouch} 上做两段式闸门。
 *
 * <p>手势约定：按住一个字母，向下滑再松手 → 执行该字母的快捷键；轻点 → 正常打字。
 *
 * <p><b>为什么不把 DOWN 交给引擎，而是扣住它。</b>最早的写法是"放 DOWN、吞 MOVE/UP"。
 * 那条路有一个看不见的泄漏：引擎在收到 DOWN 的那一刻就把字母放进它自己的预编辑缓冲区，
 * 吞掉后续事件并不能撤回它——实测被拦截的一次 C 在 {@code getCandlist()} 里留下了 "c"，
 * 下一次点击把它一起提交成 "cq"，而 {@code getTextBeforeCursor()} 看不到这段引擎内组合，
 * 所以用错探针的测试会假通过。扣住 DOWN 之后引擎什么都没收到：不需要 {@code leave(-1)} 收尾，
 * 不需要清理长按气泡（它的长按计时器根本没启动），也没有遗留组合。
 *
 * <p>因此凡是不触发快捷键的手势，都必须由我们<b>原样补发</b>：扣住 DOWN 的同时把后续
 * MOVE 逐个记下来，UP 时按原坐标、原时间戳、原顺序把 DOWN + 全部 MOVE + UP 送回
 * {@code nativeTouch}。只补一次合成点击是不够的——上滑输符号依赖引擎看到滑动过程，
 * 压平位移等于把上滑变成点击（实测导致五个被映射键的上滑符号失效）。
 *
 * <p><b>长按归还。</b>扣住 DOWN 有一个代价：引擎的 native 长按计时器从没启动过，
 * 于是别的字母长按会弹出「大写 / 字符 / 小写」选择框，被映射的五个键长按什么都不发生
 * （用户报告的 bug）。实测那个弹框在按住 350–450ms 就出现，早于引擎 501ms 发出的
 * {@code action=-1}，所以它由 native 层自己画，唯一的开关就是"引擎收到过 DOWN"。
 * 修法是按住 {@link GestureGate#HAND_BACK_MS} 还没滑过触发线时，把这一次按下补发给
 * 引擎，让它的计时器跑起来；之后 MOVE 仍然扣住不转发，抬手时再决定：
 * <ul>
 *   <li>滑过触发线 → 触发快捷键，然后给引擎发 {@code CANCEL} 撤回它刚建立的预编辑；</li>
 *   <li>没滑过 → 按原顺序补发 MOVE + UP，引擎看到的就是一次普通长按。</li>
 * </ul>
 * 归还之后必须继续扣住 MOVE，不能让引擎看到滑动过程：实测 {@code DOWN} 后跟一次
 * MOVE 再 {@code CANCEL} 撤不掉预编辑（候选栏仍在），只有"引擎只见过 DOWN"时
 * {@code CANCEL} 才干净地把组合区还原成空白。
 *
 * <p>三段判定（位移按视图高度等比缩放，实测 909 高时 GATE=12px、FIRE=60px）：
 * <pre>
 *   maxDy > FIRE              触发快捷键
 *   向下的 maxDy > GATE       作废：不打字也不触发（防止手抖的点击被当成快捷键）
 *   其余（轻点 / 上滑 / 横滑） 原样补发整段事件流，引擎照原生规则处理
 *   见过第二根手指（action=5）跳过快捷键判定，一律补发（位移归属不可信）
 * </pre>
 *
 * <p><b>补发怎么绕开自己的钩子。</b>legacy 版的反射调用会再次走进钩子，靠
 * {@code ThreadLocal REPLAYING} 放行。libxposed API 102 改为
 * {@link Invoker.Type#ORIGIN}：直接调到原方法，跳过整条钩子链——不需要重入标记，
 * 也不受其他模块钩子的影响。
 */
final class SlideHook {

    /**
     * 钩子到底挂上没。
     *
     * <p>装配失败时 {@link #install} 返回 false，但**光看返回值不够**：返回值只是
     * "动作通道接上了没有"，钩子本身可能已经挂好。豆包升级后 {@code nativeTouch}
     * 签名一变，{@link #install} 会在这里失败——那正是要告诉用户"版本不兼容"的时刻，
     * 所以这个状态要能一路传到设置页（经 ImeService 构造时的心跳）。
     */
    static volatile boolean HOOKED;

    /** 动作通道的构造钩子装上了没有；心跳里的 {@code svc=} 就是它。 */
    static volatile boolean SERVICE_READY;

    /** 本进程的「创建时心跳」只报一次（第一个 ImeService 构造时）；设置页 ping 的回报不受它限制。 */
    private static volatile boolean heartbeated;

    private static final String KEYBOARD_VIEW = "com.bytedance.android.input.keyboard.KeyboardView";
    private static final String IME_SERVICE = "com.bytedance.android.doubaoime.ImeService";

    /**
     * 映射：字母 → InputConnection 动作名。
     *
     * <p>选的是桌面端最顺手的五个：⌘C / ⌘V / ⌘X / ⌘A / ⌘Z。改这里就能换键位，
     * 动作名要和 {@link Actions} 认识的名字一致。
     */
    private static final Map<Character, String> SHORTCUTS;

    static {
        Map<Character, String> map = new HashMap<Character, String>();
        map.put('c', "copy");
        map.put('v', "paste");
        map.put('x', "cut");
        map.put('a', "selectAll");
        map.put('z', "undo");
        SHORTCUTS = Collections.unmodifiableMap(map);
    }

    /** 补发用的原方法调用器（跳过所有钩子链，见类注释）。 */
    private static volatile Invoker<?, Method> touchInvoker;

    /**
     * 钩子目标是否带第 6 个参数（延迟追踪 id）。
     *
     * <p>豆包 1.5.3 及更早：{@code nativeTouch(long,int,int,int,long)}；1.5.6 起在末尾
     * 多一个 {@code long}，由引擎的 Java 层在每次按下时用 {@code SecureRandom} 生成，
     * 同一手势的所有事件共用，只用于把事件串成一条延迟轨迹。补发时照抄原事件带的值。
     *
     * <p>装配时定一次：钩子挂上之后目标方法不会换，逐次反射问参数个数没有意义。
     */
    private static volatile boolean traceIdArg;

    /**
     * 钩子目标是否带第 7 个参数（deferred key）。
     *
     * <p>豆包 1.5.11 起在末尾再多一个 {@code int}：{@code handleTouchEvent(MotionEvent, int)}
     * 的 int 参数一路透传下来。正常触摸路径是 0，只有豆包自己的延迟按键回放
     * （{@code replayHostPinyinTouch} / {@code mDeferredKey}）才非 0。补发时照抄原事件带的值。
     */
    private static volatile boolean deferredKeyArg;

    /**
     * 判定状态机。
     *
     * <p>判据全在 {@link GestureGate} 里：纯 Java、不碰反射、有单元测试。这里只负责
     * 把引擎的事件喂给它，再按它给的结论去扣事件、触发动作或补发。
     *
     * <p>触摸事件在 UI 线程上串行到达，键盘也只有一个 KeyboardView（实测），
     * 所以一份状态足够。
     */
    private static final GestureGate GATE = new GestureGate();

    /**
     * 补发缓冲：扣住期间的那些事件。
     *
     * <p>只存 UP 时可能要用到的东西（起点、时间戳、每条 MOVE），判定不需要它们，
     * 所以不放进 {@link GestureGate}。
     */
    private static final Gesture GESTURE = new Gesture();

    private SlideHook() {
    }

    /**
     * @return 是否连输入连接也接好了。触摸钩子装不上就直接 false（模块不启用）；
     *         触摸钩子装上但 ImeService 监听失败时也返回 false——这时手势能判，
     *         但没有执行动作的通道，等于不完整。
     */
    static boolean install(XposedInterface xp, ClassLoader classLoader) {
        // 先挂 ImeService 的构造钩子：它带来两样东西——动作通道的输入连接，
        // 以及一个能往模块 App 报心跳的 Context。顺序反过来的话，nativeTouch
        // 找不到时会提前返回，连"钩子没挂上"这个状态都报不回去（设置页会误显示成
        // "还没注入"）。
        boolean serviceReady = hookImeService(xp, classLoader);
        SERVICE_READY = serviceReady;

        Class<?> keyboardView = XposedEntry.findClass(classLoader, KEYBOARD_VIEW);
        if (keyboardView == null) {
            Log.w("找不到 " + KEYBOARD_VIEW + "，模块未挂载");
            return false;
        }

        Method target = findNativeTouch(keyboardView);
        if (target == null) {
            // 最可能的原因：豆包升级改了 nativeTouch 的签名。日志里要点名，
            // 否则用户只会看到"手势没反应"，猜不到是版本问题。
            Log.w("找不到 nativeTouch 的 5/6/7 参签名，模块未挂载"
                    + "——豆包输入法可能已升级，钩子目标变了");
            return false;
        }

        try {
            Class<?>[] params = target.getParameterTypes();
            traceIdArg = HookSignature.hasTraceId(params);
            deferredKeyArg = HookSignature.hasDeferredKey(params);
            Invoker<?, Method> invoker = xp.getInvoker(target);
            invoker.setType(Invoker.Type.ORIGIN);
            touchInvoker = invoker;
            xp.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(TOUCH_HOOKER);
            HOOKED = true;
        } catch (Throwable t) {
            Log.e("挂载 nativeTouch 失败", t);
            return false;
        }

        if (serviceReady) {
            Log.always("手势闸门就绪：C 复制 / V 粘贴 / X 剪切 / A 全选 / Z 撤销");
        } else {
            // 手势能判、动作没通道：依旧是半装配，别让日志读起来像全好了。
            Log.w("手势钩子已装，动作通道未接上：手势会被判出来，但快捷键不会执行");
        }
        return serviceReady;
    }

    private static Method findNativeTouch(Class<?> keyboardView) {
        for (Method method : keyboardView.getDeclaredMethods()) {
            if (!"nativeTouch".equals(method.getName())) {
                continue;
            }
            if (HookSignature.isNativeTouch(method.getParameterTypes())) {
                return method;
            }
        }
        return null;
    }

    /**
     * 调一次 {@code nativeTouch}，按钩子目标的实际参数个数决定要不要补第 6 / 第 7 个。
     *
     * <p>补发的原则是"照抄原事件"：追踪 id 与 deferred key 都用该事件自己带的那个，
     * 没有原事件可用（例如归还的 DOWN）就沿用手势按下时的值。编造一个新值会让引擎的
     * 延迟轨迹里出现对不上的段。
     *
     * <p>走 {@link Invoker.Type#ORIGIN}：直接到原方法，跳过所有钩子（包括本模块的）。
     */
    private static void invokeTouch(View view, long handle,
                                    int x, int y, int action, long time, long trace,
                                    int deferredKey)
            throws IllegalAccessException, InvocationTargetException {
        Invoker<?, Method> invoker = touchInvoker;
        if (invoker == null) {
            throw new IllegalStateException("nativeTouch 调用器未就绪");
        }
        if (deferredKeyArg) {
            invoker.invoke(view, handle, x, y, action, time, trace, deferredKey);
        } else if (traceIdArg) {
            invoker.invoke(view, handle, x, y, action, time, trace);
        } else {
            invoker.invoke(view, handle, x, y, action, time);
        }
    }

    /**
     * 读事件里第 6 个参数（延迟追踪 id）。5 参版本返回 0。
     *
     * <p>0 是安全的缺省：引擎自己在非 {@code soft_view} 窗口也传 0，native 侧必须容得下。
     */
    private static long traceIdOf(Chain chain) {
        List<Object> args = chain.getArgs();
        if (args == null || args.size() < 6) {
            return 0L;
        }
        Object value = args.get(5);
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    /**
     * 读事件里第 7 个参数（deferred key）。6 参及更早版本返回 0。
     *
     * <p>1.5.11 起 {@code handleTouchEvent(MotionEvent, int)} 把这个 int 透传给
     * {@code nativeTouch}：正常路径是 0，只有豆包的延迟按键回放（{@code mDeferredKey}）
     * 才非 0。0 是正常路径的取值，所以旧签名补 0 不会制造差异。
     */
    private static int deferredKeyOf(Chain chain) {
        List<Object> args = chain.getArgs();
        if (args == null || args.size() < 7) {
            return 0;
        }
        Object value = args.get(6);
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    /**
     * 记住 ImeService 实例，动作层靠它拿输入连接；顺手报一次心跳。
     *
     * <p>豆包会同时留不止一个实例，只有被绑定的那个有连接（实测），所以既要都留下，
     * 也要在使用时挨个问。
     *
     * <p>心跳也在这里发：ImeService 是 Context，诊断广播需要它才能跨进程上报；
     * 装配阶段拿不到 Context。{@code HOOKED} / {@code SERVICE_READY} 在 ImeService 构造前
     * 已经定下，所以这里的两个状态就是最终状态。
     *
     * @return 是否接上了输入连接的来源；false 表示手势能判但没有执行动作的通道。
     */
    private static boolean hookImeService(XposedInterface xp, ClassLoader classLoader) {
        Class<?> service = XposedEntry.findClass(classLoader, IME_SERVICE);
        if (service == null) {
            Log.w("找不到 " + IME_SERVICE + "，快捷键将找不到输入连接");
            return false;
        }
        // 等价于 legacy 的 hookAllConstructors + afterHookedMethod。
        int hooked = 0;
        for (Constructor<?> ctor : service.getDeclaredConstructors()) {
            try {
                xp.hook(ctor)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            Actions.captureService(chain.getThisObject());
                            return result;
                        });
                hooked++;
            } catch (Throwable t) {
                Log.e("监听 ImeService 构造函数失败", t);
            }
        }
        if (hooked == 0) {
            return false;
        }

        // 心跳要等 Context 真正可用再发：构造钩子里的 ImeService 还没 attachBaseContext，
        // 调 getContentResolver() 会 NPE（实测）。onCreate 在 attach 之后由系统调用，
        // 时间点是安全的，而且不依赖 nativeTouch 钩子——签名漂移时照样能报 hooked=false。
        try {
            Method onCreate = service.getMethod("onCreate");
            xp.hook(onCreate)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        maybeHeartbeat(chain.getThisObject());
                        return result;
                    });
        } catch (NoSuchMethodException e) {
            // 没有 onCreate 也不致命：第一次按键时（onDown 里 view.getContext()）会补报。
            Log.w("找不到 ImeService.onCreate，心跳改在首次按键时报");
        } catch (Throwable t) {
            Log.e("监听 ImeService.onCreate 失败", t);
        }
        return true;
    }

    /** 本进程只报一次心跳；不是 Context 或已报过就跳过。 */
    private static void maybeHeartbeat(Object instance) {
        if (!(instance instanceof Context)) {
            return;
        }
        // Context 记下来供设置页查询时的回报用（见 Log.reportStatus）。
        Log.rememberContext((Context) instance);
        if (heartbeated) {
            return;
        }
        heartbeated = true;
        Log.heartbeat((Context) instance, XposedEntry.processName(), HOOKED, SERVICE_READY);
    }

    /**
     * 触摸钩子。返回 true 的判断由 {@link #dispatch} 给出：
     * 扣住 = 不调用 {@code chain.proceed()}、直接返回 null（原方法是 void）；
     * 放行 = {@code chain.proceed()}，把原方法（及其下游钩子）照常跑完。
     */
    private static final Hooker TOUCH_HOOKER = new Hooker() {
        @Override
        public Object intercept(Chain chain) throws Throwable {
            try {
                if (dispatch(chain)) {
                    return null;                // 扣住，不带引擎玩
                }
            } catch (Throwable t) {
                // 处理失败就把状态清干净、把这一下交给引擎：宁可打出一个字母，
                // 也不要因为模块异常把用户的触摸吃掉。
                // 三件缺一不可：不撤任务，排队的归还会用上一手势的坐标补发一次幽灵按住；
                // 不重置 GATE，后续事件仍被当成"我们扣着的"；不重置 GESTURE，
                // 补发缓冲还留着旧动作名，UP 时会把 null 动作送进动作层。
                Log.e("手势处理异常，交回引擎", t);
                cancelHandBack();
                GATE.reset();
                GESTURE.reset();
            }
            // proceed 抛的是原方法自己抛的异常，原样交回框架（吞掉会掩盖引擎的错误）。
            return chain.proceed();
        }
    };

    /**
     * 处理一条事件。
     *
     * @return true = 扣住（不要调用原方法）；false = 放行（调用 chain.proceed()）
     */
    private static boolean dispatch(Chain chain) {
        long handle = ((Number) chain.getArg(0)).longValue();
        int x = ((Number) chain.getArg(1)).intValue();
        int y = ((Number) chain.getArg(2)).intValue();
        int action = ((Number) chain.getArg(3)).intValue();
        long time = ((Number) chain.getArg(4)).longValue();
        // 每根手指只查一次配置有没有变。放在这里是为了让下面那行 DEBUG 事件日志
        // 也用上刚读到的值。
        if (action == ACTION_DOWN) {
            Log.refresh();
        }
        // 标定用：看清引擎实际透出哪些动作码（0 按下 / 1 抬起 / 2 移动 / 5 第二根手指）。
        if (Log.DEBUG) {
            Log.i("事件 action=" + action + " handle=" + handle + " " + x + "," + y
                    + " deferred=" + GATE.deferred());
        }

        if (action == ACTION_DOWN) {
            return onDown(chain, handle, x, y, time);
        }

        if (action == ACTION_UP) {
            cancelHandBack();
            Verdict verdict = GATE.onUp(x, y);
            if (verdict != Verdict.PASS) {
                finish(chain, x, y, time, verdict);
                return true;                // 无论哪种结局，这一下 UP 都不交给引擎
            }
            return false;                   // PASS = 不是我们扣下的手势，原样放行
        }

        // "该吞还是该放"只由 GestureGate 一处决定。这里不再自己判断 LEAVE，
        // 否则判据会读到一个刚被自己改写的状态（那个写法曾让"先滑过触发线、
        // 再停住"的手势静默失效）。
        boolean ownedBefore = GATE.engineOwned();
        Verdict verdict = GATE.onEvent(action, x, y);
        if (verdict == Verdict.PASS) {
            if (!ownedBefore && GATE.engineOwned() && Log.DEBUG) {
                // 长按浮层里开始横向选字：这一下从此归引擎，模块不再扣事件、不再触发。
                Log.i("长按选字：横向拖动交给引擎 " + x + "," + y + " maxDy=" + GATE.maxDy());
            }
            return false;
        }
        // LEAVE 不进补发缓冲：它不是手指的位移，补发回去只会让引擎把它当成一次抖动。
        if (action != ACTION_LEAVE) {
            GESTURE.recordMove(x, y, action, time, traceIdOf(chain), deferredKeyOf(chain));
            if (Log.DEBUG) {
                Log.i("扣住 MOVE action=" + action + " " + x + "," + y);
                if (action == ACTION_POINTER_DOWN) {
                    Log.i("多指输入：本次手势不判快捷键");
                }
            }
        }
        return true;                        // 扣住：等 UP 时再决定补发哪段
    }

    private static boolean onDown(Chain chain, long handle, int x, int y, long time) {
        // 只有第一根手指会走到这里（第二根是 action=5，由 GestureGate.onEvent 处理）。
        // 无论后面走哪条路，先清一次状态：把"上一条事件流丢了 UP"的残局收干净。
        GATE.reset();
        GESTURE.reset();

        Object thisObject = chain.getThisObject();
        if (!(thisObject instanceof View)) {
            return false;
        }
        View view = (View) thisObject;
        Log.rememberContext(view.getContext());
        // 兜底心跳：onCreate 的钩子没挂上时，第一次按键仍然能把注入状态报回去。
        if (!heartbeated) {
            maybeHeartbeat(view.getContext());
        }
        int w = view.getWidth();
        int h = view.getHeight();

        // 非 26 键字母面（数字面、符号面、表情面……）原样交给引擎。
        // 棋盘号跟着 DOWN 一起记：标定时要看清每块棋盘返回什么（已知 0/2/5，
        // 符号面与表情面的取值一直没测过）。
        int kbd = BoardGuard.kbdType();
        boolean letterBoard = BoardGuard.isLetterBoard(kbd);
        char letter = letterBoard ? Geometry.letterAt(x, y, w, h) : 0;
        // DEBUG 期用来标定坐标：每个 DOWN 都记下视图尺寸、棋盘号和它落在哪个键上。
        if (Log.DEBUG) {
            Log.i("DOWN " + x + "," + y + " view=" + w + "x" + h + " kbd=" + kbd
                    + (letterBoard ? " 字母=" + letter : ""));
        }
        if (!letterBoard) {
            return false;
        }
        String action = SHORTCUTS.get(letter);
        if (GATE.onDown(x, y, h, action) != Verdict.CAPTURE) {
            return false;                   // 未映射的键，引擎全看
        }

        GESTURE.begin(view, handle, x, y, time, letter, action,
                traceIdOf(chain), deferredKeyOf(chain));
        scheduleHandBack(view);
        if (Log.DEBUG) {
            Log.i("扣住 DOWN " + x + "," + y + " 字母=" + letter + " (" + w + "x" + h + ")");
        }

        // 关键一步：引擎看不到这次按下，也就不会往它自己的组合缓冲区里放字母。
        return true;
    }

    /**
     * 抬手之后按判定结论收尾。
     *
     * <p>三种结局各有落法：触发动作、明确作废、整段补发。判定本身在
     * {@link GestureGate}，这里只做动作。{@code PASS} 不会走到这里——那说明这一下
     * 从一开始就不是我们扣住的。
     */
    private static void finish(Chain chain, int x, int y, long time, Verdict verdict) {
        Gesture g = GESTURE;
        boolean handed = GATE.handedBack();
        Object thisObject = chain.getThisObject();
        View view = thisObject instanceof View ? (View) thisObject : null;

        switch (verdict) {
            case FIRE: {
                if (view != null) {
                    Actions.haptic(view);
                }
                boolean ok = Actions.perform(g.action);
                // 执行结果上报：设置页靠它回答"模块还可用吗"。分类见 Actions.LAST_RESULT。
                Log.fire(g.action, Actions.LAST_RESULT);
                if (Log.DEBUG) {
                    Log.i("手势 " + g.letter + " -> " + g.action + " ok=" + ok
                            + " dy=" + GATE.maxDy() + " (fire>" + GATE.fireAt() + ")"
                            + (handed ? " 归还后触发" : ""));
                }
                if (handed) {
                    // 引擎收到过归还的 DOWN，组合区里正躺着这个字母。撤掉它，
                    // 否则它会在下一次提交时一起进编辑框。
                    revokeComposition(view, x, y, time, g, deferredKeyOf(chain));
                }
                break;
            }
            case DEAD:
                // 向下滑过了死区、又没到触发线：明确作废。
                if (Log.DEBUG) {
                    Log.i("手势作废：dy=" + GATE.maxDy() + " 在 " + GATE.gateAt()
                            + " 与 " + GATE.fireAt() + " 之间");
                }
                if (handed) {
                    revokeComposition(view, x, y, time, g, deferredKeyOf(chain));
                }
                break;
            case REPLAY:
                // 轻点、上滑、横滑、多指：按原坐标、原时间戳、原顺序整段送回，引擎照
                // 它自己的规则处理。上滑输符号就是在这里恢复的；多指时位移归属不可信，
                // 只能这样。已经归还过的手势不再重发 DOWN——引擎手里已经有了。
                replayGesture(view, x, y, time, g, !handed,
                        traceIdOf(chain), deferredKeyOf(chain));
                break;
            default:
                break;
        }

        GESTURE.reset();
        GATE.reset();
    }

    /**
     * 按住到点后把这一次按下补发给引擎，让它的 native 长按计时器启动。
     *
     * <p>为什么必须有定时器：手指不动时引擎不发任何事件（实测按住 700ms 只有
     * DOWN 和 501ms 的 LEAVE），所以"按住够久"这件事只能在 DOWN 时预约，不能等事件。
     *
     * <p>时间基准不拿来比较：引擎给的事件时钟与本进程 {@code SystemClock} 不一定同源，
     * 比较两者的差值会得到荒唐的结果。定时器负责时序，{@link GestureGate#onHandback()}
     * 只负责"现在还该不该归还"。
     */
    private static void scheduleHandBack(final View view) {
        final long handle = GESTURE.handle;
        final int x0 = GESTURE.x0;
        final int y0 = GESTURE.y0;
        final long downTime = GESTURE.downTime;
        final long trace = GESTURE.traceId;
        final int deferredKey = GESTURE.deferredKey;
        final int generation = GESTURE.generation;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (generation != GESTURE.generation) {
                    return;                 // 这一下早就结束了，队列里剩的是旧任务
                }
                if (GATE.onHandback() != Verdict.HANDBACK) {
                    return;                 // 已经在往下滑、或者多指：不归还
                }
                handBack(view, handle, x0, y0, downTime, trace, deferredKey);
            }
        };
        GESTURE.handBack = task;
        if (!view.postDelayed(task, GestureGate.HAND_BACK_MS)) {
            GESTURE.handBack = null;
            Log.w("归还任务未能排队（视图可能已 detach），这次长按浮层不会出现");
        }
    }

    /** 抬手时撤掉还没跑到的归还任务。 */
    private static void cancelHandBack() {
        Runnable task = GESTURE.handBack;
        GESTURE.handBack = null;
        View view = GESTURE.view;
        if (task != null && view != null) {
            view.removeCallbacks(task);
        }
    }

    /**
     * 把这一次按下补发给引擎。
     *
     * <p>带原始时间戳。注意这只保证参数与真实事件一致，<b>不代表引擎会用它</b>：1.5.6 的
     * JNI 桥丢弃第 5 个参数、改用现场 {@code gettimeofday}（`doc/07` §1.3.1）。
     */
    private static void handBack(View view, long handle, int x0, int y0,
                                 long downTime, long trace, int deferredKey) {
        if (touchInvoker == null || view == null) {
            // 调用器与调用目标都先判空：这条红线不是形式主义，输入法崩一次的代价太高。
            return;
        }
        try {
            invokeTouch(view, handle, x0, y0, ACTION_DOWN, downTime, trace, deferredKey);
            if (Log.DEBUG) {
                Log.i("长按归还：" + GESTURE.letter + " 引擎开始长按计时");
            }
        } catch (Throwable t) {
            Log.e("长按归还失败，这一下继续按原规则处理", t);
        }
    }

    /**
     * 撤回引擎里的预编辑。
     *
     * <p>归还过 DOWN 之后，引擎的组合区里已经有这个字母了。触发快捷键或明确作废时
     * 必须把它撤掉，否则它会在下一次提交时跟着进编辑框（这是 v1 那个 `cq` 泄漏的
     * 同类问题）。
     *
     * <p>只在"引擎只见过 DOWN"时可靠：实测 DOWN 后跟一次 MOVE 再 CANCEL，候选栏
     * 不会回到空白。所以归还之后 MOVE 仍然扣住不转发。
     */
    private static void revokeComposition(View view, int x, int y, long time,
                                          Gesture g, int deferred) {
        if (touchInvoker == null || view == null) {
            return;
        }
        try {
            invokeTouch(view, g.handle, x, y, ACTION_CANCEL, time, g.traceId, deferred);
            if (Log.DEBUG) {
                Log.i("撤回预编辑：" + g.letter + "（CANCEL）");
            }
        } catch (Throwable t) {
            Log.e("撤回预编辑失败，字母可能留在引擎组合区", t);
        }
    }

    /**
     * 把扣下的整段手势补发给引擎。
     *
     * <p>顺序与坐标保持用户真实输入的样子：引擎靠相邻 MOVE 算方向，只发 DOWN+UP 会让
     * 它把上滑看成点击。时间戳照传，但 1.5.6 的 JNI 桥会丢弃它（`doc/07` §1.3.1）——
     * 救回上滑的是顺序与坐标，不是时间。
     */
    private static void replayGesture(View view, int x, int y, long time, Gesture g,
                                      boolean sendDown, long upTrace, int upDeferred) {
        if (touchInvoker == null || view == null) {
            // 没有补发通道，至少把字母提交出去，别让这次点击凭空消失。
            Actions.commitLetter(g.letter);
            return;
        }

        // 已经归还过的手势，引擎手里本来就有 DOWN，这里只补后半段。
        // 这个名字是"引擎是否已经有 DOWN"，不是"我们是否发出过 DOWN"——异常分支靠它
        // 决定该不该直接提交字母，读反就会把字母提交两次。
        boolean engineHasDown = !sendDown;
        try {
            if (sendDown) {
                invokeTouch(view, g.handle, g.x0, g.y0, ACTION_DOWN, g.downTime,
                        g.traceId, g.deferredKey);
                engineHasDown = true;
            }
            for (int i = 0; i < g.moveCount; i++) {
                invokeTouch(view, g.handle, g.moveX[i], g.moveY[i],
                        g.moveAction[i], g.moveTime[i], g.moveTrace[i], g.moveDeferredKey[i]);
            }
            invokeTouch(view, g.handle, x, y, ACTION_UP, time, upTrace, upDeferred);
            if (Log.DEBUG) {
                Log.i("补发手势：" + g.letter + " moves=" + g.moveCount + " dy=" + (y - g.y0)
                        + (sendDown ? "" : " 后半段"));
            }
        } catch (Throwable t) {
            if (engineHasDown) {
                // DOWN 已送出而后续事件没送全，引擎里会残留一次按下。这里不再补别的事件
                // （任何补偿都可能把字母提交两次），等下一次 DOWN 让它自己收尾。
                Log.e("补发手势失败，引擎可能残留一次按下", t);
            } else {
                // DOWN 都没送出去：引擎手里是干净的，直接提交字母不会重复。
                Log.e("补发 DOWN 失败，改为直接提交字母", t);
                Actions.commitLetter(g.letter);
            }
        }
    }

    /** 补发一次手势所需的数据。判定状态在 {@link GestureGate}，不在这里。 */
    private static final class Gesture {

        /**
         * 中间事件最多记这么多条。
         *
         * <p>按住滑半秒大约 30 条；512 条足够覆盖任何真实手势。溢出后不再记录，
         * 补发时引擎仍能凭已有轨迹判断方向，不会把上滑变成点击。
         */
        private static final int MAX_MOVES = 512;

        long handle;
        long downTime;
        int x0;
        int y0;
        char letter;
        String action;

        /**
         * 按下事件的延迟追踪 id（1.5.6 起有，更早版本恒为 0）。
         *
         * <p>补发 DOWN 时照抄它。归还的 DOWN 没有对应原事件可抄，沿用手势按下时的值——
         * 同一手势内所有事件共用同一个 id，这是引擎侧 Java 代码的约定。
         */
        long traceId;

        /**
         * 按下事件的 deferred key（1.5.11 起有，更早版本恒为 0）。
         *
         * <p>正常触摸路径的取值就是 0；补发时照抄按下时的值。
         */
        int deferredKey;

        View view;
        Runnable handBack;
        /**
         * 每按一次加一。队列里的旧归还任务靠它认出自己已经过期
         * （上一段事件流丢了 UP 时，旧任务会晚一步跑到现在这一下上）。
         */
        int generation;

        int moveCount;
        final int[] moveX = new int[MAX_MOVES];
        final int[] moveY = new int[MAX_MOVES];
        final int[] moveAction = new int[MAX_MOVES];
        final long[] moveTime = new long[MAX_MOVES];
        /** 每条 MOVE 自己的追踪 id，补发时原样带回。 */
        final long[] moveTrace = new long[MAX_MOVES];
        /** 每条 MOVE 自己的 deferred key，补发时原样带回。 */
        final int[] moveDeferredKey = new int[MAX_MOVES];

        void begin(View view, long handle, int x, int y, long time,
                   char letter, String action, long traceId, int deferredKey) {
            this.view = view;
            this.generation++;
            this.handBack = null;
            this.handle = handle;
            this.downTime = time;
            this.x0 = x;
            this.y0 = y;
            this.letter = letter;
            this.action = action;
            this.traceId = traceId;
            this.deferredKey = deferredKey;
            this.moveCount = 0;
        }

        void recordMove(int x, int y, int action, long time, long traceId, int deferredKey) {
            if (moveCount >= MAX_MOVES) {
                // 显式降级：丢掉的是补发轨迹的尾巴，引擎可能因此看不出方向。
                Log.once("moves-overflow",
                        "补发缓冲已满（" + MAX_MOVES + " 条），后续 MOVE 被丢弃；长手势的补发轨迹会不完整");
                return;
            }
            moveX[moveCount] = x;
            moveY[moveCount] = y;
            moveAction[moveCount] = action;
            moveTime[moveCount] = time;
            moveTrace[moveCount] = traceId;
            moveDeferredKey[moveCount] = deferredKey;
            moveCount++;
        }

        /**
         * 清空这一份缓冲。
         *
         * <p>{@code generation++} 不是可选项：排队中的归还任务只靠"生成号没变"来判断
         * 自己还属于当前手势。不递增，异常路径清完状态后旧任务照样会跑，用上一手势的
         * 坐标补发一次用户没做过的按住。
         *
         * <p>{@code view = null} 顺手放掉静态字段对 {@code View} 的长期强引用。
         */
        void reset() {
            generation++;
            letter = 0;
            action = null;
            traceId = 0L;
            deferredKey = 0;
            moveCount = 0;
            handBack = null;
            view = null;
        }
    }
}
