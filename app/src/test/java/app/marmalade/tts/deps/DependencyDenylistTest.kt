package app.marmalade.tts.deps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * No telemetry, analytics or ad library in the dependency graph (#127, #149).
 *
 * Reads app/gradle.lockfile, which pins every resolved dependency of every
 * configuration, so this runs in the merge gate on each change without a
 * build. ONNX Runtime 1.29 and later ship Microsoft's 1DS telemetry client
 * (#126); the rest are telemetry, crash-reporting, analytics and ad SDKs.
 * PRIVACY.md promises none. The packaged-bytes guard in app/build.gradle.kts
 * (check<Variant>ApkContents, check<Variant>BundleContents) is the backstop on
 * the built APKs and AABs. Ported from marmalade-stt-android's test of the
 * same name (its #145), with the ad SDKs added.
 */
class DependencyDenylistTest {

    @Test
    fun lockfileHasNoTelemetryDependencies() {
        // Unit tests run in the module directory (app/).
        val lockfile = File("gradle.lockfile")
        assertTrue("$lockfile not found", lockfile.isFile)
        val hits = DependencyDenylist.violations(lockfile.readLines())
        assertEquals("Telemetry, analytics or ad dependencies in app/gradle.lockfile (#127)", emptyList<String>(), hits)
    }

    @Test
    fun lockfileIsParsed() {
        // A format change would otherwise make the check above pass on nothing.
        val coordinates = File("gradle.lockfile").readLines().mapNotNull(DependencyDenylist::parse)
        assertTrue(coordinates.any { it.group == "com.microsoft.onnxruntime" && it.artifact == "onnxruntime-android" })
    }

    @Test
    fun onnxRuntimeFrom129IsDenied() {
        assertEquals(1, DependencyDenylist.violations(listOf(line("com.microsoft.onnxruntime:onnxruntime-android:1.30.0"))).size)
        assertEquals(1, DependencyDenylist.violations(listOf(line("com.microsoft.onnxruntime:onnxruntime:1.29.0"))).size)
        assertEquals(1, DependencyDenylist.violations(listOf(line("com.microsoft.onnxruntime:onnxruntime-android:2.0.0"))).size)
        assertEquals(1, DependencyDenylist.violations(listOf(line("com.microsoft.onnxruntime:onnxruntime-android:1.29.0-rc1"))).size)
    }

    @Test
    fun onnxRuntime128IsAllowed() {
        assertEquals(emptyList<String>(), DependencyDenylist.violations(listOf(line("com.microsoft.onnxruntime:onnxruntime-android:1.28.0"))))
        assertEquals(emptyList<String>(), DependencyDenylist.violations(listOf(line("com.microsoft.onnxruntime:onnxruntime-android:1.26.0"))))
    }

    @Test
    fun telemetryAndAdGroupsAreDenied() {
        listOf(
            "com.google.firebase:firebase-analytics:22.1.2",
            "com.google.firebase:firebase-crashlytics:19.2.1",
            "com.google.android.gms:play-services-measurement-api:22.1.2",
            "com.google.android.gms:play-services-ads:23.6.0",
            "com.google.android.gms:play-services-ads-lite:23.6.0",
            "com.google.android.gms:play-services-analytics:18.1.1",
            "com.google.android.gms:play-services-tagmanager:18.3.0",
            "com.google.android.gms:play-services-tagmanager-v4-impl:18.3.0",
            "com.google.android.datatransport:transport-runtime:3.3.0",
            "io.sentry:sentry-android:7.18.0",
            "com.bugsnag:bugsnag-android:6.10.0",
            "com.microsoft.appcenter:appcenter-analytics:5.0.5",
            "io.opentelemetry.android:android-agent:0.8.0",
            "com.datadoghq:dd-sdk-android-rum:2.15.0",
            "com.newrelic.agent.android:android-agent:7.6.2",
            "com.instabug.library:instabug:14.0.0",
            "com.mixpanel.android:mixpanel-android:8.0.0",
            "com.amplitude:analytics-android:1.19.0",
            "com.segment.analytics.android:analytics:4.11.3",
            "com.flurry.android:analytics:14.4.0",
            "com.appsflyer:af-android-sdk:6.15.0",
            "com.adjust.sdk:adjust-android:5.0.0",
            "io.branch.sdk.android:library:5.13.0",
            "com.onesignal:OneSignal:5.1.26",
            "com.facebook.android:facebook-android-sdk:17.0.0",
            "com.facebook.android:audience-network-sdk:6.18.0",
            "com.applovin:applovin-sdk:13.0.1",
            "com.unity3d.ads:unity-ads:4.12.5",
            "com.ironsource.sdk:mediationsdk:8.5.0",
            "com.vungle:vungle-ads:7.4.2",
            "com.chartboost:chartboost-sdk:9.8.1",
            "com.inmobi.monetization:inmobi-ads-kotlin:10.8.0",
            "com.google.ads.mediation:facebook:6.18.0.0",
            "com.mbridge.msdk.oversea:mbridge_android_sdk:16.8.61",
            "com.pangle.global:pag-sdk:6.4.0.6",
            "com.yandex.android:mobileads:7.8.0",
            "io.appmetrica.analytics:analytics:7.4.0",
            "com.huawei.hms:ads-lite:13.4.77.300",
            "com.huawei.hms:hianalytics:6.12.0.300",
            "com.kochava.tracker:tracker:5.6.0",
            "ly.count.android:sdk:24.7.5",
            "ch.acra:acra-http:5.11.4",
            "com.startapp:inapp-sdk:5.0.2",
            "com.microsoft.clarity:clarity:3.0.0",
        ).forEach { assertEquals(it, 1, DependencyDenylist.violations(listOf(line(it))).size) }
    }

    @Test
    fun lookAlikeGroupsAreAllowed() {
        listOf(
            // Play services other than measurement, ads, analytics and Tag Manager (none in the app today).
            "com.google.android.gms:play-services-base:18.5.0",
            "com.huawei.hms:base:6.13.0.300",
            // Facebook libraries that aren't its app SDK.
            "com.facebook.soloader:soloader:0.12.1",
            "com.facebook.fresco:fresco:3.5.0",
            // A group that only starts with a denied group's text.
            "com.adjustable:widgets:1.0.0",
            "io.sentryless:core:1.0.0",
            "androidx.core:core:1.15.0",
        ).forEach { assertEquals(it, emptyList<String>(), DependencyDenylist.violations(listOf(line(it)))) }
    }

    @Test
    fun packagedBytesGuardDeniesTheSameGroups() {
        // app/build.gradle.kts keeps its own copy, for the dependency list in an AAB (#149).
        val script = File("build.gradle.kts").readText()
        val start = "val mavenGroups = listOf("
        assertTrue("no mavenGroups in app/build.gradle.kts", start in script && "val dependencyRules" in script)
        val lists = script.substringAfter(start).substringBefore("val dependencyRules")
        val missing = (DependencyDenylist.deniedGroups + DependencyDenylist.deniedArtifacts.flatMap { (group, prefixes) -> prefixes + group })
            .filter { "\"$it\"" !in lists }
        assertEquals("Add these to mavenGroups or mavenArtifacts in app/build.gradle.kts", emptyList<String>(), missing)
    }

    @Test
    fun commentsAndEmptyLinesAreSkipped() {
        val lines = listOf("# This is a Gradle generated file for dependency locking.", "", "empty=")
        assertEquals(emptyList<String>(), DependencyDenylist.violations(lines))
    }

    private fun line(coordinate: String) = "$coordinate=fdroidReleaseRuntimeClasspath,playReleaseRuntimeClasspath"
}

/** The rules [DependencyDenylistTest] applies to Gradle lockfile lines. */
internal object DependencyDenylist {
    data class Coordinate(val group: String, val artifact: String, val version: String)

    /** Groups denied outright, with their subgroups (`io.sentry` covers `io.sentry.android`). */
    val deniedGroups = listOf(
        // Telemetry, crash reporting, analytics.
        "com.google.firebase",
        "com.google.android.datatransport",
        "io.sentry",
        "com.bugsnag",
        "com.microsoft.appcenter",
        "io.opentelemetry",
        "com.datadoghq",
        "com.newrelic",
        "com.instabug",
        "com.mixpanel",
        "com.amplitude",
        "com.segment",
        "com.flurry",
        "com.appsflyer",
        "com.adjust",
        "io.branch",
        "com.onesignal",
        "com.facebook.android",
        "io.appmetrica",
        "com.kochava",
        "ly.count",
        "ch.acra",
        "com.microsoft.clarity",
        // Ads.
        "com.google.ads",
        "com.applovin",
        "com.unity3d.ads",
        "com.ironsource",
        "com.vungle",
        "com.chartboost",
        "com.inmobi",
        "com.mbridge",
        "com.pangle",
        "com.bytedance.sdk",
        "com.yandex.android",
        "com.startapp",
        "com.mopub",
    )

    /** Artifacts denied within groups that are allowed otherwise, by prefix. */
    val deniedArtifacts = mapOf(
        "com.google.android.gms" to listOf("play-services-measurement", "play-services-ads", "play-services-analytics", "play-services-tagmanager"),
        "com.huawei.hms" to listOf("ads", "hianalytics"),
    )

    /** `group:artifact:version=configurations`; null for comments and the `empty=` line. */
    fun parse(line: String): Coordinate? {
        val gav = line.substringBefore('=').trim()
        if (gav.isEmpty() || gav.startsWith("#")) return null
        val parts = gav.split(':')
        if (parts.size != 3) return null
        return Coordinate(parts[0], parts[1], parts[2])
    }

    fun violations(lines: List<String>): List<String> = lines.mapNotNull(::parse).filter(::denied).map {
        "${it.group}:${it.artifact}:${it.version}"
    }

    private fun denied(c: Coordinate): Boolean = when {
        c.group == "com.microsoft.onnxruntime" -> onnxRuntimeHasTelemetry(c.version)
        c.group in deniedArtifacts -> deniedArtifacts.getValue(c.group).any { c.artifact.startsWith(it) }
        else -> deniedGroups.any { c.group == it || c.group.startsWith("$it.") }
    }

    /** 1.29.0 and later (#126); an unparsable version is denied too. */
    private fun onnxRuntimeHasTelemetry(version: String): Boolean {
        val m = Regex("""^(\d+)\.(\d+)""").find(version) ?: return true
        val (major, minor) = m.destructured
        return major.toInt() > 1 || (major.toInt() == 1 && minor.toInt() >= 29)
    }
}
