plugins {
    id("com.android.library")
}

// 扩展契约 ABI：宿主 App 与外置扩展包都编译这一份接口定义。
// 这里只放接口与中性值类型，不碰 App 的领域模型与存储；扩展实现不在本模块。
android {
    namespace = "com.lingying.lingying_tv.extapi"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
}
