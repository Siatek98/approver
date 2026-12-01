import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// adres i token parowania z ~/.config/approver/token (nigdy w gicie); w aplikacji też do zmiany
val secrets = Properties().apply {
    val f = rootProject.file("secrets.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// nieszyfrowany HTTP tylko do hosta z approver.server (ruch idzie tunelem WireGuard)
val defaultServer: String = secrets.getProperty("approver.server", "http://127.0.0.1:8750")
val networkConfigRes = layout.buildDirectory.dir("generated/networkConfig/res").get().asFile
networkConfigRes.resolve("xml").apply { mkdirs() }.resolve("network_security_config.xml").writeText(
    """
    <?xml version="1.0" encoding="utf-8"?>
    <network-security-config>
        <domain-config cleartextTrafficPermitted="true">
            <domain includeSubdomains="false">${URI(defaultServer).host}</domain>
        </domain-config>
    </network-security-config>
    """.trimIndent(),
)

android {
    namespace = "app.approver"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.approver"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "DEFAULT_SERVER", "\"$defaultServer\"")
        buildConfigField("String", "DEFAULT_TOKEN", "\"${secrets.getProperty("approver.token", "")}\"")
    }

    sourceSets["main"].res.srcDir(networkConfigRes)

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug") // własny sideload
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
