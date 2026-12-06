package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * H-28: the Docker entry point's default run must compile the instrumentation sources. The image
 * has no device or emulator, so this compile is the only automated gate that can catch a broken
 * `app/src/androidTest` file before someone plugs one in. Passing Gradle tasks must still replace
 * the default list, not append to it.
 */
class DockerBuildEntryContractTest {

    @Test
    fun defaultDockerTasksIncludeTheInstrumentationTestCompile() {
        val script = File("../docker-build.sh")
        assertTrue("missing build entry point: ${script.absolutePath}", script.isFile)
        val text = script.readText()

        val defaultStart = text.indexOf("GRADLE_TASKS=(\"testDebugUnitTest\"")
        assertTrue("default task list not found in docker-build.sh", defaultStart >= 0)
        val defaultBlock = text.substring(defaultStart, text.indexOf("\nfi", defaultStart))
        assertTrue(
            "the default tasks must include :app:assembleDebugAndroidTest: $defaultBlock",
            defaultBlock.contains(":app:assembleDebugAndroidTest")
        )
        assertTrue(
            "arguments must still replace the default task list",
            text.contains("GRADLE_TASKS=(\"\$@\")")
        )
    }
}
