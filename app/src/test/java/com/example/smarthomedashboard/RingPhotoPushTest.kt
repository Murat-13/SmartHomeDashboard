package com.example.smarthomedashboard

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/** Фото звонка в уведомлении на телефон (docs/ring-away-tz.md, «Фото в уведомлении»). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RingPhotoPushTest {
    private val context = RuntimeEnvironment.getApplication()
    private val tile = "door_photo_test"
    private val noHaCamera = DoorbellConfig(rtspSub = "rtsp://192.0.2.10/sub", rtspUser = "admin")
    private val sent = mutableListOf<Map<String, Any>>()
    private val uploads = mutableListOf<ByteArray>()
    private val deleted = mutableListOf<String>()
    private var now = 1_000_000L
    private var nextId = 0
    private lateinit var photo: File
    private val saved = listOf(RingPhotoPush.clock, RingPhotoPush.baseProvider, RingPhotoPush.token, RingPhotoPush.uploader,
        RingPhotoPush.deleter, RingPhotoPush.runner, RingPhotoPush.post)

    @Before fun setUp() {
        DoorbellAway.reset(); RingPhotoPush.reset()
        context.getSharedPreferences("doorbell_ring_photo", 0).edit().clear().commit()
        DoorbellAway.save(context, tile, DoorbellAway.Settings(notifyService = "notify.mobile_app_iphone"))
        DoorbellAway.sender = { _, _, data, done -> sent += data; done(true) }
        RingPhotoPush.clock = { now }
        RingPhotoPush.baseProvider = { "https://ha.example" }
        RingPhotoPush.token = { "секрет" }
        RingPhotoPush.uploader = { _, _, jpeg -> uploads += jpeg; "%032x".format(++nextId) }
        RingPhotoPush.deleter = { id, done -> deleted += id; done(true) }
        RingPhotoPush.runner = { it.run() }
        RingPhotoPush.post = { it.run() }
        photo = File(context.cacheDir, "ring.jpg").apply { writeBytes(ByteArray(2_000) { 7 }) }
    }

    @After fun tearDown() {
        DoorbellAway.reset(); RingPhotoPush.reset()
        DoorbellAway.save(context, tile, DoorbellAway.Settings())
        photo.delete()
        @Suppress("UNCHECKED_CAST") run {
            RingPhotoPush.clock = saved[0] as () -> Long
            RingPhotoPush.baseProvider = saved[1] as () -> String?
            RingPhotoPush.token = saved[2] as (android.content.Context) -> String?
            RingPhotoPush.uploader = saved[3] as (String, String, ByteArray) -> String?
            RingPhotoPush.deleter = saved[4] as (String, (Boolean) -> Unit) -> Unit
            RingPhotoPush.runner = saved[5] as (Runnable) -> Unit
            RingPhotoPush.post = saved[6] as (Runnable) -> Unit
        }
    }

    private fun data(i: Int) = sent[i]["data"] as JSONObject

    @Test fun textFirstThenSilentReplacementWithPhoto() {
        DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
        assertEquals("текст — сразу", 1, sent.size)
        assertFalse(data(0).has("image"))
        RingPhotoPush.photoSaved(context, tile, now, photo)
        assertEquals("фото — вторым уведомлением", 2, sent.size)
        assertEquals("/api/image/serve/00000000000000000000000000000001/original", data(1).getString("image"))
        assertEquals("тот же tag — заменяет первое", data(0).getString("tag"), data(1).getString("tag"))
        assertEquals("без второго звука на iPhone", "passive", data(1).getJSONObject("push").getString("interruption-level"))
        assertFalse(data(1).getJSONObject("push").has("sound"))
        assertTrue("без второго сигнала на Android", data(1).getBoolean("alert_once"))
        assertEquals(sent[0]["message"], sent[1]["message"])
        RingPhotoPush.photoSaved(context, tile, now, photo)
        assertEquals("лучший кадр того же звонка повторно не шлётся", 2, sent.size)
    }

    @Test fun photoBeforeAcknowledgementStillSent() {
        RingPhotoPush.photoSaved(context, tile, now, photo)
        assertTrue(uploads.isEmpty())
        DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
        assertEquals(2, sent.size)
        assertTrue(data(1).has("image"))
    }

    @Test fun noSecondNotificationWhenNotNeededOrImpossible() {
        DoorbellAway.onRing(context, tile, "Калитка", noHaCamera.copy(camera = "camera.door"), now)
        RingPhotoPush.photoSaved(context, tile, now, photo)
        assertEquals("камера в HA — снимок уже в первом уведомлении", 1, sent.size)

        sent.clear(); RingPhotoPush.reset()
        DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
        now += RingPhotoPush.MAX_AGE_MS + 1
        RingPhotoPush.photoSaved(context, tile, now - RingPhotoPush.MAX_AGE_MS - 1, photo)
        assertEquals("давний звонок — без фото", 1, sent.size)

        sent.clear(); RingPhotoPush.reset(); now = 2_000_000L
        DoorbellAway.sender = { _, _, data, done -> sent += data; done(false) }
        DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
        RingPhotoPush.photoSaved(context, tile, now, photo)
        assertTrue("HA не принял текст — фото не грузится", uploads.isEmpty())

        sent.clear(); RingPhotoPush.reset(); now = 3_000_000L
        DoorbellAway.sender = { _, _, data, done -> sent += data; done(true) }
        RingPhotoPush.uploader = { _, _, _ -> null }
        DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
        RingPhotoPush.photoSaved(context, tile, now, photo)
        assertEquals("фото не загрузилось — остаётся текст", 1, sent.size)
    }

    @Test fun keepsLastTenPhotosInHa() {
        repeat(12) {
            now += 1_000
            DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
            RingPhotoPush.photoSaved(context, tile, now, photo)
        }
        assertEquals(listOf("%032x".format(1), "%032x".format(2)), deleted.distinct())
        assertEquals(RingPhotoPush.KEEP, RingPhotoPush.ids(context).size)
        assertEquals("%032x".format(12), RingPhotoPush.ids(context).last())
    }

    @Test fun undeletedPhotosAreNotForgottenAndDeletionIsBounded() {
        val tries = mutableListOf<String>()
        RingPhotoPush.deleter = { id, done -> tries += id; done(false) }
        repeat(60) {
            now += 1_000
            DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
            RingPhotoPush.photoSaved(context, tile, now, photo)
            assertTrue("за звонок — не больше ${RingPhotoPush.DELETE_PER_RING} удалений", tries.size <= RingPhotoPush.DELETE_PER_RING)
            if (it < 59) tries.clear()
        }
        assertEquals("неудалённые фото не забыты", 60, RingPhotoPush.ids(context).size)
        assertEquals("самое старое пробуют удалить первым", "%032x".format(1), tries.first())

        RingPhotoPush.deleter = { id, done -> deleted += id; done(true) }
        repeat(6) {
            now += 1_000
            DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
            RingPhotoPush.photoSaved(context, tile, now, photo)
        }
        assertEquals("после возврата связи остаются последние ${RingPhotoPush.KEEP}", RingPhotoPush.KEEP, RingPhotoPush.ids(context).size)
        assertEquals("%032x".format(1), deleted.first())
    }

    @Test fun uploadSendsTokenOnlyToConnectionAndReadsId() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"id":"0123456789abcdef0123456789abcdef","content_type":"image/jpeg"}"""))
            val id = RingPhotoPush.upload(server.url("/").toString(), "tok", ByteArray(10) { 1 })
            assertEquals("0123456789abcdef0123456789abcdef", id)
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/api/image/upload", request.path)
            assertEquals("Bearer tok", request.getHeader("Authorization"))
            val body = request.body.readUtf8()
            assertTrue(body.contains("name=\"file\"; filename=\"ring.jpg\""))
            assertTrue(body.contains("Content-Type: image/jpeg"))
        }
        MockWebServer().use { other ->
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/api/image/upload")))
                assertNull("перенаправление не выполняется", RingPhotoPush.upload(server.url("/").toString(), "tok", ByteArray(10)))
                assertEquals("токен не ушёл на другой адрес", 0, other.requestCount)
            }
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"id":"../../etc"}"""))
            assertNull("чужой идентификатор не принимается", RingPhotoPush.upload(server.url("/").toString(), "tok", ByteArray(10)))
            server.enqueue(MockResponse().setResponseCode(401))
            assertNull(RingPhotoPush.upload(server.url("/").toString(), "tok", ByteArray(10)))
        }
    }
}
