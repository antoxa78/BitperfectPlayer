package com.decent.usbaudio

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Sysfs operations used only by the DAC hand-back path. */
internal object UsbRecoverySysfs {
    private val usbAddress = Regex("""/dev/bus/usb/([0-9]{3})/([0-9]{3})""")
    private val busId = Regex("""[0-9]+-[0-9]+(?:\.[0-9]+)*""")
    private val controllerId = Regex("""xhci-hcd\.[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*""")

    // A USB device node has major 189 and 128 minors per bus (Linux usbfs).
    // Resolve its kernel-owned sysfs link rather than searching by product name.
    private const val LOOKUP = """read -r minor vendor product || exit 1
node=/sys/dev/char/189:${'$'}minor
[ "${'$'}(cat "${'$'}node/idVendor")" = "${'$'}vendor" ] || exit 1
[ "${'$'}(cat "${'$'}node/idProduct")" = "${'$'}product" ] || exit 1
exec readlink -f "${'$'}node"
"""

    fun devicePath(
        deviceName: String,
        vendor: Int,
        product: Int,
        rootLookup: (String, String) -> String? = ::runRoot
    ): File? {
        val match = usbAddress.matchEntire(deviceName) ?: return null
        val bus = match.groupValues[1].toInt()
        val address = match.groupValues[2].toInt()
        if (bus !in 1..255 || address !in 1..127 || vendor !in 0..65535 || product !in 0..65535) return null
        val minor = (bus - 1) * 128 + address - 1
        val link = File("/sys/dev/char/189:$minor")
        val direct = runCatching {
            val path = link.canonicalFile
            path.takeIf {
                File(it, "idVendor").readText().trim().toInt(16) == vendor &&
                    File(it, "idProduct").readText().trim().toInt(16) == product
            }
        }.getOrNull()
        val path = direct ?: run {
            val ids = "$minor ${vendor.toString(16).padStart(4, '0')} ${product.toString(16).padStart(4, '0')}"
            rootLookup(LOOKUP, ids)?.let(::File)
        }
        return path?.takeIf {
            it.path.startsWith("/sys/devices/") && it.name.startsWith("$bus-") &&
                busId.matches(it.name) && it.path.none(Char::isISOControl)
        }
    }

    fun controller(device: File): String? = generateSequence(device.parentFile) { it.parentFile }
        .firstOrNull { controllerId.matches(it.name) }?.name

    enum class Driver(val directory: String) {
        USB("/sys/bus/usb/drivers/usb"),
        XHCI("/sys/bus/platform/drivers/xhci-hcd")
    }

    fun write(driver: Driver, id: String, bind: Boolean): Boolean {
        val pattern = if (driver == Driver.USB) busId else controllerId
        if (!pattern.matches(id)) return false
        val path = "${driver.directory}/${if (bind) "bind" else "unbind"}"
        if (runCatching { File(path).writeText(id) }.isSuccess) return true
        // path consists exclusively of constants. The validated id goes to stdin.
        return runRoot("exec cat > '$path'", id) != null
    }

    private fun runRoot(command: String, input: String): String? {
        val process = try {
            ProcessBuilder("su", "-c", command).redirectError(File("/dev/null")).start()
        } catch (_: java.io.IOException) {
            return null
        }
        return finishProcess(process, input, 3000)
    }

    internal fun finishProcess(process: Process, input: String, timeoutMs: Long): String? {
        val io = FutureTask<String?> {
            process.outputStream.bufferedWriter().use { it.write(input); it.newLine() }
            val bytes = ByteArrayOutputStream()
            process.inputStream.use { stream ->
                val chunk = ByteArray(512)
                while (true) {
                    val count = stream.read(chunk)
                    if (count < 0) break
                    if (bytes.size() + count > 4096) return@FutureTask null
                    bytes.write(chunk, 0, count)
                }
            }
            if (process.waitFor() == 0) bytes.toString("UTF-8").trim() else null
        }
        return try {
            Thread(io, "usb-recovery-su").apply { isDaemon = true; start() }
            io.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: java.util.concurrent.TimeoutException) {
            null
        } catch (_: java.util.concurrent.ExecutionException) {
            null
        } finally {
            if (process.isAlive) process.destroyForcibly()
            io.cancel(true)
        }
    }
}
