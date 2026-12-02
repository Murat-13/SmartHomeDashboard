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
        RingPhotoPush.deleter, RingPhotoPush.runner, RingPhotoPush.post, RingPhotoPush.later)

    @Before fun setUp() {
        DoorbellAway.reset(); RingPhotoPush.reset()
        context.getSharedPreferences("doorbell_ring_photo", 0).edit().clear().commit()
        DoorbellAway.save(context, tile, DoorbellAway.Settings(notifyService = "notify.mobile_app_iphone"))
        DoorbellAway.sender = { _, _, data, done -> sent += data; done(true) }
        RingPhotoPush.clock = { now }
        RingPhotoPush.baseProvider = { "https://ha.example" }
        RingPhotoPush.token = { "секрет" }
        RingPhotoPush.uploader = { _, _, jpeg -> uploads += jpeg; "%032x".format(++nextId) }
        RingPhotoPush.deleter = { id, done -> deleted += id; done(null) }
        RingPhotoPush.runner = { it.run() }
        RingPhotoPush.post = { it.run() }
        RingPhotoPush.later = { _, task -> task.run() }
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
            RingPhotoPush.deleter = saved[4] as (String, (String?) -> Unit) -> Unit
            RingPhotoPush.runner = saved[5] as (Runnable) -> Unit
            RingPhotoPush.post = saved[6] as (Runnable) -> Unit
            RingPhotoPush.later = saved[7] as (Long, Runnable) -> Unit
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

    private fun ring() {
        now += 1_000
        DoorbellAway.onRing(context, tile, "Калитка", noHaCamera, now)
        RingPhotoPush.photoSaved(context, tile, now, photo)
    }

    /** Список прежней версии: 60 неудалённых фото — удаляются не больше [RingPhotoPush.DELETE_PER_RING] за звонок. */
    @Test fun deletionPerRingIsBoundedAndOldestGoesFirst() {
        context.getSharedPreferences("doorbell_ring_photo", 0).edit()
            .putString("ids", (1..60).joinToString(",") { "%032x".format(1000 + it) }).commit()
        nextId = 2000
        val tries = mutableListOf<String>()
        RingPhotoPush.deleter = { id, done -> tries += id; done(null) }
        ring()
        assertEquals(RingPhotoPush.DELETE_PER_RING, tries.size)
        assertEquals("самое старое пробуют удалить первым", "%032x".format(1001), tries.first())
        repeat(6) { ring() }
        assertEquals("остаются последние ${RingPhotoPush.KEEP}", RingPhotoPush.KEEP, RingPhotoPush.ids(context).size)
    }

    /**
     * Аудит 02.12.2026: `image/delete` в HA — только администратору, а загрузка — любому токену. Раньше фото копились в HA
     * без предела (список помнил 200, остальные забывались). Теперь после отказа новые фото не загружаются.
     */
    @Test fun nonAdminTokenStopsUploadsInsteadOfPilingUpPhotos() {
        RingPhotoPush.deleter = { id, done -> deleted += id; done("unauthorized") }
        repeat(30) { ring() }
        assertTrue(RingPhotoPush.deleteRefused(context))
        assertEquals("загружено только до первого отказа", RingPhotoPush.KEEP + 1, uploads.size)
        assertEquals("неудалённые фото не забыты", RingPhotoPush.KEEP + 1, RingPhotoPush.ids(context).size)
        assertEquals("после отказа — только текст", 30 + RingPhotoPush.KEEP + 1, sent.size)
        assertTrue("удаление не повторяется на каждом звонке", deleted.size <= 2)

        // Через сутки панель проверяет права; дали — фото снова отправляются, старые убираются.
        RingPhotoPush.deleter = { id, done -> deleted += id; done(null) }
        now += RingPhotoPush.PROBE_MS
        ring()
        assertFalse(RingPhotoPush.deleteRefused(context))
        assertEquals(RingPhotoPush.KEEP, RingPhotoPush.ids(context).size)
        val before = uploads.size
        ring()
        assertEquals(before + 1, uploads.size)
    }

    /** Аудит 02.12.2026: неудалённое фото помнилось вечно, а 10 таких останавливали всю уборку. */
    @Test fun deleteGivesUpAfterTriesAndNotFoundCountsAsDeleted() {
        RingPhotoPush.deleter = { id, done -> deleted += id; done(RingPhotoPush.DELETE_TIMEOUT) }
        repeat(30) {
            ring()
            assertTrue("список не растёт", RingPhotoPush.ids(context).size < RingPhotoPush.KEEP + RingPhotoPush.DELETE_TRIES)
        }
        assertEquals("каждое — не больше ${RingPhotoPush.DELETE_TRIES} попыток", RingPhotoPush.DELETE_TRIES,
            deleted.groupingBy { it }.eachCount().values.max())
        assertEquals("%032x".format(1), deleted.first())
        assertFalse(RingPhotoPush.deleteRefused(context))

        RingPhotoPush.deleter = { id, done -> deleted += id; done("not_found") }
        ring()
        assertEquals("уже нет в HA — значит удалено", RingPhotoPush.KEEP, RingPhotoPush.ids(context).size)
        assertTrue(RingPhotoPush.tries(context).isEmpty())
    }

    /** Аудит 02.12.2026: звонок считался сделанным до загрузки — неудачная не повторялась. */
    @Test fun failedUploadIsRetried() {
        var calls = 0
        RingPhotoPush.uploader = { _, _, jpeg -> uploads += jpeg; if (++calls == 1) null else "%032x".format(++nextId) }
        ring()
        assertEquals(2, uploads.size)
        assertEquals("текст и фото", 2, sent.size)
        assertTrue(data(1).has("image"))
    }

    /** Аудит 02.12.2026: кадр окна звонка (HD), сохранённый во время загрузки кадра плитки, пропадал. */
    @Test fun betterFrameDuringUploadReplacesItWithOneNotification() {
        RingPhotoPush.uploader = { _, _, jpeg ->
            uploads += jpeg
            if (uploads.size == 1) { // пока грузится кадр плитки, сохранён кадр окна звонка — больше
                photo.writeBytes(ByteArray(9_000) { 3 })
                RingPhotoPush.photoSaved(context, tile, now, photo)
            }
            "%032x".format(++nextId)
        }
        ring()
        assertEquals(listOf(2_000, 9_000), uploads.map { it.size })
        assertEquals("одно уведомление с фото", 2, sent.size)
        assertEquals("/api/image/serve/${"%032x".format(2)}/original", data(1).getString("image"))
        assertEquals("заменённое фото убрано из HA", listOf("%032x".format(1)), deleted)
        assertEquals(listOf("%032x".format(2)), RingPhotoPush.ids(context))

        RingPhotoPush.photoSaved(context, tile, now, photo)
        assertEquals("после отправки больше не шлётся", 2, sent.size)
        assertEquals(2, uploads.size)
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
