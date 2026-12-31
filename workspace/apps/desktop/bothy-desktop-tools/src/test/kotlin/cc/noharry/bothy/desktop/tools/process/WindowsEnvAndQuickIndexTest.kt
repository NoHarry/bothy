package cc.noharry.bothy.desktop.tools.process

import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WindowsEnvAndQuickIndexTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Before fun setUp() {
        HeadlessQuickIndex.clearCooldownForTests()
    }

    @After fun tearDown() {
        HeadlessQuickIndex.clearCooldownForTests()
    }

    @Test
    fun shellDefaultInheritsWindowsAndToolchainVarsWhileScrubbingSecrets() {
        val parent = linkedMapOf(
            "Path" to """C:\Windows\System32;C:\Program Files\Git\cmd""",
            "SystemRoot" to """C:\Windows""",
            "ComSpec" to """C:\Windows\System32\cmd.exe""",
            "PATHEXT" to ".COM;.EXE;.BAT;.CMD",
            "UserProfile" to """C:\Users\dev""",
            "ANDROID_HOME" to """C:\Android\Sdk""",
            "GRADLE_USER_HOME" to """D:\gradle-cache""",
            "HTTP_PROXY" to "http://127.0.0.1:7890",
            "SSH_AUTH_SOCK" to "/tmp/ssh-agent.sock",
            "XAUTHORITY" to "/tmp/.Xauthority",
            "=C:" to """C:\work""",
            "DeepSeek_Api_Key" to "sk-secret",
            "OpenAI_Key" to "sk-openai",
            "My_Secret_Value" to "top-secret",
            "Custom_Access_Key" to "ak-123",
            "Github_Token" to "ghp_xxx",
            "Auth_Header" to "Bearer abc",
        )
        val env = ProcessEnvironmentSanitizer.buildEnvironment(
            parentEnv = parent,
            allowedParentKeys = setOf("my_secret_value"),
            extraEnv = mapOf("PATH" to """C:\Override\bin"""),
            inheritMode = EnvironmentInheritanceMode.ALL_MINUS_SECRETS,
            caseInsensitiveKeys = true,
        )
        assertEquals("""C:\Override\bin""", env["PATH"])
        assertFalse("Override must replace mixed-case Path without duplicates", "Path" in env)
        assertEquals("""C:\Windows""", env["SystemRoot"])
        assertEquals("""C:\Windows\System32\cmd.exe""", env["ComSpec"])
        assertEquals("""C:\Android\Sdk""", env["ANDROID_HOME"])
        assertEquals("""D:\gradle-cache""", env["GRADLE_USER_HOME"])
        assertEquals("http://127.0.0.1:7890", env["HTTP_PROXY"])
        assertEquals("/tmp/ssh-agent.sock", env["SSH_AUTH_SOCK"])
        assertEquals("/tmp/.Xauthority", env["XAUTHORITY"])
        assertEquals("top-secret", env["My_Secret_Value"])
        assertFalse("=C:" in env)
        assertFalse("DeepSeek_Api_Key" in env)
        assertFalse("OpenAI_Key" in env)
        assertFalse("Custom_Access_Key" in env)
        assertFalse("Github_Token" in env)
        assertFalse("Auth_Header" in env)
    }

    @Test
    fun coreAllowlistSupportsWindowsCaseInsensitivityAndPreservesPosixStrictness() {
        val parent = linkedMapOf(
            "Path" to """C:\Windows\System32""",
            "SystemRoot" to """C:\Windows""",
            "ComSpec" to """C:\Windows\System32\cmd.exe""",
            "LocalAppData" to """C:\Users\dev\AppData\Local""",
            "ProgramFiles(x86)" to """C:\Program Files (x86)""",
            "ANDROID_HOME" to """C:\Android\Sdk""",
            "CUSTOM_VAR" to "val",
            "DEEPSEEK_API_KEY" to "sk-secret",
        )
        val winEnv = ProcessEnvironmentSanitizer.buildEnvironment(
            parentEnv = parent,
            allowedParentKeys = setOf("custom_var"),
            nonInteractiveDefaults = false,
            inheritMode = EnvironmentInheritanceMode.CORE_ALLOWLIST,
            caseInsensitiveKeys = true,
        )
        assertEquals("""C:\Windows\System32""", winEnv["Path"])
        assertEquals("""C:\Windows""", winEnv["SystemRoot"])
        assertEquals("""C:\Windows\System32\cmd.exe""", winEnv["ComSpec"])
        assertEquals("""C:\Users\dev\AppData\Local""", winEnv["LocalAppData"])
        assertEquals("""C:\Program Files (x86)""", winEnv["ProgramFiles(x86)"])
        assertEquals("val", winEnv["CUSTOM_VAR"])
        assertFalse("ANDROID_HOME" in winEnv)
        assertFalse("DEEPSEEK_API_KEY" in winEnv)

        val posixEnv = ProcessEnvironmentSanitizer.buildEnvironment(
            parentEnv = parent + ("PATH" to "/usr/bin"),
            allowedParentKeys = setOf("custom_var"),
            nonInteractiveDefaults = false,
            inheritMode = EnvironmentInheritanceMode.CORE_ALLOWLIST,
            caseInsensitiveKeys = false,
        )
        assertEquals("/usr/bin", posixEnv["PATH"])
        assertFalse("Path" in posixEnv)
        assertFalse("CUSTOM_VAR" in posixEnv)
        assertFalse("SystemRoot" in posixEnv)
    }

    @Test
    fun headlessQuickIndexSkipsBuildDirsAndHonorsBudgetAndCooldown() {
        val root = temp.newFolder("ws-quick-index").toPath()
        for (dir in listOf("build", "Build", "target", "dist", "out", ".idea", ".cxx", ".dart_tool")) {
            val sub = root.resolve(dir)
            Files.createDirectories(sub)
            Files.writeString(sub.resolve("generated.txt"), "artifact")
        }
        Files.createDirectories(root.resolve("src"))
        Files.createDirectories(root.resolve("bin"))
        Files.writeString(root.resolve("src/Main.kt"), "fun main() = Unit")
        Files.writeString(root.resolve("bin/bothy.js"), "#!/usr/bin/env node")

        val guard = WorkspacePathGuard(root)
        val (indexed, complete) = HeadlessQuickIndex.capture(guard)
        assertTrue(complete)
        assertEquals(setOf("bin/bothy.js", "src/Main.kt"), indexed.keys)

        val fakeClock = AtomicLong(1_000_000_000L)
        val degraded = HeadlessQuickIndex.captureWithCooldown(
            pathGuard = guard,
            maxTrackedFiles = 1,
            cooldownMillis = 60_000L,
            clockNanos = { fakeClock.get() },
        )
        assertNull("Exceeding tracked file cap must return null and arm cooldown", degraded)

        var clockReadsDuringCooldown = 0
        val shortCircuited = HeadlessQuickIndex.captureWithCooldown(
            pathGuard = guard,
            maxTrackedFiles = 100,
            cooldownMillis = 60_000L,
            clockNanos = {
                clockReadsDuringCooldown += 1
                fakeClock.get()
            },
        )
        assertNull("Active cooldown must short-circuit before scanning", shortCircuited)
        assertEquals("Cooldown check should only inspect clock once without walking dirs", 1, clockReadsDuringCooldown)

        fakeClock.addAndGet(TimeUnit.SECONDS.toNanos(61L))
        val recovered = HeadlessQuickIndex.captureWithCooldown(
            pathGuard = guard,
            maxTrackedFiles = 100,
            cooldownMillis = 60_000L,
            clockNanos = { fakeClock.get() },
        )
        assertNotNull("Index capture should recover once cooldown expires", recovered)
        assertTrue(recovered!!.second)
        assertEquals(setOf("bin/bothy.js", "src/Main.kt"), recovered.first.keys)
    }

    @Test
    fun headlessQuickIndexAndCheckpointManagerHonorTimeBudget() {
        val root = temp.newFolder("ws-budget").toPath()
        Files.createDirectories(root.resolve("src"))
        Files.createDirectories(root.resolve("dist"))
        Files.writeString(root.resolve("src/App.kt"), "class App")
        Files.writeString(root.resolve("dist/bundle.js"), "console.log(1)")

        val guard = WorkspacePathGuard(root)
        val tick = AtomicLong(0L)
        val (_, timedOut) = HeadlessQuickIndex.capture(
            pathGuard = guard,
            maxDurationMillis = 10L,
            clockNanos = { tick.addAndGet(TimeUnit.MILLISECONDS.toNanos(20L)) },
        )
        assertFalse("Exceeding scan time budget must abort as incomplete", timedOut)

        val cpMgr = WorkspaceCheckpointManager(guard, temp.newFolder("cp-budget").toPath())
        try {
            val (cpIndex, cpComplete) = cpMgr.captureQuickIndex()
            assertTrue(cpComplete)
            assertEquals(setOf("src/App.kt"), cpIndex.keys)

            val cpClock = AtomicLong(0L)
            val cpAborted = cpMgr.captureQuickIndexWithCooldown(
                maxDurationMillis = 10L,
                cooldownMillis = 60_000L,
                clockNanos = { cpClock.addAndGet(TimeUnit.MILLISECONDS.toNanos(20L)) },
            )
            assertNull("Checkpoint quick index exceeding budget must return null and arm cooldown", cpAborted)

            var reads = 0
            val cpCooling = cpMgr.captureQuickIndexWithCooldown(
                maxDurationMillis = 1_000L,
                cooldownMillis = 60_000L,
                clockNanos = {
                    reads += 1
                    cpClock.get()
                },
            )
            assertNull("Checkpoint quick index must short-circuit during cooldown", cpCooling)
            assertEquals(1, reads)
        } finally {
            cpMgr.close()
        }
    }
}
