import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// ---------------------------------------------------------------------------
// Version. The project has one version: [workspace.package] version in
// mac/Cargo.toml (scripts/version.sh reads the same line). versionName is that
// string; versionCode is MAJOR*10000 + MINOR*100 + PATCH, so a pre-release
// (0.2.0-rc.1) shares its release's code and the release installs over it.
// Release CI fails if the tag is not "v" + this version.
// ---------------------------------------------------------------------------
val agyVersion: String = providers
    .fileContents(rootProject.layout.projectDirectory.file("../mac/Cargo.toml"))
    .asText
    .map { cargo ->
        val section = cargo.substringAfter("\n[workspace.package]", "").substringBefore("\n[")
        Regex("""(?m)^version\s*=\s*"([^"]+)"""").find(section)?.groupValues?.get(1)
            ?: throw GradleException("mac/Cargo.toml has no [workspace.package] version")
    }
    .get()

fun versionCodeOf(version: String): Int {
    val match = Regex("""^(0|[1-9]\d*)\.(\d+)\.(\d+)(-[0-9A-Za-z.-]+)?$""").matchEntire(version)
        ?: throw GradleException("version $version is not MAJOR.MINOR.PATCH[-suffix]")
    val (major, minor, patch) = match.destructured
    if (minor.toInt() > 99 || patch.toInt() > 99) {
        throw GradleException("version $version: MINOR and PATCH must be below 100 for versionCode")
    }
    return major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt()
}

// ---------------------------------------------------------------------------
// Release signing comes from the environment only (docs/release.md). Without
// all four variables, assembleRelease fails with the list of missing names;
// debug builds, tests and lint do not need them.
// ---------------------------------------------------------------------------
val releaseSigningVars = listOf(
    "ANDROID_KEYSTORE_PATH",
    "ANDROID_KEYSTORE_PASSWORD",
    "ANDROID_KEY_ALIAS",
    "ANDROID_KEY_PASSWORD",
)
val releaseSigning: Map<String, String?> =
    releaseSigningVars.associateWith { providers.environmentVariable(it).orNull?.takeIf(String::isNotEmpty) }

android {
    namespace = "io.github.androidimdad.agypocket"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.androidimdad.agypocket"
        minSdk = 29
        targetSdk = 35
        versionCode = versionCodeOf(agyVersion)
        versionName = agyVersion
    }

    signingConfigs {
        if (releaseSigning.values.all { it != null }) {
            create("release") {
                storeFile = file(releaseSigning.getValue("ANDROID_KEYSTORE_PATH")!!)
                storePassword = releaseSigning.getValue("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = releaseSigning.getValue("ANDROID_KEY_ALIAS")
                keyPassword = releaseSigning.getValue("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)

    implementation(libs.androidx.datastore)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
}

// ---------------------------------------------------------------------------
// Dependency ban check.
//
// Resolves each variant's compile and runtime classpaths and fails the build if
// any resolved (or requested but unresolved) module belongs to a banned group:
// Google Play services / Firebase / ML Kit, or a third-party analytics or crash
// reporting SDK. A group matches when it equals a banned prefix or starts with
// "<prefix>.". Wired into `check`, so `./gradlew check` enforces it.
// ---------------------------------------------------------------------------
val bannedDependencyGroups = listOf(
    "com.google.firebase",
    "com.google.android.gms",
    "com.google.mlkit",
    "com.google.android.datatransport", // Firebase telemetry transport
    "com.crashlytics",
    "io.fabric",
    "io.sentry",
    "com.bugsnag",
    "com.appsflyer",
    "com.mixpanel",
    "com.amplitude",
    "com.segment",
    "com.flurry",
    "com.newrelic",
    "com.datadoghq",
    "com.instabug",
    "io.branch",
    "com.adjust",
    "com.posthog",
    "com.microsoft.appcenter",
    "com.onesignal",
    "io.embrace",
    "com.heapanalytics",
    "com.smartlook",
    "com.uxcam",
    "io.appmetrica",
    "com.yandex.android",
    "com.kochava",
    "com.singular",
    "com.facebook.android",
)

abstract class BannedDependencyCheckTask : DefaultTask() {
    @get:Input
    abstract val bannedGroups: ListProperty<String>

    /** Configuration name to the sorted "group:module:version" coordinates it resolves. */
    @get:Input
    abstract val resolvedModules: MapProperty<String, List<String>>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val banned = bannedGroups.get()
        val modules = resolvedModules.get()
        val offenders = modules.flatMap { (configuration, coordinates) ->
            coordinates
                .filter { coordinate ->
                    val group = coordinate.substringBefore(':')
                    banned.any { prefix -> group == prefix || group.startsWith("$prefix.") }
                }
                .map { "$configuration -> $it" }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "Banned dependencies on the app classpath (Firebase, Play services, ML Kit, " +
                    "analytics and crash SDKs are not allowed):\n" +
                    offenders.joinToString("\n") { "  - $it" } +
                    "\nRun ./gradlew :app:dependencies to see which dependency pulls them in.",
            )
        }
        reportFile.get().asFile.writeText(
            modules.entries.joinToString("\n") { (configuration, coordinates) ->
                "$configuration: ${coordinates.size} modules, none banned"
            } + "\n",
        )
    }
}

fun Configuration.resolvedCoordinates(): Provider<List<String>> =
    incoming.resolutionResult.rootComponent.map { root ->
        val coordinates = sortedSetOf<String>()
        val visited = HashSet<ResolvedComponentResult>()
        val queue = ArrayDeque<ResolvedComponentResult>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val component = queue.removeFirst()
            if (!visited.add(component)) continue
            (component.id as? ModuleComponentIdentifier)?.let {
                coordinates += "${it.group}:${it.module}:${it.version}"
            }
            component.dependencies.forEach { dependency ->
                when (dependency) {
                    is ResolvedDependencyResult -> queue.add(dependency.selected)
                    is UnresolvedDependencyResult -> (dependency.requested as? ModuleComponentSelector)?.let {
                        coordinates += "${it.group}:${it.module}:${it.version}"
                    }
                }
            }
        }
        coordinates.toList()
    }

val checkBannedDependencies = tasks.register("checkBannedDependencies") {
    group = "verification"
    description = "Fails if a banned SDK group is on any variant's compile or runtime classpath."
}

androidComponents {
    onVariants { variant ->
        val variantTask = tasks.register<BannedDependencyCheckTask>(
            "checkBannedDependencies${variant.name.replaceFirstChar { it.uppercase() }}",
        ) {
            group = "verification"
            description = "Checks the ${variant.name} classpaths for banned SDK groups."
            bannedGroups.set(bannedDependencyGroups)
            listOf(variant.compileConfiguration, variant.runtimeConfiguration).forEach { configuration ->
                resolvedModules.put(configuration.name, configuration.resolvedCoordinates())
            }
            reportFile.set(layout.buildDirectory.file("reports/banned-dependencies/${variant.name}.txt"))
        }
        checkBannedDependencies.configure { dependsOn(variantTask) }
    }
}

tasks.named("check") {
    dependsOn(checkBannedDependencies)
}

// ---------------------------------------------------------------------------
// Release APK: named agy-pocket-<version>.apk, and only built signed.
// ---------------------------------------------------------------------------
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { output ->
            val named = output as? com.android.build.api.variant.impl.VariantOutputImpl
                ?: throw GradleException("cannot rename the release APK with this Android Gradle plugin")
            named.outputFileName.set("agy-pocket-$agyVersion.apk")
        }
    }
}

