package com.example.smarthomedashboard

import android.os.Looper
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Аудит «Энергоцентра», этап B, EC-AUD-004: два искусственных HA с одинаковыми entity_id. Пока новый сервер не ответил
 * на get_config, «Энергоцентр» его не знает — ни истории, ни привязки команд; опоздавший ответ прежней сессии не
 * применяется. Только loopback-серверы.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class EnergyCenterSessionTest {
    private val servers = mutableListOf<MockWebServer>()
    private var model: MainViewModel? = null

    private class Peer(val home: String, val holdConfig: Boolean = false) : WebSocketListener() {
        val received = CopyOnWriteArrayList<JSONObject>()
        @Volatile var socket: WebSocket? = null
        @Volatile var pendingConfig: Int? = null
        override fun onOpen(webSocket: WebSocket, response: Response) { socket = webSocket; webSocket.send("""{"type":"auth_required"}""") }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = JSONObject(text)
            received.add(message)
            when (message.optString("type")) {
                "auth" -> webSocket.send("""{"type":"auth_ok"}""")
                "get_states" -> result(webSocket, message.getInt("id"), JSONArray().put(JSONObject().put("entity_id", "sensor.soc").put("state", "50")
                    .put("attributes", JSONObject().put("unit_of_measurement", "%")).put("last_updated", "2026-12-01T10:00:00+00:00")))
                "get_config" -> if (holdConfig) pendingConfig = message.getInt("id") else answerConfig(webSocket, message.getInt("id"))
            }
        }
        fun answerConfig(socket: WebSocket, id: Int) = result(socket, id, JSONObject().put("location_name", home).put("time_zone", "UTC")
            .put("latitude", 1.0).put("longitude", 2.0))
        fun count(type: String) = received.count { it.optString("type") == type }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        private fun result(socket: WebSocket, id: Int, result: Any) =
            socket.send(JSONObject().put("id", id).put("type", "result").put("success", true).put("result", result).toString())
    }

    private fun server(peer: Peer) = MockWebServer().also { servers += it; it.enqueue(MockResponse().withWebSocketUpgrade(peer)); it.start() }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (!condition() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue("Condition timed out", condition())
    }

    private fun settle() = repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    @After fun cleanup() {
        model?.disconnectWebSocket()
        shadowOf(Looper.getMainLooper()).idle()
        servers.forEach { it.shutdown() }
    }

    @Test fun newServerIsQuarantinedUntilItsOwnGetConfig() {
        val a = Peer("Дом A")
        val b = Peer("Дом B", holdConfig = true)
        val serverA = server(a)
        val serverB = server(b)
        val model = MainViewModel().also { model = it }
        val config = EnergyConfig(roles = mapOf(EnergyRoles.BAT_SOC to EnergyConfig.Role(EnergyRoles.BAT_SOC, listOf(EnergyConfig.Source("sensor.soc")))))
        model.energy.setConfigs(listOf(config))
        model.connectWebSocket(serverA.url("/").toString(), "artificial-token", autoReconnect = false)
        // Сервер «Энергоцентру» — только вместе со снимком своего соединения (EC-REV-004): плитка подписана на свои датчики.
        model.subscribeEntities(emptyList())
        await { model.energy.instance != null }
        val keyA = model.energy.instance
        assertEquals(keyA, model.uiState.value.haSession.serverKey)

        // Другой сервер с теми же сущностями: снимок пришёл, get_config ещё нет — сервер не опознан.
        model.connectWebSocket(serverB.url("/").toString(), "artificial-token", autoReconnect = false)
        model.subscribeEntities(emptyList())
        await { b.count("get_states") >= 1 && b.pendingConfig != null }
        settle()
        assertNull("до get_config нового сервера — карантин", model.energy.instance)
        assertNull(model.uiState.value.haSession.serverKey)
        assertEquals("50", model.devices.singleStates["sensor.soc"])

        b.answerConfig(b.socket!!, b.pendingConfig!!)
        await { model.energy.instance != null }
        assertNotEquals("B — другой сервер", keyA, model.energy.instance)
    }
}
