// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Stefan Gangefors

import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import javax.inject.Inject
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The Rust core (../../core) is built by cargo-ndk into src/main/jniLibs, and
// its UniFFI Kotlin bindings are generated into build/. Both run before
// every build, so `./gradlew assembleDebug` always matches the core.
val rustCoreDir: File = rootProject.file("../core")
val jniLibsDir: File = file("src/main/jniLibs")
val rustSources = files(
    rustCoreDir.resolve("Cargo.toml"),
    rustCoreDir.resolve("Cargo.lock"),
    rustCoreDir.resolve("moto-core"),
    rustCoreDir.resolve("moto-ffi"),
)
val abis = listOf("arm64-v8a", "x86_64")

/** Trimmed output of a git command, or null if git is missing or fails. */
fun git(vararg args: String): String? = runCatching {
    val run = providers.exec {
        commandLine(listOf("git") + args)
        isIgnoreExitValue = true
    }
    if (run.result.get().exitValue == 0) run.standardOutput.asText.get().trim() else null
}.getOrNull()

// Versions come from git, in CI and locally alike (ADR-0021). The name is
// `git describe` against the newest v* tag without its "v": "0.2.0" on the
// tag, "0.2.0-3-g1a2b3c4" after it, "0.0.0-g1a2b3c4" with no tag in reach,
// "-dirty" for local changes. Release builds count the commits behind
// HEAD for their code, which only grows on an append-only main; a shallow
// clone can't count them and gets 1 (it can't be signed, see
// CheckReleaseSigning). Debug builds keep code 1, so debug-latest and
// debug-branch install over each other in any order.
val gitVersionName: String =
    git("describe", "--tags", "--match", "v[0-9]*", "--dirty", "--abbrev=7")?.removePrefix("v")
        ?: git("describe", "--always", "--dirty", "--abbrev=7")?.let { "0.0.0-g$it" }
        ?: "0.0.0-unknown"
val releaseVersionCode: Int =
    if (git("rev-parse", "--is-shallow-repository") != "false") 1
    else git("rev-list", "--count", "HEAD")?.toIntOrNull()?.takeIf { it > 0 } ?: 1

// Release signing (ADR-0021): the upload keystore's path and password,
// from the environment only. An empty variable counts as not set.
val uploadKeystore: String? = providers.environmentVariable("MOTO_UPLOAD_KEYSTORE").orNull?.takeIf { it.isNotEmpty() }
val uploadPassword: String? = providers.environmentVariable("MOTO_UPLOAD_KEYSTORE_PASSWORD").orNull?.takeIf { it.isNotEmpty() }

