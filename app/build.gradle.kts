import java.util.Properties

plugins {
    id("com.android.application")
}

// 公開用の署名。鍵はリポジトリの外（既定: ~/.smartaura/release.properties）に置き、GitHub には上げない。
// 同じ鍵で署名した APK なら、入れ直すだけで上書き更新できる（設定・ペアリング・証明書もそのまま）
val releaseProps = Properties().apply {
    val f = file(System.getenv("SMARTAURA_SIGNING") ?: "${System.getProperty("user.home")}/.smartaura/release.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
// 更新として入るよう、バージョン番号は git のコミット数で毎回増やす
val gitCount = runCatching {
    providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(1)

android {
    namespace = "dev.smartaura.ime"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.smartaura.ime"
        minSdk = 26
        targetSdk = 36
        versionCode = 100 + gitCount
        versionName = (project.findProperty("appVersion") as String? ?: "0.2.1") + " (" + gitCount + ")"
    }

    signingConfigs {
        if (releaseProps.getProperty("storeFile") != null) create("release") {
            storeFile = file(releaseProps.getProperty("storeFile"))
            storePassword = releaseProps.getProperty("storePassword")
            keyAlias = releaseProps.getProperty("keyAlias")
            keyPassword = releaseProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    buildFeatures { aidl = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // 小さな組み込みHTTP + WebSocketサーバ
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
    // 仮想マウス（/dev/uhid）を shell 権限で動かすため
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
