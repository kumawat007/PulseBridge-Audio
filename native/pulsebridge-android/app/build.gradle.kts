import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.pulsebridge.audio"
    compileSdk = 35
    ndkVersion = "27.1.12297006"

    defaultConfig {
        applicationId = "com.pulsebridge.audio"
        minSdk = 27
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        externalNativeBuild {
            cmake {
                arguments("-DANDROID_STL=c++_shared")
                cppFlags("-O3 -std=c++20")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        prefab = true
        compose = true
        aidl = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            pickFirsts += "**/liboboe.so"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(layout.buildDirectory.dir("generated/oboeJniLibs"))
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

val extractOboeJniLibs by tasks.registering {
    val outDir = layout.buildDirectory.dir("generated/oboeJniLibs")
    val oboeAarProvider = providers.provider {
        configurations.detachedConfiguration(
            dependencies.create("com.google.oboe:oboe:1.9.0")
        ).apply { isTransitive = false }.singleFile
    }
    inputs.file(oboeAarProvider)
    outputs.dir(outDir)
    doLast {
        val aarFile = oboeAarProvider.get()
        val destRoot = outDir.get().asFile
        val abis = listOf("arm64-v8a", "armeabi-v7a")
        ZipFile(aarFile).use { zip ->
            for (abi in abis) {
                val entry = zip.getEntry("prefab/modules/oboe/libs/android.$abi/liboboe.so")
                    ?: error("Missing liboboe.so for $abi in ${aarFile.name}")
                val targetFile = File(destRoot, "$abi/liboboe.so")
                targetFile.parentFile.mkdirs()
                zip.getInputStream(entry).use { input ->
                    targetFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }
}

tasks.matching {
    it.name.startsWith("merge") && it.name.endsWith("JniLibFolders")
}.configureEach {
    dependsOn(extractOboeJniLibs)
}

dependencies {
    implementation("com.google.oboe:oboe:1.9.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.11.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
}
