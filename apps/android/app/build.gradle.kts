plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val rustRoot = layout.buildDirectory.dir("generated/rust").get().asFile
val legacyLibs = file("src/main/jniLibs")
val legacyBindings = file("src/main/java")
val x86Library = "x86_64/libwedged_ffi.so"
val includeX86 = legacyLibs.resolve(x86Library).isFile ||
    listOf("directDist", "directDist/debug", "directDist/release").any {
        rustRoot.resolve("$it/jniLibs/$x86Library").isFile
    }

android {
    namespace = "app.doubao.wedged"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "app.doubao.wedged"
        minSdk = 37
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += "arm64-v8a"
            if (includeX86) abiFilters += "x86_64"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Local performance builds can update a debug install without clearing browser data.
            if (providers.gradleProperty("localTestSigning").orNull == "true") {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    // [STORE-GATE: ANDROID-PLAY] Acquisition implementations live in separate source sets.
    flavorDimensions += "distribution"
    productFlavors {
        create("directDist") {
            dimension = "distribution"
            isDefault = true
            buildConfigField("boolean", "DIRECT_DIST", "true")
            buildConfigField("boolean", "STORE_COMPLIANT", "false")
        }
        create("storeCompliant") {
            dimension = "distribution"
            buildConfigField("boolean", "DIRECT_DIST", "false")
            buildConfigField("boolean", "STORE_COMPLIANT", "true")
        }
    }

    sourceSets {
        // Never let AGP snapshot legacy DirectDist outputs as common sources.
        getByName("main") {
            java.directories.clear()
            java.directories.add("src/main/kotlin")
            kotlin.directories.clear()
            kotlin.directories.add("src/main/kotlin")
            jniLibs.directories.clear()
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val bindingPath = "app/doubao/wedged/ffi/wedged_ffi.kt"
val migrateRust = tasks.register("migrateLegacyRustArtifacts") {
    val destination = rustRoot.resolve("directDist/debug")
    val sources = mapOf(legacyLibs to "jniLibs", legacyBindings to "java")
    val binding = bindingPath
    doLast {
        for ((source, folder) in sources) {
            if (!source.isDirectory) continue
            for (entry in source.walkBottomUp()) {
                if (entry.isDirectory) {
                    // Only empty directories can be removed. Leave unrelated files intact.
                    entry.delete()
                    continue
                }
                val path = entry.relativeTo(source).invariantSeparatorsPath
                if (path != binding && entry.name != "libwedged_ffi.so") continue
                entry.copyTo(destination.resolve("$folder/$path"), overwrite = true)
                check(entry.delete()) { "Could not remove migrated Rust artifact $entry" }
            }
        }
    }
}

val rustScript = rootProject.file("../../scripts/build-android-rust.ps1")
val powerShell = if (File.separatorChar == '\\' && System.getenv("PATH").split(File.pathSeparator)
        .none { File(it, "pwsh.exe").isFile }) "powershell" else "pwsh"

val crates = rootProject.file("../../crates")
val cargoManifest = rootProject.file("../../Cargo.toml")
val cargoLock = rootProject.file("../../Cargo.lock")

fun prepareRust(flavor: String, buildType: String) {
    val configuration = buildType.replaceFirstChar { it.uppercaseChar() }
    val variant = "$flavor$configuration"
    val taskSuffix = variant.replaceFirstChar { it.uppercaseChar() }
    val output = rustRoot.resolve("$flavor/$buildType")
    val libs = output.resolve("jniLibs")
    val bindings = output.resolve("java")
    android.sourceSets.maybeCreate(variant).apply {
        kotlin.directories.add(bindings.relativeTo(projectDir).invariantSeparatorsPath)
        jniLibs.directories.add(libs.relativeTo(projectDir).invariantSeparatorsPath)
    }
    val required = buildList {
        add(libs.resolve("arm64-v8a/libwedged_ffi.so"))
        if (includeX86) add(libs.resolve(x86Library))
        add(bindings.resolve(bindingPath))
    }
    val prepare = tasks.register<Exec>("prepare${taskSuffix}RustArtifacts") {
        dependsOn(migrateRust)
        inputs.dir(crates).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.files(cargoManifest, cargoLock, rustScript).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.property("flavor", flavor)
        inputs.property("configuration", configuration)
        inputs.property("includeX86", includeX86)
        outputs.files(required)
        commandLine(powerShell, "-NoProfile", "-File", rustScript.absolutePath, "-Configuration", configuration)
        if (flavor == "storeCompliant") args("-StoreCompliant")
        if (includeX86) args("-IncludeX86_64")
        args("-OutLibsDir", libs.absolutePath, "-OutBindingsDir", bindings.absolutePath)
    }
    tasks.matching { it.name == "pre${taskSuffix}Build" }.configureEach { dependsOn(prepare) }
}

for (flavor in listOf("directDist", "storeCompliant")) {
    prepareRust(flavor, "debug")
    prepareRust(flavor, "release")
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    testImplementation(libs.junit)
}
