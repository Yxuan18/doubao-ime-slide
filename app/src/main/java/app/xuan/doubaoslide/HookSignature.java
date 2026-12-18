package app.xuan.doubaoslide;

/**
 * 钩子目标的签名契约：{@code KeyboardView.nativeTouch} 认哪几种参数表。
 *
 * <p>单独成一个类，是因为它是模块唯一会<b>静默失效</b>的地方：豆包一改签名，进程照常
 * 注入、键盘照常能用，只是手势没了。把它做成不依赖 Android / Xposed 的纯判定，
 * 就能用 JVM 单测锁住，而不必为了测试把 {@code xposed-api-82.jar} 加进测试依赖
 * （那个 jar 的约束是只能 {@code compileOnly}）。
 *
 * <p>已实测的三个版本：
 * <ul>
 *   <li>豆包 1.5.3 及更早：{@code (long handle, int x, int y, int action, long time)}；</li>
 *   <li>豆包 1.5.6 起：末尾多一个 {@code long}，是引擎 Java 层的延迟追踪 id
 *       （{@code SecureRandom.nextLong() & 0x7fff_ffff_ffff_ffff}，每个手势生成一次，
 *       同一手势的所有事件共用）。它不参与任何手势判定。</li>
 *   <li>豆包 1.5.11 起：末尾再多一个 {@code int}，是「deferred key」——
 *       {@code handleTouchEvent(MotionEvent, int)} 的那个 int 参数（正常路径是 0，
 *       豆包自己的延迟按键回放 {@code replayHostPinyinTouch} / {@code mDeferredKey} 才非 0）。</li>
 * </ul>
 *
 * <p>三种都认。只认最新版会让"豆包升级就失效"再来一次；放宽到任意同名方法则会钩错目标。
 */
final class HookSignature {

    private HookSignature() {
    }

    /**
     * @param params {@code Method.getParameterTypes()} 的结果
     * @return 是否是 {@code nativeTouch} 的 5 / 6 / 7 参签名
     */
    static boolean isNativeTouch(Class<?>[] params) {
        if (params == null || params.length < 5 || params.length > 7) {
            return false;
        }
        if (params[0] != long.class || params[1] != int.class
                || params[2] != int.class || params[3] != int.class || params[4] != long.class) {
            return false;
        }
        // 6 参起第 6 个必须是 long（延迟追踪 id）：类型对不上说明那不是同一个参数，宁可不挂。
        if (params.length >= 6 && params[5] != long.class) {
            return false;
        }
        // 7 参时第 7 个必须是 int（deferred key），同理。
        return params.length < 7 || params[6] == int.class;
    }

    /** 带追踪 id 的签名（6 参起），补发时要多传一个 long。 */
    static boolean hasTraceId(Class<?>[] params) {
        return params != null && params.length >= 6 && params[5] == long.class;
    }

    /** 带 deferred key 的签名（7 参），补发时还要再多传一个 int。 */
    static boolean hasDeferredKey(Class<?>[] params) {
        return params != null && params.length == 7 && params[6] == int.class;
    }
}
