---
name: adb-device
description: |
  在本机 Android 设备（小米 14 Pro / Android 16）上操作与取证：root shell、取控件文本、截图、注入触摸、读 LSPosed 模块日志、查进程与加载的 so。需要验证真机行为、抓日志、装 APK、模拟手势时使用。含 su -c 引号陷阱、设备掉线、日志文件随进程切换等踩过的坑。
  <example>
  Context: 改完手势代码，要在真机上确认下滑复制有没有触发
  user: "装一下新包，按住 C 往下滑，看复制生效没有"
  assistant: "按本手册装包 → force-stop 紧跟 ime set 重启输入法 → 用 input motionevent 发 DOWN、长按、MOVE、UP → 抓 LSPosed 模块日志确认 FIRE 与 result=ok。"
  </example>
  <example>
  Context: 用户报告键盘手势失灵，要先判断模块还挂着没有
  user: "下滑没反应了，帮我查一下"
  assistant: "取最新的 modules_*.log 看心跳行的 hooked= 与 svc=，再取 fire.log 末行看 result=，据此区分没注入、钩子没挂上、动作通道没接上。"
  </example>
metadata:
  version: 1.0.0
---

# 真机操作（adb）

三条铁律：`su -c` 里不能套引号；设备会掉线；装完 APK 不重启进程等于没装。

## 环境

- 设备：小米 14 Pro，Android 16，1080×2400，已 root（`su` 可用）
- root 命令统一走 `tools/adb-root.sh`（等设备回来，最多 30 秒）
- 构建需要 `export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools`
- 本仓目标应用：豆包输入法 `com.bytedance.android.doubaoime`

## 铁律 1：`su -c` 只接一条命令，别再套引号

```sh
# 对：管道可以用
sh tools/adb-root.sh 'grep -a DoubaoSlide /data/adb/lspd/log/modules_*.log | tail -5'

# 错：内层引号被吃掉，症状是 unexpected '(' 或把每个词当文件名
sh tools/adb-root.sh 'grep -a "a|b" file'
# 改用多条件
sh tools/adb-root.sh 'grep -a -e a -e b file'

# 错：`;` 与 `||` 会掉出 root，症状是假的 Permission denied / INJECT_EVENTS
sh tools/adb-root.sh 'input tap 1 1; input tap 2 2'
# 改用脚本
adb push /tmp/x.sh /data/local/tmp/x.sh && sh tools/adb-root.sh 'sh /data/local/tmp/x.sh'
```

## 铁律 2：设备会掉线

`adb devices` 会突然空掉，紧接着的命令报 `no devices/emulators found`。一次调试能碰上三五次。
一律用 `tools/adb-root.sh`；裸 `adb install` / `adb pull` 前先确认 `adb devices | grep -q device`。

## 铁律 3：装完 APK 必须重启进程

```sh
adb install -r app/build/outputs/apk/release/app-release.apk
sh tools/adb-root.sh 'am force-stop com.bytedance.android.doubaoime'
sh tools/adb-root.sh 'ime set com.bytedance.android.doubaoime/.ImeService'
```

force-stop 之后必须紧跟 `ime set`，否则系统回退到别的输入法，键盘没了。

## 取证：文本优先，截图兜底

顺序固定：控件文本 → 系统 dumpsys → 模块日志 → 截图。截图最贵，也最容易看错。

### 通道成本（2026-11-13 实测）

| 通道 | 单次体积 | 约合 token | 耗时 |
|---|---|---|---|
| 模块日志 `tail -5` | 5 行 | 100–300 | 0.10 s |
| `uiautomator dump` 原始 XML | 18 KB | ~4,500 | 2.40 s |
| 同上，只取 `text="…"` | 0.4 KB | ~150 | 同一次 dump |
| 整屏截图 1080×2400 | 127 KB | ~3,354 | 0.53 s |
| 裁剪到 520 宽 | 54 KB | ~323 | +0.1 s |

- **无障碍不比截图快**：`uiautomator dump` 要等 UI 空闲才返回，比截屏慢 4.5 倍。快的是日志。
- **图片 token 由像素块决定**（每 28×28 一块），不是文件大小。裁到 520 宽省十倍。
- **XML 别原样带回**：只 grep 需要的属性，省三十倍。
- `uiautomator` 看不见 native 自绘的东西——键位、候选栏、长按浮层在树里没有节点。
  要断言这些只能用截图或模块日志。

```sh
# 控件树（拿输入框内容、按钮文案、class）
sh tools/adb-root.sh 'uiautomator dump /sdcard/x.xml'
sh tools/adb-root.sh 'cat /sdcard/x.xml' | tr '<' '\n<' | grep -o 'text="[^"]*"'

# 键盘是否显示（后面的 Broken pipe 是正常的）
sh tools/adb-root.sh 'dumpsys input_method | grep -m1 mInputShown'

# 当前前台窗口
sh tools/adb-root.sh 'dumpsys window | grep -m1 mCurrentFocus'

# 进程与 pid（pidof 有时查不到，用 ps）
sh tools/adb-root.sh 'ps -A | grep doubao'

# 进程加载了哪些 so。pid 先在宿主侧取到，不能把 <pid> 原样塞进 root 命令
P=$(sh tools/adb-root.sh 'pidof com.bytedance.android.doubaoime' | tr -d '\r')
sh tools/adb-root.sh "grep -o '/[^ ]*\.so' /proc/$P/maps | sort -u"
```

