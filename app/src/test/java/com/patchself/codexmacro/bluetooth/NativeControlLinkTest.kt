package com.patchself.codexmacro.bluetooth

import com.patchself.codexmacro.bluetooth.NativeControlLink.Report
import com.patchself.codexmacro.protocol.CodexFrameDecoder
import com.patchself.codexmacro.protocol.CodexProtocol
import com.patchself.codexmacro.protocol.CodexRpcEngine
import com.patchself.codexmacro.protocol.DecodeResult
import com.patchself.codexmacro.protocol.DeviceStatus
import com.patchself.codexmacro.protocol.LightingSide
import com.patchself.codexmacro.protocol.ThreadLight
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class NativeControlLinkTest {
    private val link = NativeControlLink()

    @Test fun realFramedRequestsAreNotLostBeforeSubscription() {
        val decoder = CodexFrameDecoder()
        val engine = CodexRpcEngine(
            statusProvider = { DeviceStatus(73, false) },
            layerProvider = { 0 },
            threadLightProvider = { ThreadLight() },
            ambientProvider = { LightingSide() },
            keysProvider = { LightingSide() },
            onThreadLights = { },
            onLightingConfig = { _, _ -> },
        )
        link.connect("host-a", 0)
        val request = """{"method":"sys.version","id":9}"""
        val frame = CodexProtocol.frame(request).single()
        val decoded = decoder.consume(frame) as DecodeResult.Complete
        val response = requireNotNull(engine.handle(decoded.json))
        assertTrue(engine.isSupportedRequest(decoded.json))
        assertEquals(emptyList<String>(), link.receive("host-a", engine.isSupportedRequest(decoded.json), response))
        assertFalse(link.nativeReady)
        val sent = link.subscribe("host-a", Report.Vendor, true)!!.single()
        val result = Json.parseToJsonElement(sent).jsonObject
        assertEquals("9", result.getValue("id").jsonPrimitive.content)
        assertEquals(CodexRpcEngine.firmwareVersion, result.getValue("result").jsonObject.getValue("version").jsonPrimitive.content)
        assertTrue(link.nativeReady)
        assertFalse(engine.isSupportedRequest(Json.parseToJsonElement("{}").jsonObject))
        assertFalse(engine.isSupportedRequest(Json.parseToJsonElement("""{"method":"unknown"}""").jsonObject))
        assertTrue(decoder.consume(byteArrayOf(0)) is DecodeResult.Invalid)
    }

    @Test fun freshHostRequiresRealRpcAndVendorCccdInEitherOrder() {
        assertTrue(link.connect("host-a", 0))
        assertFalse(link.nativeReady)
        assertEquals(emptyList<String>(), link.receive("host-a", true, "actual-response"))
        assertFalse(link.nativeReady)
        assertEquals(listOf("actual-response"), link.subscribe("host-a", Report.Vendor, true))
        assertTrue(link.nativeReady)
        assertEquals(emptyList<String>(), link.subscribe("host-a", Report.Vendor, true))
        assertTrue(link.disconnect("host-a"))
        assertTrue(link.connect("host-a", 0))
        assertEquals(emptyList<String>(), link.subscribe("host-a", Report.Vendor, true))
        assertFalse(link.nativeReady)
        assertEquals(listOf("new-response"), link.receive("host-a", true, "new-response"))
        assertTrue(link.nativeReady)
    }

    @Test fun bondedCccdRestoresWithoutRestoringOldRpcOrQueuedReply() {
        assertTrue(link.connect("host-a", 0))
        link.subscribe("host-a", Report.Keyboard, true)
        link.subscribe("host-a", Report.Vendor, true)
        link.receive("host-a", true, "response")
        val saved = link.subscriptionBits
        assertTrue(link.disconnect("host-a"))
        assertTrue(link.connect("host-a", saved))
        assertTrue(link.enabled(Report.Keyboard))
        assertTrue(link.enabled(Report.Vendor))
        assertFalse(link.nativeReady)
        assertEquals(listOf("fresh-response"), link.receive("host-a", true, "fresh-response"))
        assertTrue(link.nativeReady)
        assertTrue(link.disconnect("host-a"))
        assertTrue(link.connect("host-b", 0))
        assertFalse(link.enabled(Report.Keyboard))
        assertFalse(link.enabled(Report.Vendor))
        assertFalse(link.nativeReady)
    }

    @Test fun staleHostAndDuplicateConnectionCannotResetLiveStateOrInjectReplies() {
        assertTrue(link.connect("host-a", 0))
        link.receive("host-a", true, "queued")
        assertFalse(link.connect("host-a", 0))
        assertFalse(link.connect("host-b", 7))
        assertNull(link.subscribe("host-b", Report.Vendor, true))
        assertNull(link.receive("host-b", true, "foreign"))
        assertFalse(link.disconnect("host-b"))
        assertEquals(listOf("queued"), link.subscribe("host-a", Report.Vendor, true))
        assertTrue(link.nativeReady)
        assertTrue(link.disconnect("host-a"))
        assertNull(link.receive("host-a", true, "stale"))
        assertTrue(link.connect("host-b", 0))
        assertEquals(emptyList<String>(), link.subscribe("host-b", Report.Vendor, true))
        assertFalse(link.nativeReady)
    }

    @Test fun unsubscribeInvalidatesSessionAndUnknownRpcDoesNotProveReadiness() {
        link.connect("host-a", 0)
        link.subscribe("host-a", Report.Vendor, true)
        assertEquals(listOf("error-response"), link.receive("host-a", false, "error-response"))
        assertFalse(link.nativeReady)
        link.receive("host-a", true, "known-response")
        assertTrue(link.nativeReady)
        link.subscribe("host-a", Report.Vendor, false)
        assertFalse(link.nativeReady)
        link.subscribe("host-a", Report.Vendor, true)
        assertFalse(link.nativeReady)
    }

    @Test fun deferredResponsesAreBoundedAndNeverLeakAcrossConnections() {
        link.connect("host-a", 0)
        repeat(16) { assertEquals(emptyList<String>(), link.receive("host-a", false, "reply-$it")) }
        assertNull(link.receive("host-a", true, "overflow"))
        assertFalse(link.rpcSeen)
        link.disconnect("host-a")
        link.connect("host-a", 0)
        assertEquals(emptyList<String>(), link.subscribe("host-a", Report.Vendor, true))
        assertFalse(link.nativeReady)
    }
}
