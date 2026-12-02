package com.example.smarthomedashboard

import android.Manifest
import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Разговор: находки аудита 02.12.2026 — режим звука, один разговор на планшет, отказ микрофона, проверочная запись. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TalkAuditTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val audio get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val looper get() = shadowOf(Looper.getMainLooper())

    private class Channel : TalkChannel {
        @Volatile override var alive = true
        val frames = AtomicInteger()
        override fun open() = "тест 16 кГц"
        override fun beginTalkspurt() {}
        override fun send(pcm: ShortArray, count: Int) { if (alive) frames.incrementAndGet() }
        override val wideband get() = true
        override val queued = 0
        override val sentPackets = 0
        override val sentVoice get() = frames.get()
        override fun close() { alive = false }
    }

    private class Street : StreetSource {
        override fun start(rtsp: String, user: String, password: String?, onSound: (Boolean) -> Unit) = onSound(true)
        override fun stop() {}
    }

    private val channels = CopyOnWriteArrayList<Channel>()

    @Before fun setUp() {
        TalkAudioMode.resetForTests()
        TalkChannels.forget()
        TalkChannels.reolink = { _, _, _ -> Channel().also { channels += it } }
        DoorbellVideoView.streetAudio = false
    }

    @After fun tearDown() {
        ShadowAudioRecord.clearSource()
        TalkChannels.reolink = { h, u, p -> BaichuanTalkSession(h, u, p) }
        TalkChannels.forget()
        TalkDebug.end()
        DebugSwitches.resetForTests()
        TalkAudioMode.resetForTests()
    }

    private fun talk(): DoorbellTalk {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        shadowOf(activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val talk = DoorbellTalk(activity) { _, result -> result(null) }
        talk.street = Street()
        talk.prepare("rtsp://127.0.0.1:1/h264Preview_01_sub", "")
        await("канал открыт") { looper.idle(); talk.state == DoorbellTalk.State.READY }
        return talk
    }

    private fun mics() = Thread.getAllStackTraces().keys.count { it.name == "talk-mic" && it.isAlive }

    private fun await(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > until) fail("Не дождались: $what")
            Thread.sleep(10)
        }
    }

    /**
     * Разговор начат во время «Проверить звук»: проверка держала «разговорный» режим, разговор запоминал его как прежний,
     * конец проверки ставил обычный посреди разговора, а конец разговора навсегда оставлял «разговорный».
     */
    @Test fun callDuringSelfCheckKeepsOriginalAudioMode() {
        audio.mode = AudioManager.MODE_NORMAL
        val check = Any()
        TalkAudioMode.hold(context, check) // самопроверка звука идёт
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        val talk = talk()
        talk.startCall()
        looper.idle()
        TalkAudioMode.release(context, check) // проверка уступила разговору и кончилась
        assertEquals("посреди разговора режим остаётся «разговорным»", AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        talk.endCall()
        assertEquals("после разговора — прежний, а не режим проверки", AudioManager.MODE_NORMAL, audio.mode)
        // Наоборот: проверка началась во время разговора и кончилась после него.
        talk.startCall(); looper.idle()
        TalkAudioMode.hold(context, check)
        talk.endCall()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        TalkAudioMode.release(context, check)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        talk.dispose()
    }

    /** Окно звонка «Ответить», пока раскрытая карточка уже в разговоре: разговор на планшете один, прежний завершается. */
    @Test fun secondCallEndsTheFirstOne() {
        audio.mode = AudioManager.MODE_NORMAL
        val card = talk()
        val ring = talk()
        val cardCalls = CopyOnWriteArrayList<Boolean>()
        card.onCall = { cardCalls += it }
        card.startCall(); looper.idle()
        assertTrue(DoorbellTalk.active)
        assertTrue("звук улицы у разговора карточки", DoorbellVideoView.streetAudio)
        ring.startCall(); looper.idle()
        assertFalse("разговор карточки завершён", card.inCall)
        assertEquals(listOf(true, false), cardCalls)
        assertTrue(ring.inCall)
        assertTrue(DoorbellTalk.active)
        assertTrue("звук улицы — у нового разговора", DoorbellVideoView.streetAudio)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        // Прежняя карточка закрывается позже — разговор окна звонка это не трогает.
        card.dispose()
        assertTrue(ring.inCall)
        assertTrue(DoorbellTalk.active)
        ring.endCall()
        assertFalse(DoorbellTalk.active)
        assertFalse(DoorbellVideoView.streetAudio)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        ring.dispose()
    }

    /** Микрофон «умер» (служба звука Android перезапустилась): разговор не шлёт молча тишину — ошибка на экране. */
    @Test fun deadMicrophoneEndsCallWithMessage() {
        val reads = AtomicInteger()
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
                    reads.incrementAndGet(); Thread.sleep(5); return AudioRecord.ERROR_DEAD_OBJECT
                }
            }
        }
        val talk = talk()
        val texts = CopyOnWriteArrayList<String>()
        talk.onState = { _, text -> texts += text }
        talk.startCall()
        await("микрофон перезапускался и разговор завершён: $texts") { looper.idle(); !talk.inCall }
        assertEquals(DoorbellTalk.State.ERROR, talk.state)
        assertTrue(texts.last(), "Микрофон" in texts.last())
        assertFalse(DoorbellTalk.active)
        talk.dispose()
    }

    /** Разовый отказ микрофона: он открывается заново, голос снова идёт в домофон в том же разговоре. */
    @Test fun microphoneIsReopenedAfterOneFailure() {
        await("микрофоны прежних тестов остановлены") { mics() == 0 }
        // Источник спрашивается на каждое чтение; первый открытый микрофон после трёх чтений «умирает» навсегда, как настоящий.
        val records = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<AudioRecord, AtomicInteger>())
        val first = java.util.concurrent.atomic.AtomicReference<AudioRecord?>(null)
        fun opened() = records.size
        ShadowAudioRecord.setSourceProvider { record ->
            first.compareAndSet(null, record)
            val reads = records.getOrPut(record) { AtomicInteger() }
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
                    Thread.sleep(5)
                    return if (record === first.get() && reads.incrementAndGet() > 3) AudioRecord.ERROR_DEAD_OBJECT else sizeInShorts
                }
            }
        }
        val talk = talk()
        talk.startCall(); looper.idle()
        await("микрофон открыт заново") { looper.idle(); opened() >= 2 }
        val before = channels.last().frames.get()
        await("голос снова идёт") { looper.idle(); channels.last().frames.get() > before + 5 }
        assertTrue(talk.inCall)
        talk.endCall()
        talk.dispose()
    }

    /** Поток микрофона кончился сам: следующий start() открывает микрофон заново, а не отвечает «работает» без него. */
    @Test fun microphoneStartsAgainAfterItsThreadDied() {
        val broken = java.util.concurrent.atomic.AtomicBoolean(true)
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
                    Thread.sleep(5)
                    if (broken.get()) throw IllegalStateException("микрофон пропал")
                    return sizeInShorts
                }
            }
        }
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val frames = AtomicInteger()
        val rates = CopyOnWriteArrayList<Int>()
        val mic = MicCapture({ _, _, rate -> frames.incrementAndGet(); rates += rate }, {})
        await("микрофоны прежних тестов остановлены") { mics() == 0 }
        assertTrue(mic.start(context))
        await("поток микрофона кончился") { mics() == 0 }
        broken.set(false)
        assertTrue(mic.start(context, wideband = true))
        await("кадры идут") { frames.get() > 3 }
        assertTrue("кадры помечены частотой своего запуска: $rates", rates.all { it == mic.rate })
        mic.stop()
    }

    private fun debugDir(): File {
        DebugSwitches.resetForTests()
        DebugSwitches.set(context, true)
        return File(context.getExternalFilesDir(null), "talk_debug").apply { mkdirs(); File(this, "on").writeText("") }
    }

    /** Карточку закрыли посреди разговора: проверочная запись кончается, следующая самопроверка в неё не дописывает. */
    @Test fun debugRecordingEndsWhenCardClosesMidCall() {
        val dir = debugDir()
        val talk = talk()
        talk.startCall(); looper.idle()
        talk.dispose()
        TalkDebug.write("street_check", ShortArray(160), 160, 16_000)
        assertFalse("после закрытия карточки запись не идёт", File(dir, "street_check.pcm").exists())
    }

    /** Разговор кончился ошибкой — запись тоже кончается. */
    @Test fun debugRecordingEndsWhenCallFails() {
        val dir = debugDir()
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
                    Thread.sleep(5); return AudioRecord.ERROR_DEAD_OBJECT
                }
            }
        }
        val talk = talk()
        talk.startCall()
        await("разговор завершён ошибкой") { looper.idle(); !talk.inCall }
        TalkDebug.write("street_check", ShortArray(160), 160, 16_000)
        assertFalse(File(dir, "street_check.pcm").exists())
        talk.dispose()
    }

    /** «Проверочный режим» погас посреди записи: дальше ничего не пишется. */
    @Test fun debugRecordingStopsWhenDebugModeExpires() {
        val dir = debugDir()
        var now = System.currentTimeMillis()
        DebugSwitches.now = { now }
        DebugSwitches.set(context, true)
        TalkDebug.begin(context)
        TalkDebug.write("mic", ShortArray(160), 160, 16_000)
        assertTrue(File(dir, "mic.pcm").exists())
        now += (DebugSwitches.HOURS + 1) * 3_600_000
        TalkDebug.write("sent", ShortArray(160), 160, 16_000)
        assertFalse("режим погас — не пишется", File(dir, "sent.pcm").exists())
    }
}
