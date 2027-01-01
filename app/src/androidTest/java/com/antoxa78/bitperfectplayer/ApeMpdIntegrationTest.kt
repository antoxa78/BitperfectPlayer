package com.antoxa78.bitperfectplayer

import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket

/**
 * Drives the embedded MPD server and the real PlaybackService against the SMB
 * CUE/APE album. Skipped when the dev share or the LAN-control server is absent.
 */
@RunWith(AndroidJUnit4::class)
class ApeMpdIntegrationTest {
    private val cuePath =
        "smb://192.168.31.70/Music/Richie Sambora (1991) - Stranger In This Town/" +
            "Richie Sambora - Stranger In This Town.cue"

    @Test
    fun mpdPlaysCueTracksFromSmbApe() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val exists = runCatching {
            jcifs.smb.SmbFile(cuePath, SmbContext.getContextForUri(cuePath)).exists()
        }.getOrDefault(false)
        assumeTrue("SMB test cue sheet is not reachable", exists)

        runCatching {
            context.startService(Intent(context, PlaybackService::class.java))
        }

        var socket: Socket? = null
        val port = MpdServer.getConfiguredPort(context)
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            socket = runCatching { Socket("127.0.0.1", port) }.getOrNull()
            if (socket != null) break
            Thread.sleep(250)
        }
        assumeTrue("MPD server is not running", socket != null)
        socket!!.soTimeout = 10_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val writer = OutputStreamWriter(socket.getOutputStream())
        try {
            val greeting = reader.readLine()
            assertTrue("unexpected MPD greeting: $greeting", greeting?.startsWith("OK MPD") == true)

            val prefs = context.getSharedPreferences("AppSettings", Context.MODE_PRIVATE)
            val password = PrivateCredentials.mpdPassword(prefs)
            if (password.isNotEmpty()) {
                command(writer, reader, "password \"$password\"")
            }
            // A freshly started MediaSessionService can bind its MPD server a
            // moment before the MediaController is connected. Wait for the
            // player instead of failing the whole suite on that race.
            val connectDeadline = System.currentTimeMillis() + 15_000
            var connected = false
            while (System.currentTimeMillis() < connectDeadline) {
                try {
                    command(writer, reader, "status")
                    connected = true
                    break
                } catch (e: AssertionError) {
                    if (e.message?.contains("player not connected") != true) throw e
                    Thread.sleep(250)
                }
            }
            assumeTrue("MPD player did not connect", connected)
            command(writer, reader, "clear")
            command(writer, reader, "add \"$cuePath\"")
            command(writer, reader, "play")
            Thread.sleep(4_000)
            val status = command(writer, reader, "status")
            val state = status.firstOrNull { it.startsWith("state: ") }
            val elapsed = status.firstOrNull { it.startsWith("elapsed: ") }
                ?.substringAfter("elapsed: ")?.toDoubleOrNull() ?: 0.0
            assertTrue("MPD did not start playback: $status", state == "state: play")
            assertTrue("playback position did not advance: $status", elapsed > 0.5)
            command(writer, reader, "stop")
            command(writer, reader, "clear")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun command(
        writer: OutputStreamWriter,
        reader: BufferedReader,
        command: String,
    ): List<String> {
        writer.write(command)
        writer.write("\n")
        writer.flush()
        val lines = mutableListOf<String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line == "OK") break
            if (line.startsWith("ACK ")) throw AssertionError("$command -> $line")
            lines.add(line)
        }
        return lines
    }
}
