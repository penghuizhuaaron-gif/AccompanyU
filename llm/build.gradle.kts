plugins {
    alias(libs.plugins.android.library)
}

dependencies {
    api(project(":text"))
    testImplementation(libs.junit)
    testImplementation(libs.json)
}

android {
    namespace = "com.duoravens.llm"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
