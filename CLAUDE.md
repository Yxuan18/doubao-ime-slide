# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 这是什么

一个 **libxposed API 102 模块**：APK 根目录的 `META-INF/xposed/module.prop` + `java_init.list` + `scope.list` 让 LSPosed 认出它，作用域只有 `com.bytedance.android.doubaoime`，入口类 `XposedEntry` 继承 `XposedModule`。模块在自己的进程里带一个设置页（`SettingsActivity`）；运行时在豆包输入法的 `KeyboardView.nativeTouch` 上挂钩（5/6/7 参三种签名都认，见 `HookSignature`），把「按住字母向下滑」翻译成快捷键。

本文件是仓库手册（唯一权威）。仓内还有一个 [`AGENTS.md`](AGENTS.md)，是给 Codex / agy 的
**导航入口**，只放摘要与链接、冲突时以本文件为准。工作区级的中文写作与证据分级规则在
`../AGENTS.md`（仓库外，仅本机存在，与本仓这两份不同）。参考性的细节都拆到了 `doc/`，见文末索引。

## 构建与装机

```bash
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools   # 需要 platform 34
./gradlew :app:assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk

adb install -r app/build/outputs/apk/release/app-release.apk
sh tools/adb-root.sh 'am force-stop com.bytedance.android.doubaoime'
sh tools/adb-root.sh 'ime set com.bytedance.android.doubaoime/.ImeService'
sh tools/adb-root.sh 'ls -t /data/adb/lspd/log/modules_*.log | head -1'
```

四个必须记住的：`su -c` 里别套引号和转义；force-stop 之后必须紧跟 `ime set`，否则键盘没了；
**重装 APK 不会重载代码**，输入法进程必须重启；**设备会掉线**，用 `tools/adb-root.sh`
而不是裸 `adb shell`（它会等设备回来再执行）。
展开与其它坑见 `doc/02-调试与验收手册.md`。

真机操作的手册在 `.claude/skills/adb-device/SKILL.md`（`su -c` 引号、设备掉线、日志随进程换文件、
截图裁剪、触摸注入与坐标换算）。要跑一整段设备任务时派 `.claude/agents/adb-runner` 子代理，
它只碰设备、不改仓库代码。

## 验收

**手势行为没有自动化测试，也没接 CI。** 唯一验收是真机手势 + 模块日志 + 控件树，
结论和证据等级写进 `ACCEPTANCE.md`。**改任何手势行为，都在那里补一行实测记录。**

纯 JVM 的判定、几何与签名契约有单元测试（`GestureGateTest` 32 项 + `GeometryTest` 11 项 +
`HookSignatureTest` 10 项，共 53 项），跑 `./gradlew :app:testDebugUnitTest`。它们锁五段判定
（含多指、死区、阈值边界、LEAVE 语义）和真机实测过的坐标命中；**不覆盖** libxposed 钩子、
`InputConnection`、渲染，绿了也不代表手势对。
lane 配置在 `.claude/tdd-guardian/config.json`（门禁默认不自动拦截）。

**标定**：`nativeTouch` 收的是视图局部坐标（本机视图 1080×909、顶边在屏幕 y=1401）。
每次手势测试先用 `Log.DEBUG=true` 构建，从 `DOWN <x>,<y> view=<w>x<h> kbd=<n> 字母=<c>` 确认落键与棋盘号，
再谈结果——屏幕坐标不能直接当视图坐标用（视图顶边实测恒为屏幕 y=1401、高度 909，
候选栏出现时也不变，见 `doc/08` §6）。

`Log.DEBUG` 是**运行时开关**：装完 APK 从桌面图标打开设置页拨一下，**下一次按键就生效，
不需要重启输入法**。配置文件读不到时回落到 `Config.DEFAULT_DEBUG`——**交付包也保持 `true`**
（2026-10-28 决定：留着日志，用户遇到问题时设置页和日志里都有线索；嫌吵的人在设置页拨掉即可）。

