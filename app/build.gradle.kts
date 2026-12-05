plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

// ktlint：只做风格检查，不阻断构建。
ktlint {
    android.set(true)
    ignoreFailures.set(true)
}

// detekt：静态缺陷扫描，同样只报告不阻断。
detekt {
    buildUponDefaultConfig = true
    ignoreFailures = true
}

android {
    namespace = "com.iptv.player"
    compileSdk = 35

    // 发布签名：CI 通过环境变量注入（优先 GitHub Secrets，未配置时用仓库内固定的 CI 密钥）。
    // 本地直接 assembleDebug 不受影响；未注入密钥时 release 走默认未签名。
    signingConfigs {
        create("release") {
            val ksPath = System.getenv("KEYSTORE_FILE")
            if (!ksPath.isNullOrBlank()) {
                storeType = "PKCS12"
                storeFile = rootProject.file("app/$ksPath")
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        applicationId = "com.iptv.player"
        // minSdk 21：覆盖 Android 5.0 起的电视盒子/老电视（Media3、Coil、AndroidX 的最低要求）
        minSdk = 21
        targetSdk = 35
        versionCode = 245
        versionName = "1.245"

        ndk {
            // 只打真机 ABI：x86/x86_64 仅模拟器用，armeabi(ARMv5) 早已淘汰。
            // VLC 的 so 很大，砍掉这三个能省下将近一半体积。
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 仅当 CI 注入了密钥时才应用正式签名配置
            if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // 核心库脱糖：让 Android 5.x/6.x 也能用 Java 8+ 的日期与集合 API
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // VLC 的 so 未压缩时有 90MB+（arm64 52MB / armv7 39MB），必须压缩打包：
            // 压缩后约 42MB，升级包才控制得住；安装时由系统解压，运行性能不受影响。
            useLegacyPackaging = true
            // VLC 自带 libc++_shared.so；将来若再引入别的 native 库也可能带同名文件，
            // 出现重复时保留一份，避免 "More than one file was found" 直接构建失败。
            pickFirsts += "**/libc++_shared.so"
        }
    }

    buildFeatures {
        viewBinding = true
    }

    // Android Lint：只报告不阻断构建。
    // CI 只跑 assembleDebug/assembleRelease，Lint 不参与打包；这里统一策略，
    // 本地执行 ./gradlew lint 时也不会因为历史告警把构建卡死。
    lint {
        abortOnError = false
        checkReleaseBuilds = false
        warningsAsErrors = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.activity.ktx)

    // 生命周期 / 协程
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // Media3 ExoPlayer（含 HLS / LL-HLS）
    // 版本由版本目录统一管理：与下面的 nextlib FFmpeg 渲染器版本配套（该库按 media3 版本号发布）
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.datasource.okhttp)

    // FFmpeg 渲染器（音频 + 视频）改为本地源码 + 预编译 so，不再依赖官方 aar。
    //
    // 原因：官方 nextlib-media3ext 的 FfmpegVideoRenderer 只有 4 参数构造，
    // 无法给 FFmpeg 传 skipFrame / skipLoopFilter / lowres 三个降载参数；
    // 盒子（Amlogic S905L，4×A53）纯软解 1080p 会掉帧，必须靠这三个参数把负载压下来。
    //
    // 源码取自 fongmi 自编译版 nextlib 1.10.0-0.12.1-fongmi-softload-av3a-avs3-ffmpeg901-r5
    // 的 sources.jar，放在 app/src/main/java/io/github/anilbeesetti/nextlib/media3ext/ffdecoder/；
    // 对应的 5 个 .so 放在 app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/。
    //
    // 已逐项核对：这些源码引用的 media3 API（DecoderVideoRenderer 四参构造、
    // createDecoder / renderOutputBufferToSurface / setDecoderOutputMode 三个抽象方法、
    // DecoderAudioRenderer(Handler, EventListener, AudioSink)、RendererCapabilities.create、
    // MediaLibraryInfo.registerModule、LibraryLoader、AudioSink.SINK_FORMAT_*）
    // 在 media3 1.7.1 中全部存在，签名一致，因此 media3 版本保持 1.7.1 不动。

    // VLC 内核：仅在设备缺少 MP2/AC-3/E-AC-3 等音频解码器时兜底（正常播放全程走 ExoPlayer）。
    // 换掉原来的 IJK，原因是它预编译的 FFmpeg 只含 aac/flac/mp3，连 MP2、AC-3 都没有，
    // 「有画面没声音」正是它造成的。VLC 的 FFmpeg 是完整构建，mp2/AC-3/E-AC-3/DTS 全覆盖。
    // 版本锁 3.6.5：3.7.x 的 aar 声明 minCompileSdk=36，而本项目 compileSdk 35 / AGP 8.5.2，
    // 升级会直接构建失败；3.6.5 的 minCompileSdk=1，API 与 3.7.x 完全一致。
    implementation(libs.libvlc.all)

    // 网络
    implementation(libs.okhttp)

    // 局域网配对 HTTP 服务
    implementation(libs.nanohttpd)

    // 图片加载（台标 / 二维码）
    implementation(libs.coil)

    // 二维码生成（局域网配对页 / 手机填写页展示的二维码）
    implementation(libs.zxing.core)
    // 相机扫码：CameraX 取景 + MLKit 识别。
    // 不用 zxing 自带的 CaptureActivity：它只能对「取景框裁剪出来的那小块」解码，
    // 框一小就必须把码精确怼进框里，反而更难扫。MLKit 是对整帧识别，
    // 取景框只当视觉引导，框外一点也能认出来，弱光/反光/斜着拿都明显更稳。
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)

    // Java 8+ API 脱糖（老系统兼容）
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // nextlib 源码里 FfmpegLibrary 用了 @MonotonicNonNull 做空值静态分析，
    // 只参与编译期检查、不进 APK，所以用 compileOnly。
    compileOnly(libs.checker.qual)

    // 核心逻辑单元测试（纯 JVM，不依赖 Android 框架）
    testImplementation(libs.junit)
}

// 打包前先跑一遍纯 JVM 单元测试：核心解析逻辑一旦回归，构建直接失败。
// 测试很轻（毫秒级），只挂在 assemble 上，不会和 preBuild/编译任务形成循环依赖。
tasks.matching { it.name == "assembleDebug" || it.name == "assembleRelease" }.configureEach {
    dependsOn("testDebugUnitTest")
}
