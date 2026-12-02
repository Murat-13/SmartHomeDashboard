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
 * через свой адрес HA. Хранятся последние [KEEP] фото, старые удаляются (`image/delete`); если HA не даёт токену
 * удалять (не администратор), новые фото не загружаются — остаётся текст.
 *
 * Токен уходит только на адрес текущего подключения к HA (он уже прошёл проверки адреса), без перенаправлений.
 */
internal object RingPhotoPush {
    private const val TAG = "RingPhotoPush"
    private const val PREFS = "doorbell_ring_photo"
    private const val KEY_IDS = "ids"
    private const val KEY_TRIES = "tries"
    private const val KEY_REFUSED_AT = "delete_refused_at"
    private const val KEY_PROBE_AT = "delete_probe_at"
    const val KEEP = 10
    internal const val DELETE_PER_RING = 10
    /** Предел списка для данных прежних версий; с остановкой загрузок при отказе в правах он не достигается. */
    internal const val TRACKED = 200
    /** Столько неудачных попыток удаления (нет связи, нет ответа, другая ошибка HA) — и фото забывается. */
    internal const val DELETE_TRIES = 3
    /** Загрузок на один звонок: первая и одна повторная (не загрузилось или пришёл кадр лучше). */
    internal const val UPLOADS_PER_RING = 2
    internal const val RETRY_MS = 5_000L
    /** HA отказал в удалении — раз в столько панель проверяет, не дали ли токену права. */
    internal const val PROBE_MS = 24 * 3_600_000L
    /** Звонок старше этого — фото уже неинтересно. */
    const val MAX_AGE_MS = 90_000L
    private const val MAX_BYTES = 4 * 1024 * 1024
    /** Идентификатор картинки службы `image_upload` HA: uuid4 без дефисов. */
    val IMAGE_ID = Regex("^[a-f0-9]{32}$")
    /** Свои коды неудачи удаления ([HomeAssistantWebSocket.deleteUploadedImage]); остальные — коды ошибок HA. */
    const val DELETE_NO_CONNECTION = "no_connection"
    const val DELETE_TIMEOUT = "timeout"
    private const val HA_NOT_FOUND = "not_found"
    private const val HA_UNAUTHORIZED = "unauthorized"

    /** Принятое HA текстовое уведомление о звонке: что повторить с фото. */
    data class Ring(val atMs: Long, val title: String, val domain: String, val service: String, val gates: JSONArray?,
                    val base: String? = baseProvider())

    /** Фото одного звонка плитки: сколько было загрузок, идёт ли загрузка, закончено ли (ушло или отказались). */
    private class Job(val atMs: Long) {
        var uploads = 0
        var uploading = false
        var finished = false
        /** Кадр сохранён заново, пока шла загрузка. */
        var newer = false
    }

    private val rings = mutableMapOf<String, Ring>()
    private val photos = mutableMapOf<String, Pair<Long, File>>()
    private val jobs = mutableMapOf<String, Job>()

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { Thread(it, "ring-photo").apply { isDaemon = true } }

    // ---- Подменяется в тестах ----

    internal var clock: () -> Long = { System.currentTimeMillis() }
    /** Адрес текущего подключения к HA (null — нет авторизованного подключения). */
    internal var baseProvider: () -> String? = { DoorbellHub.httpBase() }
    internal var token: (Context) -> String? = { HaTokenAccess.create(it).read().value?.takeIf { v -> v.isNotBlank() } }
    internal var uploader: (String, String, ByteArray) -> String? = { base, token, jpeg -> upload(base, token, jpeg) }
    /** Удаление картинки: null — удалена, иначе код ошибки (см. [HomeAssistantWebSocket.deleteUploadedImage]). */
    internal var deleter: (String, (String?) -> Unit) -> Unit = { id, result ->
        DoorbellHub.connection?.invoke()?.deleteUploadedImage(id, result) ?: result(DELETE_NO_CONNECTION)
    }
    internal var runner: (Runnable) -> Unit = { io.execute(it) }
    internal var post: (Runnable) -> Unit = { main.post(it) }
    internal var later: (Long, Runnable) -> Unit = { ms, task -> main.postDelayed(task, ms) }

    /** Текстовое уведомление о звонке принято HA. Главный поток. */
    fun ringSent(context: Context, tileId: String, ring: Ring) {
        val photo = synchronized(this) {
            rings[tileId] = ring
            photos[tileId]?.takeIf { it.first == ring.atMs }
        }
        if (photo != null) start(context.applicationContext, tileId)
    }

    /** Кадр звонка [atMs] сохранён в [file] (лучший кадр того же звонка пишется в тот же файл). Любой поток. */
    fun photoSaved(context: Context, tileId: String, atMs: Long, file: File) {
        val ready = synchronized(this) {
            photos[tileId] = atMs to file
            rings[tileId]?.atMs == atMs
        }
        if (ready) start(context.applicationContext, tileId)
    }