它是 `volatile` 而不是 `static final`：编译期常量会被 javac 内联，取 `false` 时
`if (Log.DEBUG)` 整块被删掉，运行时就再也打不开了。

## 架构

十二个类，边界别混：

| 类 | 职责 |
|---|---|
| `XposedEntry` | `extends XposedModule`：`onPackageReady` 按包名注入；`System.setProperty` 做跨 ClassLoader 去重；装配不完整时打警告；装配之后挂设置页查询监听 |
| `BoardGuard` | 棋盘守卫：`KeyboardJni.getCurrentKbdType()` 只认 `0`(拼音 26) / `2`(英文 26)，其余棋盘一律不武装 |
| `Geometry` | 比例化键位模型（按视图高度缩放），坐标 → 字母 |
| `GestureGate` | 纯判定状态机（`PASS`/`CAPTURE`/`FIRE`/`DEAD`/`REPLAY`/`HANDBACK`），不碰反射与 `View`，JVM 可测 |
| `SlideHook` | 用 libxposed hook 挂 `nativeTouch`、扣事件、按判定结论补发（`Invoker.Type.ORIGIN` 直接调原方法）；判定本身不在这里 |
| `HookSignature` | 钩子签名契约：认 `nativeTouch` 的 5 参（≤1.5.3）、6 参（1.5.6 起）与 7 参（1.5.11 起）三种；纯 Java，JVM 可测 |
| `Actions` | 动作层：`InputConnection.performContextMenuAction`，copy/paste 有剪贴板兜底 |
| `Log` | 日志出口与诊断上报：`i` 受 `DEBUG` 控制、`always` 生命周期、`once` 预期内失败只打一次、`e` 异常带堆栈；`refresh()` 每根手指读一次远程配置；`heartbeat()` / `fire()` 经 `DiagReceiver` 广播报回设置页；`attachPrefs()` 监听设置页的 ping |
| `Config` | 存储契约：远程配置 group 名、键名、默认值、诊断广播的 extras 与令牌键。模块 App 写、注入进程读，两端必须同名 |
| `SettingsActivity` | 设置页：一个 DEBUG 开关 + 一屏诊断。跑在模块自己的进程里，不在豆包进程里；打开时经远程配置 ping 一次 |
| `Diagnostics` | 读心跳 / 执行结果两个诊断文件，解析成设置页能直接用的说法。不依赖 Activity，与 `Log` 一侧共同定义文件格式 |
| `DiagReceiver` | 诊断接收器：校验令牌后把广播里的心跳 / 执行结果行落进模块 App 的私有目录，并通知设置页刷新 |

`GestureGate` 的判定表（七条规则、`FIRE`/`GATE` 阈值）见 `doc/13-架构.md` §4。

三条必须读懂的不变量：

1. **引擎看不到被映射键的 DOWN——直到归还为止。** 引擎收到 DOWN 就把字母塞进自己的预编辑缓冲，吞掉后续事件撤不回来（`getTextBeforeCursor()` 看不到这段引擎内组合，用错探针会假通过）。
   **例外**：按住 `HAND_BACK_MS`（300ms）还没滑过触发线时，把这一次按下补发给引擎，
   引擎的组合区会多出这个字母，触发快捷键时要发一条 `CANCEL` 撤掉。
   引擎的 native 长按浮层要画出来，需要同时看到 `nativeTouch(0)`（DOWN）和
   `nativeTouch(-1)`（LEAVE）——两样都拦就只剩中间一个组合预览气泡。
   所以归还之后**必须放行 LEAVE**，否则浮层画不出第二格。
   归还之后还要在「横拖选字」和「下滑快捷键」之间分叉：第一次横向位移超过 24px 且大于
   纵移时，这一下整个交给引擎（`GestureGate.engineOwned`）——豆包自己的长按浮层就是靠
   横向拖动切换大写/字符/小写的，全扣住会让浮层"画得出来但选不中"（`ACCEPTANCE.md` 第 47 项）。
   反过来，**未归还时 LEAVE 必须吞掉、且不能清判定状态**——那条 LEAVE 是 Java 层
   501ms 计时器发的，与引擎是否见过 DOWN 无关；用它清状态会让"先滑过触发线、
   再停住"的手势静默失效（2026-10-26 复审发现并修掉）。