android {
    namespace = "se.gangefors.moto"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "se.gangefors.moto"
        minSdk = 26
        targetSdk = 37
        // Release builds replace the code (see releaseVersionCode).
        versionCode = 1
        versionName = gitVersionName
        ndk { abiFilters += abis }
    }

    signingConfigs {
        getByName("debug") {
            // CI passes a stable debug key so each APK installs over the last.
            providers.environmentVariable("MOTO_DEBUG_KEYSTORE").orNull?.let { storeFile = file(it) }
        }
        // The Play upload key (ADR-0021): only when both variables are set.
        // PKCS12 uses one password for the store and the key.
        if (uploadKeystore != null && uploadPassword != null) {
            create("upload") {
                storeFile = file(uploadKeystore)
                storePassword = uploadPassword
                keyAlias = "upload"
                keyPassword = uploadPassword
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            // Its own application id, so a debug build installs beside the
            // Play build (signed with another key) instead of over it; the
            // launcher label is "moto debug" (src/debug/res).
            applicationIdSuffix = ".debug"
            // The debug tools (src/debug) report which commit the APK was built from.
            val commit = runCatching {
                providers.exec { commandLine("git", "rev-parse", "--short=7", "HEAD") }
                    .standardOutput.asText.get().trim()
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "unknown"
            resValue("string", "debug_commit", commit)
        }
        release {
            // R8 (full mode, AGP's default) and resource shrinking; the
            // keep rules for JNA and the UniFFI bindings are in
            // proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Play symbolises native crashes from the Rust library's
            // symbol table (its debug info is already stripped).
            ndk { debugSymbolLevel = "SYMBOL_TABLE" }
            // The upload key, or nothing (an unsigned bundle, which Play
            // refuses): never the debug key. CheckReleaseSigning fails a
            // half-set-up signing and warns about an unsigned build.
            signingConfig = signingConfigs.findByName("upload")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        resValues = true
    }
}

val cargoNdkBuild = tasks.register<Exec>("cargoNdkBuild") {
    group = "rust"
    description = "Builds moto-ffi for Android with cargo-ndk."
    workingDir = rustCoreDir
    val ndkDir = androidComponents.sdkComponents.ndkDirectory
    doFirst { environment("ANDROID_NDK_HOME", ndkDir.get().asFile.absolutePath) }
    commandLine(
        listOf("cargo", "ndk") +
            abis.flatMap { listOf("-t", it) } +
            listOf("-o", jniLibsDir.absolutePath, "build", "--release", "-p", "moto-ffi"),
    )
    inputs.files(rustSources).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(jniLibsDir)
}

/** Generates the UniFFI Kotlin bindings for moto-ffi from a host build of the library. */
abstract class UniffiBindgen @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Internal
    abstract val coreDir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val coreSources: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val core = coreDir.get().asFile
        val out = outputDir.get().asFile
        out.deleteRecursively()
        // bindgen reads the UniFFI metadata from the host library.
        exec.exec {
            workingDir = core
            commandLine("cargo", "build", "-p", "moto-ffi")
        }
        exec.exec {
            workingDir = core
            commandLine(
                "cargo", "run", "-p", "moto-ffi", "--features", "cli", "--bin", "uniffi-bindgen", "--",
                "generate", "--library", core.resolve("target/debug/libmoto_ffi.so").absolutePath,
                "--language", "kotlin", "--no-format", "--out-dir", out.absolutePath,
            )
        }
    }
}

val uniffiBindings = tasks.register<UniffiBindgen>("uniffiBindings") {
    group = "rust"
    coreDir.set(rustCoreDir)
    coreSources.from(rustSources)
}

/**
 * Writes the app's licence notices (ADR-0004) into the APK's assets as
 * `licenses/third_party.txt`: the app's own licence, then every Rust crate
 * linked into moto-ffi for the Android targets and every library on the
 * variant's runtime classpath, with their licence texts. Built by
 * `.github/scripts/third_party.py` at every build, so it always matches
 * what ships; a dependency without a licence text fails the build.
 */
abstract class ThirdPartyLicenses @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Internal
    abstract val coreDir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val coreSources: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val script: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val keptLicences: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val appLicence: RegularFileProperty

    /** "group:name:version" of every library on the variant's runtime
     * classpath. */
    @get:Input
    abstract val modules: SetProperty<String>

    /** Its archives, and the POMs of its libraries and their parents,
     * resolved by Gradle (see [pomsOf]). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val runtimeFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val poms: ConfigurableFileCollection

    @get:Input
    abstract val rustTargets: ListProperty<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val core = coreDir.get().asFile
        val work = temporaryDir
        val out = outputDir.get().asFile
        out.deleteRecursively()

        val maven = work.resolve("maven.txt").apply { writeText(modules.get().sorted().joinToString("\n", postfix = "\n")) }
        val artifacts = work.resolve("artifacts.txt").apply {
            writeText((runtimeFiles.files + poms.files).joinToString("\n", postfix = "\n") { it.absolutePath })
        }

        fun cargoTo(file: File, vararg args: String) = file.also {
            FileOutputStream(it).use { stream ->
                exec.exec {
                    workingDir = core
                    commandLine(listOf("cargo") + args)
                    standardOutput = stream
                }
            }
        }
        val trees = rustTargets.get().map { target ->
            cargoTo(
                work.resolve("tree-$target.txt"),
                "tree", "--locked", "-q", "-p", "moto-ffi", "-e", "normal,no-proc-macro",
                "--target", target, "--prefix", "none", "--format", "{p}|{l}",
            )
        }
        val metadata = cargoTo(work.resolve("metadata.json"), "metadata", "--locked", "-q", "--format-version", "1")

        exec.exec {
            commandLine(
                listOf("python3", script.get().asFile.absolutePath) +
                    trees.flatMap { listOf("--cargo-tree", it.absolutePath) } +
                    listOf(
                        "--cargo-metadata", metadata.absolutePath,
                        "--maven", maven.absolutePath,
                        "--artifacts", artifacts.absolutePath,
                        "--licenses", keptLicences.get().asFile.absolutePath,
                        "--app-licence", appLicence.get().asFile.absolutePath,
                        "--out", out.resolve("licenses/third_party.txt").absolutePath,
                    ),
            )
        }
    }
}

/**
 * The POM files of the libraries [modules] ("group:name:version") and of
 * their parent POMs, where licences are often declared: resolved as `@pom`
 * artifacts, so Gradle downloads any its cache lacks (a restored CI cache
 * holds what builds need, not POMs), and a missing one fails the build.
 */
