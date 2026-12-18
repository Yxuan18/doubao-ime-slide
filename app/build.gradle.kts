// 豆包输入法下滑快捷键（libxposed API 102 模块）
//
// 构建约束（本机实测）：Gradle 8.9 / AGP 8.5.2 / SDK platform 34 已缓存，
// Kotlin Gradle 插件未缓存。模块因此用 Java 编写：不把 Kotlin 标准库塞进 APK。
plugins {
    id("com.android.application")
}

android {
    namespace = "app.xuan.doubaoslide"

    compileSdk = 34

    defaultConfig {
        // 模块自己的 applicationId，与目标（豆包输入法）无关：LSPosed 靠 APK 里的
        // META-INF/xposed/module.prop 与 java_init.list 识别模块，不靠包名。
        applicationId = "app.xuan.doubaoslide"
        minSdk = 26
        targetSdk = 34

        versionCode = 6
        versionName = "1.2.0"
    }

    buildTypes {
        release {
            // 自用模块：复用 debug 签名，未签名的 APK 系统会拒绝安装。
            // 换签名需要先卸载旧包（见 AGENTS.md 的安装步骤）。
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // src/main/resources/META-INF/xposed/* 是 libxposed 读取的模块元数据，
    // 必须原样进 APK 根目录；其余 Java resources 不进包（与 libxposed 官方示例一致）。
    packaging {
        resources {
            merges += "META-INF/xposed/*"
            excludes += "**"
        }
    }
}

dependencies {
    // libxposed API 102：仅编译期可见，运行时由 LSPosed 提供，绝不能打包进 APK。
    compileOnly("io.github.libxposed:api:102.0.0")
    // 模块 App 侧（设置页）与框架通信的服务接口：需要打进 APK。
    implementation("io.github.libxposed:service:102.0.0")

    // 只有 Geometry / GestureGate / HookSignature 是纯 JVM 代码，能用单元测试锁住。
    testImplementation("junit:junit:4.13.2")
}
