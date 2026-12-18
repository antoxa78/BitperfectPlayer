package com.decent.usbaudio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class UsbRecoverySysfsTest {
    @Test fun recoveryUsesUsbAddressNotDeviceText() {
        val path = "/sys/devices/platform/xhci-hcd.0.auto/usb255/255-1.2"
        val commands = mutableListOf<String>()
        val inputs = mutableListOf<String>()
        val lookup = { command: String, input: String ->
            commands.add(command)
            inputs.add(input)
            path
        }
        val device = UsbRecoverySysfs.devicePath("/dev/bus/usb/255/035", 0x20b1, 0x3033, lookup)
        UsbRecoverySysfs.devicePath("/dev/bus/usb/255/036", 1, 2, lookup)
        assertEquals(File(path), device)
        assertEquals("xhci-hcd.0.auto", UsbRecoverySysfs.controller(requireNotNull(device)))
        assertEquals(listOf("32546 20b1 3033", "32547 0001 0002"), inputs)
        assertEquals(1, commands.distinct().size)
    }

    @Test fun malformedDeviceAddressesAndInvalidLookupResultsAreRejected() {
        for (address in listOf("USB DAC", "/dev/bus/usb/000/001", "/dev/bus/usb/001/128")) {
            assertNull(UsbRecoverySysfs.devicePath(address, 1, 2) { _, _ -> error("unexpected lookup") })
        }
        for (path in listOf("/sys/devices/255-1:1.0", "/tmp/255-1", "/sys/devices/1-2")) {
            assertNull(UsbRecoverySysfs.devicePath("/dev/bus/usb/255/035", 1, 2) { _, _ -> path })
        }
        assertFalse(UsbRecoverySysfs.write(UsbRecoverySysfs.Driver.USB, "../bind", bind = true))
    }

    private class FakeProcess(output: String, val code: Int = 0, hangs: Boolean = false) : Process() {
        val input = ByteArrayOutputStream()
        private val response = ByteArrayInputStream(output.toByteArray())
        private val exited = CountDownLatch(if (hangs) 1 else 0)
        override fun getOutputStream() = input
        override fun getInputStream() = response
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int { exited.await(); return code }
        override fun exitValue(): Int {
            if (exited.count > 0) throw IllegalThreadStateException()
            return code
        }
        override fun destroy() = exited.countDown()
    }

    @Test fun onlyBoundedOutputFromSuccessfulCommandsIsAccepted() {
        val process = FakeProcess("1-2\n")
        assertEquals("1-2", UsbRecoverySysfs.finishProcess(process, "123", 1000))
        assertEquals("123\n", process.input.toString("UTF-8"))
        assertNull(UsbRecoverySysfs.finishProcess(FakeProcess("1-2", code = 1), "123", 1000))
        assertNull(UsbRecoverySysfs.finishProcess(FakeProcess("x".repeat(4097)), "123", 1000))
    }

    @Test(timeout = 2000) fun stalledCommandIsTerminated() {
        val process = FakeProcess("", hangs = true)
        assertNull(UsbRecoverySysfs.finishProcess(process, "123", 100))
        assertFalse(process.isAlive)
    }
}
