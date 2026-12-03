plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

import com.android.build.gradle.internal.api.BaseVariantOutputImpl

android {
    namespace = "br.com.leitor"
    compileSdk = 35

    defaultConfig {
        applicationId = "br.com.leitor"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "0.2.10"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

android.applicationVariants.all {
    val currentVariant = this
    outputs.all {
        (this as BaseVariantOutputImpl).outputFileName = "Entrelinhas-${currentVariant.name}-v${currentVariant.versionName}.apk"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("com.github.junrar:junrar:8.1.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
