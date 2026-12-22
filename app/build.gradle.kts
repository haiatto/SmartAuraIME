plugins {
    id("com.android.application")
}

android {
    namespace = "dev.smartaura.ime"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.smartaura.ime"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "0.1.0"
    }

    buildTypes {
        release { isMinifyEnabled = false }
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