fun pomsOf(modules: Set<String>): Set<File> {
    val found = mutableSetOf<File>()
    val seen = mutableSetOf<String>()
    var todo = modules
    // Parent chains are short; the bound only stops a cycle.
    repeat(5) {
        todo = todo - seen
        if (todo.isEmpty()) return found
        seen += todo
        val poms = configurations.detachedConfiguration(*todo.map { dependencies.create("$it@pom") }.toTypedArray())
            .apply { isTransitive = false }
            .resolve()
        found += poms
        todo = poms.mapNotNull(::pomParent).toSet()
    }
    return found
}

/** "group:name:version" of a POM's <parent>, or null. */
fun pomParent(pom: File): String? {
    val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
        // POMs come from repositories: no DTDs or external entities.
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        isExpandEntityReferences = false
    }
    val root = factory.newDocumentBuilder().parse(pom).documentElement
    val parent = (0 until root.childNodes.length).map { root.childNodes.item(it) }
        .firstOrNull { it.nodeName == "parent" } ?: return null
    fun field(name: String) = (0 until parent.childNodes.length).map { parent.childNodes.item(it) }
        .firstOrNull { it.nodeName == name }?.textContent?.trim().orEmpty()
    val (g, a, v) = listOf(field("groupId"), field("artifactId"), field("version"))
    return if (g.isEmpty() || a.isEmpty() || v.isEmpty()) null else "$g:$a:$v"
}

/** "group:name:version" of every library in a resolved graph. */
fun modulesOf(root: ResolvedComponentResult): Set<String> {
    val modules = mutableSetOf<String>()
    val seen = mutableSetOf<ResolvedComponentResult>()
    val queue = ArrayDeque(listOf(root))
    while (queue.isNotEmpty()) {
        val c = queue.removeFirst()
        if (!seen.add(c)) continue
        (c.id as? ModuleComponentIdentifier)?.let { modules += "${it.group}:${it.module}:${it.version}" }
        c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { queue += it.selected }
    }
    return modules
}

/** Prints the release variant's version, `versionName=…` and
 * `versionCode=…`, for the release job to check against the tag. */
abstract class ReleaseVersion : DefaultTask() {
    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val versionCode: Property<Int>

    @TaskAction
    fun print() {
        println("versionName=${versionName.get()}")
        println("versionCode=${versionCode.get()}")
    }
}

val releaseVersion = tasks.register<ReleaseVersion>("releaseVersion") {
    group = "moto"
    description = "Prints the release build's versionName and versionCode."
}

/**
 * Runs before every release build (ADR-0021). Signing needs both
 * MOTO_UPLOAD_KEYSTORE and MOTO_UPLOAD_KEYSTORE_PASSWORD: with exactly one
 * the build fails naming the other; with neither it warns that the
 * release is unsigned. A signed release also needs a git clone with full
 * history (its versionCode counts commits) and a clean working tree (it
 * is exactly the tagged commit). Only whether each variable is set is an
 * input, never the password.
 */