// ---------------------------------------------------------------------------
// R8 serialization check. R8 shrinks and obfuscates the release build, which
// can break kotlinx.serialization where a serializer is found by reflection
// (Navigation's typed routes do that). This runs the release build's R8 (the
// one inside the Android Gradle plugin) with AGP's default rules and
// proguard-rules.pro over the app's release classes and R8SerializationProbe
// (src/test), writing JVM class files, then runs the probe on the result.
// Part of `check`.
//
// kotlinx.serialization's own R8 rules are stripped from its jar for this run,
// so it checks that proguard-rules.pro alone is enough (the APK build has
// both). Without either set of rules the probe fails. Not the same as the APK:
// the AndroidX code (Navigation itself) is not in this run, and the result runs
// on a JVM, not ART.
// ---------------------------------------------------------------------------
val r8Tool: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val r8ProbeLibraries: Configuration by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    }
}
dependencies {
    r8Tool("com.android.tools.build:builder:${libs.versions.agp.get()}")
    r8ProbeLibraries(libs.kotlinx.serialization.json)
}

val r8CheckDir = layout.buildDirectory.dir("r8-serialization-check")

// R8's command line takes jars, not class directories.
val r8ProbeInput = tasks.register<Zip>("r8ProbeInput") {
    description = "Puts the release classes and R8SerializationProbe in one jar for R8."
    from(tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileReleaseKotlin").flatMap { it.destinationDirectory })
    from(tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileReleaseUnitTestKotlin").flatMap { it.destinationDirectory })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    archiveFileName.set("input.jar")
    destinationDirectory.set(r8CheckDir)
}

val r8ProbeLibrariesJar = tasks.register<Zip>("r8ProbeLibrariesJar") {
    description = "kotlin-stdlib and kotlinx.serialization in one jar, without kotlinx.serialization's R8 rules."
    from(r8ProbeLibraries.elements.map { jars -> jars.map { zipTree(it.asFile) } }) {
        exclude("META-INF/com.android.tools/**/kotlinx-serialization-*", "META-INF/proguard/kotlinx-serialization-*")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    archiveFileName.set("libraries.jar")
    destinationDirectory.set(r8CheckDir)
}

val r8SerializationShrink = tasks.register<JavaExec>("r8SerializationShrink") {
    description = "Shrinks the release classes and R8SerializationProbe with R8, as JVM class files."
    dependsOn("extractProguardFiles")
    val output = r8CheckDir.map { it.file("probe.jar") }
    val log = r8CheckDir.map { it.file("r8.log") }
    val input = r8ProbeInput.flatMap { it.archiveFile }
    val libraries = r8ProbeLibrariesJar.flatMap { it.archiveFile }
    val bootClasspath = androidComponents.sdkComponents.bootClasspath
    val javaHome = javaLauncher.map { it.metadata.installationPath.asFile.path }
    inputs.files(input, libraries, "proguard-rules.pro", "r8-probe-rules.pro")
    outputs.file(output)
    classpath = r8Tool
    mainClass.set("com.android.tools.r8.R8")
    argumentProviders.add(
        CommandLineArgumentProvider {
            val rules = listOf(
                android.getDefaultProguardFile("proguard-android-optimize.txt"),
                file("proguard-rules.pro"),
                file("r8-probe-rules.pro"),
            )
            listOf("--classfile", "--release", "--output", output.get().asFile.path, "--lib", javaHome.get()) +
                bootClasspath.get().flatMap { listOf("--lib", it.asFile.path) } +
                rules.flatMap { listOf("--pg-conf", it.path) } +
                listOf(input.get().asFile.path, libraries.get().asFile.path)
        },
    )
    // R8 notes every rule that matches nothing; keep that in a log.
    isIgnoreExitValue = true
    doFirst {
        val stream = log.get().asFile.outputStream()
        standardOutput = stream
        errorOutput = stream
    }
    doLast {
        val code = executionResult.get().exitValue
        if (code != 0) {
            throw GradleException("R8 failed ($code):\n" + log.get().asFile.readText().takeLast(4000))
        }
    }
}

val r8SerializationCheck = tasks.register<JavaExec>("r8SerializationCheck") {
    group = "verification"
    description = "Runs R8SerializationProbe against the R8-shrunk release classes."
    dependsOn(r8SerializationShrink)
    classpath = files(r8CheckDir.map { it.file("probe.jar") })
    mainClass.set("io.github.androidimdad.agypocket.R8SerializationProbe")
    args(rootProject.file("../protocol/PROTOCOL.md").path)
}

tasks.named("check") {
    dependsOn(r8SerializationCheck)
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    group = "verification"
    description = "Fails unless the release signing variables are set (docs/release.md)."
    val missing = releaseSigning.filterValues { it == null }.keys.toList()
    val keystore = releaseSigning["ANDROID_KEYSTORE_PATH"]
    doLast {
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Release builds are signed with a keystore from the environment. Missing: " +
                    missing.joinToString(", ") + ". See docs/release.md.",
            )
        }
        if (!File(keystore!!).isFile) {
            throw GradleException("ANDROID_KEYSTORE_PATH does not name a keystore file.")
        }
    }
}

tasks.matching {
    it.name in setOf("validateSigningRelease", "packageRelease", "signReleaseBundle", "packageReleaseBundle")
}.configureEach {
    dependsOn(verifyReleaseSigning)
}