### 模块日志：每次重启 IME 都会换文件

`/data/adb/lspd/log/modules_*.log` 按进程创建时间新建。**每次都重新取最新那个**，不能沿用路径：

```sh
L=$(sh tools/adb-root.sh 'ls -t /data/adb/lspd/log/modules_*.log | head -1')
```

打日志前先记行数，再按 `tail -n +$((M+1))` 取增量，避免把历史混进来：

```sh
M=$(sh tools/adb-root.sh "wc -l $L" | awk '{print $1}')
# ...做动作...
sh tools/adb-root.sh "tail -n +$((M+1)) $L | grep -a -e 'DOWN ' -e '手势'"
```

grep 里带方括号/引号会踩铁律 1；需要复杂文本处理就把脚本推上去跑。

## 截图

```sh
sh tools/adb-root.sh 'screencap -p /data/local/tmp/x.png'
adb pull /data/local/tmp/x.png /tmp/x.png
# 先裁掉无关区域再读：整图看不清细节，也浪费上下文
ffmpeg -y -i /tmp/x.png -vf "crop=1080:940:0:1390,scale=520:-1" /tmp/xs.png
```

然后用 Read 工具看 `/tmp/xs.png`。裁剪比例记在 `doc/02-调试与验收手册.md`。

## 注入触摸

```sh
sh tools/adb-root.sh 'input tap 540 1200'                  # 屏幕坐标
sh tools/adb-root.sh 'input swipe 432 2025 432 2163 300'   # 起点 终点 时长ms
sh tools/adb-root.sh 'input motionevent DOWN 432 2025'     # 逐条控制时序
```

- **每次 adb 调用有 150–250ms 延迟。** 需要 200ms 内完成的序列（双击、快速两击）必须写成
  脚本推上去，否则两次点击间隔必然超时。
- `input motionevent` 可以按住再拖（先 DOWN，sleep，再 MOVE，再 UP），用来模拟长按；
  但它**造不出真多指**。
- 点击返回成功 ≠ 事件到达。某个区域可能被别的视图吃掉，**必须用日志或控件文本确认**。

## 坐标：屏幕坐标与视图坐标是两套

- `input tap/swipe` 用**屏幕坐标**
- `KeyboardView.nativeTouch` 收的是**视图局部坐标**
- 换算关系：`y_view = y_screen - 视图顶边`。**本机当前值见 `doc/08` §3**（那里也记了推导来源），
  本文件不抄具体像素——抄了就会与那边不同步
- 拿不准就先用日志里的 `DOWN x,y view=WxH` 标定一次，反推出视图顶边，再谈结果；
  候选栏出现/消失、横屏、悬浮都可能改变它

## 手势回归矩阵

改任何手势行为后跑这五条。**手势没有自动化测试，这是唯一的验收路径**，结论写进
`ACCEPTANCE.md` 新的一行。

准备：本机记事类 App 的 EditText（不要用会把内容发出去的应用），光标放进正文。

| # | 动作 | 期望日志 | 期望输入框 |
|---|---|---|---|
| 1 | 轻点 C | `扣住 DOWN … 字母=c` + `补发手势：c moves=0 dy=0` | `text="c"` |
| 2 | 上滑 C 260px | `补发手势：c moves=… dy=-260` | `text="c#"` |
| 3 | 下滑 C 150px | `手势 c -> copy ok=true`，`fire.log` 末行 `result=ok` | 文本不变 |
| 4 | 按住 C 0.9s | `长按归还：c 引擎开始长按计时`，随后 `补发手势` 或 `归还后触发` + `撤回预编辑` | 长按浮层（只有截图看得见） |
| 5 | 轻点 B（未映射对照） | 只有 `DOWN … 字母=b`，没有 `扣住` | 追加 `b` |

坐标：视图 (432,624) = C、(648,624) = B，屏幕 y = 视图 y + 1401。
x=162 恰在 ⇧ / Z 的边界上，实测（1.5.11）引擎判成 ⇧——对照键别选边界点。
**第 1 条兼做标定**：日志里的 `字母=` 不是 c，就按实际落键反推坐标再继续。

判据只看两样：输入框文本、模块日志。`ok=true` 只说明调用被受理，不说明动作生效。

## 停下来先问的情况

- 会改用户设置的操作（切换键盘类型、开关、清除数据）
- 可能让输入法崩溃的调用
- 卸载、清数据、重启设备
- 往设备写文件（除 `/data/local/tmp` 与 `/sdcard` 的临时取样）

## 证据纪律

- 拿不到文本证据就直接说拿不到，不用"看起来对了"代替。
- 日志里的 `ok=true` 只说明调用被受理，不说明动作生效（见 `ACCEPTANCE.md`）。
- 一次动作后 [日志] 与 [界面] 对不上时，先怀疑坐标或进程没重启，再怀疑代码。
