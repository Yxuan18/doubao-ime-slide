# 验收记录：豆包下滑快捷键

记录日期：2026-10-26。所有结论来自真机实测，证据以 LSPosed 自身日志
`/data/adb/lspd/log/modules_*.log`、`logcat` 与截屏为准。

> 证据介质在 2026-10-26 下午切换：第 1–20 项按当时标准引用过截屏，保留不改；
> 第 21 项起只用文本证据（模块日志 + `uiautomator dump`），规则见
> `doc/02-调试与验收手册.md` 的「证据走文本」。
>
> 第 26 项起（长按浮层那条 bug）再次放开截屏：那个浮层是 native 自绘的，既不在
> `uiautomator dump` 的树里，也不产生任何日志，纯文本拿不到。放开后的取证方式仍然
> 不用肉眼读图，而是把截屏转成差分折线（ffmpeg `blend=all_mode=difference` →
> 灰度 → ASCII）再做形态比对——见第四节「受限项」里的「渲染类结果的取证通道」。

## 一、验收线（动手前定下的数字）

| 项 | 判定线 | 依据 |
|---|---|---|
| 下滑触发 | 位移 > 60px（视图高 909px 时） | `FIRE_FRAC = 60/909` |
| 轻点放行 | 位移 ≤ 12px 时补发整段（DOWN+UP），字母照常打出 | `GATE_FRAC = 12/909` |
| 非触发手势保真 | 轻点/上滑/横滑必须按原始事件流补发，引擎的原生手势（含上滑输符号）不得失效 | 用户报告的回退项 |
| 死区 | 12px < 位移 ≤ 60px：既不打字也不触发 | 防止手抖误触快捷键 |
| 引擎残留 | 拦截一次下滑后，下一次点击的组合区里不得出现被拦字母 | spike 阶段的泄漏信号 |
| 连续稳定 | 连续 20 次手势，输入法进程 PID 不变、无崩溃、无卡键气泡 | 稳定性下限 |
| 棋盘隔离 | 非 26 键字母面（数字、符号面）零介入 | `BoardGuard` |
| 长按浮层（映射键） | 映射键 C 按住 ≥0.9s，键正上方必须出现与未映射键 B 同款的长按浮层（三个并列格子）。判据：把该键正上方 `y-230 … y-70` 区域与基准帧做差分，ASCII 折线图的形状与对照组逐行一致 | 用户报告的 bug：其他字母长按有框，C/V 没有 |
| 慢速下滑不静默失效 | 两种时序都必须出现 `手势 c -> copy ok=true`：①按住 0.6s 后下滑 120px；②**先滑过触发线、再停住直到超过 501ms 的 LEAVE、然后抬手** | 实测暴露的既有缺陷：>500ms 的手势被 LEAVE 吞掉，无任何输出（②是 2026-10-26 复审补上的漏网分支） |
| 长按后仍可下滑触发 | 长按 0.7s（已过归还阈值）后再下滑 120px，必须出现 `手势 c -> copy ok=true` | 用户明确要求：长按之后这一下仍要能当快捷键用 |
| 快捷键不残留字母 | 下滑触发一次后，下一次提交不得出现被映射的字母（如 `cq`） | 第三节 #11 的泄漏回归；本次改为「引擎先收到 DOWN」后这条更关键 |
| 触发前字段干净 | 触发快捷键时，被映射字母不得留在字段的预编辑里（触发后候选栏须为空） | `CANCEL` 撤回语义的直接验收 |
| 非映射键长按不受影响 | 未映射键 B 的长按浮层、符号、原生行为与装模块前一致 | 对照组 |
| 长按浮层选中项一致 | 映射键 C 长按后提交，默认选中项与未映射键 B 相同（`#` 对 `？`） | 浮层不只是"出现"，还得能用 |
| 开关即时生效 | 设置页拨动 DEBUG 后**不重启输入法**，下一次按键即按新值打日志：关→新增 0 行，开→每次固定的 5 行 | 用户要求：装完 APK 就能调，不再为改一个布尔值重装 |
| 开关持久 | 冷启动（`am force-stop` + `ime set`）之后仍读到上次设置的值 | 输入法进程会被系统随时回收 |
| 配置缺失回落 | 配置文件不存在或读不到时用 `Config.DEFAULT_DEBUG`，且输入法不崩、只打一条 `W` | 失败方向必须是"安静"，不是"崩" |
| 写入后可读 | 设置页每次 `commit()` 之后把文件置为世界可读；不置时豆包进程读不到（spike 已证 0660 时 `可读=false`） | 跨 UID 读取的唯一障碍 |
| 导出面不变 | 模块的导出组件只有设置页那一个 Activity，没有新增 provider / receiver / service | 不为一个日志开关换进新的攻击面 |
| 迁移到 libxposed API 102 | 53 项单测绿；四个豆包进程 `hooked=true svc=true`；设置页能显示实时状态并读写 DEBUG；用户真机手势可用 | 开放问题 1 |
| 诊断通道有校验 | 只有带正确令牌的显式广播才落盘；广播被 MIUI 链式唤醒拦截时由设置页 ping 触发回报 | 替代世界的 0666 共享文件 |

> 「写入后可读」（第 36 项）与「导出面不变」（第 37 项）随 1.2.0 迁移到 libxposed API 102 变更：
> 远程配置替代共享文件；导出组件变为 `SettingsActivity` + `XposedProvider`（框架服务 binder）+
> `DiagReceiver`（令牌校验），实测见第 57、58 项。

## 二、环境

