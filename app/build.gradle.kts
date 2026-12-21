import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * 计算所有运行在 system_server 中的系统 Hook 源码与元数据的确定性 SHA-256 指纹（前 16 位 hex）。
 *
 * ① 解决的真实场景：LSPosed API 102 开启 autoHotReload=true 后，每次覆盖安装 APK 都会触发热重载，
 *    把整包 Dex 重新映射到 system_server 的匿名内存中，频繁改 UI 安装会导致旧代 Dex 累积占内存。
 * ② 判断边界：仅哈希 `xposed/`、`core/` 与 `META-INF/xposed/` 以及 applicationId；
 *    仅修改 Compose UI、资源或 App 侧工具类时指纹保持不变，模块在 onHotReloading() 中比对后
 *    直接返回 false 跳过热重载；只有改动系统 Hook 逻辑时才触发热重载。
 */
fun computeSystemHookFingerprint(moduleDir: File, appId: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("appId=$appId\n".toByteArray(Charsets.UTF_8))
    val roots = listOf(
        File(moduleDir, "src/main/kotlin/top/cbug/adbx/xposed"),
        File(moduleDir, "src/main/kotlin/top/cbug/adbx/core"),
        File(moduleDir, "src/main/resources/META-INF/xposed"),
    )
    val files = mutableListOf<File>()
    for (root in roots) {
        if (root.exists()) {
            root.walkTopDown().filter { it.isFile }.forEach { files.add(it) }
        }
    }
    val basePath = moduleDir.toPath()
    files.sortBy { basePath.relativize(it.toPath()).toString().replace('\\', '/') }
    for (f in files) {
        val rel = basePath.relativize(f.toPath()).toString().replace('\\', '/')
        digest.update("$rel\n".toByteArray(Charsets.UTF_8))
        digest.update(f.readBytes())
        digest.update(0.toByte())
    }
    return digest.digest().joinToString("") { "%02x".format(it) }.substring(0, 16)
}

android {
    namespace = "top.cbug.adbx"
    compileSdk = 37

    defaultConfig {
        applicationId = "top.cbug.adbx"
        minSdk = 30
        targetSdk = 36
        versionCode = 201
        versionName = "2.1.0"

        val hookFingerprint = computeSystemHookFingerprint(projectDir, applicationId!!)
        buildConfigField("String", "HOOK_FINGERPRINT", "\"$hookFingerprint\"")
        manifestPlaceholders["hookFingerprint"] = hookFingerprint
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    // suqi8/coui 2.3.0 — ColorOS-styled Jetpack Compose UI library
    implementation("io.github.suqi8.coui.kmp:coui-ui-android:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-blur-android:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-preference-android:2.3.0")
    implementation("io.github.suqi8.coui.kmp:coui-icons-android:2.3.0")

    testImplementation("io.github.libxposed:api:102.0.0")
    testImplementation("junit:junit:4.13.2")
}
