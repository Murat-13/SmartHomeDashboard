package com.example.smarthomedashboard

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Прогон всей обработки голоса хозяина ([MicChain]) на записи разговора (`TALK_REPLAY` — папка проверочной записи): микрофон
 * (`mic`, с подставной речью ночных проверок), опоры — что играл динамик планшета (`street`) и что ушло в домофон (`sent_ref`),
 * по времени начала дорожек. Выход — `replay_mic.pcm` (что ушло бы в домофон). `ECHO_ENGINE=webrtc` — движок WebRTC.
 * Без папки пропускается.
 */
class MicChainReplayTest {
    private fun pcm(f: File): ShortArray { val b = f.readBytes(); return ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)).toShort() } }
    private fun t0(dir: File, name: String) = File(dir, "$name.t0").takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 0L

    @Test fun replayMicrophoneChain() {
        hostLibrary()
        val path = System.getenv("TALK_REPLAY")
        assumeTrue("нет папки с записями (TALK_REPLAY)", !path.isNullOrBlank() && File(path, "mic.pcm").isFile)
        val dir = File(path!!)
        val mic = pcm(File(dir, "mic.pcm")); val played = pcm(File(dir, "street.pcm")); val sent = pcm(File(dir, "sent_ref.pcm"))
        val rate = DuplexEcho.RATE
        val micT0 = t0(dir, "mic")
        fun lead(name: String) = if (micT0 == 0L || t0(dir, name) == 0L) 0 else ((micT0 - t0(dir, name)) * rate / 1_000_000_000L).toInt()
        val leadPlayed = lead("street"); val leadSent = lead("sent_ref")
        val duplex = DuplexEcho(webrtc = System.getenv("ECHO_ENGINE") == "webrtc").apply { active = true }
        duplex.far.log = {}; duplex.near.log = { println("REPLAY   микрофон: $it") }; duplex.room.log = { println("REPLAY   петля: $it") }
        val chain = MicChain(rate)
        val chunk = rate / 50
        val out = ShortArray(mic.size)
        val afterEcho = ShortArray(mic.size)
        val buf = ShortArray(chunk)
        var wp = 0; var ws = 0; var at = 0
        while (at + chunk <= mic.size) {
            val upP = (at + chunk + leadPlayed).coerceIn(0, played.size)
            if (upP > wp) { duplex.played.write(played.copyOfRange(wp, upP), upP - wp); wp = upP }
            val upS = (at + chunk + leadSent).coerceIn(0, sent.size)
            if (upS > ws) { duplex.sent.write(sent.copyOfRange(ws, upS), upS - ws); ws = upS }
            System.arraycopy(mic, at, buf, 0, chunk)
            val here = at
            chain.process(buf, chunk, duplex, { after, pcm, n -> if (after) System.arraycopy(pcm, 0, afterEcho, here, n) })
            System.arraycopy(buf, 0, out, at, chunk)
            at += chunk
        }
        println("REPLAY   " + duplex.near.summary()); println("REPLAY   " + duplex.room.summary())
        duplex.release()
        File(dir, "replay_mic_aec.pcm").writeBytes(ByteArray(afterEcho.size * 2) { i -> if (i % 2 == 0) afterEcho[i / 2].toByte() else (afterEcho[i / 2].toInt() shr 8).toByte() })
        File(dir, "replay_mic.pcm").writeBytes(ByteArray(out.size * 2) { i -> if (i % 2 == 0) out[i / 2].toByte() else (out[i / 2].toInt() shr 8).toByte() })
    }
}