| 项 | 值 |
|---|---|
| 设备 | Xiaomi 23116PN5BC（小米 14 Pro） |
| 系统 | Android 16 / API 36 |
| 豆包输入法 | `com.bytedance.android.doubaoime`。第 1–53 项在 1.5.3（versionCode 100503006）上测；第 54 项在 1.5.6（versionCode 100506010）上测；第 56 项在 1.5.11（versionCode 100511006）上测 |
| 模块 | `app.xuan.doubaoslide`。第 1–16 项在 1.0.0 上测；第 17–20 项在 1.0.1（versionCode 2）上测；第 21–25 项在「1.0.1 + `GestureGate` 重构」上测；第 26–36 项在 1.0.1 + 后续修复上测；第 37–53 项在 1.1.0（versionCode 3，含设置页）上测；第 54 项在 1.1.1（versionCode 5）上测；第 56 项在 1.1.1（versionCode 5，含 7 参兼容改动）上测；第 57–58 项在 1.2.0（versionCode 6，libxposed API 102）上测 |
| LSPosed | 2.2.2 (7954)。第 1–56 项在 2.2.0-it 上测（当时模块带 “legacy” 标签）；第 57–58 项起在 2.2.2 + libxposed API 102 上测 |
| 键盘视图 | 1080×909，视图顶边在屏幕 y=1401 |

## 三、结果

