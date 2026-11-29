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

    buildTypes {
        release {
            isMinifyEnabled = false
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