    /**
     * Загрузить кадр звонка и отправить уведомление с ним. Звонок закончен только после удачной загрузки: не загрузилось —
     * ещё одна попытка (новым кадром или через [RETRY_MS]); кадр лучше (больше), сохранённый во время загрузки, заменяет
     * загруженный. Всего не больше [UPLOADS_PER_RING] загрузок и одно уведомление с фото на звонок.
     */
    private fun start(app: Context, tileId: String) {
        val (ring, file) = synchronized(this) {
            val ring = rings[tileId] ?: return
            val file = photos[tileId]?.takeIf { it.first == ring.atMs }?.second ?: return
            val job = jobs[tileId]?.takeIf { it.atMs == ring.atMs } ?: Job(ring.atMs).also { jobs[tileId] = it }
            if (job.finished) return
            if (job.uploading) { job.newer = true; return }
            if (job.uploads >= UPLOADS_PER_RING) return
            job.uploads++
            job.uploading = true
            ring to file
        }
        val base = ring.base
        val reason = when {
            clock() - ring.atMs > MAX_AGE_MS -> "звонок уже давний"
            base == null -> "нет связи с HA"
            deleteRefused(app) -> "HA не даёт удалять старые фото (нужен токен администратора)"
            else -> null
        }
        if (reason != null || base == null) {
            finish(tileId, ring.atMs)
            Log.i(TAG, "Фото звонка не отправлено: $reason")
            if (deleteRefused(app)) post(Runnable { probe(app) })
            return
        }
        runner(Runnable { uploadAndSend(app, tileId, ring, base, file) })
    }

    /** Фоновый поток. */
    private fun uploadAndSend(app: Context, tileId: String, ring: Ring, base: String, file: File) {
        val key = token(app)
        if (key == null) { Log.w(TAG, "Фото звонка не отправлено: токен HA недоступен"); finish(tileId, ring.atMs); return }
        var replaced: String? = null
        while (true) {
            val jpeg = try { file.readBytes() } catch (_: Exception) { null }
            val id = if (jpeg == null || jpeg.isEmpty() || jpeg.size > MAX_BYTES) {
                Log.w(TAG, "Фото звонка не прочитано"); null
            } else uploader(base, key, jpeg)?.also { Log.i(TAG, "Фото звонка загружено в HA (${jpeg.size / 1024} КБ)") }
            if (id == null || jpeg == null) {
                if (jpeg != null) Log.w(TAG, "Фото звонка не загружено в HA")
                failed(app, tileId, ring, replaced); return
            }
            if (!betterArrived(tileId, ring.atMs, file, jpeg.size)) {
                val old = replaced
                post(Runnable { send(app, tileId, ring, id, old) }); return
            }
            Log.i(TAG, "Пришёл кадр звонка лучше — загружается он")
            replaced?.let { stale -> post(Runnable { remember(app, null, listOf(stale)) }) }
            replaced = id
        }
    }

    /** После удачной загрузки: загрузить ли ещё раз лучший кадр, или звонок закончен. */
    private fun betterArrived(tileId: String, atMs: Long, file: File, uploaded: Int): Boolean = synchronized(this) {
        val job = jobs[tileId]?.takeIf { it.atMs == atMs }
        val better = job != null && job.newer && job.uploads < UPLOADS_PER_RING && file.length() > uploaded
        if (job != null) {
            job.newer = false
            if (better) job.uploads++ else { job.uploading = false; job.finished = true }
        }
        if (!better) drop(tileId, atMs)
        better
    }

    /** Загрузка не удалась: повторить (новым кадром или через [RETRY_MS]), если попытки остались. Фоновый поток. */
    private fun failed(app: Context, tileId: String, ring: Ring, replaced: String?) {
        if (replaced != null) { // загруженный раньше кадр того же звонка есть — его и отправить
            finish(tileId, ring.atMs)
            post(Runnable { send(app, tileId, ring, replaced, null) }); return
        }
        val retry = synchronized(this) {
            val job = jobs[tileId]?.takeIf { it.atMs == ring.atMs } ?: return
            job.uploading = false
            job.newer = false
            job.uploads < UPLOADS_PER_RING
        }
        if (retry) later(RETRY_MS, Runnable { start(app, tileId) }) else finish(tileId, ring.atMs)
    }

    private fun finish(tileId: String, atMs: Long) = synchronized(this) {
        jobs[tileId]?.takeIf { it.atMs == atMs }?.let { it.uploading = false; it.finished = true }
        drop(tileId, atMs)
    }

    private fun drop(tileId: String, atMs: Long) {
        if (rings[tileId]?.atMs == atMs) rings.remove(tileId)
        if (photos[tileId]?.first == atMs) photos.remove(tileId)
    }

