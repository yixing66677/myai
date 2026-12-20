import org.gradle.api.artifacts.ComponentMetadataContext
import org.gradle.api.artifacts.ComponentMetadataRule
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.model.ObjectFactory
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
}

// matheclipse-external 依赖 Guava 的 -jre 变体（其 Suppliers 实现 java.util.function.Supplier），
// 但 AGP 按 Android 运行时环境做 variant-aware 解析，会从同一 -jre 版本里挑体积更小的 android 变体，
// 导致 Symja 的 Sum/Product 运行期抛 “NonSerializableMemoizingSupplier does not implement Supplier”。
// 这里用 ComponentMetadataRule 仅针对 Guava 交换两个变体的 jvm.environment 属性，让 AGP 的 android
// 请求命中真正的 jre jar；不影响任何其它依赖的变体选择。jre 变体的 Java-8 API 由已开启的核心库脱糖覆盖。
abstract class GuavaPreferJre : ComponentMetadataRule {
    @get:Inject abstract val objects: ObjectFactory
    override fun execute(context: ComponentMetadataContext) {
        val android = objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.ANDROID)
        val standard = objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM)
        context.details.withVariant("jreRuntimeElements") {
            attributes.attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, android)
        }
        context.details.withVariant("jreApiElements") {
            attributes.attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, android)
        }
        context.details.withVariant("androidRuntimeElements") {
            attributes.attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, standard)
        }
        context.details.withVariant("androidApiElements") {
            attributes.attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, standard)
        }
    }
}

dependencies {
    components {
        withModule("com.google.guava:guava", GuavaPreferJre::class.java)
    }
}

android {
    namespace = "com.example.myai"
    // llama.cpp 需要 NDK 里的 clang 交叉编译
    ndkVersion = "30.0.16248370"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.myai"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        // 只保留 64 位真机与主流模拟器架构：llama.cpp 在 32 位 ARM 上性能极差，
        // 保留它会白白让 APK 体积翻倍，因此这里剔除 armeabi-v7a
        ndk {
            abiFilters += setOf("arm64-v8a", "x86_64")
        }

        // 注意：这里不再编译任何 native 库。
        // 本地推理已经改成「内置 llama-server 子进程 + HTTP」，程序以 libllamaserver.so
        // 的形式直接放在 jniLibs 里，不走 externalNativeBuild。
        // 旧的进程内 JNI（libmyai_llama.so，约 23MB）已删除。

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // 测试版：包名与正式版一致，均为 com.example.myai，版本 1.0.0
        }
        release {
            // 正式版：包名 com.example.myai.release，与测试版 com.example.myai 并存
            applicationIdSuffix = ".release"
            // R8（full mode）：代码裁剪 + 混淆 + 优化 + 优化型资源压缩一并启用（AGP 9.3+ 新 DSL）。
            // keep 规则写在 src/main/keepRules/*.keep，AGP 自动合并；默认平台规则已自动包含。
            // 注意：不要加 packageScope 限定，否则应用自身代码不会被混淆/优化。
            optimization {
                enable = true
            }
            // 个人应用直接用 debug 证书签名，release APK 可立即安装验证；上架前请换成正式 keystore
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        // Symja(matheclipse-core) 及其依赖是 JDK-11 字节码，用到 List.of / String.chars / java.time 等；
        // 在 minSdk 26 上需核心库脱糖才能在运行时提供这些 API，否则 NoSuchMethodError。
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        viewBinding = true
    }
    packaging {
        // Symja 传递依赖里 matheclipse-external 与 jgrapht-io 都打包了 graphml.xs 等重复资源；
        // log4j/commons 还会带 META-INF 许可与多版本 module-info，统一排除避免 merge 冲突（不影响类加载）。
        resources {
            excludes += setOf(
                "**/*.xsd",
                "graphml.xsd",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.*",
                "META-INF/LICENSE.TXT",
                "META-INF/NOTICE",
                "META-INF/NOTICE.*",
                "META-INF/*.version",
                "META-INF/proguard/*",
                "META-INF/versions/9/module-info.class",
                "LICENSE.md",
                "choco-solver.license"
            )
        }
        jniLibs {
            useLegacyPackaging = true
            // libllamaserver.so 其实是 llama-server 可执行文件，不是共享库；
            // 别让 AGP 对它做 strip，strip 会按 .so 的段布局处理，可能把它弄坏
            keepDebugSymbols.add("**/libllamaserver.so")
            // libcloudflared.so 同理，是 cloudflared 的 Go 可执行文件，strip 容易把它弄坏
            keepDebugSymbols.add("**/libcloudflared.so")
        }
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    // EMF/WMF 先由自研解析器转 SVG，再由 AndroidSVG 直接绘到 Canvas，图表页不必回退 WebView。
    implementation("com.caverock:androidsvg:1.4")
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.pdfbox.android)
    implementation(libs.mlkit.text.recognition.chinese)
    // 拍照/录像：CameraX 五件套（core 基础、camera2 实现、lifecycle 生命周期、view 的 PreviewView、video 录像）
    implementation("androidx.camera:camera-core:1.5.0")
    implementation("androidx.camera:camera-camera2:1.5.0")
    implementation("androidx.camera:camera-lifecycle:1.5.0")
    implementation("androidx.camera:camera-view:1.5.0")
    implementation("androidx.camera:camera-video:1.5.0")
    // 扫一扫：ML Kit 条码识别（bundled 版，模型随 APK 分发，不依赖 Google 服务）
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    // 内置 ADB（无线调试）客户端：Apache-2.0 选项使用，自带 spake2/bouncycastle 依赖
    implementation("com.github.MuntashirAkon:libadb-android:3.1.0")
    // 数学公式（LaTeX）渲染：原生 jlatexmath（AAR，自带字体与自动初始化），把 $…$/$$…$$ 等转成位图 ImageSpan
    implementation("ru.noties:jlatexmath-android:0.2.0")
    implementation("ru.noties:jlatexmath-android-font-cyrillic:0.2.0")
    implementation("ru.noties:jlatexmath-android-font-greek:0.2.0")
    // 全能数学引擎 Symja（matheclipse-core）：符号+数值 CAS（积分/求导/解方程/化简/矩阵/精确分数）。
    // LGPL-3.0；纯 Java 无 native，自带约 20 个传递依赖（jas/hipparchus/choco/kryo/logicng 等），
    // 主要代价是 APK 体积；运行期 API 依赖下面的核心库脱糖。
    implementation("org.matheclipse:matheclipse-core:3.0.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation(libs.junit)
    // JVM 单测里的 org.json 是 android.jar 的「未 mock」桩，调用即抛；补一份真实现用于解析测试。
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}