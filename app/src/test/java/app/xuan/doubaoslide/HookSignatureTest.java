package app.xuan.doubaoslide;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 锁住 {@link HookSignature#isNativeTouch(Class[])} 的认签名规则。
 *
 * <p>为什么这条值得单独测：模块唯一会"静默失效"的地方就是这里。豆包 1.5.6 把
 * {@code nativeTouch} 从 5 参改成 6 参，模块当天就挂了，而进程照常注入、键盘照常能用，
 * 用户看到的是"手势没了"。这个判据必须同时认两种签名，且不能放宽到把别的 6 参方法
 * 当成钩子目标。
 *
 * <p>它只覆盖"认不认"，**不覆盖**反射调用、参数个数分支和补发本身——那些只能真机验收。
 */
public class HookSignatureTest {

    @Test
    public void 五参旧签名被接受() {
        assertTrue(HookSignature.isNativeTouch(
                new Class<?>[]{long.class, int.class, int.class, int.class, long.class}));
    }

    @Test
    public void 六参新签名被接受() {
        assertTrue(HookSignature.isNativeTouch(
                new Class<?>[]{long.class, int.class, int.class, int.class, long.class, long.class}));
    }

    @Test
    public void 第六个参数不是long时拒绝() {
        assertFalse(HookSignature.isNativeTouch(
                new Class<?>[]{long.class, int.class, int.class, int.class, long.class, int.class}));
    }

    @Test
    public void 参数个数不对时拒绝() {
        assertFalse(HookSignature.isNativeTouch(new Class<?>[]{}));
        assertFalse(HookSignature.isNativeTouch(
                new Class<?>[]{long.class, int.class, int.class, int.class}));
        assertFalse(HookSignature.isNativeTouch(
                new Class<?>[]{long.class, int.class, int.class, int.class, long.class,
                        long.class, long.class}));
    }

    @Test
    public void 前五个参数类型不对时拒绝() {
        // 首参不是 long：handle 没了。
        assertFalse(HookSignature.isNativeTouch(
                new Class<?>[]{int.class, int.class, int.class, int.class, long.class}));
        // 第五参不是 long：时间戳被换成了别的类型。
        assertFalse(HookSignature.isNativeTouch(
                new Class<?>[]{long.class, int.class, int.class, int.class, int.class}));
        // 中间三个不是 int：坐标或动作码换了类型。
        assertFalse(HookSignature.isNativeTouch(
                new Class<?>[]{long.class, long.class, int.class, int.class, long.class}));
    }

    @Test
    public void null被拒绝而不是抛异常() {
        assertFalse(HookSignature.isNativeTouch(null));
    }

    @Test
    public void 只有六参签名才需要补追踪id() {
        assertFalse(HookSignature.hasTraceId(
                new Class<?>[]{long.class, int.class, int.class, int.class, long.class}));
        assertTrue(HookSignature.hasTraceId(
                new Class<?>[]{long.class, int.class, int.class, int.class, long.class, long.class}));
        assertFalse(HookSignature.hasTraceId(null));
    }
}