    /** Второе уведомление — с фото. Главный поток. */
    private fun send(app: Context, tileId: String, ring: Ring, id: String, replaced: String?) {
        val message = DoorbellAway.notification(ring.title, "", ring.atMs, tileId, photoPath = "/api/image/serve/$id/original")
        if (ring.gates != null && ring.gates.length() > 0) (message["data"] as? JSONObject)?.put("actions", ring.gates)
        remember(app, id, listOfNotNull(replaced)) // до отправки: фото уже лежит в HA, его надо будет убрать
        DoorbellAway.sender(ring.domain, ring.service, message) { ok ->
            Log.i(TAG, if (ok) "Уведомление с фото звонка отправлено" else "Уведомление с фото звонка не отправлено")
        }
    }

    // ---- Старые фото ----

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun ids(context: Context): List<String> =
        prefs(context).getString(KEY_IDS, "").orEmpty().split(',').filter { IMAGE_ID.matches(it) }

    /** Сколько раз фото уже не удалось удалить. */
    internal fun tries(context: Context): Map<String, Int> =
        prefs(context).getString(KEY_TRIES, "").orEmpty().split(',').mapNotNull { entry ->
            val parts = entry.split(':')
            val n = parts.getOrNull(1)?.toIntOrNull()
            if (parts.size == 2 && IMAGE_ID.matches(parts[0]) && n != null) parts[0] to n else null
        }.toMap()

    private fun store(context: Context, ids: List<String>, tries: Map<String, Int> = tries(context)) =
        prefs(context).edit {
            putString(KEY_IDS, ids.joinToString(","))
            putString(KEY_TRIES, tries.filterKeys { it in ids }.entries.joinToString(",") { "${it.key}:${it.value}" })
        }

    /** HA отказал этому токену в удалении: новые фото не загружаются (иначе они копились бы в HA навсегда). */
    internal fun deleteRefused(context: Context) = prefs(context).getLong(KEY_REFUSED_AT, 0L) != 0L

    /**
     * Запомнить новое фото [id] и удалить из HA те, что старше последних [KEEP], и [extra] (заменённые кадром лучше).
     * Не больше [DELETE_PER_RING] удалений за раз. Главный поток.
     */
    private fun remember(app: Context, id: String?, extra: List<String> = emptyList()) {
        val fresh = listOfNotNull(id)
        val all = (extra + (ids(app) - extra.toSet() - fresh.toSet()) + fresh).takeLast(TRACKED)
        store(app, all)
        if (deleteRefused(app)) return
        (extra + all.dropLast(KEEP)).distinct().take(DELETE_PER_RING).forEach { old -> delete(app, old) }
    }

    /**
     * Удалить фото из HA. Удалено или его там уже нет (`not_found`) — забыть. HA отказал в правах (`unauthorized`: в HA
     * удалять картинки может только администратор, а загружать — любой) — фото остаётся в списке, загрузка новых
     * выключается (проверка прав раз в [PROBE_MS]). Любая другая неудача (нет связи, нет ответа, другая ошибка) —
     * попытка; после [DELETE_TRIES] фото забывается. Главный поток.
     */
    private fun delete(app: Context, id: String) = deleter(id) { code ->
        when (code) {
            null, HA_NOT_FOUND -> store(app, ids(app) - id)
            HA_UNAUTHORIZED -> refused(app)
            else -> {
                val n = (tries(app)[id] ?: 0) + 1
                if (n >= DELETE_TRIES) {
                    Log.w(TAG, "Старое фото звонка не удалено из HA за $DELETE_TRIES попытки ($code) — больше не пробую")
                    store(app, ids(app) - id)
                } else store(app, ids(app), tries(app) + (id to n))
            }
        }
    }

    private fun refused(app: Context) {
        if (deleteRefused(app)) return
        Log.w(TAG, "HA не даёт удалять старые фото звонков (нужен токен администратора) — " +
            "фото в уведомлении выключено, остаётся текст")
        prefs(app).edit { putLong(KEY_REFUSED_AT, clock()); putLong(KEY_PROBE_AT, clock()) }
    }

    /** Не дали ли токену права удалять: не чаще раза в [PROBE_MS] пробуем удалить самое старое фото. Главный поток. */
    private fun probe(app: Context) {
        val p = prefs(app)
        if (clock() - p.getLong(KEY_PROBE_AT, 0L) < PROBE_MS) return
        p.edit { putLong(KEY_PROBE_AT, clock()) }
        val oldest = ids(app).firstOrNull()
        if (oldest == null) { p.edit { remove(KEY_REFUSED_AT) }; return }
        deleter(oldest) { code ->
            if (code == null || code == HA_NOT_FOUND) {
                store(app, ids(app) - oldest)
                prefs(app).edit { remove(KEY_REFUSED_AT) }
                Log.i(TAG, "HA снова даёт удалять фото звонков — фото в уведомлении включено")
                remember(app, null)
            }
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

    internal fun reset() = synchronized(this) { rings.clear(); photos.clear(); jobs.clear() }
}
