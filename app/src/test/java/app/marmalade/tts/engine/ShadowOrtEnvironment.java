package app.marmalade.tts.engine;

import ai.onnxruntime.OrtEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Skips {@link OrtEnvironment}'s static initializer, which loads the ORT
 * native library (only onnxruntime-android is on the unit-test classpath, so
 * there is none). With it a JVM test can hold an {@code OrtEnvironment}
 * instance as an engine's "loaded" marker; it must never call into it.
 * Needs {@code instrumentedPackages = "ai.onnxruntime"} on the test's Config.
 */
@Implements(value = OrtEnvironment.class, isInAndroidSdk = false)
public class ShadowOrtEnvironment {
    @Implementation
    protected static void __staticInitializer__() {}
}
