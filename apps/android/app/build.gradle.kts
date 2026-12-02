// 仅使用系统控件及 SQLite，保持客户端依赖简单。
plugins { id("com.android.application") }
android {
    namespace = "dev.lyushi.app"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.lyushi.app"
        minSdk = 26
        targetSdk = 37
        // 新客户端沿用协议 5；安装版本号递增，以便正式签名包覆盖升级。
        versionCode = 13
        versionName = "2.1.0"
    }
    // Android 和桌面从同一份 PNG 读取粉白 Ly 图案，避免各平台图标更新遗漏。
    sourceSets.named("main") { res.directories.add(rootProject.file("../../assets/branding/res").absolutePath) }
    buildFeatures { buildConfig = true }
}
