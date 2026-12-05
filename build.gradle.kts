// 顶层构建文件：插件版本统一由 gradle/libs.versions.toml 提供（不应用到根项目）
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
}
