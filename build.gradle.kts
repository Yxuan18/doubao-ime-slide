// 顶层构建脚本：豆包输入法下滑快捷键（LSPosed 模块）
//
// 只声明 Android 应用插件。Xposed API 走 Maven Central 的 io.github.libxposed
// （见 app/build.gradle.kts）：api 是 compileOnly，service 打进 APK。
plugins {
    id("com.android.application") version "8.5.2" apply false
}
