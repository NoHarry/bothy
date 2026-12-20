package cc.noharry.bothy.desktop.process

import com.sun.jna.Platform
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProcessTreeKillerTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    @Test
    fun isFlockHeldDetectsLiveAndReleasedPosixFlock() {
        if (Platform.isWindows()) return
        val lockFile = temp.root.toPath().resolve("probe.hold")
        Files.writeString(lockFile, "")
        val child = ProcessBuilder(
            "python3",
            "-c",
            "import fcntl, sys; f = open(sys.argv[1], 'r+'); fcntl.flock(f.fileno(), fcntl.LOCK_EX); print('LOCKED', flush=True); sys.stdin.readline()",
            lockFile.toString(),
        ).start()
        try {
            assertEquals("LOCKED", child.inputStream.bufferedReader().readLine())
            assertTrue("isFlockHeld must detect active flock(2)", ProcessTreeKiller.isFlockHeld(lockFile))
            child.outputStream.close()
            assertEquals(0, child.waitFor())
            assertFalse("isFlockHeld must report released flock(2) as not held", ProcessTreeKiller.isFlockHeld(lockFile))
        } finally {
            child.destroyForcibly()
            child.waitFor()
        }
    }

    @Test
    fun killTreeTerminatesProcessSubtreeCleanlyWithFixedArityPidfd() {
        if (Platform.isWindows()) return
        if (Platform.isLinux()) {
            // Directly prove fixed-arity Linux pidfd_open + pidfd_send_signal dispatch works (not merely fallback).
            val probe = ProcessBuilder("/bin/sh", "-c", "sleep 20").start()
            var fd = -1
            try {
                fd = ProcessTreeKiller.openVerifiedPidfd(probe.pid()) { probe.isAlive }
                assertTrue("Linux pidfd_open via fixed-arity JNA syscall must return valid fd >= 0 (got $fd)", fd >= 0)
                assertTrue("Linux pidfd_send_signal(SIGTERM) via fixed-arity JNA syscall must return true", ProcessTreeKiller.sendPidfdSignal(fd, 15))
                assertTrue("Child signaled via pidfd_send_signal must exit promptly", probe.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                if (fd >= 0) ProcessTreeKiller.closeFd(fd)
                runCatching { probe.destroyForcibly() }
            }
        }
        val child = ProcessTreeKiller.start(ProcessBuilder("/bin/sh", "-c", "sleep 20"))
        try {
            assertTrue("Child shell must be alive after start", child.isAlive)
            assertTrue("killTree must cleanly terminate shell subtree", ProcessTreeKiller.killTree(child))
            assertFalse("Child shell must not remain alive after killTree", child.isAlive)
        } finally {
            runCatching { ProcessTreeKiller.killTree(child) }
        }
    }
}
