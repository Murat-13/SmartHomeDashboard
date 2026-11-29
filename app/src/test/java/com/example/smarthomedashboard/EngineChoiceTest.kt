package com.example.smarthomedashboard

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Движок выбирается один раз на разговор: общий выбор [EchoCore.webrtc] (его меняет и самопроверка звука) не даёт
 * разговору половину одного движка и половину другого.
 */
class EngineChoiceTest {
    init { hostLibrary() }
    private val before = EchoCore.webrtc

    @After fun restore() { EchoCore.webrtc = before }

    @Test fun talkKeepsItsOwnChoiceWhateverTheSharedOneSays() {
        assumeTrue("нет библиотеки WebRTC (SHD_APM_LIB)", WebRtcApm.available)
        EchoCore.webrtc = true
        val own = DuplexEcho(webrtc = false)
        assertFalse(own.webrtcFull)
        assertEquals(listOf(false, false, false), listOf(own.far.onWebrtc, own.near.onWebrtc, own.room.onWebrtc))
        own.release()
        EchoCore.webrtc = false
        val chosen = DuplexEcho(webrtc = true)
        assertTrue(chosen.webrtcFull)
        // Петля комнаты — всегда свой движок (он не резал голос хозяина).
        assertEquals(listOf(true, true, false), listOf(chosen.far.onWebrtc, chosen.near.onWebrtc, chosen.room.onWebrtc))
        assertTrue("микрофон через петлю комнаты, затем WebRTC", chosen.mic === chosen.room)
        chosen.release()
    }
}
