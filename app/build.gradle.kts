import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.time.Duration
import java.util.zip.ZipFile

// Empty strings count as unset. When the new name and a legacy name are set to different values, fail.
fun envOrLegacy(name: String, vararg legacy: String): String? {
    val new = System.getenv(name)?.takeIf { it.isNotEmpty() }
    val old = legacy.firstNotNullOfOrNull { System.getenv(it)?.takeIf { v -> v.isNotEmpty() } }
    if (new != null && old != null && new != old) {
        throw GradleException("$name and a legacy name (${legacy.joinToString()}) are both set to different values; remove the legacy one")
    }
    return new ?: old
}

// One place for the on phone polishing runtime version: the dependency and BuildConfig.LITERTLM_VERSION both read it.
// Design onphone-polishing section 1: pinned exactly; a bump is its own PR and repeats the network check.
val litertlmVersion = "0.19.1"

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.mikepenz.aboutlibraries.plugin")
}

// Release signing inputs. A keystore that is set but unusable must fail the release build, never fall back to unsigned.
val releaseKeystorePath: String? = envOrLegacy("BABBLESCRIBE_KEYSTORE", "BABBLEFLOW_KEYSTORE", "MURMUR_KEYSTORE") // brand-legacy
val releaseKeystorePassword: String? = envOrLegacy("BABBLESCRIBE_KEYSTORE_PASSWORD", "BABBLEFLOW_KEYSTORE_PASSWORD", "MURMUR_KEYSTORE_PASSWORD") // brand-legacy
val releaseKeyAlias: String = envOrLegacy("BABBLESCRIBE_KEY_ALIAS", "BABBLEFLOW_KEY_ALIAS") ?: "murmur" // brand-legacy: alias inside the existing release keystore

