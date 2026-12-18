package app.xuan.doubaoslide;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Resources;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.inputmethod.InputConnection;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 快捷键动作层。
 *
 * <p>全部走 Android 标准 {@link InputConnection} 通道（{@code performContextMenuAction}），
 * 不碰豆包自己的编辑逻辑：输入法升级后这条通道一般不变。
 *
 * <p>资源 id 运行时解析：{@code android.R.id} 的字段是 static final int，编译期被内联，
 * 运行时类表里没有这些字段（frida 侧实测 {@code Java.use('android.R.id')} 直接抛），
 * 所以以系统资源解析为准，解析不到再退回编译期常量。
 */
final class Actions {

    private static final int MAX_SERVICES = 4;

    /**
     * 豆包会同时留不止一个 ImeService，只有被绑定的那个有输入连接（实测），所以都留着挨个问。
     *
     * <p>普通 {@code ArrayList} + 每次访问显式加锁：原来还套了一层
     * {@code Collections.synchronizedList}，两种惯用法并存，读的人得先判断哪个在起作用。
     */
    private static final List<Object> SERVICES = new ArrayList<Object>(MAX_SERVICES);

    private static final Map<String, Integer> RES_IDS = new HashMap<String, Integer>();

    private Actions() {
    }

    // ---------------------------------------------------------------- 服务实例

    static void captureService(Object service) {
        if (service == null) {
            return;
        }
        synchronized (SERVICES) {
            for (Object existing : SERVICES) {
                if (existing == service) {
                    return;
                }
            }
            SERVICES.add(service);
            while (SERVICES.size() > MAX_SERVICES) {
                evictOne();
            }
        }
    }

    /**
     * 淘汰一个实例。
     *
     * <p>优先淘汰拿不到输入连接的那个——被绑定的那个要是恰好最旧，按 FIFO 直接
     * {@code remove(0)} 会把它踢掉，之后所有快捷键都失效。全都拿得到（或探测失败）时退回最旧的。
     *
     * <p>探测会调进 IME 对象里，所以整段兜住异常：这里抛出去会经过构造函数的钩子，
     * 直接打断输入法的初始化。
     */
    private static void evictOne() {
        for (Object candidate : new ArrayList<Object>(SERVICES)) {
            if (!hasConnection(candidate)) {
                SERVICES.remove(candidate);
                return;
            }
        }
        SERVICES.remove(0);
    }

    /** 已解析的 {@code getCurrentInputConnection}，按 ImeService 实现类缓存。 */
    private static final Map<Class<?>, Method> GET_IC = new ConcurrentHashMap<Class<?>, Method>();

    /**
     * 反射调 {@code getCurrentInputConnection()}（替代 legacy 的 {@code XposedHelpers.callMethod}）。
     *
     * <p>方法声明在哪一层类上不确定（随豆包实现类变化），所以先按 public 找、再沿父类链找；
     * 找到的 Method 按运行时类缓存，不在每次手势里重复查。
     */
    private static Object getCurrentInputConnection(Object service) throws Exception {
        Method m = GET_IC.get(service.getClass());
        if (m == null) {
            m = findMethod(service.getClass(), "getCurrentInputConnection");
            if (m == null) {
                throw new NoSuchMethodException(service.getClass().getName()
                        + ".getCurrentInputConnection");
            }
            GET_IC.put(service.getClass(), m);
        }
        return m.invoke(service);
    }

