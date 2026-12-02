package me.rerere.rikkihub.web

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.rikkihub.service.notificationUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class WebServerManagerTest {

    @Test
    fun `lan address populates immediately before mdns finishes and stays active continuously`() = runTest {
        val mdnsEnabled = MutableStateFlow(true)
        val mdnsGate = CompletableDeferred<Unit>()
        var registerCalls = 0
        var unregisterCalls = 0

        val controller = WebServerRuntimeController(
            scope = backgroundScope,
            mdnsEnabledFlow = mdnsEnabled,
            currentMdnsEnabled = { mdnsEnabled.value },
            resolveLanAddress = { "192.168.1.50" },
            registerMdns = { port, serviceName, onRegistered ->
                registerCalls++
                mdnsGate.await()
                onRegistered(
                    RegisteredServiceInfo(
                        serviceName = serviceName,
                        hostname = "$serviceName.local",
                        port = port,
                        address = InetAddress.getByName("192.168.1.50"),
                    )
                )
            },
            unregisterMdns = { unregisterCalls++ },
            startEngine = { _, _, _, _ ->
                StartedWebEngine(secure = true, stop = {})
            },
        )

        controller.start(port = 8080, localhostOnly = false)
        runCurrent()

        // LAN IP is immediately available while JmDNS is still probing .local
        assertTrue(controller.state.value.isRunning)
        assertEquals("192.168.1.50", controller.state.value.address)
        assertNull(controller.state.value.hostname)
        assertEquals("https://192.168.1.50:8080", controller.state.value.notificationUrl())

        mdnsGate.complete(Unit)
        runCurrent()

        assertEquals(1, registerCalls)
        assertEquals("rikkihub.local", controller.state.value.hostname)
        assertEquals("192.168.1.50", controller.state.value.address)

        // Remains continuously registered without idle/screen-off drop
        advanceTimeBy(24L * 60 * 60 * 1000)
        runCurrent()

        assertEquals(0, unregisterCalls)
        assertEquals("rikkihub.local", controller.state.value.hostname)
        assertEquals("192.168.1.50", controller.state.value.address)
    }

    @Test
    fun `live toggling mdns enabled dynamically unregisters and reregisters while keeping lan address`() = runTest {
        val mdnsEnabled = MutableStateFlow(true)
        var registerCalls = 0
        var unregisterCalls = 0

        val controller = WebServerRuntimeController(
            scope = backgroundScope,
            mdnsEnabledFlow = mdnsEnabled,
            currentMdnsEnabled = { mdnsEnabled.value },
            resolveLanAddress = { "192.168.1.77" },
            registerMdns = { port, serviceName, onRegistered ->
                registerCalls++
                onRegistered(
                    RegisteredServiceInfo(
                        serviceName = serviceName,
                        hostname = "$serviceName.local",
                        port = port,
                        address = InetAddress.getByName("192.168.1.77"),
                    )
                )
            },
            unregisterMdns = { unregisterCalls++ },
            startEngine = { _, _, _, _ ->
                StartedWebEngine(secure = true, stop = {})
            },
        )

        controller.start(port = 8443, localhostOnly = false)
        runCurrent()

        assertEquals(1, registerCalls)
        assertEquals(0, unregisterCalls)
        assertEquals("rikkihub.local", controller.state.value.hostname)
        assertEquals("192.168.1.77", controller.state.value.address)
        val initialNotificationUrl = controller.state.value.notificationUrl()
        assertEquals("https://192.168.1.77:8443", initialNotificationUrl)

        // Disable mDNS while server is running
        mdnsEnabled.value = false
        runCurrent()

        assertEquals(1, registerCalls)
        assertEquals(1, unregisterCalls)
        assertTrue(controller.state.value.isRunning)
        assertNull(controller.state.value.hostname)
        assertEquals("192.168.1.77", controller.state.value.address)
        assertEquals(initialNotificationUrl, controller.state.value.notificationUrl())

        // Re-enable mDNS while server is running
        mdnsEnabled.value = true
        runCurrent()

        assertEquals(2, registerCalls)
        assertEquals(1, unregisterCalls)
        assertEquals("rikkihub.local", controller.state.value.hostname)
        assertEquals("192.168.1.77", controller.state.value.address)
    }

    @Test
    fun `starting with mdns disabled populates lan address without registering mdns`() = runTest {
        val mdnsEnabled = MutableStateFlow(false)
        var registerCalls = 0
        var unregisterCalls = 0

        val controller = WebServerRuntimeController(
            scope = backgroundScope,
            mdnsEnabledFlow = mdnsEnabled,
            currentMdnsEnabled = { mdnsEnabled.value },
            resolveLanAddress = { "192.168.43.1" },
            registerMdns = { _, _, _ -> registerCalls++ },
            unregisterMdns = { unregisterCalls++ },
            startEngine = { _, _, _, _ -> StartedWebEngine(secure = false, stop = {}) },
        )

        controller.start(port = 8080, localhostOnly = false)
        runCurrent()

        assertTrue(controller.state.value.isRunning)
        assertEquals("192.168.43.1", controller.state.value.address)
        assertNull(controller.state.value.hostname)
        assertEquals(0, registerCalls)
        assertEquals(0, unregisterCalls)
    }

    @Test
    fun `localhost only never resolves lan address or registers mdns even when toggled`() = runTest {
        val mdnsEnabled = MutableStateFlow(true)
        var resolveCalls = 0
        var registerCalls = 0

        val controller = WebServerRuntimeController(
            scope = backgroundScope,
            mdnsEnabledFlow = mdnsEnabled,
            currentMdnsEnabled = { mdnsEnabled.value },
            resolveLanAddress = {
                resolveCalls++
                "192.168.1.50"
            },
            registerMdns = { _, _, _ -> registerCalls++ },
            unregisterMdns = {},
            startEngine = { _, _, _, _ -> StartedWebEngine(secure = false, stop = {}) },
        )

        controller.start(port = 8080, localhostOnly = true)
        runCurrent()

        mdnsEnabled.value = false
        runCurrent()
        mdnsEnabled.value = true
        runCurrent()

        assertEquals(0, resolveCalls)
        assertEquals(0, registerCalls)
        assertNull(controller.state.value.address)
        assertNull(controller.state.value.hostname)
    }

    @Test
    fun `stop called while mdns register is in flight serializes and never leaks registration`() = runTest {
        val mdnsEnabled = MutableStateFlow(true)
        val mdnsGate = CompletableDeferred<Unit>()
        val callOrder = mutableListOf<String>()

        val controller = WebServerRuntimeController(
            scope = backgroundScope,
            mdnsEnabledFlow = mdnsEnabled,
            currentMdnsEnabled = { mdnsEnabled.value },
            resolveLanAddress = { "192.168.1.50" },
            registerMdns = { port, serviceName, onRegistered ->
                callOrder += "register:start"
                mdnsGate.await()
                onRegistered(
                    RegisteredServiceInfo(
                        serviceName = serviceName,
                        hostname = "$serviceName.local",
                        port = port,
                        address = InetAddress.getByName("192.168.1.50"),
                    )
                )
                callOrder += "register:end"
            },
            unregisterMdns = {
                callOrder += "unregister"
            },
            startEngine = { _, _, _, _ ->
                callOrder += "engine:start"
                StartedWebEngine(
                    secure = true,
                    stop = { callOrder += "engine:stop" },
                )
            },
        )

        controller.start(port = 8080, localhostOnly = false)
        runCurrent()
        assertEquals(listOf("engine:start", "register:start"), callOrder)

        // Stop requested while registerMdns is still waiting
        controller.stop()
        assertFalse(controller.state.value.isRunning)
        assertTrue(controller.state.value.isLoading)

        mdnsGate.complete(Unit)
        runCurrent()

        assertEquals(
            listOf("engine:start", "register:start", "register:end", "engine:stop", "unregister"),
            callOrder
        )
        assertFalse(controller.state.value.isRunning)
        assertFalse(controller.state.value.isLoading)
        assertNull(controller.state.value.hostname)
        assertNull(controller.state.value.address)
    }
}
