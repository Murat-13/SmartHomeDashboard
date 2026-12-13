package com.example.smarthomedashboard

import android.os.Looper
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class HomeAssistantWebSocketTest {
    private val servers = mutableListOf<MockWebServer>()
    private val clients = mutableListOf<HomeAssistantWebSocket>()

    private class Peer(private val accept: Boolean = true, private val challenge: Boolean = true) : WebSocketListener() {
        val received = CopyOnWriteArrayList<JSONObject>()
        @Volatile var socket: WebSocket? = null
        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            if (challenge) webSocket.send("""{"type":"auth_required"}""")
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = JSONObject(text)
            received.add(message)
            if (message.optString("type") == "auth") {
                webSocket.send(if (accept) """{"type":"auth_ok"}""" else """{"type":"auth_invalid"}""")
            }
        }
        // Как HA: на кадр закрытия клиента сервер отвечает своим (иначе соединение висит до тайм-аута).
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }

    private fun server(peer: Peer): MockWebServer = MockWebServer().also {
        servers.add(it)
        it.enqueue(MockResponse().withWebSocketUpgrade(peer))
        it.start()
    }

    private fun client(host: String, alternatives: List<String> = emptyList(), retry: Boolean = true,
                       connected: () -> Unit = {}, error: (String) -> Unit = {}, status: (String) -> Unit = {},
                       state: (String, String, JSONObject) -> Unit = { _, _, _ -> }): HomeAssistantWebSocket =
        HomeAssistantWebSocket(host, "test-token", state, connected, {}, alternateHosts = alternatives,
            autoReconnect = retry, onError = error, onStatus = status).also { clients.add(it) }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Condition timed out", condition())
    }

    /** Ждёт условие, сдвигая часы главного потока: выдержки и повторы проб идут по отложенным задачам. */
    private fun awaitAdvancing(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("Condition timed out", condition())
    }

    @After fun cleanup() {
        clients.forEach { it.disconnect() }
        shadowOf(Looper.getMainLooper()).idle()
        servers.forEach { it.shutdown() }
    }

    @Test fun silentSubscriptionWithoutEventsExpiresAndReconnects() {
        val peer = Peer()
        val second = Peer()
        val server = server(peer)
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        val socket = client(server.url("/").toString())
        socket.connect()
        socket.subscribeEntities(listOf("light.test"))
        await { peer.received.any { it.optString("type") == "get_states" } }
        val id = peer.received.first { it.optString("type") == "get_states" }.getInt("id")
        peer.socket!!.send(JSONObject().put("type", "result").put("id", id).put("success", true)
            .put("result", org.json.JSONArray()).toString())
        shadowOf(Looper.getMainLooper()).idleFor(91, TimeUnit.SECONDS)
        awaitAdvancing { second.received.any { it.optString("type") == "get_states" } }
        assertEquals(1, second.received.count { it.optString("type") == "subscribe_events" })
    }

    @Test fun rejectedStateSubscriptionReconnectsAndRequestsNewSnapshot() {
        val peer = Peer()
        val second = Peer()
        val server = server(peer)
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        val socket = client(server.url("/").toString())
        socket.connect()
        socket.subscribeEntities(listOf("light.test"))
        await { peer.received.any { it.optString("type") == "get_states" } }
        val id = peer.received.first { it.optString("type") == "subscribe_events" }.getInt("id")
        peer.socket!!.send(JSONObject().put("type", "result").put("id", id).put("success", false).toString())
        awaitAdvancing { second.received.any { it.optString("type") == "get_states" } }
        assertEquals(1, second.received.count { it.optString("type") == "subscribe_events" })
    }

    @Test fun urlsPreserveSchemesAndNormalizeEndpoint() {
        assertEquals("ws://192.0.2.1:8123/api/websocket", HomeAssistantAddress.webSocketUrl("192.0.2.1:8123"))
        assertEquals("ws://ha.example.invalid:8123/api/websocket", HomeAssistantAddress.webSocketUrl("http://ha.example.invalid:8123"))
        assertEquals("wss://ha.example.invalid/api/websocket", HomeAssistantAddress.webSocketUrl("https://ha.example.invalid"))
        assertEquals("ws://ha.example.invalid/api/websocket", HomeAssistantAddress.webSocketUrl("ws://ha.example.invalid"))
        assertEquals("wss://ha.example.invalid/api/websocket", HomeAssistantAddress.webSocketUrl("wss://ha.example.invalid/api/websocket"))
        assertEquals("wss://ha.example.invalid/api/websocket", HomeAssistantAddress.webSocketUrl("https://ha.example.invalid/"))
    }

    /** Кнопки в уведомлении на телефоне (docs/gate-tz.md, решение 5): подписка — только когда нужна, нажатие доходит. */
    @Test fun notificationActionsSubscribedOnlyWhenWantedAndDelivered() {
        val pressed = mutableListOf<String>()
        try {
            HaEvents.onNotificationAction = { pressed += it }
            val quiet = Peer()
            client(server(quiet).url("/").toString()).apply { connect(); subscribeEntities(listOf("light.test")) }
            await { quiet.received.any { it.optString("type") == "get_states" } }
            assertTrue("Кнопок на телефоне нет — подписки нет", quiet.received.none { it.optString("event_type") == HaEvents.NOTIFICATION_ACTION })
            HaEvents.wanted = { true }
            val peer = Peer()
            client(server(peer).url("/").toString()).apply { connect(); subscribeEntities(listOf("light.test")) }
            await { peer.received.any { it.optString("event_type") == HaEvents.NOTIFICATION_ACTION } }
            val id = peer.received.first { it.optString("event_type") == HaEvents.NOTIFICATION_ACTION }.getInt("id")
            peer.socket!!.send(JSONObject().put("id", id).put("type", "event").put("event", JSONObject()
                .put("event_type", HaEvents.NOTIFICATION_ACTION).put("data", JSONObject().put("action", "SHD_GATE_abc"))).toString())
            await { pressed == listOf("SHD_GATE_abc") }
        } finally {
            HaEvents.wanted = { false }
            HaEvents.onNotificationAction = null
        }
    }

    @Test fun retryDelayIsBoundedAndIncreasing() {
        assertEquals(listOf(2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L),
            (0..6).map { HomeAssistantAddress.retryDelay(it) })
    }

    @Test fun socketOpenDoesNotAuthenticateUntilChallenge() {
        val peer = Peer(challenge = false)
        val server = server(peer)
        var connected = false
        val client = client(server.url("/").toString(), connected = { connected = true })
        client.connect()
        client.subscribeEntities(listOf("light.test"))
        await { peer.socket != null }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(connected)
        assertTrue(peer.received.isEmpty())
        peer.socket!!.send("""{"type":"auth_required"}""")
        await { connected && peer.received.any { it.optString("type") == "get_states" } }
        assertEquals("auth", peer.received.first().getString("type"))
        assertEquals(1, peer.received.count { it.optString("type") == "subscribe_events" })
    }

    @Test fun authenticationFailureFallsBackAndManualDisconnectDoesNotRetry() {
        val local = Peer(accept = false)
        val remote = Peer()
        val first = server(local)
        val second = server(remote)
        var connected = false
        val client = client(first.url("/").toString(), listOf(second.url("/").toString()),
            connected = { connected = true })
        client.connect()
        await { connected }
        assertEquals(second.url("/").toString(), client.getHost())
        client.disconnect()
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.MINUTES)
        assertEquals(1, first.requestCount)
        assertEquals(1, second.requestCount)
    }

    private fun probingClient(local: String, remote: String, onConnected: () -> Unit, onSwitched: () -> Unit = {}) =
        HomeAssistantWebSocket(local, "test-token", { _, _, _ -> }, onConnected, {}, alternateHosts = listOf(remote),
            primaryProbeIntervalMs = 1_000L, onEndpointSwitched = onSwitched).also { clients.add(it) }

    // 0.9.5 (решение владельца 04.11.2026): проба локального адреса авторизуется и сама становится
    // основным соединением — без повторного подключения и без «разрыва» для панели.
    @Test fun returnsToLocalAddressWhenItIsBackWithoutReconnecting() {
        val probe = Peer()
        val remotePeer = Peer()
        // Локальный сначала недоступен, затем отвечает на пробу.
        val local = MockWebServer().also { servers.add(it) }
        local.enqueue(MockResponse().setResponseCode(503))
        local.enqueue(MockResponse().withWebSocketUpgrade(probe))
        local.start()
        val remote = server(remotePeer)
        var connections = 0
        var switches = 0
        val client = probingClient(local.url("/").toString(), remote.url("/").toString(), { connections++ }, { switches++ })
        client.subscribeEntities(listOf("light.test"))
        client.connect()
        await { connections == 1 }
        assertEquals(remote.url("/").toString(), client.getHost())

        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        await { probe.received.any { it.optString("type") == "auth" } }
        awaitAdvancing { switches == 1 }
        assertEquals(local.url("/").toString(), client.getHost())
        assertEquals("Повторного подключения нет", 1, connections)
        // Подписки восстановлены на том же сокете пробы.
        await { probe.received.any { it.optString("type") == "subscribe_events" } }
        assertEquals(2, local.requestCount)
        assertEquals(1, remote.requestCount)
    }

    @Test fun staysOnRemoteWhileLocalIsDownAndChecksAgainLater() {
        val probe = Peer()
        val local = MockWebServer().also { servers.add(it) }
        repeat(2) { local.enqueue(MockResponse().setResponseCode(503)) }
        local.enqueue(MockResponse().withWebSocketUpgrade(probe))
        local.start()
        val remote = server(Peer())
        var connections = 0
        var switches = 0
        val client = probingClient(local.url("/").toString(), remote.url("/").toString(), { connections++ }, { switches++ })
        client.connect()
        await { connections == 1 }

        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        await { local.requestCount == 2 }
        // Неудачная проба не разрывает работающее соединение.
        assertEquals(remote.url("/").toString(), client.getHost())
        assertEquals(1, connections)

        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        await { probe.received.any { it.optString("type") == "auth" } }
        awaitAdvancing { switches == 1 }
        assertEquals(local.url("/").toString(), client.getHost())
        assertEquals(1, connections)
    }

    @Test fun unavailableLocalFallsBackToRemote() {
        val remote = Peer()
        val server = server(remote)
        var connected = false
        client("http://127.0.0.1:1", listOf(server.url("/").toString()),
            retry = false, connected = { connected = true }).connect()
        await { connected }
    }

    @Test fun invalidTokenStopsRetries() {
        val peer = Peer(accept = false)
        val server = server(peer)
        var error = ""
        client(server.url("/").toString(), error = { error = it }).connect()
        await { error.contains("токен") }
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.MINUTES)
        assertEquals(1, server.requestCount)
    }

    @Test fun invalidTokenRetriesAfterLongDelayAndKeepsExplicitTokenStatus() {
        val denied = Peer(accept = false)
        val server = server(denied)
        val recovered = Peer()
        server.enqueue(MockResponse().withWebSocketUpgrade(recovered))
        var status = ""
        var connected = false
        val socket = client(server.url("/").toString(), connected = { connected = true }, status = { status = it })
        socket.connect()
        await { status.contains("10 минут") }
        assertTrue(status.contains("токен"))
        socket.connect() // Resuming must not bypass the token cooldown.
        shadowOf(Looper.getMainLooper()).idleFor(599, TimeUnit.SECONDS)
        assertEquals(1, server.requestCount)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        await { connected }
        assertEquals(2, server.requestCount)
    }

    /** Аудит 25.11.2026, HA-05: отозванный токен пробуется всё реже — 10 минут, час, 6 часов (при блокировке по IP в HA частые попытки — бан). */
    @Test fun revokedTokenIsRetriedLessAndLessOften() {
        val server = server(Peer(accept = false))
        server.enqueue(MockResponse().withWebSocketUpgrade(Peer(accept = false)))
        server.enqueue(MockResponse().withWebSocketUpgrade(Peer(accept = false)))
        var status = ""
        val socket = client(server.url("/").toString(), status = { status = it })
        socket.connect()
        await { status.contains("10 минут") }
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MINUTES)
        await { status.contains("через 60 минут") || status.contains("через 1 ч") }
        assertEquals(2, server.requestCount)
        shadowOf(Looper.getMainLooper()).idleFor(59, TimeUnit.MINUTES)
        assertEquals(2, server.requestCount)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MINUTES)
        await { status.contains("через 6 ч") }
        assertEquals(3, server.requestCount)
        socket.disconnect()
    }

    /** HA-05: сервер принимает вход и сразу рвёт связь — паузы между попытками растут, а не обнуляются каждым «удачным» входом. */
    @Test fun connectionDroppedRightAfterLoginBacksOff() {
        class Dropping : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("""{"type":"auth_required"}""") }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (JSONObject(text).optString("type") == "auth") { webSocket.send("""{"type":"auth_ok"}"""); webSocket.close(1011, "restart") }
            }
        }
        val server = MockWebServer().also { servers.add(it) }
        repeat(4) { server.enqueue(MockResponse().withWebSocketUpgrade(Dropping())) }
        server.start()
        val delays = CopyOnWriteArrayList<String>()
        val socket = client(server.url("/").toString(), status = { if (it.startsWith("Переподключение через")) delays += it.substringBefore(":") })
        socket.connect()
        awaitAdvancing { delays.size >= 3 }
        socket.disconnect()
        assertEquals(listOf("Переподключение через 2 сек.", "Переподключение через 4 сек.", "Переподключение через 8 сек."), delays.take(3))
    }

    /** HA-05: сеть вернулась — отложенная попытка делается сразу, а не через минуту; ожидание после отказа токена не сокращается. */
    @Test fun returnedNetworkRetriesAtOnce() {
        val server = MockWebServer().also { servers.add(it) }
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().withWebSocketUpgrade(Peer()))
        server.start()
        var status = ""
        var connected = false
        val socket = client(server.url("/").toString(), connected = { connected = true }, status = { status = it })
        socket.connect()
        await { status.contains("Переподключение через 2") }
        assertEquals(1, server.requestCount)
        socket.networkReturned()
        await { connected }
        assertEquals(2, server.requestCount)
        socket.disconnect()

        // Обычная неудача, затем отказ токена: вернувшаяся сеть отклонённый токен не повторяет.
        val denied = MockWebServer().also { servers.add(it) }
        denied.enqueue(MockResponse().setResponseCode(500))
        denied.enqueue(MockResponse().withWebSocketUpgrade(Peer(accept = false)))
        denied.start()
        val second = client(denied.url("/").toString(), status = { status = it })
        second.connect()
        awaitAdvancing { status.contains("10 минут") }
        assertEquals(2, denied.requestCount)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        second.networkReturned()
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MINUTES)
        Thread.sleep(700) // запрос, если бы он ушёл, идёт в своём потоке
        assertEquals("после отказа токена сеть попытку не ускоряет", 2, denied.requestCount)
        second.disconnect()
    }

    @Test fun handshakeUnauthorizedAndForbiddenRetryAsTransientFailures() {
        for (code in listOf(401, 403)) {
            val server = MockWebServer().also { servers.add(it) }
            server.enqueue(MockResponse().setResponseCode(code))
            server.enqueue(MockResponse().withWebSocketUpgrade(Peer()))
            server.start()
            var status = ""
            var connected = false
            val socket = client(server.url("/").toString(), connected = { connected = true }, status = { status = it })
            socket.connect()
            await { status.contains("Переподключение") }
            assertTrue(status.contains("HTTP $code"))
            shadowOf(Looper.getMainLooper()).idleFor(1999, TimeUnit.MILLISECONDS)
            assertEquals(1, server.requestCount)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
            await { connected }
            socket.disconnect()
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun disconnectCancelsLongTokenRetry() {
        val server = server(Peer(accept = false))
        var status = ""
        val socket = client(server.url("/").toString(), status = { status = it })
        socket.connect()
        await { status.contains("10 минут") }
        socket.disconnect()
        shadowOf(Looper.getMainLooper()).idleFor(11, TimeUnit.MINUTES)
        assertEquals(1, server.requestCount)
    }

    @Test fun authTimeoutFallsBackAndDuplicateConnectDoesNotOpenAnotherSocket() {
        val silent = Peer(challenge = false)
        val remote = Peer()
        val localServer = server(silent)
        val remoteServer = server(remote)
        var connected = false
        val client = client(localServer.url("/").toString(), listOf(remoteServer.url("/").toString()),
            retry = false, connected = { connected = true })
        client.connect()
        client.connect()
        await { silent.socket != null }
        assertFalse(connected)
        shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.SECONDS)
        await { connected }
        assertEquals(1, localServer.requestCount)
        assertEquals(1, remoteServer.requestCount)
    }

    @Test fun manualDisconnectCancelsScheduledReconnectAndOfflineCommandsAreNotReplayed() {
        val peer = Peer()
        val server = server(peer)
        var connects = 0
        var errors = 0
        val client = client(server.url("/").toString(), connected = { connects++ }, error = { errors++ })
        client.connect()
        await { connects == 1 }
        peer.socket!!.close(1001, "offline")
        await { errors == 1 }
        client.callService("light", "turn_on", "light.test")
        client.disconnect()
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.MINUTES)
        assertEquals(1, server.requestCount)
        assertFalse(peer.received.any { it.optString("type") == "call_service" })
    }

    @Test fun bothServersRejectTokenWithoutRetryLoop() {
        val local = server(Peer(accept = false))
        val remote = server(Peer(accept = false))
        var errors = 0
        client(local.url("/").toString(), listOf(remote.url("/").toString()), error = { errors++ }).connect()
        await { errors == 2 }
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.MINUTES)
        assertEquals(1, local.requestCount)
        assertEquals(1, remote.requestCount)
    }

    @Test fun networkErrorsHaveSpecificMessages() {
        assertTrue(HomeAssistantAddress.errorMessage(java.net.UnknownHostException()).contains("DNS"))
        assertTrue(HomeAssistantAddress.errorMessage(javax.net.ssl.SSLHandshakeException("test")).contains("TLS"))
        assertTrue(HomeAssistantAddress.errorMessage(java.net.SocketTimeoutException()).contains("Тайм-аут"))
        assertTrue(HomeAssistantAddress.errorMessage(java.net.ConnectException()).contains("сети"))
    }

    @Test fun reconnectRestoresStatesForecastAndServiceControl() {
        val first = Peer()
        val second = Peer()
        val server = server(first)
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        var connects = 0
        var errors = 0
        var state = ""
        val client = client(server.url("/").toString(), connected = { connects++ },
            error = { errors++ }, state = { _, value, _ -> state = value })
        client.subscribeEntities(listOf("light.test"))
        client.subscribeForecast("weather.home")
        client.connect()
        await { connects == 1 && first.received.size >= 4 }
        first.socket!!.close(1001, "restart")
        await { errors == 1 }
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
        await { connects == 2 && second.received.size >= 4 }
        assertTrue(second.received.any { it.optString("type") == "subscribe_events" })
        assertTrue(second.received.any { it.optString("type") == "get_states" })
        assertTrue(second.received.any { it.optString("type") == "weather/subscribe_forecast" })
        second.socket!!.send(JSONObject().put("type", "result").put("success", true)
            .put("id", second.received.single { it.optString("type") == "get_states" }.getInt("id"))
            .put("result", org.json.JSONArray("""[{"entity_id":"light.test","state":"on","attributes":{}}]""")).toString())
        await { state == "on" }
        client.callService("light", "turn_off", "light.test")
        await { second.received.any { it.optString("type") == "call_service" } }
        assertEquals(1, second.received.count { it.optString("type") == "subscribe_events" })
    }
    @Test fun serverControlledErrorCodeCannotLeakIntoDiagnosticCallback() {
        val peer=Peer();val errors=CopyOnWriteArrayList<String>();var connected=false
        client(server(peer).url("/").toString(),connected={connected=true},error={errors.add(it)}).connect()
        await{connected}
        peer.socket!!.send(JSONObject().put("type","result").put("id",991).put("success",false)
            .put("error",JSONObject().put("code","FAKE-PRIVATE-KEY-IN-CODE")).toString())
        await{errors.isNotEmpty()}
        assertFalse(errors.joinToString().contains("FAKE-PRIVATE-KEY-IN-CODE"))
    }
    @Test fun forecastErrorCodeCannotLeakIntoDiagnosticCallback() {
        val peer=Peer();val errors=CopyOnWriteArrayList<String>();var connected=false
        val client=client(server(peer).url("/").toString(),connected={connected=true},error={errors.add(it)})
        client.subscribeForecast("weather.fake");client.connect();await{connected}
        await{peer.received.any{it.optString("type")=="weather/subscribe_forecast"}}
        val command=peer.received.last{it.optString("type")=="weather/subscribe_forecast"}
        peer.socket!!.send(JSONObject().put("type","result").put("id",command.getInt("id")).put("success",false)
            .put("error",JSONObject().put("code","FAKE-PRIVATE-FORECAST-CODE")).toString())
        await{errors.isNotEmpty()}
        assertFalse(errors.joinToString().contains("FAKE-PRIVATE-FORECAST-CODE"))
    }

    @Test fun serviceAckCompletesOnlyItsRequestWithoutClaimingAnEntityState() {
        val peer = Peer()
        val errors = mutableListOf<String>()
        var connected = false
        var states = 0
        var finished = 0
        val client = client(server(peer).url("/").toString(), connected = { connected = true },
            error = { errors.add(it) }, state = { _, _, _ -> states++ })
        client.connect()
        await { connected }
        assertTrue(client.callService("switch", "turn_on", "switch.test") { finished++ })
        await { peer.received.any { it.optString("type") == "call_service" } }
        val request = peer.received.single { it.optString("type") == "call_service" }
        peer.socket!!.send(JSONObject().put("type", "result").put("id", request.getInt("id"))
            .put("success", false).put("error", JSONObject().put("code", "artificial-private-code")).toString())
        await { finished == 1 }
        assertEquals(0, states)
        assertEquals(1, errors.size)
        assertFalse(errors.single().contains("artificial-private-code"))
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.SECONDS)
        assertEquals(1, finished)
        assertEquals(1, peer.received.count { it.optString("type") == "call_service" })
    }

    /** Уведомление на телефон (docs/ring-away-tz.md): у `notify` нет сущности — `entity_id` не отправляется. */
    @Test fun serviceWithoutEntityHasNoEntityIdAndServicesListIsReadOnly() {
        val peer = Peer()
        var connected = false
        val client = client(server(peer).url("/").toString(), connected = { connected = true })
        client.connect()
        await { connected }
        var result: ServiceCommandResult? = null
        assertTrue(client.callService("notify", "mobile_app_phone", "", mapOf("message" to "Звонят в калитку")) { result = it })
        await { peer.received.any { it.optString("type") == "call_service" } }
        val request = peer.received.single { it.optString("type") == "call_service" }
        val data = request.getJSONObject("service_data")
        assertFalse("у notify нет entity_id", data.has("entity_id"))
        assertEquals("Звонят в калитку", data.getString("message"))
        peer.socket!!.send(JSONObject().put("type", "result").put("id", request.getInt("id")).put("success", true).toString())
        await { result != null }
        assertEquals(ServiceCommandResult.ACKNOWLEDGED, result)
    }

    @Test fun largeSnapshotAndFastMotionTransitionsStayOrderedOnMainThread() {
        val peer = Peer()
        val batches = mutableListOf<List<HaEntityState>>()
        val motion = mutableListOf<String>()
        val order = mutableListOf<String>()
        var connected = false
        val client = HomeAssistantWebSocket(server(peer).url("/").toString(), "artificial-token",
            { id, value, _ ->
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                if (id == "binary_sensor.motion") { motion.add(value); order.add(value) }
            }, { connected = true }, {}, onStatesSnapshot = {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                batches.add(it); order.add("snapshot")
            }).also { clients.add(it) }
        client.subscribeEntities(emptyList())
        client.connect()
        await { connected && peer.received.any { it.optString("type") == "get_states" } }
        val request = peer.received.last { it.optString("type") == "get_states" }
        val rows = org.json.JSONArray()
        repeat(2000) { rows.put(JSONObject().put("entity_id", "sensor.artificial_$it").put("state", it.toString())) }
        peer.socket!!.send(JSONObject().put("type", "result").put("id", request.getInt("id"))
            .put("success", true).put("result", rows).toString())
        repeat(100) { i ->
            val value = if (i % 2 == 0) "on" else "off"
            peer.socket!!.send(JSONObject().put("type", "event").put("event", JSONObject()
                .put("event_type", "state_changed").put("data", JSONObject().put("entity_id", "binary_sensor.motion")
                    .put("new_state", JSONObject().put("state", value).put("attributes", JSONObject())))).toString())
        }
        await { batches.size == 1 && motion.size == 100 }
        assertEquals(2000, batches.single().size)
        assertEquals("snapshot", order.first())
        assertEquals((0 until 100).map { if (it % 2 == 0) "on" else "off" }, motion)
    }
}