android {
    namespace = "dev.sudharsana.babbleflow" // brand-legacy: the Kotlin package keeps its name
    // Android 17 (API 37); minor release 37.2 is the newest stable platform.
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    // Test seams are marked @VisibleForTesting; app code reaching one fails the build.
    lint { error += "VisibleForTests" }

    defaultConfig {
        applicationId = "dev.sudharsana.babblescribe"
        minSdk = 30
        targetSdk = 37
        testInstrumentationRunner = "dev.sudharsana.babbleflow.TranscriptWindowScrollTestRunner"
        versionCode = 63
        versionName = "0.34.0"
        buildConfigField("boolean", "OWNER_BACKUP_VALIDATION", "false")
        buildConfigField("String", "LITERTLM_VERSION", "\"$litertlmVersion\"")

        ndk { abiFilters += "arm64-v8a" }
    }

    // `oss` is the GitHub APK and the default. `play` is the Google Play build. Both share the applicationId, the
    // release key and the versionCode, so they update each other. versionName is identical: Play shows it to users.
    // Every flavor must ship its own src/<flavor>/res/xml/network_security_config.xml (the manifest names it).
    flavorDimensions += "distribution"
    productFlavors {
        create("oss") {
            dimension = "distribution"
            isDefault = true
            buildConfigField("boolean", "ALLOW_PLAIN_HTTP", "true")
            buildConfigField("boolean", "PERSONAL_VOICE", "true")
        }
        create("play") {
            dimension = "distribution"
            // ADR-007: the Data safety form answers "encrypted in transit: Yes", and personal voice is hidden for the closed test.
            buildConfigField("boolean", "ALLOW_PLAIN_HTTP", "false")
            buildConfigField("boolean", "PERSONAL_VOICE", "false")
        }
    }

    signingConfigs {
        if (!releaseKeystorePath.isNullOrBlank() && !releaseKeystorePassword.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                this.keyPassword = releaseKeystorePassword
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Measurement build for the on phone polishing spike (design onphone-polishing, PR 3): debuggable, debug key, installs next to the
        // release app. Only the oss flavor has it, it is never part of a release output, and no CI release step builds it.
        create("spike") {
            initWith(getByName("debug"))
            matchingFallbacks += listOf("debug")
            applicationIdSuffix = ".spike"
            versionNameSuffix = "-spike"
        }
        create("ownerValidation") {
            initWith(getByName("release"))
            isDebuggable = false
            matchingFallbacks += listOf("release")
            versionNameSuffix = "-owner-validation"
            buildConfigField("boolean", "OWNER_BACKUP_VALIDATION", "true")
            proguardFiles("proguard-owner-validation.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    // LICENSE, NOTICE and the font licences ship inside the APK so the in-app Licences screen can show them.
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.get().asFile.resolve("generated/legalAssets"))

    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    implementation("com.k2fsa:sherpa-onnx:1.13.8@aar")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.startup:startup-runtime:1.2.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    // The browser panel (Custom Tabs) for Get a key and the policy pages, ADR 0013. 1.9 or later for Auth Tab (guided connect PR 5).
    implementation("androidx.browser:browser:1.10.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("com.mikepenz:aboutlibraries-compose-m3:15.3.0")
    // On phone polishing (design onphone-polishing): Apache 2.0, Google Maven, no permission or component in its manifest, no network
    // symbols in its arm64 library (checked per version, see the design's verification plan). Only LiteRtLocalPolish.kt imports it.
    // 0.19.1 (2026-11-05) is raised before the usual two week window, on the owner's approval, for Conversation.clone() (design onphone-speed, PR S3b0).
    implementation("com.google.ai.edge.litertlm:litertlm-android:$litertlmVersion")

    // ADR-008 (Google account backup). Play flavor only: scripts/check_flavor_classpath.py keeps these out of oss and
    // keeps the play classpath inside its Google allowlist.
    // play-services-auth 21.6.0 (2026-05-27) is the newest 21.x; 22.0.0 (2026-08-25) is a major bump left for a later PR.
    "playImplementation"("com.google.android.gms:play-services-auth:21.6.0")
    // bcprov-jdk18on 1.86 (2026-09-11) is the newest release older than two weeks. Argon2id lives in bcprov, so the
    // provider and bcpkix jars are not needed.
    "playImplementation"("org.bouncycastle:bcprov-jdk18on:1.87")
    // zxcvbn4j 1.9.0 (2024-04-06, MIT, no dependencies) estimates how many guesses a backup password takes (ADR-008 section 4).
    "playImplementation"("com.nulab-inc:zxcvbn:1.9.0")
    // Google Play In-App Review (Play flavor only). review 2.0.2 (2024-10-18) is the newest release. Its pom adds core-common and uses play-services-tasks
    // and basement, both already allowed. Its manifest adds no permission, no exported component and no queries; core-common adds one non-exported activity (PlayCoreDialogWrapperActivity), which the manifest allowlist check accepts.
    "playImplementation"("com.google.android.play:review:2.0.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")
    // HTTPS test servers for the play only Drive client (HeldCertificate, HandshakeCertificates).
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.1")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("org.json:json:20240303")
}

val copyLegalAssets by tasks.registering(Copy::class) {
    // The AboutLibraries plugin does not attach its generated resource under AGP 9, so ship its JSON as an asset.
    dependsOn("exportLibraryDefinitions")
    from(layout.buildDirectory.file("generated/aboutLibraries/aboutlibraries.json"))
    from(rootProject.file("LICENSE"), rootProject.file("NOTICE"))
    from(rootProject.file("licenses")) { into("licenses") }
    into(layout.buildDirectory.dir("generated/legalAssets/legal"))
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(copyLegalAssets) }

tasks.withType<Test> {
    // A flaky test in CI printed only its exception class. Print the full stack of every failure so the next flake names its cause.
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
    }
    // ThirdPartyNoticeTest compares the shipped notice with the file inside the resolved litertlm-android AAR, so a version bump without a refresh fails in CI.
    doFirst { systemProperty("litertlm.aar", litertlmAarFile()?.absolutePath ?: "") }
    // OnnxRuntimeNoticeTest reads the ONNX Runtime version out of libonnxruntime.so inside the resolved sherpa-onnx AAR.
    doFirst { systemProperty("sherpa.aar", sherpaAarFile()?.absolutePath ?: "") }
    // Source scan tests read src/main/kotlin, so a change there must rerun them.
    inputs.dir("src/main/kotlin").withPathSensitivity(PathSensitivity.RELATIVE)
    // The suite runs 3 to 4+ minutes on CI runners; 4 minutes timed out on a healthy run.
    // 20 minutes: the shared CI runner is often starved, and a whole-suite run can pass 10.
    timeout.set(Duration.ofMinutes(20))
    // Gradle gives a test worker 512 MB unless told otherwise. The suite (3,000+ Robolectric tests) peaked at 494 MB of heap, and every
    // Robolectric sandbox maps the Android resources natively, which grew the worker to 3 GB of resident memory and then failed with
    // OutOfMemoryError in ShadowArscApkAssets9 (FileMap). A fresh worker every 100 test classes returns that native memory; 1 GB of heap
    // gives the classes in between room. Kept small on purpose: the shared runner also runs other jobs.
    maxHeapSize = "1g"
    forkEvery = 100
    // Maven Central answers 429 to CI runners; Google's mirror of Maven Central (the one settings.gradle.kts trusts) serves the same android-all jars.
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
}

// Runs before any release variant task. Debug builds and tests never look at the keystore.
val verifyReleaseSigning by tasks.registering {
    val path = releaseKeystorePath
    val password = releaseKeystorePassword
    val alias = releaseKeyAlias
    val allowUnsigned = providers.gradleProperty("allowUnsignedRelease").isPresent
    doLast {
        if (path.isNullOrBlank()) {
            if (!allowUnsigned) throw GradleException("BABBLESCRIBE_KEYSTORE is not set, so the release APK would be unsigned. Use scripts/build-release.sh, or pass -PallowUnsignedRelease to build an unsigned APK on purpose.")
            logger.warn("Building an UNSIGNED release APK (-PallowUnsignedRelease). It cannot be installed.")
            return@doLast
        }
        if (password.isNullOrBlank()) throw GradleException("BABBLESCRIBE_KEYSTORE is set but BABBLESCRIBE_KEYSTORE_PASSWORD is empty. Refusing to build an unsigned release.")
        val store = file(path)
        if (!store.isFile) throw GradleException("BABBLESCRIBE_KEYSTORE does not point to a file. Refusing to build an unsigned release.")
        try {
            val keys = KeyStore.getInstance(KeyStore.getDefaultType())
            store.inputStream().use { keys.load(it, password.toCharArray()) }
            if (!keys.containsAlias(alias)) throw GradleException("The keystore has no key alias '$alias'. Set BABBLESCRIBE_KEY_ALIAS. Refusing to build an unsigned release.")
        } catch (e: IOException) {
            throw GradleException("The keystore could not be opened (wrong password or not a keystore). Refusing to build an unsigned release.")
        } catch (e: GeneralSecurityException) {
            throw GradleException("The keystore could not be read: ${e.javaClass.simpleName}. Refusing to build an unsigned release.")
        }
    }
}
tasks.matching { it.name.startsWith("pre") && (it.name.endsWith("ReleaseBuild") || it.name.endsWith("OwnerValidationBuild")) }
    .configureEach { dependsOn(verifyReleaseSigning) }

// scripts/verify-bundle.sh runs bundletool from this classpath. Resolving it through Gradle keeps every jar under
// gradle/verification-metadata.xml, so the release check adds no unpinned download.
// The three forced versions are the ones the Android Gradle plugin already pins in the metadata.
val bundletoolTool: Configuration by configurations.creating {
    isCanBeConsumed = false
    resolutionStrategy.force(
        "com.android.tools.build:aapt2-proto:9.4.1-15978811",
        "com.google.errorprone:error_prone_annotations:2.53.0",
        "com.google.protobuf:protobuf-java:3.25.9",
    )
}
dependencies { bundletoolTool("com.android.tools.build:bundletool:1.18.3") }
tasks.register("printBundletoolClasspath") {
    val files = bundletoolTool
    doLast { println("BUNDLETOOL_CLASSPATH=" + files.files.joinToString(File.pathSeparator)) }
}

// scripts/check_flavor_classpath.py reads this. One line per resolved module: "<flavor>[-debug] <group>:<name>:<version>".
tasks.register("printFlavorClasspaths") {
    val configs = mapOf(
        "oss" to "ossReleaseRuntimeClasspath", "play" to "playReleaseRuntimeClasspath",
        "oss-debug" to "ossDebugRuntimeClasspath", "play-debug" to "playDebugRuntimeClasspath",
    ).mapValues { (_, name) -> configurations.getByName(name) }
    doLast {
        configs.forEach { (flavor, config) ->
            config.incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }
                .map { "${it.group}:${it.name}:${it.version}" }
                .sorted()
                .forEach { println("FLAVOR_MODULE $flavor $it") }
        }
    }
}

// The resolved LiteRT LM AAR file (null when it is not on the classpath); ThirdPartyNoticeTest reads its notice file.
fun litertlmAarFile(): File? =
    configurations.getByName("ossReleaseRuntimeClasspath").resolvedConfiguration.resolvedArtifacts
        .firstOrNull { it.moduleVersion.id.group == "com.google.ai.edge.litertlm" && it.extension == "aar" }?.file

// The resolved sherpa-onnx AAR file (null when it is not on the classpath); OnnxRuntimeNoticeTest reads the ONNX Runtime version out of it.
fun sherpaAarFile(): File? =
    configurations.getByName("ossReleaseRuntimeClasspath").resolvedConfiguration.resolvedArtifacts
        .firstOrNull { it.moduleVersion.id.group == "com.k2fsa" && it.moduleVersion.id.name == "sherpa-onnx" && it.extension == "aar" }?.file

// The LiteRT LM AAR's native libraries, read from the resolved AAR itself. Release builds ship them (on phone polishing is wired); the abiFilters
// above keep only arm64-v8a. scripts/check_litertlm_packaging.py checks the APKs against this list: present for arm64-v8a, no other ABI.
fun litertlmNativeLibNames(): List<String> =
    configurations.getByName("ossReleaseRuntimeClasspath").resolvedConfiguration.resolvedArtifacts
        .filter { it.moduleVersion.id.group == "com.google.ai.edge.litertlm" && it.extension == "aar" }
        .flatMap { artifact -> ZipFile(artifact.file).use { zip -> zip.entries().asSequence().map { it.name }.filter { it.startsWith("jni/") && it.endsWith(".so") }.map { it.substringAfterLast('/') }.toList() } }
        .distinct().sorted()
tasks.register("printLitertlmNativeLibs") {
    doLast { litertlmNativeLibNames().forEach { println("LITERTLM_NATIVE_LIB $it") } }
}

// The spike variant only runs its own harness tests; the rest of the suite is covered by the debug variants (the UI tests there need the
// ui-test-manifest debug dependency, which the spike variant does not carry).
tasks.matching { it.name == "testOssSpikeUnitTest" }.configureEach { (this as Test).filter.includeTestsMatching("*LocalPolish*") }

// The spike build exists for the oss flavor only.
androidComponents.beforeVariants(androidComponents.selector().withBuildType("spike")) { variant ->
    variant.enable = variant.productFlavors.any { (_, flavor) -> flavor == "oss" }
    // The harness tests live in src/testSpike, so this variant needs its JVM test component (run: :app:testOssSpikeUnitTest).
    variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
}

// Only the Google enabled flavor has an owner validation build. Ordinary releases remain unchanged.
androidComponents.beforeVariants(androidComponents.selector().withBuildType("ownerValidation")) { variant ->
    variant.enable = variant.productFlavors.any { (_, flavor) -> flavor == "play" }
}


// Only the JVM test component is needed to check the actual release capability flags.
androidComponents.beforeVariants { variant ->
    if (variant.productFlavors.any { (_, flavor) -> flavor == "play" }) {
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}
