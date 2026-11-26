package com.example.smarthomedashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Движок WebRTC за общим интерфейсом ([WebRtcEcho]). Нужна библиотека под компьютер, где идут тесты
 * (`SHD_APM_LIB=<путь к libshd_apm.dylib>`, сборка — tools/webrtc-apm/build.sh host); без неё тесты пропускаются.
 */
class WebRtcEchoTest {
    private val r = EchoSim.RATE

    init { hostLibrary() }

    private fun loop(tap: RefTap) = EchoLoop("проверка", tap, r, 250, 3_000, 6, 1.0, engine = WebRtcEcho(EchoLoop.BLOCK))

    @Test fun echoIsRemovedAndGuestIsKept() {
        assumeTrue("нет библиотеки WebRTC (SHD_APM_LIB)", WebRtcApm.available)
        val own = EchoSim.voice(20.0, 1, 120.0, 4_000.0)
        val echo = EchoSim.farEcho(own, (0.7 * r).toInt() + 37)
        val guest = EchoSim.voice(20.0, 2, 200.0, 1_500.0).also { for (i in 0 until 12 * r) it[i] = 0.0 }
        val tap = RefTap(r)
        val loop = loop(tap)
        val out = EchoSim.run(loop, tap, own, EchoSim.mix(echo, guest, EchoSim.noise(own.size, 15.0, 3)))
        assertTrue("сдвиг найден", loop.locked)
        val quieter = EchoSim.db(EchoSim.power(echo, 6 * r, 12 * r) / EchoSim.power(out, 6 * r, 12 * r))
        assertTrue("эхо тише на $quieter дБ", quieter > 15)
        assertTrue("гость слышен: ${EchoSim.power(out, 12 * r, 20 * r) / EchoSim.power(guest, 12 * r, 20 * r)}",
            EchoSim.power(out, 12 * r, 20 * r) > 0.3 * EchoSim.power(guest, 12 * r, 20 * r))
    }

    /** Без опоры (сдвиг не найден) звук проходит с той же задержкой, что у своего движка, — блок. */
    @Test fun bypassKeepsLatency() {
        assumeTrue("нет библиотеки WebRTC (SHD_APM_LIB)", WebRtcApm.available)
        val engine = WebRtcEcho(EchoLoop.BLOCK)
        val input = DoubleArray(EchoLoop.BLOCK) { it.toDouble() }
        val out = DoubleArray(EchoLoop.BLOCK)
        engine.bypass(input, 1.0, out)
        assertEquals(0.0, out.sum(), 0.0)
        engine.bypass(DoubleArray(EchoLoop.BLOCK), 1.0, out)
        assertEquals(input.toList(), out.toList())
        engine.release()
    }
}

/** Библиотека WebRTC под компьютер, где идут тесты: путь — в `SHD_APM_LIB`. */
internal fun hostLibrary() {
    val path = System.getenv("SHD_APM_LIB")
    if (!path.isNullOrBlank()) WebRtcApm.load = { System.load(path) }
}
