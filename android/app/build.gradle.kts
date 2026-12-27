plugins {
    id("com.android.application")
}

// 签名信息只从构建参数和环境变量里读（GitHub Actions 上来自仓库的 Secrets），不写进任何文件。
// 没有配置签名时也能构建，只是产出的是不签名的包（装不上）。
// 这几个变量名特意和签名配置的属性名（storeFile / storePassword / keyAlias / keyPassword）区分开：
// 在下面 create("salary") { ... } 里面，不带限定名的 keyPassword 指的是配置自己的属性，
// 同名的话就写成了"自己 = 自己"，keyPassword 永远是空的。
val signStoreFile = project.findProperty("salary.keystoreFile") as String?
val signStorePassword = System.getenv("SALARY_KEYSTORE_PASSWORD")
val signKeyAlias = System.getenv("SALARY_KEY_ALIAS")
val signKeyPassword = System.getenv("SALARY_KEY_PASSWORD")
val hasSigning = !signStoreFile.isNullOrBlank() && !signStorePassword.isNullOrBlank() &&
    !signKeyAlias.isNullOrBlank() && !signKeyPassword.isNullOrBlank()

android {
    namespace = "com.hukernel.salary"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hukernel.salary"
        minSdk = 24
        targetSdk = 35
        // 版本号由工作流从 salary.html 的 <meta name="salary-app-version"> 里读出来传进来
        versionCode = (project.findProperty("salary.versionCode") as String? ?: "1").toInt()
        versionName = project.findProperty("salary.versionName") as String? ?: "0"
    }

    signingConfigs {
        if (hasSigning) {
            create("salary") {
                storeFile = file(signStoreFile)
                storePassword = signStorePassword
                keyAlias = signKeyAlias
                keyPassword = signKeyPassword
                storeType = "pkcs12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("salary")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // 发布包只做编译签名，不让 lint 的告警挡住构建
        checkReleaseBuilds = false
    }
}

// 各个依赖自带的 Kotlin 标准库版本不一样：1.8 起标准库已经并入了旧的 jdk7 / jdk8 两个包，
// 但旧版本的那两个包还会被带进来，打包时会报"类重复"。统一到同一个版本。
configurations.all {
    resolutionStrategy {
        force("org.jetbrains.kotlin:kotlin-stdlib:1.8.22")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
    }
}

// 网页文件和启动图标都在仓库根目录（本工程的上一级）：构建时拷进安装包，仓库里不留副本，网页改了重新构建就是新的
val repoRoot = rootProject.projectDir.parentFile
val webFiles = listOf("salary.html", "manifest.json", "icon-192.png", "icon-512.png", "icon-512-maskable.png")
val webDir = layout.buildDirectory.dir("generated/salaryWeb")
val iconResDir = layout.buildDirectory.dir("generated/salaryIcons")

// Copy 对不存在的源文件是静默跳过的：不检查的话，路径写错也"构建成功"，只是打出一个没有网页的安装包。
// （SkipWhenEmpty 的任务在没有源文件时整个被跳过，所以检查要放在单独一个任务里）
val verifyWebFiles by tasks.registering {
    doLast {
        val missing = webFiles.filter { !repoRoot.resolve(it).isFile }
        if (missing.isNotEmpty()) {
            throw GradleException("仓库根目录（${repoRoot}）里找不到要打进安装包的文件：${missing.joinToString()}")
        }
    }
}

val syncWeb by tasks.registering(Copy::class) {
    dependsOn(verifyWebFiles)
    from(repoRoot) { include(webFiles) }
    into(webDir)
}

val syncIcons by tasks.registering(Copy::class) {
    dependsOn(verifyWebFiles)
    from(repoRoot.resolve("icon-512.png")) { rename { "ic_launcher.png" } }
    from(repoRoot.resolve("icon-512.png")) { rename { "ic_launcher_round.png" } }
    from(repoRoot.resolve("icon-512-maskable.png")) { rename { "ic_launcher_foreground.png" } }
    into(iconResDir.map { it.dir("mipmap-xxxhdpi") })
}

android.sourceSets.getByName("main") {
    assets.srcDir(webDir)
    res.srcDir(iconResDir)
}

tasks.named("preBuild") {
    dependsOn(syncWeb, syncIcons)
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.activity:activity:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    // 应用锁的指纹验证用官方的生物识别库（它负责各个系统版本上的差异，包括退到锁屏密码）。
    // 这个库要求页面所在的活动继承 FragmentActivity，所以 MainActivity 改继承了它
    implementation("androidx.fragment:fragment:1.3.6")
    implementation("androidx.biometric:biometric:1.1.0")
}
