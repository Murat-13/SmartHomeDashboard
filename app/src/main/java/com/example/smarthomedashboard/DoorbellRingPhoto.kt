package com.example.smarthomedashboard

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.edit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Фото звонящего в уведомлении на телефон (docs/ring-away-tz.md, «Фото в уведомлении», решение владельца 27.11.2026).
 *
 * Домофона нет в HA, поэтому снимок `camera_proxy` в уведомление не положить. Панель сама снимает кадр звонка
 * ([RingLog]); как только он сохранён и текстовое уведомление принято HA, кадр загружается в службу картинок HA
 * (`POST /api/image/upload`, как фото людей) и уходит второе уведомление с тем же `tag` и картинкой
 * `/api/image/serve/<id>/original` — оно тихо заменяет первое. Приложение HA на телефоне само берёт картинку
 * через свой адрес HA. Хранятся последние [KEEP] фото, старые удаляются (`image/delete`).
 *
 * Токен уходит только на адрес текущего подключения к HA (он уже прошёл проверки адреса), без перенаправлений.
 */
internal object RingPhotoPush {
    private const val TAG = "RingPhotoPush"
    private const val PREFS = "doorbell_ring_photo"
    private const val KEY_IDS = "ids"
    const val KEEP = 10
    internal const val DELETE_PER_RING = 10
    internal const val TRACKED = 200
    /** Звонок старше этого — фото уже неинтересно. */
    const val MAX_AGE_MS = 90_000L
    private const val MAX_BYTES = 4 * 1024 * 1024
    /** Идентификатор картинки службы `image_upload` HA: uuid4 без дефисов. */
    val IMAGE_ID = Regex("^[a-f0-9]{32}$")

    /** Принятое HA текстовое уведомление о звонке: что повторить с фото. */
    data class Ring(val atMs: Long, val title: String, val domain: String, val service: String, val gates: JSONArray?,
                    val base: String? = baseProvider())

    private val rings = mutableMapOf<String, Ring>()
    private val photos = mutableMapOf<String, Pair<Long, File>>()
    private val done = mutableMapOf<String, Long>()

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { Thread(it, "ring-photo").apply { isDaemon = true } }

    // ---- Подменяется в тестах ----

    internal var clock: () -> Long = { System.currentTimeMillis() }
    /** Адрес текущего подключения к HA (null — нет авторизованного подключения). */
    internal var baseProvider: () -> String? = { DoorbellHub.httpBase() }
    internal var token: (Context) -> String? = { HaTokenAccess.create(it).read().value?.takeIf { v -> v.isNotBlank() } }
    internal var uploader: (String, String, ByteArray) -> String? = { base, token, jpeg -> upload(base, token, jpeg) }
    internal var deleter: (String, (Boolean) -> Unit) -> Unit = { id, result ->
        DoorbellHub.connection?.invoke()?.deleteUploadedImage(id, result) ?: result(false)
    }
    internal var runner: (Runnable) -> Unit = { io.execute(it) }
    internal var post: (Runnable) -> Unit = { main.post(it) }

    /** Текстовое уведомление о звонке принято HA. Главный поток. */
    fun ringSent(context: Context, tileId: String, ring: Ring) {
        val photo = synchronized(this) {
            rings[tileId] = ring
            photos[tileId]?.takeIf { it.first == ring.atMs }
        }
        if (photo != null) start(context.applicationContext, tileId, photo.second)
    }

    /** Кадр звонка [atMs] сохранён в [file]. Любой поток. */
    fun photoSaved(context: Context, tileId: String, atMs: Long, file: File) {
        val ready = synchronized(this) {
            photos[tileId] = atMs to file
            rings[tileId]?.atMs == atMs
        }
        if (ready) start(context.applicationContext, tileId, file)
    }

    private fun start(app: Context, tileId: String, file: File) {
        val ring = synchronized(this) {
            val ring = rings[tileId] ?: return
            if (done[tileId] == ring.atMs) return
            done[tileId] = ring.atMs
            rings.remove(tileId); photos.remove(tileId)
            ring
        }
        if (clock() - ring.atMs > MAX_AGE_MS) { Log.i(TAG, "Фото звонка не отправлено: звонок уже давний"); return }
        val base = ring.base
        if (base == null) { Log.i(TAG, "Фото звонка не отправлено: нет связи с HA"); return }
        runner(Runnable {
            val jpeg = try { file.readBytes() } catch (_: Exception) { null }
            if (jpeg == null || jpeg.isEmpty() || jpeg.size > MAX_BYTES) { Log.w(TAG, "Фото звонка не прочитано"); return@Runnable }
            val key = token(app)
            if (key == null) { Log.w(TAG, "Фото звонка не отправлено: токен HA недоступен"); return@Runnable }
            val id = uploader(base, key, jpeg)
            if (id == null) { Log.w(TAG, "Фото звонка не загружено в HA"); return@Runnable }
            Log.i(TAG, "Фото звонка загружено в HA (${jpeg.size / 1024} КБ)")
            post(Runnable { send(app, tileId, ring, id) })
        })
    }

    /** Второе уведомление — с фото. Главный поток. */
    private fun send(app: Context, tileId: String, ring: Ring, id: String) {
        val message = DoorbellAway.notification(ring.title, "", ring.atMs, tileId, photoPath = "/api/image/serve/$id/original")
        if (ring.gates != null && ring.gates.length() > 0) (message["data"] as? JSONObject)?.put("actions", ring.gates)
        remember(app, id) // до отправки: фото уже лежит в HA, его надо будет убрать
        DoorbellAway.sender(ring.domain, ring.service, message) { ok ->
            Log.i(TAG, if (ok) "Уведомление с фото звонка отправлено" else "Уведомление с фото звонка не отправлено")
        }
    }

    // ---- Старые фото ----

    internal fun ids(context: Context): List<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_IDS, "").orEmpty()
            .split(',').filter { IMAGE_ID.matches(it) }

    private fun store(context: Context, ids: List<String>) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(KEY_IDS, ids.joinToString(",")) }

    /**
     * Запомнить новое фото и удалить из HA те, что старше последних [KEEP]. Неудалённые (нет связи, токен не администратора)
     * не забываются — их попробуют убрать со следующим звонком, но не больше [DELETE_PER_RING] за раз; список ограничен
     * [TRACKED], чтобы при вечном отказе он не рос без предела. Главный поток.
     */
    private fun remember(app: Context, id: String) {
        val all = (ids(app) - id + id).takeLast(TRACKED)
        store(app, all)
        all.dropLast(KEEP).take(DELETE_PER_RING).forEach { old ->
            deleter(old) { ok -> if (ok) store(app, ids(app) - old) }
        }
    }

    // ---- Загрузка ----

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false) // токен — только на адрес подключения
            .build()
    }

    /** `POST /api/image/upload` → идентификатор картинки или null. Блокирующее. */
    internal fun upload(base: String, token: String, jpeg: ByteArray): String? = try {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "ring.jpg", jpeg.toRequestBody("image/jpeg".toMediaType()))
            .build()
        val request = Request.Builder().url(base.trimEnd('/') + "/api/image/upload")
            .header("Authorization", "Bearer $token").post(body).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) { Log.w(TAG, "HA отклонил фото: HTTP ${response.code}"); null }
            else JSONObject(response.body?.string().orEmpty()).optString("id").takeIf { IMAGE_ID.matches(it) }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Фото звонка не загружено: ${e.javaClass.simpleName}"); null
    }

    internal fun reset() = synchronized(this) { rings.clear(); photos.clear(); done.clear() }
}
