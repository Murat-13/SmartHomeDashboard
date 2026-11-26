package com.example.smarthomedashboard.deep

import com.example.smarthomedashboard.EchoLoop
import com.example.smarthomedashboard.WebRtcApm
import com.example.smarthomedashboard.WebRtcEcho
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Библиотека движка WebRTC (`libshd_apm.so`) загружается на этом Android и убирает эхо. */
class WebRtcEngineDeepTest {
    @Test fun libraryLoadsAndCancelsEcho() {
        assertTrue("libshd_apm.so не загрузилась", WebRtcApm.available)
        val n = EchoLoop.BLOCK
        val engine = WebRtcEcho(n)
        val ref = DoubleArray(n); val cap = DoubleArray(n); val out = DoubleArray(n)
        val rnd = java.util.Random(1)
        var prev = 0.0
        var inPower = 0.0; var outPower = 0.0
        val blocks = 16_000 * 8 / n
        // Опора — шум с «речевой» окраской, словами по полсекунды; эхо — она же через 32 мс (как после нашего поиска сдвига), вдвое тише.
        val delay = 2 * n
        val line = DoubleArray(delay)
        var at = 0
        for (b in 0 until blocks) {
            val word = (b / 30) % 3 != 2
            val loud = if (word) 3_000.0 * (0.6 + 0.4 * sin(2 * PI * b / 9.0)) else 0.0
            for (i in 0 until n) {
                prev = 0.9 * prev + rnd.nextGaussian(); ref[i] = loud * prev * 0.3
                cap[i] = 0.5 * line[at]; line[at] = ref[i]; at = (at + 1) % delay
            }
            engine.process(cap, ref, out)
            if (b > blocks / 2) for (i in 0 until n) { inPower += cap[i] * cap[i]; outPower += out[i] * out[i] }
        }
        engine.release()
        assertTrue("эхо тише всего в ${inPower / outPower} раз по мощности", inPower > 30 * outPower)
        assertEquals(n, engine.latency)
    }
}
