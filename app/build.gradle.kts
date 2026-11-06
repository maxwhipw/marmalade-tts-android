import java.io.ByteArrayOutputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

// Release signing: keystore.properties at the repo root (gitignored; see
// docs/release/SIGNING.md and scripts/make-keystore-properties.sh). When the
// file is absent — fresh clones, F-Droid's buildserver — release builds are
// simply unsigned, which is also correct for F-Droid (they sign their own).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

// Reproducible builds: pin the entire resolved dependency graph in
// app/gradle.lockfile so a rebuild weeks later (F-Droid's verification
// server) cannot pick up a newer transitive than the CI build did.
// After any dependency change, regenerate with
//   ./gradlew :app:dependencies --write-locks
dependencyLocking {
    lockAllConfigurations()
}

android {
    namespace = "app.marmalade.tts"
    compileSdk = 36

    // No Google-encrypted dependency blob in the APK signing block:
    // F-Droid's scanner rejects it as an opaque extra signing block,
    // and only Google can decrypt it anyway. The AAB keeps it for Play
    // Console's dependency insights.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
    }

    defaultConfig {
        applicationId = "app.marmalade.tts"
        minSdk = 28
        targetSdk = 36
        // G4 versioning (internal release notes):
        // versionCode = MAJOR*10_000_000 + MINOR*10_000 + PATCH*10 + ABI.
        // The trailing ABI digit is reserved for possible future split
        // APKs (0=universal, 1=armv7, 2=arm64, 3=x86, 4=x86_64); a split
        // build must give every ABI a distinct, ascending versionCode.
        // Safe headroom: 32-bit int caps at ~214.7.0.0.
        // Written as a plain literal (not the formula as arithmetic):
        // F-Droid's checkupdates parses this line with a regex and only
        // sees the first number of an expression.
        versionCode = 10030030
        versionName = "1.3.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        // Real Android devices are arm64-v8a (modern) or armeabi-v7a (older
        // 32-bit ARM). x86 / x86_64 are emulator-only; shipping their native
        // libs costs APK size with zero real-device benefit. Drop them.
        // Anyone running the app in an x86 emulator can do a from-source build.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }

        // CMake build: espeak-ng compiled from source (pinned submodule at
        // third_party/espeak-ng) into libespeak-ng.so, plus our JNI shims.
        // Play forbids downloading executable code, so the espeak lib must
        // ship in the APK; building it from source also satisfies F-Droid.
        // Shipping it makes the distributed APK a GPL-3.0-or-later combined
        // work — the source tree stays MIT. See cpp/espeak-ng/CMakeLists.txt,
        // cpp/espeak_jni.c + NOTICE.md.
        externalNativeBuild {
            cmake {
                // Reproducible builds: without these, the same source built from
                // two different checkout paths produces different .so bytes, which
                // fails F-Droid's reproducible-build verification.
                //   -ffile-prefix-map  strips the absolute checkout path out of
                //     __FILE__ strings (openjtalk/mecab embeds a dozen of them).
                //     Those strings live in a merge-strings .rodata section, so a
                //     one-character path difference reorders the whole section and
                //     cascades into .rela.dyn addends and .text address literals —
                //     ~37 KB of diff from 12 strings.
                //   --build-id=none  drops the GNU build-id note, which the NDK
                //     derives from something path-sensitive: libespeak-ng.so was
                //     otherwise byte-identical across two checkouts and still
                //     differed in exactly those 20 bytes.
                // Verified 2026-08-09 by building the same commit from two paths
                // and comparing every APK zip entry.
                val prefixMapRoot = rootProject.layout.projectDirectory.asFile.absolutePath
                cFlags += listOf("-ffile-prefix-map=$prefixMapRoot=.")
                cppFlags += listOf("-ffile-prefix-map=$prefixMapRoot=.")
                // 16 KB page-size compliance (required by Google Play for apps
                // targeting SDK 35+ submitted/updated after 2025-11-01). NDK
                // 26.3 (r26) does NOT align to 16 KB by default — that only
                // landed in r28 — so we force it via the linker. Affects this
                // project's JNI libs (espeak-jni, openjtalk-jni, espeak-ng).
                // Verify with `readelf -lW` → LOAD segments at 0x4000.
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384 -Wl,--build-id=none",
                    "-DCMAKE_EXE_LINKER_FLAGS=-Wl,--build-id=none",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    ndkVersion = "26.3.11579264"

    // Two distribution flavors sharing one applicationId, signing config and
    // feature set. Every feature is free in both — the Pro paywall was removed
    // in 1.0.0-beta.1 (see the internal release notes for why). The split
    // survives for one difference: `src/fdroid/` carries a GitHub Sponsors
    // link in About, and `src/play/` deliberately doesn't, because Google's
    // payments policy is unsettled on out-of-app donation links for a
    // developer who isn't a registered charity.
    flavorDimensions += "distribution"
    productFlavors {
        create("fdroid") { dimension = "distribution" }
        create("play") { dimension = "distribution" }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
        // Dedicated distribution key for the F-Droid/GitHub releases
        // (decided 2026-08-09, internal release notes, R-track): the
        // permanent F-Droid signing identity must not share fate with
        // the Play upload key, which Google can reset. Optional dist*
        // quartet in the same keystore.properties; absent → the fdroid
        // flavor falls back to "release" (or unsigned), which is fine
        // everywhere except a real distribution build.
        if (keystoreProps.getProperty("distStoreFile") != null) {
            create("dist") {
                storeFile = file(keystoreProps.getProperty("distStoreFile"))
                storePassword = keystoreProps.getProperty("distStorePassword")
                keyAlias = keystoreProps.getProperty("distKeyAlias")
                keyPassword = keystoreProps.getProperty("distKeyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
            // Emulator testing: debug builds also carry x86_64 (espeak-ng
            // builds from source, ORT ships x86_64 in its AAR). Release
            // keeps the arm-only filter from defaultConfig.
            ndk { abiFilters += "x86_64" }
        }
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Reproducible builds: AGP embeds META-INF/version-control-info
            // whose content depends on the checkout's shape (git worktrees
            // yield NO_VALID_GIT_FOUND, real clones the revision) — the one
            // entry that differed between an fdroid-build and a host build
            // of the same commit. Omit it entirely.
            vcsInfo { include = false }
            signingConfig = signingConfigs.findByName("release")
            // On-device R8 smoke testing: `-PsmokeRelease` builds this same
            // minified release variant but installable side-by-side as
            // app.marmalade.tts.rc, signed with the debug key so adb can
            // install it without keystore.properties. Never distribute a
            // smokeRelease artifact.
            if (project.hasProperty("smokeRelease")) {
                applicationIdSuffix = ".rc"
                signingConfig = signingConfigs.getByName("debug")
                // The emulator's ABI too, for the network smoke test
                // (scripts/release-smoke/network-smoke.py, #127).
                ndk { abiFilters += "x86_64" }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api"
        )
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        // Shipped UI languages (keep in sync with res/xml/locales_config.xml).
        // Also strips unused locales from library resources.
        localeFilters += listOf("en", "es", "fr", "hi", "it", "ja", "pt-rBR", "zh-rCN")
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
        // Pick the first copy if two dependencies ever bundle the same ORT
        // native lib (harmless with the single onnxruntime-android dep).
        jniLibs {
            pickFirsts += "lib/*/libonnxruntime.so"
            pickFirsts += "lib/*/libonnxruntime4j_jni.so"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric tests resolve real string resources (e.g. the engine
        // catalog's license disclosures), which needs the merged resources
        // on the unit-test classpath.
        unitTests.isIncludeAndroidResources = true
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Force transitive dependencies to versions available in the offline Gradle cache.
configurations.all {
    resolutionStrategy {
        force("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
        force("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
        force("androidx.lifecycle:lifecycle-livedata:2.8.7")
        force("androidx.lifecycle:lifecycle-livedata-core:2.8.7")
        force("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
        force("androidx.fragment:fragment:1.5.4")
        force("androidx.appcompat:appcompat:1.7.0")
        force("androidx.core:core:1.15.0")
        force("androidx.core:core-ktx:1.15.0")
        force("org.jetbrains.kotlin:kotlin-stdlib:2.1.0")
        force("com.google.guava:guava:33.0.0-jre")
        force("com.google.devtools.ksp:symbol-processing-api:2.1.0-1.0.29")
    }
}

// The fdroid release variant signs with the dedicated distribution key
// when one is configured (see the signingConfigs comment). Variant API
// because signingConfig set on a buildType can't differ per flavor.
// smokeRelease keeps its debug-key override — never ship that variant.
androidComponents {
    onVariants(selector().withFlavor("distribution" to "fdroid").withBuildType("release")) { variant ->
        // Single line on purpose: F-Droid's remove_signing_keys() strips
        // gradle lines matching `android.signingConfigs.` with no `{` on
        // the line. A multi-line form leaves a dangling reference behind
        // and the stripped script no longer compiles on their builder.
        if (!project.hasProperty("smokeRelease")) {
            android.signingConfigs.findByName("dist")?.let { variant.signingConfig.setConfig(it) }
        }
    }
}

// Reproducible builds (#90): AGP's compiled ART baseline profile
// (assets/dexopt/baseline.prof and .profm) is not deterministic; it changes
// with the build machine's core count. F-Droid's build of 1.3.0 failed its
// byte comparison on exactly those two entries
// (https://f-droid.org/repo/app.marmalade.tts_10030000.log.gz). Disabling the
// profile tasks drops both files from the fdroid release APK. The cost: ART
// compiles the app's hot code from on-device profiling instead, so the first
// launches after an install or update are a little slower. Play keeps its
// profile (the AAB isn't byte-compared).
tasks.matching { it.name.contains("FdroidRelease") && it.name.contains("ArtProfile") }
    .configureEach { enabled = false }

dependencies {
    // Core Android
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    // Compose
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Hilt DI
    implementation("com.google.dagger:hilt-android:2.54")
    ksp("com.google.dagger:hilt-android-compiler:2.54")

    // Room
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // DataStore (Preferences)
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Microsoft onnxruntime-android (MIT). The inference runtime for every
    // shipping engine — Kokoro Direct, Kitten Direct, and Pocket each run
    // their ONNX graphs directly on ORT (no sherpa-onnx wrapper).
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.26.0")

    // Media session (lock-screen + BT transport controls in MarmaladeSynthService).
    // Provides MediaSessionCompat / PlaybackStateCompat / MediaButtonReceiver.
    implementation("androidx.media:media:1.7.0")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Engine bundle extraction (tar.bz2). EngineInstaller streams the
    // single-archive engine download through BZip2CompressorInputStream
    // + TarArchiveInputStream. Apache-2.0.
    implementation("org.apache.commons:commons-compress:1.27.1")

    // Reader mode: article extraction (Apache-2.0; JitPack-only artifact).
    implementation("com.github.dankito:Readability4J:1.0.8")
    // Force-upgrade Readability4J's transitive jsoup 1.11.2 (CVE-2021-37714).
    implementation("org.jsoup:jsoup:1.23.2")

    // Testing — JVM
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("androidx.room:room-testing:$roomVersion")
    testImplementation("org.robolectric:robolectric:4.13")
    // Provides ApplicationProvider — used by Robolectric tests (Room DAO + TTS service).
    testImplementation("androidx.test:core:1.5.0")

    // Testing — Instrumented
    // Requested 1.2.1; 1.1.5 is the latest version in the offline Gradle cache.
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    // Requested 1.6.2; 1.5.0 is the latest version in the offline Gradle cache.
    androidTestImplementation("androidx.test:runner:1.5.0")
    androidTestImplementation("androidx.test:rules:1.6.1")
}

tasks.withType<Test>().configureEach {
    useJUnit()
    // Robolectric makes ~200 robolectric-* dirs per run in java.io.tmpdir and
    // deletes them in a shutdown hook capped at 10 s. A test JVM that is
    // killed or starved leaves them all behind, and on marmalade /tmp is a
    // small tmpfs shared by every session (#47). Keep them in this task's
    // build/tmp dir instead, and sweep any a previous run left.
    systemProperty("java.io.tmpdir", temporaryDir.absolutePath)
    doFirst {
        temporaryDir.listFiles { f -> f.name.startsWith("robolectric-") }
            ?.forEach { it.deleteRecursively() }
    }
    // DependencyDenylistTest reads the lockfile (#127): a changed lockfile reruns it.
    inputs.file("gradle.lockfile").withPathSensitivity(PathSensitivity.RELATIVE)
}

// -----------------------------------------------------------------------------
// Shared espeak-ng-data — build-time generation (FULL language set).
//
// espeak is one process-global instance behind every engine, and it takes
// exactly one data path — so the app ships ONE full espeak-ng-data (every
// language dict, ~19 MB) at an app-level asset path, seeded once to filesDir
// by SharedEspeakData and used by every espeak engine (Kokoro's es/fr/hi/it/pt
// voices, Kitten's en, and any alias phonemization-language override).
// Per-bundle espeak data is ignored legacy. The GPL data is NOT committed —
// it's compiled here from the pinned third_party/espeak-ng submodule by
// tools/espeak-hostgen, exactly the way libespeak-ng.so is compiled-in but
// never committed. The repo stays espeak-free; the APK is already GPL via the
// linked .so, so the espeak *data* changes nothing license-wise.
//
// Output lands in build/generated/espeakAssets/ (gitignored) and is merged
// into the APK assets. Offline + F-Droid-reproducible: the host CMake
// deliberately avoids the submodule's deps.cmake (which network-fetches
// libsonic). See tools/espeak-hostgen/CMakeLists.txt.
// -----------------------------------------------------------------------------
run {
    val hostgenSrc = rootProject.file("tools/espeak-hostgen")
    val submodule = rootProject.file("third_party/espeak-ng")
    val cmakeBuildDir = layout.buildDirectory.dir("espeak-hostgen")
    val seedAssetsDir = layout.buildDirectory.dir("generated/espeakAssets")
    val bakedEngineRel = "espeak/espeak-ng-data"

    val generateEspeakData = tasks.register("generateEspeakData") {
        group = "build"
        description = "Compile the full espeak-ng-data set from the espeak-ng submodule for the app-level shared phonemizer data."
        // Incrementality: rerun only when the generator or the espeak sources change.
        inputs.dir(hostgenSrc).withPropertyName("hostgen")
        inputs.dir(File(submodule, "dictsource")).withPropertyName("dictsource")
        inputs.dir(File(submodule, "phsource")).withPropertyName("phsource")
        inputs.dir(File(submodule, "espeak-ng-data")).withPropertyName("dataSrc")
        val outDir = seedAssetsDir.get().dir(bakedEngineRel).asFile
        outputs.dir(outDir).withPropertyName("espeakData")
        doLast {
            if (!File(submodule, "src/libespeak-ng/CMakeLists.txt").exists()) {
                throw GradleException(
                    "espeak-ng submodule missing at $submodule — run: git submodule update --init",
                )
            }
            val buildDir = cmakeBuildDir.get().asFile.apply { mkdirs() }
            // Prefer the SDK's own cmake (same version externalNativeBuild pins):
            // a bare PATH `cmake` doesn't exist on minimal build hosts like the
            // F-Droid buildserver, where only the SDK package is guaranteed.
            val sdkCmake = android.sdkDirectory.resolve("cmake/3.22.1/bin/cmake")
            val cmakeBin = if (sdkCmake.isFile) sdkCmake.absolutePath else "cmake"
            exec {
                commandLine(
                    cmakeBin, "-S", hostgenSrc.absolutePath, "-B", buildDir.absolutePath,
                    "-DCMAKE_BUILD_TYPE=Release",
                )
            }
            // Dict compiles share one dictsource working dir, so the espeakdata
            // target must run single-job: parallel dict jobs race on that dir
            // and make the output byte-order depend on host core count —
            // poison for F-Droid reproducible-build verification.
            exec {
                commandLine(
                    cmakeBin, "--build", buildDir.absolutePath, "--target", "espeakdata",
                    "-j", "1",
                )
            }
            val generated = File(buildDir, "espeak-ng-data")
            // Every language Kokoro actually feeds through espeak, plus a
            // couple of sentinels (de/ru) that only exist when the full
            // dict loop ran — a silently-trimmed set must fail the build,
            // not ship an English-only APK again.
            val requiredDicts = listOf(
                "en_dict", "es_dict", "fr_dict", "hi_dict", "it_dict",
                "pt_dict", "de_dict", "ru_dict",
            )
            val missing = requiredDicts.filterNot { File(generated, it).exists() }
            if (missing.isNotEmpty()) {
                throw GradleException("espeak data generation incomplete at $generated — missing: $missing")
            }
            outDir.parentFile.mkdirs()
            if (outDir.exists()) outDir.deleteRecursively()
            copy {
                from(generated)
                into(outDir)
            }
            // Pre-1.0 this task emitted an English-only tree under the Kitten
            // seed path. A stale build dir would keep shipping it alongside
            // the shared tree — purge it so incremental builds self-heal.
            File(seedAssetsDir.get().asFile, "engines-seed").deleteRecursively()
        }
    }

    // The generated dir is an extra assets source root; AGP unions it with
    // src/main/assets (disjoint paths: espeak/ is generated here and never
    // committed there, so no collision).
    android.sourceSets.getByName("main").assets.srcDir(seedAssetsDir)

    // Every flavor×buildType's asset merge must wait for generation.
    tasks.withType<com.android.build.gradle.tasks.MergeSourceSetFolders>().configureEach {
        dependsOn(generateEspeakData)
    }
    // Lint reads the asset source roots too, so its model/analysis tasks consume
    // this task's output. Without the edge, `assembleFdroidRelease` fails
    // Gradle's implicit-dependency validation before it ever reaches packaging.
    // Matched by name rather than by type: the task class
    // (com.android.build.gradle.internal.lint.LintModelWriterTask) is AGP-internal.
    tasks.matching { it.name.contains("lint", ignoreCase = true) }.configureEach {
        dependsOn(generateEspeakData)
    }
}

// -----------------------------------------------------------------------------
// In-app privacy policy
// -----------------------------------------------------------------------------
// The canonical policy is the repo-root PRIVACY.md. It's copied into the APK
// assets at build (build/generated/privacyAssets/PRIVACY.md, gitignored under
// build/) and rendered by PrivacyPolicyScreen — one source of truth, no
// committed duplicate to drift. full_description.txt promises this in-app policy.
run {
    val privacyAssetsDir = layout.buildDirectory.dir("generated/privacyAssets")
    val copyPrivacyPolicy = tasks.register<Copy>("copyPrivacyPolicy") {
        group = "build"
        description = "Bundle the canonical repo-root PRIVACY.md into app assets for the in-app privacy screen."
        from(rootProject.file("PRIVACY.md"))
        into(privacyAssetsDir)
    }
    android.sourceSets.getByName("main").assets.srcDir(privacyAssetsDir)
    tasks.withType<com.android.build.gradle.tasks.MergeSourceSetFolders>().configureEach {
        dependsOn(copyPrivacyPolicy)
    }
    // Same implicit-dependency problem as generateEspeakData above.
    tasks.matching { it.name.contains("lint", ignoreCase = true) }.configureEach {
        dependsOn(copyPrivacyPolicy)
    }
}

// -----------------------------------------------------------------------------
// Telemetry guards: no tracking or telemetry in any APK or AAB (#126, #127)
// -----------------------------------------------------------------------------
// From 1.29 on, Microsoft's onnxruntime-android AAR declares a ContentProvider
// (ai.onnxruntime.TelemetryInitializer) that starts a 1DS telemetry client at
// every app launch, merges ACCESS_NETWORK_STATE, and its libonnxruntime.so
// posts device and model-load events to mobile.events.data.microsoft.com.
// PRIVACY.md promises no telemetry, so ORT stays at 1.28 or lower (REPO-MAP,
// "Engines"). The guards below make a version bump, or any other library that
// brings telemetry, analytics or ads, fail the build instead of shipping.
// They only read build outputs; the APK is unchanged.
//
// check<Variant>TelemetryManifest fails the variant's APK, AAB and unit tests
// (so the merge gate) when its merged manifest has the provider, its
// authority, or ACCESS_NETWORK_STATE, which nothing else we use asks for.
abstract class TelemetryManifestGuard : DefaultTask() {
    @get:InputFile
    abstract val manifest: RegularFileProperty

    @TaskAction
    fun scan() {
        val text = manifest.get().asFile.readText()
        val hits = listOf(
            "onnxruntime_telemetry_initializer",
            "ai.onnxruntime.TelemetryInitializer",
            "android.permission.ACCESS_NETWORK_STATE",
        ).filter { it in text }
        if (hits.isNotEmpty()) {
            throw GradleException(
                "Telemetry entries in the merged manifest ${manifest.get().asFile} (see #126, REPO-MAP " +
                    "\"Engines\"): " + hits.joinToString(", "),
            )
        }
    }
}

// check<Variant>ManifestAllowlist (#127) fails the variant's APK, AAB and unit
// tests when its merged manifest has a permission or an auto-start component
// (provider, receiver, service, androidx.startup initializer) that
// app/manifest-allowlist.txt doesn't list for that variant, or when the list
// names one the manifest no longer has. A library that adds a component under
// any name, the way ORT's telemetry gets in, stops here until someone reads it
// and adds the line. Activities aren't listed: nothing starts them on its own.
abstract class ManifestAllowlistGuard : DefaultTask() {
    @get:InputFile
    abstract val manifest: RegularFileProperty

    @get:InputFile
    abstract val allowlist: RegularFileProperty

    /** A permission named after it is written ${applicationId}.… in the list (.debug and .rc builds differ). */
    @get:Input
    abstract val applicationId: Property<String>

    /** The variant's name, build type and flavor: the selectors that make a line hold for it. */
    @get:Input
    abstract val variantNames: SetProperty<String>

    /** Every variant, build type and flavor name: anything else in a selector is a typo. */
    @get:Input
    abstract val knownSelectors: SetProperty<String>

    @TaskAction
    fun verify() {
        val listFile = allowlist.get().asFile
        val problems = mismatches(manifest.get().asFile, listFile, applicationId.get(), variantNames.get(), knownSelectors.get())
        if (problems.isNotEmpty()) {
            throw GradleException(
                buildString {
                    append("The merged manifest ${manifest.get().asFile} doesn't match $listFile (see #127):")
                    problems.forEach { append("\n  $it") }
                    append("\nA new permission or auto-start component needs a reason to exist (no telemetry, ")
                    append("PRIVACY.md); once it has one, add its line to $listFile. Remove lines the app no longer has.")
                },
            )
        }
    }

    companion object {
        /** "not on the list: …" and "on the list, not in the manifest: …" lines; checkNoTrackingGuards tests it. */
        fun mismatches(manifest: File, listFile: File, appId: String, names: Set<String>, knownSelectors: Set<String>): List<String> {
            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
            val found = sortedSetOf<String>()
            fun add(kind: String, name: String) {
                val listed = if (kind.endsWith("permission") && name.startsWith("$appId.")) "\${applicationId}" + name.removePrefix(appId) else name
                found += "$kind $listed"
            }
            for (tag in listOf("uses-permission", "uses-permission-sdk-23", "permission", "provider", "receiver", "service")) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val name = (nodes.item(i) as org.w3c.dom.Element).getAttribute("android:name")
                    add(if (tag == "uses-permission-sdk-23") "uses-permission" else tag, name)
                }
            }
            val meta = doc.getElementsByTagName("meta-data")
            for (i in 0 until meta.length) {
                val e = meta.item(i) as org.w3c.dom.Element
                if (e.getAttribute("android:value") == "androidx.startup") add("startup", e.getAttribute("android:name"))
            }

            // "<kind> <name> [selector ...]": with selectors, the line holds only for a variant,
            // build type or flavor named there.
            val allowed = listFile.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
                .map { it.split(Regex("\\s+")) }
                .onEach { if (it.size < 2) throw GradleException("$listFile: \"${it.joinToString(" ")}\" is not \"<kind> <name> [selector ...]\"") }
                .onEach { line ->
                    val unknown = line.drop(2) - knownSelectors
                    if (unknown.isNotEmpty()) throw GradleException("$listFile: \"${line.joinToString(" ")}\": no variant, build type or flavor is called ${unknown.joinToString(", ")}")
                }
                .filter { it.size == 2 || it.drop(2).any { s -> s in names } }
                .map { "${it[0]} ${it[1]}" }.toSortedSet()
            return (found - allowed).map { "not on the list: $it" } + (allowed - found).map { "on the list, not in the manifest: $it" }
        }
    }
}

// check<Variant>ApkContents and check<Variant>BundleContents (#127) fail
// assemble<Variant>, install<Variant> and bundle<Variant> when any entry of the
// APK or AAB (native libraries, dex, assets, resources, the manifest; not the
// signature, AGP's encrypted dependency blob, or our privacy policy and licence
// texts, which may name what we don't use) carries an endpoint or a package
// name of ONNX Runtime's telemetry client or of a common analytics, crash-
// reporting or ad SDK. Endpoints matter as much as package names: R8 can rename
// an SDK's packages in a release build, its hosts survive. The match is
// case-insensitive, '/' reads as '.' (dex names classes Lcom/foo/Bar;, the
// manifest com.foo.Bar), and NUL bytes are dropped from binary XML, the
// resource table and an AAB's protobuf files, so UTF-16 strings match too. The
// list follows marmalade-stt-android's PackagedBytesGuard (its #145) plus the
// ad SDKs. app/src/test/.../deps/DependencyDenylistTest.kt checks the lockfile
// for the same SDKs on every unit test run; this is the backstop on the bytes
// that ship. The #126 audit found none of these in any release.
abstract class PackagedBytesGuard : DefaultTask() {
    /** A directory of APKs (SingleArtifact.APK), or an AAB file. */
    @get:InputFiles
    abstract val archives: ConfigurableFileCollection

    /** What was scanned; also lets Gradle skip an unchanged archive. */
    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun scan() {
        val files = archives.files.flatMap { f -> if (f.isDirectory) f.walk().filter { it.extension == "apk" }.toList() else listOf(f) }
        if (files.isEmpty()) throw GradleException("No APK or AAB found in ${archives.files}")
        val summary = mutableListOf<String>()
        val hits = scan(files, summary)
        if (hits.isNotEmpty()) {
            throw GradleException(
                "Telemetry, analytics or ad SDK strings in the packaged app (see #127, REPO-MAP \"Engines\"):\n" +
                    hits.joinToString("\n"),
            )
        }
        report.get().asFile.writeText(summary.joinToString("\n", postfix = "\n"))
        logger.lifecycle("Packaged-bytes guard: no telemetry, analytics or ad SDK strings in ${summary.joinToString("; ")}.")
    }

    companion object {
        /** The hits in [files] (APKs or AABs), one line each; [summary] gets a line per file scanned. checkNoTrackingGuards tests it. */
        fun scan(files: List<File>, summary: MutableList<String>): List<String> {
            // Lowercase, with '/' written as '.'. A host needs no letter, digit, '_' or '-' right after it, so a
            // package such as audio/amplitude/compressor doesn't read as amplitude.com. Nothing is required before
            // a hit: dex, protobuf and binary XML put a length byte there, which can be any character.
            val hosts = listOf(
                // ONNX Runtime 1.29+ (#126): its 1DS endpoint.
                "events.data.microsoft.com", "vortex.data.microsoft.com",
                "app-measurement.com", "firebaselogging-pa.googleapis.com", "firebaselogging.googleapis.com",
                "crashlytics.com", "crashlyticsreports-pa.googleapis.com", "google-analytics.com", "googletagmanager.com",
                "doubleclick.net", "googlesyndication.com", "googleadservices.com", "sentry.io", "in.appcenter.ms",
                "api.mixpanel.com", "amplitude.com", "bugsnag.com", "datadoghq.com", "newrelic.com", "flurry.com",
                "appsflyer.com", "app.adjust.com", "api.segment.io", "api2.branch.io", "onesignal.com",
                "graph.facebook.com", "applovin.com", "unityads.unity3d.com", "supersonicads.com", "instabug.com",
                "appmetrica.yandex.net", "mc.yandex.ru",
            )
            val names = listOf(
                // ONNX Runtime 1.29+ (#126): its auto-start provider's authority and package.
                "onnxruntime_telemetry_initializer", "ai.onnxruntime.telemetry",
                "com.google.firebase.", "com.google.android.gms.measurement", "com.google.android.gms.ads.",
                "com.google.android.gms.analytics.", "com.google.ads.", "com.google.android.datatransport.",
                "io.sentry.", "com.bugsnag.", "com.microsoft.appcenter.", "io.opentelemetry.", "com.segment.analytics",
                "com.newrelic.", "com.datadog.", "com.instabug.", "com.flurry.", "com.appsflyer.", "com.adjust.sdk.",
                "io.branch.referral.", "com.mixpanel.", "com.amplitude.", "com.onesignal.", "com.facebook.ads.",
                "com.facebook.appevents.", "com.applovin.", "com.unity3d.ads.", "com.unity3d.services.",
                "com.ironsource.", "com.vungle.", "com.chartboost.", "com.inmobi.", "com.mbridge.",
                "com.bytedance.sdk.openadsdk.", "com.yandex.mobile.ads.", "com.yandex.metrica.", "io.appmetrica.",
                "com.huawei.hms.analytics.", "com.huawei.hms.ads.", "com.kochava.", "ly.count.android.sdk.", "org.acra.",
                "com.startapp.", "com.mopub.", "com.microsoft.clarity.",
            )
            fun word(c: Char?) = c != null && (c.isLetterOrDigit() || c == '_' || c == '-')
            fun find(text: String, pattern: String, host: Boolean): Int {
                var at = text.indexOf(pattern)
                while (at >= 0 && host && word(text.getOrNull(at + pattern.length))) at = text.indexOf(pattern, at + 1)
                return at
            }
            val denied = hosts.map { it to true } + names.map { it to false }
            val hits = mutableListOf<String>()
            for (file in files) {
                val seen = mutableMapOf("so" to 0, "dex" to 0, "assets" to 0, "manifest" to 0)
                var scanned = 0
                ZipFile(file).use { zip ->
                    for (entry in zip.entries().asSequence()) {
                        val name = entry.name
                        if (entry.isDirectory || name.startsWith("META-INF/") || name.startsWith("BUNDLE-METADATA/")) continue
                        // Our own prose may name what we don't use: the privacy policy, licence texts.
                        val asset = name.removePrefix("base/")
                        if (asset == "assets/PRIVACY.md" || asset.startsWith("assets/licenses/")) continue
                        when {
                            name.endsWith(".so") -> "so"
                            name.endsWith(".dex") -> "dex"
                            name.startsWith("assets/") || name.startsWith("base/assets/") -> "assets"
                            name == "AndroidManifest.xml" || name == "base/manifest/AndroidManifest.xml" -> "manifest"
                            else -> null
                        }?.let { seen[it] = seen.getValue(it) + 1 }
                        scanned++
                        var bytes = zip.getInputStream(entry).use { it.readBytes() }
                        if (name.endsWith(".xml") || name.endsWith(".arsc") || name.endsWith(".pb")) {
                            bytes = bytes.filter { it != 0.toByte() }.toByteArray()
                        }
                        // ISO-8859-1 maps every byte to one char, so this searches the raw bytes.
                        val text = String(bytes, Charsets.ISO_8859_1).lowercase().replace('/', '.')
                        for ((pattern, host) in denied) {
                            val at = find(text, pattern, host)
                            if (at < 0) continue
                            val context = text.substring(maxOf(0, at - 20), minOf(text.length, at + pattern.length + 20))
                                .replace(Regex("[^\\x20-\\x7e]"), ".")
                            hits += "${file.name}!$name: $pattern in \"$context\""
                        }
                    }
                }
                // A layout change must not leave the scan with nothing to read.
                val missing = seen.filterValues { it == 0 }.keys
                if (missing.isNotEmpty()) throw GradleException("${file.name}: no ${missing.joinToString("/")} entries to scan")
                summary += "${file.name}: $scanned entries ($seen)"
            }
            return hits
        }
    }
}

// checkNoTrackingGuards (#149) runs the packaged-bytes scan and the manifest
// allowlist on small crafted APKs, AABs and manifests: each case is something
// the guards must catch, or must let through, and says why. Every unit test
// run depends on it, so a change that stops a guard catching something fails
// the merge gate instead of passing silently. It writes nothing outside its
// own build directories.
abstract class NoTrackingGuardsSelfTest : DefaultTask() {
    /** The cases that ran; also lets Gradle skip it until this script changes. */
    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun run() {
        val dir = temporaryDir.apply { deleteRecursively(); mkdirs() }
        var made = 0
        fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)
        fun utf16(s: String) = s.toByteArray(Charsets.UTF_16LE)
        fun zipBytes(entries: Map<String, ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                for ((name, data) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
            }
            return out.toByteArray()
        }
        fun archive(extension: String, base: Map<String, ByteArray>, extra: Array<out Pair<String, ByteArray>>) =
            File(dir, "case${made++}.$extension").apply { writeBytes(zipBytes(base + extra)) }
        // The entries every APK and AAB has; the scan fails an archive without them.
        fun apk(vararg extra: Pair<String, ByteArray>) = archive(
            "apk",
            mapOf(
                "AndroidManifest.xml" to utf16("manifest\u0000app.marmalade.tts\u0000"),
                "classes.dex" to bytes("dex\n035\u0000\u0010Lapp/marmalade/Main;\u0000"),
                "lib/arm64-v8a/libapp.so" to bytes("\u007fELF\u0002\u0001\u0001\u0000app_main\u0000"),
                "assets/a.txt" to bytes("hello"),
            ),
            extra,
        )
        fun aab(vararg extra: Pair<String, ByteArray>) = archive(
            "aab",
            mapOf(
                "base/manifest/AndroidManifest.xml" to bytes("\n\u0008manifest\u0012\u0011app.marmalade.tts"),
                "base/dex/classes.dex" to bytes("dex\n035\u0000\u0010Lapp/marmalade/Main;\u0000"),
                "base/lib/arm64-v8a/libapp.so" to bytes("\u007fELF\u0002\u0001\u0001\u0000app_main\u0000"),
                "base/assets/a.txt" to bytes("hello"),
            ),
            extra,
        )
        fun scan(vararg files: File): List<String> =
            try {
                PackagedBytesGuard.scan(files.toList(), mutableListOf())
            } catch (e: GradleException) {
                listOf(e.message.orEmpty())
            }
        fun manifest(application: String, list: String): List<String> {
            val xml = File(dir, "case${made}.xml").apply {
                writeText(
                    """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="app.marmalade.tts">""" +
                        """<uses-permission android:name="android.permission.INTERNET"/>$application</manifest>""",
                )
            }
            val listFile = File(dir, "case${made++}.txt").apply { writeText("uses-permission android.permission.INTERNET\n$list") }
            return ManifestAllowlistGuard.mismatches(xml, listFile, "app.marmalade.tts", setOf("release"), setOf("debug", "release"))
        }

        val results = mutableListOf<String>()
        val wrong = mutableListOf<String>()
        fun caught(case: String, problems: List<String>) {
            results += "caught: $case"
            if (problems.isEmpty()) wrong += "MISSED: $case"
        }
        fun passed(case: String, problems: List<String>) {
            results += "passed: $case"
            if (problems.isNotEmpty()) wrong += "FALSE POSITIVE: $case\n    " + problems.joinToString("\n    ")
        }

        passed("a clean APK", scan(apk()))
        passed("a clean AAB", scan(aab()))
        caught("dex: a class of a denied SDK", scan(apk("classes2.dex" to bytes("dex\n035\u0000\u001fLcom/google/firebase/Analytics;\u0000"))))
        passed(
            "dex: a host followed by a word character is another name (audio/amplitude/compressor)",
            scan(apk("classes2.dex" to bytes("dex\n035\u0000\u001aLaudio/amplitude/compressor;\u0000"))),
        )
        caught("binary XML: a UTF-16 host followed by NUL", scan(apk("res/xml/a.xml" to utf16("https://sentry.io\u0000"))))
        passed("our privacy policy may name what we don't use", scan(apk("assets/PRIVACY.md" to bytes("No Firebase, no sentry.io, no io.sentry."))))
        passed(
            "a manifest that matches its list",
            manifest("<application><service android:name=\"app.marmalade.tts.S\"/></application>", "service app.marmalade.tts.S"),
        )
        caught(
            "manifest: an unlisted provider",
            manifest("<application><provider android:name=\"com.example.Init\"/></application>", ""),
        )

        if (wrong.isNotEmpty()) {
            throw GradleException("The no-tracking guards' self-test failed (#149):\n" + wrong.joinToString("\n"))
        }
        report.get().asFile.writeText(results.joinToString("\n", postfix = "\n"))
        logger.lifecycle("No-tracking guards' self-test: ${results.size} cases as expected.")
    }
}

val noTrackingGuardsSelfTest = tasks.register<NoTrackingGuardsSelfTest>("checkNoTrackingGuards") {
    group = "verification"
    description = "Run the packaged-bytes and manifest-allowlist guards on crafted archives and manifests."
    report.set(layout.buildDirectory.file("reports/packaged-bytes/self-test.txt"))
}
tasks.matching { it.name.startsWith("test") && it.name.endsWith("UnitTest") }.configureEach { dependsOn(noTrackingGuardsSelfTest) }

androidComponents {
    onVariants { variant ->
        val cap = variant.name.replaceFirstChar { it.uppercase() }
        val manifestGuard = tasks.register<TelemetryManifestGuard>("check${cap}TelemetryManifest") {
            group = "verification"
            description = "Fail if the ${variant.name} merged manifest has ONNX Runtime's telemetry provider or ACCESS_NETWORK_STATE."
            manifest.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.MERGED_MANIFEST))
        }
        val allowlistGuard = tasks.register<ManifestAllowlistGuard>("check${cap}ManifestAllowlist") {
            group = "verification"
            description = "Fail if the ${variant.name} merged manifest has a permission or auto-start component off app/manifest-allowlist.txt."
            manifest.set(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.MERGED_MANIFEST))
            allowlist.set(layout.projectDirectory.file("manifest-allowlist.txt"))
            applicationId.set(variant.applicationId)
            variantNames.set(listOfNotNull(variant.name, variant.buildType, variant.flavorName).filter { it.isNotEmpty() })
            val buildTypes = android.buildTypes.names
            val flavors = android.productFlavors.names
            knownSelectors.set(buildTypes + flavors + flavors.flatMap { f -> buildTypes.map { f + it.replaceFirstChar(Char::uppercase) } })
        }
        tasks.matching { it.name in setOf("assemble$cap", "bundle$cap", "test${cap}UnitTest") }
            .configureEach { dependsOn(manifestGuard, allowlistGuard) }
        // dependsOn, not finalizedBy: nothing counts as built or gets installed before its scan passed.
        val apkGuard = tasks.register<PackagedBytesGuard>("check${cap}ApkContents") {
            group = "verification"
            description = "Fail if the ${variant.name} APK carries telemetry, analytics or ad SDK strings."
            archives.from(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK))
            report.set(layout.buildDirectory.file("reports/packaged-bytes/${variant.name}-apk.txt"))
        }
        tasks.matching { it.name in setOf("assemble$cap", "install$cap") }.configureEach { dependsOn(apkGuard) }
        val bundleGuard = tasks.register<PackagedBytesGuard>("check${cap}BundleContents") {
            group = "verification"
            description = "Fail if the ${variant.name} AAB carries telemetry, analytics or ad SDK strings."
            archives.from(variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.BUNDLE))
            report.set(layout.buildDirectory.file("reports/packaged-bytes/${variant.name}-aab.txt"))
        }
        tasks.matching { it.name == "bundle$cap" }.configureEach { dependsOn(bundleGuard) }
    }
}
