plugins {
    alias(libs.plugins.android.library)
}

abstract class BuildUserlandNative : Exec() {
    @get:OutputDirectory
    abstract val jniDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val sourceDirectory: DirectoryProperty
}

abstract class BuildSkillRuntime : Exec() {
    @get:OutputDirectory
    abstract val jniDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDirectory: DirectoryProperty
}

val tools = rootProject.layout.projectDirectory.dir("tools/userland")
val skillTools = rootProject.layout.projectDirectory.dir("tools/skill-runtime")
val nativeOutput = layout.buildDirectory.dir("userland/native")
val rootfsOutput = layout.buildDirectory.dir("userland/rootfs")
val testAssets = layout.buildDirectory.dir("userland/test-assets")
val skillRuntimeOutput = layout.buildDirectory.dir("userland/skill-runtime")
val metadata = layout.projectDirectory.file("src/main/assets/lumynoid-userland.properties")
val sdk = androidComponents.sdkComponents.sdkDirectory

val buildUserlandNative = tasks.register<BuildUserlandNative>("buildUserlandNative") {
    inputs.files(
        tools.file("build-native.sh"), tools.file("proot-exitkill.patch"), tools.file("supervisor.c"),
        rootProject.layout.projectDirectory.file("tools/userland-spike/talloc-cross-answers.txt"),
    )
    jniDirectory.set(nativeOutput.map { it.dir("jni") })
    sourceDirectory.set(nativeOutput.map { it.dir("sources") })
    commandLine("bash", tools.file("build-native.sh").asFile, nativeOutput.get().asFile, sdk.get().asFile)
}

val buildSkillRuntime = tasks.register<BuildSkillRuntime>("buildSkillRuntime") {
    inputs.dir(skillTools)
    inputs.file(rootProject.layout.projectDirectory.file("LICENSE"))
    inputs.property("patchelf", providers.environmentVariable("PATCHELF").orElse("patchelf"))
    jniDirectory.set(skillRuntimeOutput.map { it.dir("jni") })
    assetsDirectory.set(skillRuntimeOutput.map { it.dir("assets") })
    commandLine("bash", skillTools.file("build-runtime.sh").asFile, skillRuntimeOutput.get().asFile, sdk.get().asFile)
}

val buildUserlandRootfs = tasks.register<Exec>("buildUserlandRootfs") {
    inputs.files(
        tools.file("build-rootfs.sh"), tools.file("alpine-inputs.lock"),
        tools.file("alpine-source-provenance.tsv"), metadata,
        tools.file("alpine-inputs.tar"),
    )
    outputs.dir(rootfsOutput)
    commandLine("bash", tools.file("build-rootfs.sh").asFile, rootfsOutput.get().asFile)
}

// The glibc (Debian) rootfs for spike 9.1 is built on demand for the Lumynoid Test launcher only.
// Library tests and CI do not depend on it: it needs mmdebstrap, sudo and snapshot.debian.org.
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

tasks.register<Sync>("stageGlibcFixture") {
    dependsOn(buildGlibcRootfs)
    from(glibcRootfsOutput) {
        include("*.tar.gz")
        // AAPT unpacks assets ending in .gz. Keep the original bytes for digest verification.
        rename { "$it.fixture" }
    }
    into(glibcTestAssets)
}

val stageUserlandTestAssets = tasks.register<Sync>("stageUserlandTestAssets") {
    val fixtureSuffix = ".fixture"
    inputs.property("fixtureSuffix", fixtureSuffix)
    dependsOn(buildUserlandRootfs)
    from(rootfsOutput) {
        include("*.tar.gz")
        // AAPT unpacks assets ending in .gz. Keep the original bytes for digest verification.
        rename { "$it$fixtureSuffix" }
    }
    into(testAssets)
}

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
        keepDebugSymbols += "**/libskill_*.so"
    }

    sourceSets["androidTest"].assets.srcDir(testAssets.get().asFile)
    sourceSets["androidTest"].kotlin.directories += "src/checks/kotlin"
}

tasks.matching { it.name == "mergeDebugAndroidTestAssets" }.configureEach { dependsOn(stageUserlandTestAssets) }

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildUserlandNative, BuildUserlandNative::jniDirectory)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildSkillRuntime, BuildSkillRuntime::jniDirectory)
    variant.sources.assets?.addGeneratedSourceDirectory(buildSkillRuntime, BuildSkillRuntime::assetsDirectory)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.ktor.client.core)
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
