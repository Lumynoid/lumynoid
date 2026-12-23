plugins {
    alias(libs.plugins.android.library)
}

abstract class BuildUserlandNative : Exec() {
    @get:OutputDirectory
    abstract val jniDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val sourceDirectory: DirectoryProperty
}

val tools = rootProject.layout.projectDirectory.dir("tools/userland")
val nativeOutput = layout.buildDirectory.dir("userland/native")
val sdk = androidComponents.sdkComponents.sdkDirectory

val buildUserlandNative = tasks.register<BuildUserlandNative>("buildUserlandNative") {
    inputs.files(
        tools.file("build-native.sh"), tools.file("proot-exitkill.patch"), tools.file("proot-link-exdev.patch"),
        tools.file("supervisor.c"),
        rootProject.layout.projectDirectory.file("tools/userland-spike/talloc-cross-answers.txt"),
    )
    jniDirectory.set(nativeOutput.map { it.dir("jni") })
    sourceDirectory.set(nativeOutput.map { it.dir("sources") })
    commandLine("bash", tools.file("build-native.sh").asFile, nativeOutput.get().asFile, sdk.get().asFile)
}

// The Debian rootfs is staged on demand as a device-test fixture (the launcher, the instrumentation suite and the projects
// check). Library tests and CI do not depend on it: the rootfs needs mmdebstrap, sudo and snapshot.debian.org.
val glibcRootfsOutput = layout.buildDirectory.dir("userland/rootfs-glibc")
val glibcTestAssets = layout.buildDirectory.dir("userland/glibc-test-assets")

val buildGlibcRootfs = tasks.register<Exec>("buildGlibcRootfs") {
    inputs.files(
        tools.file("build-debian-rootfs.sh"), tools.file("debian-inputs.lock"), tools.file("debian-packages.tsv"),
        layout.projectDirectory.file("src/main/assets/lumynoid-userland-glibc.properties"),
    )
    outputs.dir(glibcRootfsOutput)
    commandLine("bash", tools.file("build-debian-rootfs.sh").asFile, glibcRootfsOutput.get().asFile)
}

val stageGlibcFixture = tasks.register<Sync>("stageGlibcFixture") {
    dependsOn(buildGlibcRootfs)
    from(glibcRootfsOutput) {
        include("*.tar.gz")
        // AAPT unpacks assets ending in .gz. Keep the original bytes for digest verification.
        rename { "$it.fixture" }
    }
    into(glibcTestAssets)
}

// The fixture is staged on demand, so the test APK does not depend on it; when both run, it runs first.
tasks.matching { it.name == "mergeDebugAndroidTestAssets" }.configureEach { mustRunAfter(stageGlibcFixture) }

android {
    namespace = "dev.lusalhi.lumynoid.userland"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 29
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        targetSdk = 37
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += setOf("**/libproot.so", "**/libproot_loader.so", "**/libuserland_supervisor.so")
    }

    sourceSets["androidTest"].assets.srcDir(glibcTestAssets.get().asFile)
    sourceSets["androidTest"].kotlin.directories += "src/checks/kotlin"
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildUserlandNative, BuildUserlandNative::jniDirectory)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.ktor.client.core)
    testImplementation(libs.junit)
    // The replay harness (src/test/.../replay): the real router and adapters, and a client with an OkHttp interceptor.
    testImplementation(project(":llm"))
    testImplementation(libs.ktor.client.okhttp)
    testImplementation(libs.ktor.client.mock)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
