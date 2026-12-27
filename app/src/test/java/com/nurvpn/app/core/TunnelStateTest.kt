package com.nurvpn.app.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Xizmat holati UI'ga yetib borishini va listener olib tashlanishini qulflaydi. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TunnelStateTest {

    private val events = mutableListOf<Pair<String, String?>>()
    private val listener: (String, String?) -> Unit = { s, e -> events.add(s to e) }
    private val badListener: (String, String?) -> Unit = { _, _ -> throw RuntimeException("boom") }

    @After
    fun tearDown() {
        TunnelState.removeListener(listener)
        TunnelState.removeListener(badListener)
    }

    @Test
    fun `notifyServiceState barcha listenerlarga yetadi va xatoga chidamli`() {
        TunnelState.addListener(listener)
        TunnelState.addListener(badListener)

        TunnelState.notifyServiceState("connected")
        TunnelState.notifyServiceState("error", "xato")

        assertEquals(listOf("connected" to null, "error" to "xato"), events)
    }

    @Test
    fun `removeListener dan keyin xabar kelmaydi`() {
        TunnelState.addListener(listener)
        TunnelState.removeListener(listener)
        TunnelState.notifyServiceState("disconnected")
        assertTrue(events.isEmpty())
    }

    @Test
    fun `isConnected bayrog'i o'zgaradi`() {
        TunnelState.isConnected = true
        assertTrue(TunnelState.isConnected)
        TunnelState.isConnected = false
        assertFalse(TunnelState.isConnected)
    }
}