2. **补发必须整段，不能压平成 DOWN+UP。** 压平后引擎只能判成轻点，**上滑输符号会失效**——这是 `v1.0.0` 修掉的回退项，细节见 `doc/05-历史修复记录.md` 第 4 节。救回上滑的是**顺序与坐标**，不是时间戳：1.5.6 的 JNI 桥丢弃 Java 传的时间、改用现场 `gettimeofday`，见 `doc/07` §1.3.1。
3. **补发走 `Invoker.Type.ORIGIN`，不经过钩子链。** libxposed 的 `Invoker` 直接调到原方法（LSPosed 里是 `invokeOriginalMethod`），不需要 legacy 版的 `ThreadLocal REPLAYING` 重入标记，也不受其他模块钩子的影响。

## 健康护栏

模块钩的是 `KeyboardView.nativeTouch` 这个**具体签名**：5 参 `(long,int,int,int,long)`
（豆包 ≤1.5.3）、6 参（1.5.6 起末尾多一个延迟追踪 id long）或 7 参（1.5.11 起
末尾再多一个 deferred key int），三种都认（`HookSignature`）。
豆包再改它，模块就挂不上——而且是**静默**的：进程照常注入，键盘照常能用，只是手势没了。
用户看到的是"功能坏了"，不是"版本不兼容"。

**不用版本号判断。** 版本是**代理信号**：豆包每发一个小版本就会误报，而手势未必真的坏了；
反过来版本没变也可能坏（配置漂移）。要回答的是"模块此刻能不能干活"，只有运行时事实能答：

| 信号 | 谁写 | 说明 |
|---|---|---|
| 心跳 `hooked=` | `SlideHook.maybeHeartbeat`（`ImeService` 创建时，首次按键兜底），值来自 `SlideHook.HOOKED` | `nativeTouch` 找到并 hook 成功没有 |
| 心跳 `svc=` | 同上，值来自 `SlideHook.SERVICE_READY`（`install()` 的返回值） | 动作通道（`ImeService` 构造钩子）接上没有 |
| `fire.log` `result=` | 每次快捷键执行后由 `Log.fire()` 写 | `ok` / `nochannel` / `noresid` / `exception` / `editor` |

设置页只对**模块侧坏了**的三种结果报警（`nochannel` 找不到输入连接、`noresid` 动作名查不到
资源 id、`exception` 抛异常）。`editor`（没选区时复制、空撤销栈时撤销）是编辑器自己拒绝，
日常就会发生，**不报警**——拿它当故障和拿版本号当判据是同一个错误。

**两条通道怎么走。** libxposed 的远程配置在注入侧**只读**，没有"注入进程 → 模块 App"的写通道
（legacy 的共享目录 + 0666 文件已随 API 82 退役）。所以：

- 配置（设置页 → 注入进程）：模块 App 通过 `XposedService.getRemotePreferences("settings")` 写，
  注入进程 `getRemotePreferences` 只读，变更由框架转发；
- 诊断（注入进程 → 设置页）：`Log.heartbeat()` / `Log.fire()` 发**显式组件广播**给
  `DiagReceiver`，extra 带远程配置中的一次性令牌 `diag_token`，接收端拿本地 prefs 里的副本
  校验后落盘到模块 App 私有目录；
- 查询（设置页 → 注入进程 → 设置页）：MIUI 会拦"目标 App 没在运行"的跨应用广播
  （`dumpsys activity broadcasts` 里是 `SKIPPED … Security_WakePath Restrict`），所以设置页
  打开时往远程配置写 `diag_ping`；注入进程的监听器（`Log.attachPrefs`）看到就当场回报一次。

**心跳读的是装配之后的状态。** `HOOKED` / `SERVICE_READY` 在 `SlideHook.install()` 里定下来，
`Log.attachPrefs()` 挂在 `XposedEntry` 装配之后；装配整段抛异常就没有钩子也没有心跳行，
设置页显示"无记录"，不会误报"已注入"。改了装配顺序时记得同步这条。

