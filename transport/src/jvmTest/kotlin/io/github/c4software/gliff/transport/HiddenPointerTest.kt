package io.github.c4software.gliff.transport

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume

/**
 * Runs the remote command line of a private screen for real, with a stand-in
 * for `hyprctl` that notes what it is asked. The runtime directory is a
 * temporary one: the Hyprland of this machine never hears of it.
 */
class HiddenPointerTest {
    private val dir = File.createTempFile("gliff-pointer", "").apply { delete(); mkdirs() }
    private val asked = File(dir, "asked")
    private val hidden = File(dir, "hidden")
    private val started = ArrayList<Process>()

    private fun script(name: String, body: String) = File(dir, name).apply {
        writeText("#!/bin/sh\n$body\n")
        setExecutable(true)
    }

    private fun setUp(lua: Boolean = true) {
        Assume.assumeTrue("needs flock and setsid", listOf("flock", "setsid").all { tool ->
            System.getenv("PATH").split(':').any { File(it, tool).canExecute() }
        })
        File(dir, "hypr/instance-1").mkdirs()
        // Hyprland keeps the setting, notes each change asked of it, and answers "ok" only to what it takes.
        script(
            "hyprctl",
            """
            [ "${'$'}3" = getoption ] && { echo "bool: ${'$'}(cat '$hidden')"; echo "set: true"; exit; }
            echo "${'$'}*" >> '$asked'
            [ "${'$'}3" = ${if (lua) "eval" else "keyword"} ] || { echo 'unknown request'; exit; }
            case "${'$'}*" in *true*) echo true > '$hidden';; *) echo false > '$hidden';; esac
            echo ok
            """.trimIndent(),
        )
        hidden.writeText("false\n")
        // Says its pid, then lives as long as its input, like gliff-server.
        script("server", "echo \"\$\$ \$*\"\nexec cat")
    }

    @AfterTest
    fun stop() {
        started.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
        Thread.sleep(200)
        dir.deleteRecursively()
    }

    private class Running(val process: Process, val pid: Long, val args: String) {
        /** The connection drops: the server's input ends. */
        fun drop() = process.outputStream.close()
    }

    private fun open(vararg args: String): Running {
        val command = SshTarget("h", "u", serverBin = "$dir/server", serverArgs = args.toList()).command
        val process = ProcessBuilder("sh", "-c", command).apply {
            environment()["XDG_RUNTIME_DIR"] = dir.path
            environment()["PATH"] = dir.path + ":" + System.getenv("PATH")
            environment().remove("HYPRLAND_INSTANCE_SIGNATURE")
        }.start()
        started += process
        // The first line is the server's: nothing else may write where the protocol goes.
        val line = process.inputStream.bufferedReader().readLine()
        return Running(process, line.substringBefore(' ').toLong(), line.substringAfter(' '))
    }

    private fun lines(): List<String> = if (asked.exists()) asked.readLines() else emptyList()

    private fun lua(hidden: Boolean) = "-i instance-1 eval hl.config({ cursor = { invisible = $hidden } })"

    private fun awaitLines(expected: List<String>) {
        repeat(50) {
            if (lines() == expected) return
            Thread.sleep(100)
        }
        assertEquals(expected, lines())
    }

    @Test
    fun aPrivateScreenHidesTheRemotePointerUntilTheConnectionDrops() {
        setUp()
        val session = open("--headless")
        assertEquals("--stdio --headless", session.args)
        assertEquals(listOf(lua(true)), lines())
        session.drop()
        awaitLines(listOf(lua(true), lua(false)))
    }

    @Test
    fun aKilledServerStillGivesThePointerBack() {
        setUp()
        val session = open("--headless")
        assertTrue(ProcessHandle.of(session.pid).get().destroyForcibly())
        awaitLines(listOf(lua(true), lua(false)))
    }

    /** Omarchy's screensaver gives the pointer back when it ends, and a reload of the configuration does too. */
    @Test
    fun aPointerShownBySomethingElseIsHiddenAgain() {
        setUp()
        val session = open("--headless")
        hidden.writeText("false\n")
        awaitLines(listOf(lua(true), lua(true)))
        // Nothing more is asked while it stays hidden.
        Thread.sleep(2_500)
        assertEquals(listOf(lua(true), lua(true)), lines())
        session.drop()
        awaitLines(listOf(lua(true), lua(true), lua(false)))
    }

    @Test
    fun thePointerComesBackWithTheLastPrivateScreen() {
        setUp()
        val first = open("--headless")
        val second = open("--headless")
        first.drop()
        assertTrue(first.process.waitFor(5, TimeUnit.SECONDS))
        Thread.sleep(500)
        assertEquals(listOf(lua(true), lua(true)), lines())
        second.drop()
        // Each session gives it back; what matters is that none did before the last one ended.
        awaitLines(listOf(lua(true), lua(true), lua(false), lua(false)))
    }

    @Test
    fun aMirrorLeavesThePointerAlone() {
        setUp()
        val session = open("--output", "auto")
        session.drop()
        assertTrue(session.process.waitFor(5, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals(emptyList(), lines())
    }

    @Test
    fun aHyprlandWithoutLuaIsAskedByKeyword() {
        setUp(lua = false)
        val session = open("--headless")
        val hide = listOf(lua(true), "-i instance-1 keyword cursor:invisible true")
        assertEquals(hide, lines())
        session.drop()
        awaitLines(hide + listOf(lua(false), "-i instance-1 keyword cursor:invisible false"))
    }
}