| # | 项 | 实测 | 证据 | 等级 |
|---|---|---|---|---|
| 1 | 注入 | 主进程、`:upgrade`、`:push`、`:sandboxed_process0` 四个进程全部注入并打出两行就绪日志 | modules.log：`注入 com.bytedance.android.doubaoime pid=14162` | A |
| 2 | 轻点照常打字 | 轻点 C → `扣住 DOWN 420,657 字母=c` + `补发手势：c moves=0 dy=0`，组合区出现 “c” | 日志 + 截屏（候选栏 从/错/…） | A |
| 3 | 连续轻点 | 轻点 h e l l o 五键，输入框得到 “hello”，无丢字、无重字 | 截屏（`hello` 下划线组合态） | A |
| 4 | 下滑 A 全选 | `performContextMenuAction(selectAll, 16908319) = true`，地址栏与笔记正文均出现选中态 | 日志 + 截屏 | A |
| 5 | 下滑 C 复制 | `performContextMenuAction(copy, 16908321) = true`；系统剪贴板条显示 “复制的文本 https://example.com/” | 日志 + 截屏 | A |
| 6 | 下滑 V 粘贴 | `performContextMenuAction(paste, 16908322) = true`；地址栏粘回 URL，笔记里粘回 “hc / hello” | 日志 + 截屏（字数 7 字） | A |
| 7 | 下滑 X 剪切 | `performContextMenuAction(cut, 16908320) = true`；笔记正文清空（0 字），剪贴板保留被剪内容 | 日志 + 截屏 | A |
| 8 | 下滑 Z 撤销 | `performContextMenuAction(undo, 16908338) = true`，但小米笔记未回滚刚剪切或刚输入的文本 | 日志 + 截屏（两次均为 0 字 / 9 字不变） | A（通道）/ 见 `doc/05-历史修复记录.md` 第 4 节 |
| 9 | 死区 | 在 C 上下滑 35px → `手势作废：dy=35 在 12 与 60 之间`，字数不变、无 c 无快捷键 | 日志 + 截屏 | A |
| 10 | 数字棋盘隔离 | 数字面上轻点 5 与在 5 上下滑，均无任何钩子日志，引擎照常打出 “55” | 日志（无新增行）+ 截屏（11 字 “hello qq55”） | A |
| 11 | 拼音面残留 | 拼音面下滑 C 复制后轻点 h，组合区只有 “h”，无残留的 “c” | 日志 + 截屏（候选 和/&/好） | A |
| 12 | 连续稳定 | 交替 A、C 连续 20 次，20 次全部 `ok=true`，输入法 PID 1544 维持不变，屏幕无卡键、无长按气泡、正文无损 | modules.log 时间序列 01:00:0x–01:00:37 + 截屏 | A |
| 13 | 发布包冒烟 | `DEBUG=false` 的正式包装入后轻点 C（组合区 “c”）+ 下滑 C（复制），PID 14162 稳定，`logcat` 无 FATAL | 日志 + 截屏 | A |
| 14 | 上滑输符号（被映射键） | 视图内上滑 164px：组合区从 “c” 变成 “c#”，C 的上滑符号 `#` 回来了 | `补发手势：c moves=31 dy=-164` + 截屏 | A |
| 15 | 上滑输符号（未映射键对照） | 同距离上滑 G → 插入 “(”，即 G 的上滑符号；G 从未被钩子扣下，这是原生行为 | 截屏 | A |
| 16 | 短距离上滑 | 上滑 120px（被映射键）只打出 “c”，即仍被引擎当作轻点 | `补发手势：c moves=27 dy=-120` + 截屏 | A（现象）/ B（阈值） |
| 17 | 发布包复测（DEBUG=false） | 轻点 C → 组合区 “c”；上滑 C → 组合区 “c#”；下滑 C 不插入字母、文本不变 | 截屏 | A |
| 18 | 多指不误触发 | 手指1 按 A（视图 y=408）、手指2 按 C（视图 y=629），手指1 先抬：改前 `手势 a -> selectAll ok=true dy=221`（误触发），改后 `补发手势：a moves=1 dy=221`，无快捷键 | modules.log 前后对照 | A |
| 19 | 多指事件形态 | 第二根手指按下时引擎发 `action=5`（`ACTION_POINTER_DOWN`）；整段多点事件 `handle` 是同一个值（`-5476376677671717424`），不能用来区分指针；`MOVE` 不带指针下标 | modules.log `事件 action=5 handle=…` | A |
| 20 | 多指输入不丢字 | 手指1 按 A、手指2 按 C，交替抬起，输入框得到 “ac”（两个字母都在） | 截屏（组合区 `ac`） + 日志 `补发手势：a moves=1` | A |
| 21 | 重构后：轻点 / 上滑 / 死区 | 轻点 C → `补发手势：c moves=0 dy=0`，编辑框 `text="c"`；上滑 260px → `补发手势：c moves=24 dy=-260`，`text="c#"`；下滑 35px → `手势作废：dy=35 在 12 与 60 之间`，文字不变 | modules.log + `uiautomator dump`（纯文本） | A |
| 22 | 重构后：全选 → 复制 → 粘贴 | `手势 a -> selectAll ok=true dy=270`、`手势 c -> copy ok=true dy=260`；点 ⌫ 后编辑框变空（证明选中态真实存在）；`手势 v -> paste ok=true dy=261` 后编辑框恢复 `text=" c#"` | modules.log + `uiautomator dump` | A |
| 23 | 重构后：数字面隔离 | 切数字面后在同一坐标 (431,2030) 下滑，无任何 `DOWN`/`扣住` 行，引擎原生输入 `,`；字母面上同坐标是 `字母=c` | modules.log 无新增钩子行 + `uiautomator dump` | A |
| 24 | 重构后：多指不误触发 | 同一注入脚本：`多指输入：本次手势不判快捷键` → `补发手势：a moves=1 dy=221`，**没有** `手势 a -> …`，编辑框追加 `ac` | modules.log + `uiautomator dump` | A |
| 25 | 发布包冒烟（`DEBUG=false`） | 装入后键盘 `mInputShown=true`，轻点 C 编辑框追加 `c`；日志在重启后的时间段内没有任何 `DOWN`/`扣住`/`补发` 行 | modules.log + `uiautomator dump` | A |
| 26 | 长按浮层（映射键 C） | 按住 C 0.9s：键正上方出现与未映射键 B **形状逐行一致**的三格浮层（差分折线图相同）；改前该区域 n=0~5（只有中间一个预览气泡），改后 n=7~15 | 截屏差分折线（`ffmpeg` → ASCII） | A |
| 27 | 慢速下滑不静默失效 | 按住 C 0.7s 后下滑 94px → `手势 c -> copy ok=true dy=94 (fire>60) 归还后触发` + `撤回预编辑：c（CANCEL）` | modules.log | A |
| 28 | 长按后仍可下滑触发 | 同上：`归还后触发` 出现在日志里，说明归还之后位移判定照常 | modules.log | A |
| 29 | 触发后不残留字母 | 下滑触发 copy 后，MIUI 笔记标题字段文本仍是 ` `（基线），没有 `c`；长按后下滑同样是 ` ` | `uiautomator dump`（EditText 的 `text`） | A |
| 30 | 死区（归还后） | 按住 C 0.9s 后下滑 25px → `手势作废：dy=25 在 12 与 60 之间` + `撤回预编辑：c（CANCEL）` | modules.log | A |
| 31 | 长按浮层选中项一致 | 映射键 C 长按后提交 → 标题字段 `# `；未映射键 B 长按后提交 → `？ `。两者都是浮层默认选中项 | `uiautomator dump` | A |
| 32 | 未映射键不受影响 | 按住 B 0.9s：模块日志只有 `DOWN 648,625 字母=b`，无 `扣住`/`长按归还`；行为与装模块前一致 | modules.log | A |
| 33 | 先滑过线再停住（P0-1 回归） | 按住 → 滑 100px（dy > FIRE）→ 停 700ms（跨过引擎 501ms 的 LEAVE）→ 抬手：`事件 action=-1 … deferred=true` 之后出现 `手势 c -> copy ok=true dy=100 (fire>60)`。改前同一脚本**没有任何输出** | modules.log 前后对照 | A |
| 34 | LEAVE 语义改动的回归矩阵 | 轻点→`补发手势 dy=0`；下滑 120px→`归还后触发`+`撤回预编辑`；长按 900ms→`补发手势 … 后半段`；长按 700ms 后下滑→`归还后触发`；死区 25px→`手势作废`+`撤回预编辑`；未映射键 B→无钩子行。六项与改前一致 | modules.log | A |
| 35 | 长按浮层未被 LEAVE 改动破坏 | 映射键 C 长按 0.9s 的浮层差分折线与第 26 项逐行同形（三格） | 截屏差分折线 | A |
| 36 | 交付前无异常/告警 | 上述全部用例跑完后，模块日志里 `E`/`W` 行数为 0；`logcat -b crash` 无 doubaoime 记录 | modules.log + logcat | A |
| 37 | 跨 UID 读配置（spike） | 无 `xposedsharedprefs` 时豆包进程 `存在=false`（基线）；加上后路径重定向到 `/data/misc/apexdata/<id>/prefs/app.xuan.doubaoslide/`；文件 0660 时 `可读=false`，App `setReadable(true,false)` 后 `可读=true` 且值随写入变化 | modules.log 的 `SPIKE[…]` 行 | A |
| 38 | 设置页写入生效 | 拨关：`settings.xml` 变 `false` 且权限 `-rw-rw-r--`；**不重启输入法**轻点一次，新增日志 0 行。拨开：同一进程轻点一次，恢复 5 行 | modules.log + 文件系统 | A |
| 39 | 冷启动持久 | 设 `false` 后 `am force-stop` + `ime set`，重启后轻点仍是 0 行（只有 `always` 三行注入日志） | modules.log | A |
| 40 | 配置缺失回落 | 删除 `settings.xml` 后轻点：回到默认值 `true`（有 DEBUG 行），`logcat -b crash` 无记录 | modules.log + logcat | A |
| 41 | 导出面 | `dumpsys package app.xuan.doubaoslide` 只有一个组件：`SettingsActivity`（launcher filter），无 provider / receiver / service | dumpsys | A |
| 42 | 诊断页内容 | 设置页显示：状态句「模块已注入键盘进程，最后一次是 9 分钟前」、模块 1.1.0、豆包输入法 1.5.3、当前值「开，已保存」、配置文件绝对路径 + 「可读」、键盘进程「pid=8923，10-27 00:25:38 启动 / 共 4 个进程写过」 | `uiautomator dump` 读 Activity 的 TextView | A |
| 43 | 启动图标与桌面名 | `application-icon` 指向自适应图标（`mipmap-anydpi-v26` 背景/前景/单色三层）；launcher 解析到 `.SettingsActivity`；桌面名是短名「下滑快捷键」，应用名仍是「豆包下滑快捷键」（全名在 5 个汉字处被 MIUI 截断成"豆包下滑快…"）。真机截屏看过图标形态：深色圆角方 + 白色下箭头 + 灰色基线 | `aapt2 dump badging` + `resolve-activity` + 截屏 | A（形态） / 观感见受限项 |
| 44 | 界面改版后功能不回归 | 改版（状态句提到首位、诊断去表格式、强调色分主题两档）之后：点整行拨关 → `settings.xml` 立刻变 `false` 且「当前值」变「关，已保存」；再拨开 → 变 `true` 且回到「开，已保存」。亮/暗两套主题各截一帧，均无状态栏下色带、标签列不与值列错位 | 文件系统 + 截屏 + `uiautomator dump` | A（功能）/ 观感见受限项 |
| 45 | 逆向下游结论的运行时核对 | 拼音 26 字母面 `DOWN … kbd=0`；点 123 后 `kbd=5`；点符号后 `kbd=3`。`getToolbarHeight()` 实测返回 **0**（不能拿来替换 `STRIP_FRAC`，见 `doc/06` §3.5）。候选栏行（y≈1500–1535）连点三次，`nativeTouch` 零事件；同期点键区正常出 `DOWN …`。带候选栏的版面上点 (386,2062) 仍是 `DOWN 386,661`，视图顶边 1401、高度 909 未变 | modules.log | A（因果：3 次采样） |
| 46 | 几何顶部带按布局 XML 对上 | `cls_input_kbd_adaptive.padding1x="0,57,0,1.25"` 减去 `cls_input_kbd_inset_adaptive.inset` 的上内缩 4.75，设计单位 ×3.0（`min(屏宽,屏高)/360`，1080 宽即 3.0）→ 顶部 156.75 px、底部 3.75 px、行高 187.125。截屏逐像素核过：键面首行顶边在屏幕 1572（视图 171 = 156.75 + 上 margin 14.25），四行顶边 1572/1759/1946/2133，pitch 187。旧常数 151 / 189.5 分别差 5.75 / 2.38 px，已改成 156.75 / 187.125。另：视图 y=152–170 的点击不产生 `nativeTouch`（工具条/候选带吃掉），y=176 起正常 | 截屏像素扫描 + 布局 XML | A |
| 47 | 长按浮层里左右选字 | 按住 C 1 秒（浮层已出）后：向左拖 180px 松手 → 输入框得到大写 `C`；向右拖 200px → 得到小写 `c`；同一手势改为下滑 150px → 仍 `手势 c -> copy ok=true dy=150 归还后触发`；轻点 → `补发手势：c moves=0 dy=0`。修复前 MOVE 全被扣住，横拖不改变提交结果 | modules.log + `uiautomator dump` | A |
| 48 | doc/07「未证实」复核 | 候选栏点击与横滑：`nativeTouch` 0 条、`preHandleTouchEvent` 0 条（键区触摸每帧都有 `preHandle`）。换棋盘（字母 0 → 数字 5 → 字母 0）`handle` 恒为 `-5476376677671322144`。全量日志 action 统计：2=2796、0=201、1=192、−1=56、**3=1**；4/5/6 无样本。空格横滑不调用 `ShiftCursor`/`enterMoveCursorMode`（探针 0 次）。`enable_double_click_space` 默认 false，本机双击空格出两个空格 | modules.log + 只读探针（已删） | A（行为）/ B（实现） |
| 49 | doc/08「未证实」复核 | 英文面 `kbd=2`（拼音 0 / 数字 5 / 符号 3 之外第四个锚点）。英文 123 键元素写 `target="8"`、拼音写 `target="9"`，两块棋盘实测都是 `kbd=5` —— class 侧 target 胜出。数字面 1/2 之间逐点：x=350/390/410/425 出 `1`，x=430 出 `2`，边界在键面右缘 426；行间空隙 y=1795 出下一行的 `4` —— 命中按格、留白归后一个键。`/data/data/…/files/data/skin` 不存在。更多候选面板点击产生 0 条 `nativeTouch`。`libkeyboard.so` 的 RTTI 无 `WubiLayout`/`HandwriteLayout`/`MoreSymbolLayout` | 真机手势 + `uiautomator dump` + 二进制符号 | A（行为）/ B（实现） |
| 50 | doc/09–11「未证实」复核 | ① 按住 500ms 松手：映射键 c 出 `#`、未映射键 n 出 `!`（长按浮层默认格），不是"什么都不发生"。② Z 手势在小米笔记：`undo ok=true`，前后两次 dump 文本逐字不变；编辑框 class 为 `android.widget.EditText`。③ 豆包设置页真机顺序：语音输入 → 键盘输入 → 辅助输入 → 隐私与权限 → 更多；首屏是智能联想预览卡，没有"三个一级开关"。④ `/proc/<pid>/maps` 里只有 libkeyboard/libshell 等，没有 librelax/librvm/libclay。⑤ 218 个 native 声明 = 176 个 `Jni_*` 导出 + 41 个名字字符串（RegisterNatives）+ 1 个 `getMessage`。⑥ 字体 name 表：9k.ttf=Apple Color Emoji、bf.ttf=Qihei for Doubao、9U.ttf=oimeui | 真机手势 + `uiautomator dump` + `nm`/TTF 解析 | A（行为）/ B（实现） |
| 51 | 版本护栏（**已被第 52 项取代**） | 心跳行加 `hooked=` 字段：`… pid=20841 hooked=true`。把心跳改成 `hooked=false` 后设置页状态句出现「但手势钩子没挂上——豆包输入法可能已升级，模块抓不到按键了」；把 `VERIFIED_IME_VERSION` 临时改成 9.9.9 后状态句出现「豆包输入法是 1.5.3，模块验收的是 9.9.9——手势可能不工作」，「豆包输入法」行显示「1.5.3（模块验收于 1.5.3，未验证）」。改回常量后恢复「1.5.3（已验收）」，心跳回到 `hooked=true`。手势未受影响：重装后下滑仍 `手势 c -> copy ok=true dy=138`。**当晚撤销**：版本是代理信号，豆包小版本一更新就误报，改为动态健康信号（第 52 项） | 真机 + 设置页截屏 | A |
| 52 | 动态健康信号 | 撤掉版本比对，改由输入法进程写三样运行时事实：心跳 `hooked=`/`svc=`、`fire.log` 每行 `result=`。真机：下滑一次 → `copy result=ok`，设置页「最近快捷键」显示 `copy → ok, 10-27 21:49`，状态句无报警。把 `fire.log` 改成 `result=nochannel` → 状态句「上一次快捷键没执行成功（copy → nochannel…）——动作通道可能已经不通了」。改成 `result=editor` → **不报警**（编辑器自己拒绝属日常，与版本误报是同一类错误，故排除）。心跳 `svc=false` → 状态句「但动作通道没接上——手势能判出来，快捷键不会执行」 | modules.log + 设置页截屏 | A |
| 53 | 代码审查 P0–P2 修复 | 按 `doc/03` 逐条扫过全部 10 个类：P0 空 catch 三处补 `Log.once`/`android.util.Log.w`；P1 `Log.fire` 改为单线程后台写（积压 8 条即丢，不再挡 UI 线程）、四处 `try/finally` 改 try-with-resources；P2 `4096` 提成 `Config.LOG_WINDOW`（写侧读侧共用）、心跳/执行日志解析拆到 `Diagnostics`、`versionOf` 不再用 `"读取失败"` 当返回值。验证：单测 43 项绿；真机下滑后 `fire.log` 仍出现新行（异步写生效）；设置页渲染与重构前一致（`copy → ok, 10-27 22:06`） | 构建 + 真机截屏 | A |
| 54 | 豆包 1.5.6 签名兼容 | 1.5.6（versionCode 100506010）把 `nativeTouch` 从 5 参 `(JIIIJ)V` 改成 6 参 `(JIIIJJ)V`，末尾多一个延迟追踪 id（`SecureRandom.nextLong() & 0x7fff…`，同一手势的所有事件共用，非 `soft_view` 窗口恒传 0）。旧模块 `findNativeTouch` 返回 null、`hooked=false svc=false`，手势静默失效。改成两种签名都认（`HookSignature`），补发时按目标参数个数传值、第 6 个照抄原事件的值。装机后用户手动验证：轻点、长按、下滑快捷键均恢复正常。**自动矩阵（轻点 / 上滑 / 下滑复制 / 长按归还 / 未映射键对照）跑到一半被打断，未跑完** | 升级前后 modules.log 对照：`找不到 nativeTouch…钩子目标变了` / `模块未完整装配：棋盘守卫=true 手势闸门=false` + 用户手动确认 | A（根因与心跳）/ B（功能恢复为人工确认） |
| 55 | 1.5.6 延迟埋点链路逆向 | `nativeTouch` 第 6 参是延迟追踪 id：`RegisterNatives` 表项（`libime_ui_android_platform.so`：名字 `0x11ac4c`、签名 `(JIIIJJ)V`、函数 `0x1392e8`）；JNI 桥保存 `x7` 并转发，引擎在 DOWN 写 `[view+0x40]`、UP/POINTER_UP 比对陈旧、POINTER_DOWN 回调 `KeyboardView.onKeyLogicalRelease(J)V`；**所有用途都在埋点内**，按键分发不读它（静态推断，未做真机对照）。同批反汇编还发现**第 5 个参数（Java 时间戳）被桥接层丢弃**，改由 `gettimeofday` 现场取。设置链路：`InputSettings.keyboardConfig`(`d5.k`) 在 `ImeService.onStartInputView` 一次性配置 `m4.e`，慢路径由 `PerformanceConfig.isEnablePrintLog()` 控制 | Ghidra 反汇编 `libime_ui_android_platform.so`（`0x1392e8` / `0x14d858` / `0x11a8ee`）+ dex 反汇编（`ImeService.onStartInputView` / `KeyboardView.onKeyLogicalRelease`） | A（静态） |
| 56 | 豆包 1.5.11 签名兼容 | 1.5.11（versionCode 100511006）把 `nativeTouch` 从 6 参 `(JIIIJJ)V` 改成 7 参 `(JIIIJJI)V`：末尾多一个 `int`，是 `handleTouchEvent(MotionEvent, int)` 的第 2 个参数一路透传（正常路径传 0；豆包自己的延迟按键回放 `replayHostPinyinTouch` / `mDeferredKey` 才非 0，见 `doc/07` §1.3.1）。旧模块 `hooked=false svc=false`，日志「找不到 nativeTouch 的 5 参或 6 参签名」。`HookSignature` 改成认 5/6/7 参，`SlideHook` 补发时照抄原事件的延迟追踪 id 与 deferred key。单测 53 项绿。装机重启 IME 后主进程与三个子进程 `hooked=true svc=true`、日志「手势闸门就绪」。真机（小米笔记搜索框，视图 1080×909，kbd=2）：轻点 C → `text="c"`；上滑 C 260px → `text="c#"`；下滑 C 150px → `手势 c -> copy ok=true dy=150`，`fire.log` 追加 `copy result=ok`，文本不变；按住 C 1s → `长按归还` + `补发手势…后半段`，松手出 `#`；轻点未映射的 B（648,624）→ 只有 `DOWN … 字母=b`、没有 `扣住`。长按浮层本次只验了日志，未截屏；x=162 落在 ⇧/Z 边界上（引擎判成 ⇧，与模块 Geometry 的 z 不同），已在 adb-device 手册记为边界陷阱 | 升级前后 modules.log：`找不到 nativeTouch…` / `模块未完整装配` → `手势闸门就绪`；heartbeat.log `hooked=true svc=true`；手势：modules.log + `uiautomator dump` 的 `android:id/input` 文本 + fire.log | A |
| 57 | 迁移到 libxposed API 102 | 依赖换成 `io.github.libxposed:api:102.0.0`（compileOnly）+ `service:102.0.0`（implementation），删掉 `app/libs/xposed-api-82.jar` 与 `assets/xposed_init`，模块元数据改 `META-INF/xposed/{module.prop,java_init.list,scope.list}`（minApi 101 / targetApi 102 / staticScope）。入口改 `XposedModule.onPackageReady`；`BoardGuard` / `SlideHook` / `ImeService` 构造与 `onCreate` 的钩子改 `hook(...).setExceptionMode(PROTECTIVE).intercept(Hooker)`；补发改 `getInvoker(nativeTouch).invoke(Invoker.Type.ORIGIN, …)`，去掉 `ThreadLocal REPLAYING`；`Actions` 仍反射 `getCurrentInputConnection`。设置页经 `XposedService` + `XposedProvider` 读写远程配置；诊断改为令牌校验的显式广播 `DiagReceiver` + 设置页 ping（远程配置在注入侧只读，没有反向写通道）。单测 53 项绿；装机后四个豆包进程日志「注入 … / 棋盘守卫就绪 / 手势闸门就绪」；heartbeat.log 四行 `hooked=true svc=true`；设置页 `uiautomator dump` 显示「已连接 LSPosed 服务（API 102）」、「键盘进程 pid=20662 hooked=true svc=true / 共 4 个进程写过」；拨 DEBUG 关→「关，已保存」、开→「开，已保存」 | 构建 + 单测 + modules.log + heartbeat.log + 设置页 dump | A |
| 58 | 迁移后手势可用 + 诊断通道实测 | 用户手动测试确认「当前模块功能可以用」。日志侧面：fire.log 追加 `selectAll result=ok`、`copy result=ok`、`paste result=ok`（12-18 21:43），随后设置页 ping 触发的回报里出现「诊断上报 fire：1797601398248 paste result=ok」，heartbeat.log 四进程刷新为 `hooked=true svc=true`。迁移中确认两个平台限制：① MIUI 对目标 App 未运行的跨应用广播报 `SKIPPED … Security_WakePath Restrict`（`dumpsys activity broadcasts`），App 进程活着时 `DELIVERED … reason: remote app`；② `getSentFromUid()` 在发送方未开 `setShareIdentityEnabled` 时返回 -1，故改为远程配置令牌校验。**自动化补发文本校验本次没取到判据**：adb `input tap` 经过模块与绕过模块都没在输入框落字，截屏里键盘区为空白灰底带「显示键盘/隐藏键盘」，原因未查清；迁移后的手势细节仍以第 56 项的自动化记录（1.1.1）为最后一套 | modules.log + fire.log + heartbeat.log + `dumpsys activity broadcasts` + 用户手动确认 | A（注入/通道）/ B（手势为人工确认） |

## 四、未达标与受限项

- **撤销在小米笔记里没有可见效果。** `InputConnection.performContextMenuAction(16908338)`
  返回 true，但笔记没有回滚。小米笔记的撤销栈不接受经输入法通道提交的编辑。
  这是应用侧行为，不是模块故障；同一通道的复制、粘贴、剪切、全选在同一应用里都能观察到效果。
- **浏览器地址栏不支持剪切。** 在 1DM 地址栏里下滑 X 无效；用键盘工具栏自带的剪刀图标
  做对照，同样无效。判定为该输入框不提供 cut 能力，模块侧无改动空间。
- **几何模型只在 1080×909 上逐键对齐过。** 比例换算在别的分辨率上尚未实测（等级 B，推断）。
  同一台机器上拼音面、英文面、带编辑工具栏的版面都命中正确字母，日志显示视图恒为 1080×909。
  2026-10-26 复测：无组合与有候选栏两种版面上，同一屏幕坐标都得到 `view=1080x909` 且落键相同，
  **没有观察到视图内部位移**（细节与撤回的旧结论见 `doc/05-历史修复记录.md` 第 4 节）。
  模型只描述纵向比例，不描述任何版面差异。
- **引擎自己的上滑门槛比我们的 `FIRE` 大得多。** 实测 120px 上滑仍被引擎判成轻点，
  164px 才出符号；而 `FIRE` 是 60px。所以「下滑 60px 触发快捷键、上滑 80px 只出字母」
  不是模块的偏心，是两套门槛本来就不同。短距离上滑在装模块前也是这个结果（等级 B：
  未映射键在 164px 上是原生行为，同一未映射键的 120px 对照没取到干净样本）。
- **上面那个 164px 只在测量当时的版面成立。** 无候选栏的版面上，同样的 164px 上滑只打出字母，
  滑到 260px 才出 `#`（等级 A，2026-10-26 复测）。**为什么变，机制没查清**——同一批复测里
  视图尺寸恒为 1080×909，所以"候选栏把视图撑高了"解释不了它；可能是引擎自己的阈值随版面
  变化，也可能是两次测量落在了不同版面上。文档里的绝对像素值只能当量级用，
  标定请以 `DOWN … view=…` 行给出的视图高度**和实际落键**为准（等级 C：现象 A，机制未定）。
- **渲染类结果不在文本证据的覆盖范围内。** 触感反馈、选中高亮的外观、候选栏内容、
  键位视觉对齐——这些是屏幕画出来的东西，纯文本拿不到。第 21–25 项能证明「事件被分到
  正确的档、编辑框状态正确」，不能证明「用户看到的画面正确」。
- **渲染类结果的取证通道（第 26 项起启用，仍不是肉眼读图）。** 长按浮层是 native 自绘的
  （`uiautomator dump` 的树里没有它，也不产生日志），只能从截屏取。取法固定为三步：
  1. 同一构建、同一脚本、同一个键各拍「基准帧」和「按住中的帧」；
  2. `ffmpeg -i base.png -i target.png -filter_complex "[0:v][1:v]blend=all_mode=difference,
     format=gray,crop=1080:<h>:0:<y>,scale=<w>:<rows>"` 转成灰度差分；
  3. 打印成 ASCII 折线，比对**形态**而不是像素计数——计数会被浮层里的字母内容干扰
     （`b` 与 `c` 的笔画数不同，同一个浮层的 n 值会差一截）。
  这条通道能证明「浮层在不在、形状对不对」，证不了「浮层里写了什么字」——后者靠
  第 31 项的 `uiautomator dump` 读提交后的文本。
- **界面好不好看没有验收线。** 第 42–44 项只能证「控件在、文案对、状态读得出来」，
  证不了「看起来不像模板」。配色、间距、字重靠截屏肉眼比对，没有可自动化的判据；
  换个系统主题或 MIUI 版本，观感会变，这一项不算已验收。
- **日志里的 `ok=true` 不等于动作成功。** `Actions` 走的是
  `InputConnection.performContextMenuAction`，AOSP 的实现（`EditableInputConnection`）
  无条件 `return true`，`TextView.onTextContextMenuItem` 的 `ID_UNDO` 分支注释原文就是
  "Returns true even if nothing was undone."（依据见 `doc/09` 第四节）。
  所以第 27、28、30 项里 `copy ok=true` 这类判据只能证明「调用被受理」，真正的通过判据是
  输入框文本或剪贴板内容变了没有。撤销（Z）尤其如此——豆包自己从不调这条通道，
  它全源码只有三处 `performContextMenuAction`（两次 `selectAll`、一次 `paste`），
  所以「撤销无效」不是兼容性问题，是这条 API 本来就没有保证。
- **配置文件路径会在 UUID 中间换行。** 等宽字体在 12sp 下不按 `/` 断行，截图里路径
  断在 `…-ad1` / `b-4d84-…` 之间。只影响观感：长按全选复制拿到的是完整字符串，
  换行由 TextView 软换行产生，不进入文本。要修得自己写断行点，代价不划算。
- **API 102 迁移后没有重跑完整的自动化手势矩阵。** 第 2–35 项的自动化记录来自 legacy 版
  （1.1.1 及更早）；1.2.0 迁移后用户手动确认功能可用（第 58 项），但轻点文本、上滑输符号、
  长按浮层差分这些细项没有在 1.2.0 上重新取证。另：迁移会话里 adb 注入的轻点没有在输入框里
  落字，键盘区截屏是空白灰底（带「显示键盘/隐藏键盘」），原因未查清。

## 五、认账

**被放弃的方案：**

1. **放 DOWN、吞 MOVE/UP。** 实测有看不见的泄漏：引擎收到 DOWN 就把字母塞进自己的
   预编辑缓冲区，吞掉后续事件撤不回来——被拦的一次 C 在候选列表里留下 "c"，
   下一次点击把它一起提交成 "cq"，而 `getTextBeforeCursor` 看不到这段引擎内组合，
   用错探针会假通过。改为扣住 DOWN、由 UP 时补发。
2. ~~**靠 `leave(-1)` 收尾。** 扣住 DOWN 之后引擎根本没收到按下，不需要 LEAVE；
   这条路径也一并删掉。~~ **2026-10-26 复审翻掉了后半句。** 引擎确实不需要 LEAVE 收尾，
   但**它自己会发**：`KeyboardView.delaySendLongPressMessage` 的 501ms 计时器与
   "引擎是否见过 DOWN"无关，映射键也会收到 `action=-1`。原来的 `reset()` 把它当成
   "收尾"并清空判定状态，于是"先滑过触发线、再停住"的手势抬手时判不出来，静默失效。
   现在的规则：**LEAVE 永远不清状态**；已归还时放行（引擎靠它画浮层第二格），未归还时吞掉。
3. **事后清理长按气泡。** 长按计时器在 DOWN 之后才启动，扣住 DOWN 后计时器不会开火，
   不需要在 UP 时拆气泡。实测 20 次手势期间屏幕上没有出现过气泡。
4. **UP 时只补发一次合成轻点。** 这是第一版的写法，代价是把用户的位移整段丢掉：
   引擎只会判成轻点，上滑输符号随之失效（`doc/05-历史修复记录.md` 第 4 节）。
   改为按原坐标、原时间戳、原顺序补发整段事件流，代价是每个手势要留一个 512 条的中间事件缓冲。

**接受的取舍：**

- ~~五个被映射的键（C V X A Z）失去豆包自带的长按备选符号。~~ **这条在 2026-10-26 晚间被推翻了。**
  原判断的依据是「扣住 DOWN ⇒ native 长按计时器不启动 ⇒ 没有浮层」。修复的实测（第 26–32 项）
  证明真实机制是另一回事：浮层要画出来，引擎需要同时看到
  ①一次 `nativeTouch(0)`（DOWN）和 ②一次 `nativeTouch(-1)`（LEAVE）。
  缺 ① 只剩中间那个组合预览气泡，缺 ② 浮层画不出第二格。模块两样都拦，所以浮层残缺。
  现在的做法是「按住 `HAND_BACK_MS`（300ms）还没滑过触发线就把这一次按下补发给引擎，
  并放行引擎自己的 LEAVE」，浮层与未映射键完全一致（字面量级 A）。代价见下一条。
- **长按归还后，引擎已经收到了这次按下，组合区里会多出这个字母。** 触发快捷键时模块发
  一条 `CANCEL`（`action=3`）把它撤掉。实测 `CANCEL` 只在「引擎只见过 DOWN」时才干净——
  一旦引擎见过 MOVE 再收 `CANCEL`，候选栏不会回到空白。所以归还之后 MOVE 一律扣住不转发，
  引擎因此看不到滑动过程，也就看不到「这是往下滑」而不是「这是长按」。
  代价：归还之后引擎拿到的是「按住了 300ms 才被告知有这根手指」，比原生手指晚 300ms；
  弹框因此比未映射键晚约 300ms 出现（实测未映射键浮层在 1.15s 出现，映射键在归还后
  立刻开始画）。这是"既要浮层又要快捷键"必须付的代价。
- 12px–60px 之间是死区，这一段滑动会吞掉本次按键（不打字也不触发）。这是拿“手抖误触”换
  “不误触发快捷键”的明确选择。
- 全局一份手势状态（单实例键盘，触摸事件在 UI 线程串行到达）。多指输入的代价见
  `doc/05-历史修复记录.md` 第 5 节：一旦见到第二根手指，这次手势就放弃快捷键判定、只做补发。也就是说两根手指同时按两个
  被映射键时，快捷键不会触发；换来的是不会误触发别的动作。

## 六、开放问题

1. ~~**Xposed API 82 已被 LSPosed 标为 legacy。**~~ **已解决（1.2.0，第 57 项）：**
   迁移到 libxposed API 102，legacy jar 与 `assets/xposed_init` 已移除。
2. **其他分辨率与键盘皮肤未实测**（等级 B）。比例模型在 1080×909 上逐键对齐。
3. **上滑只按原生行为补发，不做快捷键。** 上滑位移为负，按现判定走整段补发，
   交给引擎打符号。如果以后想把上滑也映射成快捷键（例如上滑 C 也复制），需要另加方向判定，
   并且要和引擎自己的符号手势抢同一个几何区间。

## 七、证据位置

- LSPosed 日志：`/data/adb/lspd/log/modules_2026-10-24T13:57:50.725467.log`（第 1–16 项）；
  `/data/adb/lspd/log/modules_2026-10-26T08:58:25.907758.log`（第 21–25 项，含 `action=5` 的标定行与重构后的手势行）；
  `/data/adb/lspd/log/modules_2026-12-15T23:54:05.415779.log`（第 57–58 项，API 102 迁移）
- 诊断文件（模块 App 私有目录）：`/data/data/app.xuan.doubaoslide/files/heartbeat.log` 与 `fire.log`
- 截屏：`/tmp/doubao-ime/fp/`（`note4_s.png` 连续轻点、`note6_s.png` 剪切后、`note8_s.png` 粘贴后、
  `num3_s.png` 数字面、`leak_s.png` 残留检查、`final1_s.png` 20 次手势后、`smoke_s.png` 发布包冒烟）。
  第 21 项起不再产生截屏；复现靠日志关键字（`扣住 DOWN` / `补发手势` / `手势 … -> …` /
  `手势作废` / `多指输入`）与 `adb shell uiautomator dump` 里的编辑框 `text`。

## 八、归档

两条"已关闭、不再增长"的记录，细节都不在这里：

**历史修复记录** → `doc/05-历史修复记录.md`（原第 4 / 5 / 6 节）

| 原节 | 内容 |
|---|---|
| 第 4 节 | 上滑输符号失效：压平补发导致引擎只判成轻点 |
| 第 5 节 | 多指误触发：`action=5` 被当成 MOVE，`dy` 跨了两根手指 |
| 第 6 节 | 重构：判定抽成 `GestureGate`、排障日志改懒输出、静默降级改显式 |

日常改手势不需要读它；只在怀疑"这是不是老问题复发"时去查。

**先查轮子** → `doc/04-方案讨论与防顺从.md`

骨架与动作层借 `InputMethodBarEnhance`（MIT），手势拦截与几何模型没有现成实现，
自己实测。仓内无重复实现。