升级豆包后的第一件事：看设置页顶部那句话。它只在这四件事之一成立时才转成提示：
没注入、钩子没挂上、动作通道没接上、上一次快捷键在模块侧失败。

## 硬约束

- **只用 libxposed API 102**：`XposedModule`（`onModuleLoaded` / `onPackageReady`）、`XposedInterface.hook(Executable).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(Hooker)`、`Chain.getArg/proceed`、`getInvoker(Method)`（`Invoker.Type.ORIGIN`）、`log()`、`getRemotePreferences(group)`。legacy 的 `XposedBridge` / `XposedHelpers` 已不用（API 82 被 LSPosed 标 legacy，迁移记录见 `ACCEPTANCE.md` 第 57 项）。
- **`io.github.libxposed:api:102.0.0` 只能 `compileOnly`，`io.github.libxposed:service:102.0.0` 才 `implementation`。** 前者运行时由 LSPosed 提供，打进 APK 会冲突；后者是设置页与框架通信的接口（经 `XposedProvider` 转发），必须进包。
- **模块元数据放 `app/src/main/resources/META-INF/xposed/`**（`module.prop` + `java_init.list` + `scope.list`），由 `packaging.resources.merges` 原样放进 APK 根目录；`excludes += "**"` 让其余 Java resources 不进包。
- **远程配置在注入侧只读。** 设置页 → 注入进程走远程配置；反向只能 `DiagReceiver` 显式广播 + 令牌（见「健康护栏」）。
- **绝不调用 `KeyboardJni` 的静态入口。** 没有实例时那样调会把输入法进程打挂（实测发生过）。只能拿实例、调实例方法，且每次按下重读类型、不缓存。
- **输入法是最不能崩的组件。** 任何异常都 `catch` 住并把事件交回引擎；宁可少一个快捷键，也不要让用户没有键盘。`BoardGuard` / `SlideHook` 的失败路径都遵守这条。
- 手势状态是全局单例：键盘单实例、触摸事件在 UI 线程串行到达。**多指要单独处理**：第二根手指按下时引擎发的是 `action=5`（不是又一个 0），`handle` 在多指事件里是同一个值，`MOVE` 也不带指针下标——第二根手指落下之后，任何一条坐标都可能属于另一根手指。所以见到 `action=5` 就把这次手势标记为多指，放弃快捷键判定、只做补发。去掉这条限制时，A + C 两指实测误触发过一次 `selectAll`（`doc/05-历史修复记录.md` 第 5 节）。

## 工程红线（P0 摘要）

- 密码 / token / 授权码不进代码、日志与对话记录。
- `Method.invoke` 前判空、校验目标与参数类型。
- 不写空 `catch`；至少一行日志（本仓用 `Log.once` / `Log.e`）。
- 不做大文件全量读。

P1 / P2 清单、例外认账与 Spike 规则见 `doc/03-工程红线.md`（裁剪自本机的 `~/SEC/tstools/CLAUDE.md`，仓库外文件）。

## 方案讨论（防顺从）

默认动作是 **"我不信没有人做过，去找"**。新功能立项前先答 JTBD 三问（什么情境下的
什么 Job / 现在怎么解决 / 比现状好多少），答不出具体数字就不立项；最大的竞争者通常是
"手动做"和"不做"。完整规则与本仓例证见 `doc/04-方案讨论与防顺从.md`，
同一套规则在仓内 `AGENTS.md` 摘要、工作区级原文在 `../AGENTS.md`。

## 发布

```bash
./gradlew :app:assembleRelease
gh release create vX.Y.Z app/build/outputs/apk/release/app-release.apk \
  --title "vX.Y.Z — <一句话>" --notes-file <notes.md> --target main
```

- APK 用 Android 通用 debug 证书签名（`app/build.gradle.kts`）。换签名必须先卸载。
- 不往仓库或 release 里放打包好的第三方 APK（豆包本体、LSPatch 打出来的成品）。
- 发布前核对：`versionName`/`versionCode`、`Config.DEFAULT_DEBUG == true`、`ACCEPTANCE.md` 是否补了新行。