    private static Method findMethod(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                try {
                    m.setAccessible(true);
                } catch (Throwable t) {
                    // 设不成也继续：多数情况下它本来就是 public，按现有访问级别调。
                    Log.once("accessible-" + name, name + " 无法设为可访问，按现有访问级别调用：" + t);
                }
                return m;
            } catch (NoSuchMethodException e) {
                // 这一层没有，继续往父类找（找不到由调用方统一报）。
            }
        }
        return null;
    }

    private static boolean hasConnection(Object service) {
        try {
            return getCurrentInputConnection(service) instanceof InputConnection;
        } catch (Throwable t) {
            // 探测失败就当它没连接、可以淘汰；但要留痕，否则某个实例每次都抛异常时
            // 表现是"它被静默淘汰了"，而日志里查不到原因。
            Log.once("ic-probe-" + service.getClass().getName(),
                    "hasConnection 探测失败，按无连接处理：" + t);
            return false;
        }
    }

    private static InputConnection connection() {
        List<Object> snapshot;
        synchronized (SERVICES) {
            snapshot = new ArrayList<Object>(SERVICES);
        }
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            Object service = snapshot.get(i);
            try {
                Object candidate = getCurrentInputConnection(service);
                if (candidate instanceof InputConnection) {
                    return (InputConnection) candidate;
                }
            } catch (Throwable t) {
                // 某个实例拿不到连接是常态（未被绑定），继续问下一个。
                // 用 once 而不是逐次：每次手势都会走到这里，逐次打会把日志淹掉；
                // 一次不打又等于空 catch。按实例类型分开去重，一个坏实例压不掉另一个。
                Log.once("ic-" + service.getClass().getName(),
                        "getCurrentInputConnection 失败：" + t);
            }
        }
        return null;
    }

    static Context contextOf() {
        List<Object> snapshot;
        synchronized (SERVICES) {
            snapshot = new ArrayList<Object>(SERVICES);
        }
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            if (snapshot.get(i) instanceof Context) {
                return (Context) snapshot.get(i);
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 动作

    /**
     * 最近一次快捷键执行的结果分类，设置页靠它判断「模块还可用吗」。
     *
     * <p>五类里前三类是**模块侧坏了**，值得报警：
     * <ul>
     *   <li>{@code nochannel}：没有一个 ImeService 实例拿得到输入连接——动作通道断了；</li>
     *   <li>{@code noresid}：动作名查不到资源 id——豆包改版后 id 漂移的典型症状；</li>
     *   <li>{@code exception}：调用抛异常。</li>
     * </ul>
     * 后两类不报警：{@code editor} 是编辑器自己拒绝（没选区时复制、空撤销栈时撤销），
     * 日常就会发生；{@code noaction} 是异常残局下的空动作名。
     * 把 editor 当成"坏了"会天天误报——那和拿版本号当判据是同一个错误。
     */
    static volatile String LAST_RESULT = "";

    /** @return 动作是否执行成功；失败时已经尝试过兜底通道。 */
    static boolean perform(String action) {
        if (action == null) {
            // 正常路径不会走到这里；异常残局下 finish() 可能带着 null 动作名下来。
            Log.w("没有动作名，本次快捷键不执行");
            LAST_RESULT = "noaction";
            return false;
        }
        InputConnection ic = connection();
        if (ic == null) {
            Log.w("没有输入连接，" + action + " 未执行");
            LAST_RESULT = "nochannel";
            return false;
        }
        boolean ok;
        if ("copy".equals(action)) {
            ok = copy(ic);
        } else if ("paste".equals(action)) {
            ok = paste(ic);
        } else {
            ok = contextMenuAction(ic, action);
        }
        if (ok) {
            LAST_RESULT = "ok";             // 兜底通道成功也算成功
        }
        return ok;
    }

    private static boolean contextMenuAction(InputConnection ic, String name) {
        int id = resId(name);
        if (id <= 0) {
            Log.once("resid-" + name, "找不到资源 id：" + name + "，该动作不可用");
            LAST_RESULT = "noresid";
            return false;
        }
        try {
            boolean ok = ic.performContextMenuAction(id);
            if (Log.DEBUG) Log.i("performContextMenuAction(" + name + ", " + id + ") = " + ok);
            if (!ok) {
                LAST_RESULT = "editor";     // 编辑器自己拒绝，日常正常，不报警
            }
            return ok;
        } catch (Throwable t) {
            Log.e("performContextMenuAction(" + name + ") 失败", t);
            LAST_RESULT = "exception";
            return false;
        }
    }

    private static boolean copy(InputConnection ic) {
        if (contextMenuAction(ic, "copy")) {
            return true;
        }
        // 兜底：拿选中文本自己写系统剪贴板。
        try {
            CharSequence selected = ic.getSelectedText(0);
            if (selected == null || selected.length() == 0) {
                if (Log.DEBUG) Log.i("没有选中内容，复制未执行");
                return false;
            }
            Context ctx = contextOf();
            ClipboardManager cm = ctx == null
                    ? null
                    : (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                return false;
            }
            cm.setPrimaryClip(ClipData.newPlainText("doubao-slide", selected));
            if (Log.DEBUG) Log.i("复制走兜底通道（" + selected.length() + " 字符）");
            return true;
        } catch (Throwable t) {
            Log.e("复制兜底失败", t);
            return false;
        }
    }

    private static boolean paste(InputConnection ic) {
        if (contextMenuAction(ic, "paste")) {
            return true;
        }
        try {
            Context ctx = contextOf();
            ClipboardManager cm = ctx == null
                    ? null
                    : (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) {
                if (Log.DEBUG) Log.i("剪贴板为空，粘贴未执行");
                return false;
            }
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(ctx);
            if (text == null || text.length() == 0) {
                return false;
            }
            ic.commitText(text, 1);
            if (Log.DEBUG) Log.i("粘贴走兜底通道（" + text.length() + " 字符）");
            return true;
        } catch (Throwable t) {
            Log.e("粘贴兜底失败", t);
            return false;
        }
    }

    /**
     * 最后一道保险：补发轻点时引擎调用失败，直接把字母提交进输入框。
     *
     * <p>只在补发 DOWN 就没送出去时调用——那时引擎什么都没收到，提交一个字母不会重复。
     */
    static void commitLetter(char letter) {
        if (letter == 0) {
            // 异常残局下 letter 可能已经被清成 0；提交一个 NUL 字符比什么都不做更糟。
            Log.w("没有字母可提交，跳过");
            return;
        }
        InputConnection ic = connection();
        if (ic == null) {
            Log.w("补发失败且没有输入连接，字母 '" + letter + "' 丢失");
            return;
        }
        try {
            ic.commitText(String.valueOf(letter), 1);
            Log.w("补发失败，直接提交字母 '" + letter + "'");
        } catch (Throwable t) {
            Log.e("提交字母 '" + letter + "' 失败", t);
        }
    }

    static void haptic(View view) {
        if (view == null) {
            return;
        }
        try {
            view.performHapticFeedback(
                    HapticFeedbackConstants.KEYBOARD_TAP,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
        } catch (Throwable t) {
            // 部分机型不支持触感反馈，忽略——但留一行只打一次的记录，
            // 否则交付构建里这就是一个空 catch。
            Log.once("haptic", "触感反馈不可用：" + t);
        }
    }

    // ---------------------------------------------------------------- 资源 id

    private static int resId(String name) {
        Integer cached;
        synchronized (RES_IDS) {
            cached = RES_IDS.get(name);
        }
        if (cached != null) {
            return cached;
        }
        int resolved = 0;
        try {
            resolved = Resources.getSystem().getIdentifier(name, "id", "android");
        } catch (Throwable t) {
            Log.e("解析资源 id 失败：" + name, t);
        }
        if (resolved <= 0) {
            resolved = fallbackId(name);
            Log.w("运行时解析不到 " + name + "，使用编译期常量 " + resolved);
        }
        synchronized (RES_IDS) {
            RES_IDS.put(name, resolved);
        }
        return resolved;
    }

    private static int fallbackId(String name) {
        if ("selectAll".equals(name)) {
            return android.R.id.selectAll;
        }
        if ("cut".equals(name)) {
            return android.R.id.cut;
        }
        if ("copy".equals(name)) {
            return android.R.id.copy;
        }
        if ("paste".equals(name)) {
            return android.R.id.paste;
        }
        if ("undo".equals(name)) {
            return android.R.id.undo;
        }
        if ("redo".equals(name)) {
            return android.R.id.redo;
        }
        return -1;
    }
}
