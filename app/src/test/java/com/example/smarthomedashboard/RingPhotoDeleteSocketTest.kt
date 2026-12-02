package com.example.smarthomedashboard

import android.os.Looper
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList

/** `image/delete` отдаёт код ошибки HA — по нему фото звонка решает, забыть ли картинку (аудит 02.12.2026). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class RingPhotoDeleteSocketTest {
    private val server = MockWebServer()
    private var client: HomeAssistantWebSocket? = null

    /** Как HA: удаление — только администратору; неизвестная картинка — `not_found`. */
    private class Peer : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("""{"type":"auth_required"}""") }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val json = JSONObject(text)
            when (json.optString("type")) {
                "auth" -> webSocket.send("""{"type":"auth_ok"}""")
                "image/delete" -> {
                    val id = json.getInt("id")
                    when (json.getString("image_id").first()) {
                        'a' -> webSocket.send("""{"id":$id,"type":"result","success":true,"result":null}""")
                        'b' -> webSocket.send("""{"id":$id,"type":"result","success":false,
                            "error":{"code":"not_found","message":"Unable to find image_id"}}""")
                        'c' -> webSocket.send("""{"id":$id,"type":"result","success":false,
                            "error":{"code":"unauthorized","message":"Unauthorized"}}""")
                        else -> Unit // молчит
                    }
                }
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }

    @After fun tearDown() {
        client?.disconnect()
        shadowOf(Looper.getMainLooper()).idle()
        server.shutdown()
    }

    private fun await(ms: Long, condition: () -> Boolean): Boolean {
        val until = System.nanoTime() + ms * 1_000_000
        while (!condition() && System.nanoTime() < until) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        return condition()
    }

    @Test fun deleteReportsHaErrorCode() {
        server.enqueue(MockResponse().withWebSocketUpgrade(Peer()))
        server.start()
        var connected = false
        val c = HomeAssistantWebSocket("http://127.0.0.1:${server.port}", "TEST-TOKEN", { _, _, _ -> }, { connected = true }, {},
            autoReconnect = false)
        client = c
        c.connect()
        assertTrue(await(3_000) { connected })

        val results = CopyOnWriteArrayList<Pair<Char, String?>>()
        listOf('a', 'b', 'c').forEach { k -> c.deleteUploadedImage(k.toString().repeat(32)) { results += k to it } }
        assertTrue(await(3_000) { results.size == 3 })
        assertEquals(mapOf('a' to null, 'b' to "not_found", 'c' to "unauthorized"), results.toMap())

        val silent = CopyOnWriteArrayList<String?>()
        c.deleteUploadedImage("d".repeat(32)) { silent += it }
        await(300) { false }
        c.disconnect()
        assertTrue(await(1_000) { silent.isNotEmpty() })
        assertEquals("обрыв — неудача без ответа HA", listOf<String?>(RingPhotoPush.DELETE_NO_CONNECTION), silent.toList())
    }
}