## 输出风格

- **结论先行。** 第一段就是答案，不铺垫过程、不复述刚做的操作。
- **不重复已有记录。** 写进 `ACCEPTANCE.md` / `doc/` 的数据不再在对话里复述一遍。
- **能一句说完的不写三段。** 汇报改动只需：改了什么、为什么、验没验。
- **表格只在多列并排时用**，不要为了排版把两句话拆成表。
- 需要用户拍板时，只问那一个具体问题，不做开放式征询。

## 执行要求

- 先读文件，再动手。改动前先看 `ACCEPTANCE.md`；碰手势判定时再读 `doc/13-架构.md` §4 的判定表。
- 倾向编辑，不倾向重写。
- **声称完成前必须测试**：改 `.java` 至少跑 `./gradlew :app:testDebugUnitTest`，
  改手势行为还必须真机跑一遍并补 `ACCEPTANCE.md` 一行。
- 用户指令始终优先于此文件。

## 证据与文档

- `ACCEPTANCE.md`：验收线、逐项实测与证据等级、回退项与根因、被放弃的方案、开放问题。**动手改手势行为之前先读它。**
- `README.md`：面向用户的用法、调阈值、排障日志格式。
- 模块日志：`/data/adb/lspd/log/modules_*.log`（grep `DoubaoSlide`）；系统原生崩溃：`/data/system/dropbox/`（`system_app_native_crash@*.txt`）。

`doc/` 下是非主线参考，只在本文件、`ACCEPTANCE.md`、`README.md` 引用到它时才查，不必通读：

| 文件 | 内容 |
|---|---|
| `doc/01-长按浮层缺失根因与修复.md` | 长按浮层 bug 的完整定位过程、四组对照、复盘教训 |
| `doc/02-调试与验收手册.md` | 装机坑、文本探针表、截屏差分配方、标定与闭环、证据介质变更史 |
| `doc/03-工程红线.md` | P0/P1/P2 完整清单、例外认账、Spike 规则 |
| `doc/04-方案讨论与防顺从.md` | JTBD 三问、先查轮子、验收先于实现、数字化验收线、认账 |
| `doc/05-历史修复记录.md` | 三个已关闭问题的定位过程：上滑输符号、多指误触发、`GestureGate` 重构 |
| `doc/06-逆向-总览与可扩展点.md` | **豆包 1.5.3 反编译的裁决文档**：值得做/再看的扩展点、四个技术债、被放弃的方向。动手扩展前先读它 |
| `doc/07-逆向-手势与键盘视图.md` | 触摸链路、安全接缝、光标/浮动/连续删除等 native 能力 |
| `doc/08-逆向-布局棋盘与皮肤.md` | 布局 XML schema、15 种棋盘号、键位几何、工具栏与皮肤 |
| `doc/09-逆向-文本与编辑能力面.md` | 剪贴板历史/常用语/清空；撤销无效的源码解释 |
| `doc/10-逆向-架构与工程借鉴.md` | Java/native 分工、混淆策略、179 MB 的真实体积分布 |
| `doc/11-逆向-用户体验观察.md` | 豆包的设置体系与反馈设计；模块与原生行为的四处不一致 |
| `doc/12-产品需求.md` | 目标、已实现功能、功能边界（明确不做的七条）|
| `doc/13-架构.md` | 技术栈、目录、分层、触摸调用链、配置与诊断数据流 |
| `doc/14-设计规范.md` | 设置页与图标的既有规范：色板、字号、间距、文案 |
| `doc/15-待办任务.md` | 待办清单：优先级、验收标准、出处 |

`tools/adb-root.sh`：等设备回来再执行一条 root shell 命令（USB 会掉线）。`tools/recon-anchors.sh` 查豆包 APK 的六个兼容锚点（豆包升级后先跑它）；`tools/check-docs.sh` 校验类数、单测数与验收编号。
