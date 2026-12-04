package com.example.voiceapp3.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The app ships ONNX Runtime 1.22.0 JNI libraries; Gradle must resolve that same fixed version. */
class Iter67OnnxRuntimePinTest {
    @Test
    fun gradlePinsTheJavaArtifactToTheBundledNativeRuntime() {
        val gradle = File("app/build.gradle.kts").readText()
        assertTrue(gradle.contains("com.microsoft.onnxruntime:onnxruntime-android:1.22.0"))
        assertFalse(gradle.contains("onnxruntime-android:latest.release"))
    }
}
