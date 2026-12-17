package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * The Docker entry point's default run must compile the instrumentation sources, and passing
 * Gradle tasks must replace the default list, not append to it.
 *
 * Release signing stays outside the repository. When the host has a local `keystore.properties`
 * pointing at a keystore outside the checkout, the script must make that one directory visible
 * read-only inside the container at the path Gradle resolves, without copying the keystore or its
 * passwords into the project tree or the image. The tests run the real script against a fake
 * `docker` binary so no Docker daemon or Gradle invocation is involved.
 */
class DockerBuildEntryContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private companion object {
        const val IMAGE_NAME = "zoterood-android-builder:latest"
        const val STORE_PASSWORD_SENTINEL = "SYNTHETIC_STORE_PASSWORD_9f3a"
        const val KEY_PASSWORD_SENTINEL = "SYNTHETIC_KEY_PASSWORD_7c2b"
        const val KEY_ALIAS_SENTINEL = "synthetic-release-alias"
    }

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

    @Test
    fun defaultTasksRunWithoutExtraKeystoreMountWhenNotConfigured() {
        val project = newProject()
        val run = runScript(project)

        assertEquals(run.output, 0L, run.exitCode.toLong())
        val gradleArgs = run.runCall().gradleArgs()
        val noDaemon = gradleArgs.indexOf("--no-daemon")
        assertTrue("--no-daemon must remain in the Gradle invocation: $gradleArgs", noDaemon >= 0)
        assertEquals(
            "no arguments must run the default task list, not replace it",
            listOf("testDebugUnitTest", "assembleDebug", ":app:assembleDebugAndroidTest"),
            gradleArgs.subList(0, noDaemon)
        )
        assertTrue(gradleArgs.contains("--stacktrace"))

        val mounts = run.runCall().mounts()
        assertEquals(
            "without keystore.properties docker run must keep only the three base mounts: $mounts",
            3,
            mounts.size
        )
        assertTrue("no mount should be read-only by default: $mounts", mounts.none { it.readOnly })
        assertEquals(
            setOf("/workspace", "/gradle-cache", "/root/.android"),
            mounts.map { Paths.get(it.target).normalize().toString() }.toSet()
        )
        val workspaceMount = mounts.first { Paths.get(it.target).normalize().toString() == "/workspace" }
        assertEquals(
            "the project directory must still be bind-mounted at /workspace",
            project.root.canonicalFile,
            File(workspaceMount.source).canonicalFile
        )
    }

    @Test
    fun passedGradleTasksReplaceTheDefaultList() {
        val project = newProject()
        val tasks = listOf(":app:testDebugUnitTest", "--tests", "io.github.lionelsy.zoteroreader.SomeTest")
        val run = runScript(project, *tasks.toTypedArray())

        assertEquals(run.output, 0L, run.exitCode.toLong())
        val gradleArgs = run.runCall().gradleArgs()
        val noDaemon = gradleArgs.indexOf("--no-daemon")
        assertTrue("--no-daemon must remain in the Gradle invocation: $gradleArgs", noDaemon >= 0)
        assertEquals(
            "passed tasks must replace the default task list, not append to it",
            tasks,
            gradleArgs.subList(0, noDaemon)
        )
        assertFalse(gradleArgs.contains("testDebugUnitTest"))
        assertFalse(gradleArgs.contains("assembleDebug"))
        assertFalse(gradleArgs.contains(":app:assembleDebugAndroidTest"))
    }

    @Test
    fun absoluteExternalStoreFileIsMountedReadOnlyAtItsContainerPath() {
        val project = newProject()
        val keystore = File(project.outsideDir, "release.jks").apply { writeText("synthetic keystore fixture") }
        writeKeystoreProperties(project.root, keystore.absolutePath)

        val run = runScript(project)

        assertEquals(run.output, 0L, run.exitCode.toLong())
        val containerPath = Paths.get(keystore.absolutePath).normalize().toString()
        assertReadOnlyMountCovers(
            run.runCall(),
            containerPath,
            keystore,
            "an absolute external storeFile must be visible read-only inside the container"
        )
        assertDockerBoundary(run, project, keystore)
    }

    @Test
    fun relativeExternalStoreFileIsMountedReadOnlyAtWorkspaceRelativeContainerPath() {
        val project = newProject()
        val keystore = File(project.outsideDir, "release.jks").apply { writeText("synthetic keystore fixture") }
        writeKeystoreProperties(project.root, "../outside-keystore/release.jks")

        val run = runScript(project)

        assertEquals(run.output, 0L, run.exitCode.toLong())
        val containerPath = Paths.get("/workspace")
            .resolve("../outside-keystore/release.jks")
            .normalize()
            .toString()
        assertEquals("/outside-keystore/release.jks", containerPath)
        assertReadOnlyMountCovers(
            run.runCall(),
            containerPath,
            keystore,
            "a workspace-relative external storeFile must resolve to the same container path Gradle uses"
        )
        assertDockerBoundary(run, project, keystore)
    }

    @Test
    fun missingStoreFileIsNotMountedAndLeavesTheConfigurationFailureToGradle() {
        val project = newProject()
        val missingKeystore = File(project.outsideDir, "release.jks")
        writeKeystoreProperties(project.root, missingKeystore.absolutePath)

        val run = runScript(project)

        assertEquals(run.output, 0L, run.exitCode.toLong())
        val mounts = run.runCall().mounts()
        assertEquals(
            "a missing storeFile must not add a mount: $mounts",
            3,
            mounts.size
        )
        assertTrue("no mount should be read-only: $mounts", mounts.none { it.readOnly })
        assertTrue(
            "no mount may reference the missing keystore: $mounts",
            mounts.none { it.source.contains("outside-keystore") || it.target.contains("outside-keystore") }
        )
        assertNoPasswordLeak(run)
    }

    @Test
    fun trackedKeystorePropertiesIsNotAutoMounted() {
        val project = newProject()
        val keystore = File(project.outsideDir, "release.jks").apply { writeText("synthetic keystore fixture") }
        writeKeystoreProperties(project.root, keystore.absolutePath)

        val run = runScript(project, extraEnv = mapOf("FAKE_GIT_LS_FILES_EXIT" to "0"))

        assertEquals(run.output, 0L, run.exitCode.toLong())
        val mounts = run.runCall().mounts()
        assertEquals(
            "a git-tracked keystore.properties must not trigger an automatic host mount: $mounts",
            3,
            mounts.size
        )
        assertTrue("no mount should be read-only: $mounts", mounts.none { it.readOnly })
        assertNoPasswordLeak(run)
    }

    private data class Mount(val source: String, val target: String, val readOnly: Boolean)

    private data class DockerCall(val subcommand: String, val args: List<String>)

    private data class ScriptRun(val exitCode: Int, val output: String, val calls: List<DockerCall>) {
        fun buildCall(): DockerCall {
            val call = calls.firstOrNull { it.subcommand == "build" }
            assertNotNull("docker build was not invoked; calls=${calls.map { it.subcommand }}", call)
            return call!!
        }

        fun runCall(): DockerCall {
            val call = calls.firstOrNull { it.subcommand == "run" }
            assertNotNull("docker run was not invoked; calls=${calls.map { it.subcommand }}", call)
            return call!!
        }
    }

    private class Project(
        val root: File,
        val outsideDir: File,
        val fakeBin: File,
        val dockerLog: File,
        val script: File
    )

    private fun newProject(): Project {
        val source = File("../docker-build.sh")
        assertTrue("missing build entry point: ${source.absolutePath}", source.isFile)
        val caseDir = tempFolder.newFolder("case")
        val root = File(caseDir, "project").apply { assertTrue(mkdirs()) }
        val outsideDir = File(caseDir, "outside-keystore").apply { assertTrue(mkdirs()) }
        val fakeBin = File(caseDir, "bin").apply { assertTrue(mkdirs()) }

        val script = File(root, "docker-build.sh")
        source.copyTo(script, overwrite = true)

        val gradlew = File(root, "gradlew").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true, false)
        }
        assertTrue("failed to create stub gradlew", gradlew.canExecute())
        val wrapperDir = File(root, "gradle/wrapper").apply { assertTrue(mkdirs()) }
        File(wrapperDir, "gradle-wrapper.jar").writeText("stub")
        File(wrapperDir, "gradle-wrapper.properties").writeText("stub\n")
        File(root, "docker").apply { assertTrue(mkdirs()) }

        val docker = File(fakeBin, "docker")
        docker.writeText(
            """
            #!/bin/sh
            log="${'$'}{FAKE_DOCKER_LOG:?}"
            {
              printf 'CALL\n'
              for arg in "${'$'}@"; do
                printf 'ARG\t%s\n' "${'$'}arg"
              done
            } >> "${'$'}{log}"
            exit "${'$'}{FAKE_DOCKER_EXIT:-0}"
            """.trimIndent() + "\n"
        )
        assertTrue("failed to make fake docker executable", docker.setExecutable(true, false))

        val git = File(fakeBin, "git")
        git.writeText(
            """
            #!/bin/sh
            if [ -n "${'$'}{FAKE_GIT_LOG:-}" ]; then
              printf '%s\n' "${'$'}*" >> "${'$'}FAKE_GIT_LOG"
            fi
            exit "${'$'}{FAKE_GIT_LS_FILES_EXIT:-1}"
            """.trimIndent() + "\n"
        )
        assertTrue("failed to make fake git executable", git.setExecutable(true, false))

        return Project(
            root = root,
            outsideDir = outsideDir,
            fakeBin = fakeBin,
            dockerLog = File(caseDir, "docker.log"),
            script = script
        )
    }

    private fun runScript(
        project: Project,
        vararg args: String,
        extraEnv: Map<String, String> = emptyMap()
    ): ScriptRun {
        val bash = listOf("/bin/bash", "/usr/bin/bash")
            .map { File(it) }
            .firstOrNull { it.canExecute() }
            ?: File("bash")
        val command = listOf(bash.absolutePath, project.script.absolutePath) + args
        val process = ProcessBuilder(command)
            .directory(project.root)
            .redirectErrorStream(true)
            .apply {
                val env = environment()
                val inheritedPath = env["PATH"].orEmpty()
                env["PATH"] = project.fakeBin.absolutePath + File.pathSeparator + inheritedPath
                env["FAKE_DOCKER_LOG"] = project.dockerLog.absolutePath
                env["FAKE_GIT_LS_FILES_EXIT"] = "1"
                env.putAll(extraEnv)
            }
            .start()

        val finished = process.waitFor(60, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            fail("docker-build.sh did not finish within 60 seconds")
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return ScriptRun(
            exitCode = process.exitValue(),
            output = output,
            calls = parseDockerCalls(project.dockerLog)
        )
    }

    private fun parseDockerCalls(log: File): List<DockerCall> {
        if (!log.isFile) return emptyList()
        val rawCalls = mutableListOf<MutableList<String>>()
        var current: MutableList<String>? = null
        for (line in log.readLines()) {
            when {
                line == "CALL" -> {
                    current = mutableListOf<String>().also { rawCalls += it }
                }
                line.startsWith("ARG\t") -> current?.add(line.substring(4))
            }
        }
        return rawCalls.mapNotNull { raw ->
            if (raw.isEmpty()) null else DockerCall(raw.first(), raw.drop(1))
        }
    }

    private fun writeKeystoreProperties(root: File, storeFile: String) {
        File(root, "keystore.properties").writeText(
            "storeFile=$storeFile\n" +
                "storePassword=$STORE_PASSWORD_SENTINEL\n" +
                "keyAlias=$KEY_ALIAS_SENTINEL\n" +
                "keyPassword=$KEY_PASSWORD_SENTINEL\n"
        )
    }

    private fun DockerCall.imageIndex(): Int {
        val index = args.indexOf(IMAGE_NAME)
        assertTrue("docker ${subcommand} must use $IMAGE_NAME: $args", index >= 0)
        return index
    }

    private fun DockerCall.gradleArgs(): List<String> {
        val afterImage = args.drop(imageIndex() + 1)
        val gradlew = afterImage.indexOf("./gradlew")
        assertTrue("docker run must invoke ./gradlew: $afterImage", gradlew >= 0)
        return afterImage.drop(gradlew + 1)
    }

    private fun DockerCall.mounts(): List<Mount> {
        val found = mutableListOf<Mount>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg == "-v" || arg == "--volume" -> {
                    val spec = requireNotNull(args.getOrNull(i + 1)) {
                        "$arg without a value in docker run args: $args"
                    }
                    found += parseVolumeSpec(spec)
                    i += 2
                }
                arg.startsWith("--volume=") -> {
                    found += parseVolumeSpec(arg.removePrefix("--volume="))
                    i++
                }
                arg.startsWith("-v") && arg.length > 2 && !arg.startsWith("--") -> {
                    found += parseVolumeSpec(arg.substring(2))
                    i++
                }
                arg == "--mount" -> {
                    val spec = requireNotNull(args.getOrNull(i + 1)) {
                        "$arg without a value in docker run args: $args"
                    }
                    found += parseMountSpec(spec)
                    i += 2
                }
                arg.startsWith("--mount=") -> {
                    found += parseMountSpec(arg.removePrefix("--mount="))
                    i++
                }
                else -> i++
            }
        }
        return found
    }

    private fun parseVolumeSpec(spec: String): Mount {
        val parts = spec.split(":")
        assertTrue("invalid volume spec: $spec", parts.size in 2..3)
        val modes = parts.getOrNull(2)?.split(",")?.map { it.trim() }.orEmpty()
        return Mount(
            source = parts[0],
            target = parts[1],
            readOnly = modes.any { it == "ro" || it == "readonly" }
        )
    }

    private fun parseMountSpec(spec: String): Mount {
        var source = ""
        var target = ""
        var readOnly = false
        for (field in spec.split(",")) {
            val separator = field.indexOf('=')
            val key = if (separator >= 0) field.substring(0, separator) else field
            val value = if (separator >= 0) field.substring(separator + 1) else ""
            when (key.trim()) {
                "source", "src" -> source = value
                "target", "dst", "destination" -> target = value
                "readonly", "ro" -> readOnly = value.isEmpty() || value == "true" || value == "1"
            }
        }
        assertTrue("invalid --mount spec: $spec", source.isNotEmpty() && target.isNotEmpty())
        return Mount(source, target, readOnly)
    }

    private fun assertReadOnlyMountCovers(
        run: DockerCall,
        containerPath: String,
        hostFile: File,
        message: String
    ) {
        val expectedContainer = Paths.get(containerPath).normalize()
        val expectedHost = hostFile.canonicalFile.toPath().normalize()
        val root = Paths.get("/")
        val mounts = run.mounts()
        val matching = mounts.filter { mount ->
            if (!mount.readOnly) return@filter false
            val target = Paths.get(mount.target).normalize()
            if (!expectedContainer.startsWith(target)) return@filter false
            if (target == root) return@filter false
            val rawSource = Paths.get(mount.source)
            val source = if (rawSource.isAbsolute) {
                runCatching { rawSource.toRealPath() }.getOrElse { rawSource.normalize() }
            } else {
                rawSource.normalize()
            }
            val resolved = if (target == expectedContainer) {
                source
            } else {
                source.resolve(target.relativize(expectedContainer)).normalize()
            }
            resolved == expectedHost
        }
        assertTrue(
            "$message; mounts=$mounts expected container path=$expectedContainer host=$expectedHost",
            matching.isNotEmpty()
        )
    }

    private fun assertDockerBoundary(run: ScriptRun, project: Project, keystore: File) {
        assertNoPasswordLeak(run)

        val runArgs = run.runCall().args
        assertTrue(
            "docker run must not receive an --env-file: $runArgs",
            runArgs.none { it == "--env-file" || it.startsWith("--env-file=") }
        )
        assertTrue(
            "docker run args must not reference keystore.properties: $runArgs",
            runArgs.none { it.contains("keystore.properties") }
        )

        val build = run.buildCall()
        val expectedContext = File(project.root, "docker").canonicalFile
        assertEquals(
            "the docker build context must stay the project's docker directory",
            expectedContext,
            File(build.args.last()).canonicalFile
        )
        assertTrue(
            "docker build args must not carry the keystore path or file: ${build.args}",
            build.args.none {
                it.contains(project.outsideDir.absolutePath) ||
                    it.contains(project.outsideDir.name) ||
                    it.contains(keystore.name)
            }
        )

        val copiesInsideWorkspace = project.root.walkTopDown()
            .filter { it.isFile && it.name == keystore.name }
            .toList()
        assertTrue(
            "the keystore must never be copied into the project tree: $copiesInsideWorkspace",
            copiesInsideWorkspace.isEmpty()
        )
    }

    private fun assertNoPasswordLeak(run: ScriptRun) {
        val secrets = listOf(STORE_PASSWORD_SENTINEL, KEY_PASSWORD_SENTINEL)
        val dockerArgs = run.calls.flatMap { listOf(it.subcommand) + it.args }.joinToString("\n")
        for (secret in secrets) {
            assertFalse("password sentinel leaked into docker arguments", dockerArgs.contains(secret))
            assertFalse("password sentinel leaked into script output", run.output.contains(secret))
        }
    }
}