abstract class CheckReleaseSigning @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Input
    abstract val keystoreSet: Property<Boolean>

    @get:Input
    abstract val passwordSet: Property<Boolean>

    @get:Internal
    abstract val repoDir: DirectoryProperty

    private fun gitOutput(vararg args: String): String? = runCatching {
        val out = ByteArrayOutputStream()
        val result = exec.exec {
            workingDir = repoDir.get().asFile
            commandLine(listOf("git") + args)
            standardOutput = out
            errorOutput = ByteArrayOutputStream()
            isIgnoreExitValue = true
        }
        if (result.exitValue == 0) out.toString(Charsets.UTF_8).trim() else null
    }.getOrNull()

    @TaskAction
    fun check() {
        val keystore = keystoreSet.get()
        val password = passwordSet.get()
        if (keystore != password) {
            val (set, missing) = if (keystore) "MOTO_UPLOAD_KEYSTORE" to "MOTO_UPLOAD_KEYSTORE_PASSWORD"
            else "MOTO_UPLOAD_KEYSTORE_PASSWORD" to "MOTO_UPLOAD_KEYSTORE"
            throw GradleException(
                "Release signing is half set up: $set is set but $missing is not. " +
                    "Set both to sign the release with the upload key, or neither for an unsigned build.",
            )
        }
        if (!keystore) {
            logger.warn(
                "warning: the release is unsigned (MOTO_UPLOAD_KEYSTORE and MOTO_UPLOAD_KEYSTORE_PASSWORD " +
                    "are not set); Play refuses an unsigned bundle.",
            )
            return
        }
        if (gitOutput("rev-parse", "--is-inside-work-tree") != "true") {
            throw GradleException("A signed release must be built from a git clone, but git is missing or this is not one.")
        }
        if (gitOutput("rev-parse", "--is-shallow-repository") != "false") {
            throw GradleException(
                "A signed release needs the full git history (its versionCode counts commits), " +
                    "but this is a shallow clone: run git fetch --unshallow.",
            )
        }
        val status = gitOutput("status", "--porcelain")
            ?: throw GradleException("A signed release needs a clean working tree, but git status failed.")
        if (status.isNotEmpty()) {
            val files = status.lines().take(10).joinToString("\n")
            throw GradleException("A signed release needs a clean working tree; commit or stash these first:\n$files")
        }
    }
}

val checkReleaseSigning = tasks.register<CheckReleaseSigning>("checkReleaseSigning") {
    group = "moto"
    description = "Checks the release signing set-up and, when signing, the git tree."
    keystoreSet.set(uploadKeystore != null)
    passwordSet.set(uploadPassword != null)
    repoDir.set(rootProject.layout.projectDirectory)
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseSigning) }
// The bundle carries the native symbols for Play; AGP writes them as
// outputs/native-debug-symbols/release/native-debug-symbols.zip only for
// an APK, so the bundle asks for it too, for the release job to keep.
tasks.matching { it.name == "bundleRelease" }.configureEach { dependsOn("mergeReleaseNativeDebugMetadata") }

// The Rust targets cargo-ndk builds for `abis`.
val rustTargetOfAbi = mapOf("arm64-v8a" to "aarch64-linux-android", "x86_64" to "x86_64-linux-android")

androidComponents {
    onVariants { variant ->
        if (variant.buildType == "release") {
            val output = variant.outputs.single()
            output.versionCode.set(releaseVersionCode)
            releaseVersion.configure {
                versionName.set(output.versionName.map { it })
                versionCode.set(output.versionCode.map { it })
            }
        }
        variant.sources.kotlin?.addGeneratedSourceDirectory(uniffiBindings, UniffiBindgen::outputDir)
        val licences = tasks.register<ThirdPartyLicenses>("${variant.name}ThirdPartyLicenses") {
            group = "moto"
            coreDir.set(rustCoreDir)
            coreSources.from(rustSources)
            script.set(rootProject.file("../.github/scripts/third_party.py"))
            keptLicences.set(file("licenses"))
            appLicence.set(rootProject.file("../LICENSE"))
            val libraries = variant.runtimeConfiguration.incoming.resolutionResult.rootComponent.map(::modulesOf)
            modules.set(libraries)
            runtimeFiles.from(variant.runtimeConfiguration)
            poms.from(libraries.map(::pomsOf))
            rustTargets.set(abis.map { rustTargetOfAbi.getValue(it) })
            // cargo-ndk has fetched the crates whose licence files are read.
            dependsOn(cargoNdkBuild)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(licences, ThirdPartyLicenses::outputDir)
    }
}

tasks.named("preBuild") { dependsOn(cargoNdkBuild) }

dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.maplibre.android)
    // UniFFI's Kotlin bindings load the native library through JNA.
    implementation("${libs.jna.get()}@aar")

    testImplementation(libs.junit)
}
