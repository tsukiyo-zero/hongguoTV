// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

// 内容数据访问入口：封装搜索、详情与播放信息请求；界面层通过此处获取内容数据。

import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** 站点 CDN 在重定向时下发 ttwid 并拦截无 Cookie 的后续请求，内存 Cookie 罐使其自动流转。 */
internal class MemoryCookies : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    // RFC 语义：同名 + 同域 + 同路径的新 Cookie 替换旧值，而不是叠加。
    private fun List<Cookie>.replacedBy(cookies: List<Cookie>) =
        filter { kept ->
                cookies.none {
                    it.name == kept.name && it.domain == kept.domain && it.path == kept.path
                }
            }
            .toMutableList()
            .also { it += cookies }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        store.compute(url.host) { _, kept -> kept.orEmpty().replacedBy(cookies) }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return store[url.host].orEmpty().filter { it.expiresAt > now }
    }
}

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()

internal fun cleanUrl(s: String) =
    s.replace("\\/", "/")
        .replace("\\u002F", "/", ignoreCase = true)
        .replace("\\u0026", "&")
        .replace("&amp;", "&")

data class Series(
    val id: String,
    val title: String,
    val cover: String = "",
    val description: String = "",
    val badge: String = "",
    val tags: String = "",
) {
    fun toJson() =
        JSONObject()
            .put("id", id)
            .put("title", title)
            .put("cover", cover)
            .put("description", description)
            .put("badge", badge)
            .put("tags", tags)

    companion object {
        fun fromJson(o: JSONObject) =
            Series(
                o.str("id"),
                o.str("title"),
                o.str("cover"),
                o.str("description"),
                o.str("badge"),
                o.str("tags"),
            )
    }
}

data class Detail(val series: Series, val episodes: List<String>, val castRecord: String = "")

data class RankPosition(val rank: Int?, val heat: String, val metrics: String = "")

data class ComicRanking(
    val positions: Map<String, RankPosition>,
    val totalPages: Int,
    val updatedText: String,
)

data class TrialHint(val episodeId: String, val episodeCount: Int)

data class CatalogPage(
    val items: List<Series>,
    val hasMore: Boolean,
    val ranking: ComicRanking? = null,
    val discovery: DiscoveryInfo? = null,
    val trialHints: Map<String, TrialHint> = emptyMap(),
)

data class StreamInfo(val url: String, val key: ByteArray?, val quality: String)

/** One playable rendition; width/height are the coded dimensions when the API reports them. */
data class Rendition(
    val quality: Int,
    val codec: String,
    val width: Int?,
    val height: Int?,
    val url: String,
    val key: ByteArray?,
) {
    fun toStreamInfo() = StreamInfo(url, key, if (quality > 0) "${quality}P" else "自动")
}

/**
 * All playable renditions of one episode. Capability-first selection: TV boxes commonly cap AVC
 * decoders at 1920x1088 with width/height checked independently, rejecting portrait sizes.
 */
class StreamLadder(val renditions: List<Rendition>) {
    var storyboard: SeekStoryboard? = null
        internal set

    // 采集画质诊断时填充已过滤的档位数字，不持有原始响应，也不参与选流。
    var excludedBytevc2: List<Int> = emptyList()
        internal set

    // Ascending order: a greater element is the better tier (higher quality, h264 over others).
    // maxWithOrNull picks the best tier; minWithOrNull yields the closest-below fallback.
    private val better =
        compareBy<Rendition> { it.quality }.thenBy { if (it.codec in AVC_LABELS) 1 else 0 }

    fun select(maxQuality: Int, supported: (Rendition) -> Boolean = { true }): Rendition? {
        val pool = renditions.filter(supported).ifEmpty { renditions }
        return pool.filter { it.quality in 1..maxQuality }.maxWithOrNull(better)
            ?: pool.filter { it.quality <= 0 }.maxWithOrNull(better)
            ?: pool.minWithOrNull(better)
    }

    /** select() first, then every lower or equal tier best-first for verified downgrade. */
    fun playbackOrder(
        maxQuality: Int,
        supported: (Rendition) -> Boolean = { true },
    ): List<Rendition> {
        val pick = select(maxQuality, supported) ?: return emptyList()
        val alternates =
            renditions
                .filter { it !== pick && it.quality <= pick.quality }
                .sortedWith(better.reversed())
        return listOf(pick) + alternates
    }

    companion object {
        private val AVC_LABELS = setOf("h264", "avc", "avc1", "avc3")
    }
}

class ContentHttpException(val statusCode: Int) : IOException("内容请求失败（HTTP $statusCode）")

class SearchSessionExpiredException : IOException("搜索结果已过期，请从第 1 页重新搜索")

/** `detail` 仅携带路径代号、HTTP/字节数/协议与注册结果，不含地址与凭据。 */
class EmptyPlaybackResponseException(val detail: String? = null) :
    IOException("播放接口暂时返回空响应，请稍后重试")

/** 连续前台空失败的恢复阈值；全路径已知为空时，还可在本轮剩余额度内提前恢复。 */
private const val IDENTITY_ROTATE_ROUNDS = 2

class ContentRepository
@JvmOverloads
constructor(
    val http: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .cookieJar(MemoryCookies())
            .build(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val playbackSession: PlaybackDeviceSession = PlaybackDeviceSession(),
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    // 签名时钟与应用时钟同源：测试可注入，重签后的 ts/_rticket 保持在同一时间基上。
    private val signer = Signer(clock)

    // 有界恢复状态：部分采样中新会话可以恢复，但不能保证消除所有空响应。
    // prefetch/试播/正式播放可能并发，统一持锁；轮换的网络 I/O 在锁外执行。
    private val playbackIdentityLock = Any()
    private var emptyPlaybackRounds = 0
    private var emptyPlaybackRotated = false
    private var playbackFailureGeneration = 0
    private var playbackRotationResult: Boolean? = null
    private var playbackRotationAt = 0L

    // 榜单页偶发被 CDN 软拦截（空响应或挂起到超时）：收紧超时并单次重试，
    // 让整榜失败在最坏约 15 秒内暴露，而不是分钟级的全局超时。
    private val rankHttp: OkHttpClient by lazy {
        http
            .newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val site = "https://hongguoduanju.com"
    private val suggestionWebId = UUID.randomUUID().toString()
    private val searchTitleSeparators = Regex("[\\p{P}\\s\\p{Z}]+")

    private data class SearchCursor(
        val searchId: String,
        val passback: String,
        val offset: Int?,
        val updatedAt: Long,
    )

    private val searchCursors = linkedMapOf<Triple<ContentType, String, Int>, SearchCursor>()

    private data class UpcomingPlaybackModel(val entry: JSONObject, val savedAt: Long)

    private val upcomingPlaybackModels = linkedMapOf<String, UpcomingPlaybackModel>()
    private val playbackModelOwner = Any()
    private val requestedPlaybackModels = linkedSetOf<String>()

    // 构造并执行内容请求，统一检查 HTTP 状态和响应大小；仅按规则重试临时故障。
    private fun text(
        url: String,
        signed: Signer.Request? = null,
        retryTransient: Boolean = false,
        client: OkHttpClient = http,
        retryEmptyPlayback: Boolean = false,
    ): String {
        val request = signedRequest(url, signed)
        var retries = 0
        while (true) {
            try {
                return fetchOnce(request, client, refreshTicket = retryEmptyPlayback)
            } catch (e: IOException) {
                val temporary = PlayRetryPlan.temporary(e)
                val delay =
                    if (e is EmptyPlaybackResponseException) listOf(700L, 1500L).getOrNull(retries)
                    else if (retries == 0) 700L else null
                if (
                    !retryTransient ||
                        !temporary ||
                        delay == null ||
                        Thread.currentThread().isInterrupted
                )
                    throw e
                // 空响应最多三次读取；连接故障仍只重试一次，不改变搜索、榜单的原有预算。
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw java.io.InterruptedIOException("请求已取消")
                }
                retries++
            }
        }
    }

    // 构造内容请求：站点 UA 与语言头在前，签名头按序覆盖；供 text() 与播放信息重试循环共用。
    private fun signedRequest(url: String, signed: Signer.Request?): Request.Builder {
        val request =
            Request.Builder()
                .url(url)
                .header("User-Agent", VendorConstants.VIDEO_UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
        signed?.headers?.forEach { (k, v) -> request.header(k, v) }
        signed?.body?.let {
            request.post(it.toRequestBody("application/json; charset=utf-8".toMediaType()))
        }
        return request
    }

    /** Sign the final query and body together, using the same registered identity in Medusa.
     * Never refresh _rticket after signing; each retry builds a new signature instead.
     */
    private fun playbackRequest(
        base: String,
        identity: PlaybackDeviceSession.Profile,
        extra: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): Request.Builder {
        val profile = identity.values + mapOf(
            "version_code" to "73932", "manifest_version_code" to "73932",
            "update_version_code" to "73932", "pv_player" to "73932",
            "version_name" to "7.3.9.32",
        )
        val signed = identity.signer(clock, profile)
            .signPlayback(base, profile + extra, body, now = clock())
        // 上游现在校验真签名：旧的占位 x-argus/x-ladon 会被静默丢弃（200 空体）。
        // 用 PlayerSigner（fqapp 的 argus/ladon 移植）按最终 query 重新生成这几个头。
        val query = signed.url.substringAfter('?', "")
        val ticket = query.split('&')
            .firstOrNull { it.startsWith("_rticket=") }
            ?.substringAfter('=')
            ?.toLongOrNull()
        // x-khronos 必须与 URL 的 _rticket 同源，否则签名与 query 对不上。
        val real =
            if (ticket != null) PlayerSigner.headers(query, body, ts = ticket / 1000, ticket = ticket)
            else PlayerSigner.headers(query, body)
        // 旧的占位签名头（x-gorgon/x-helios/x-medusa 等）会被上游当作伪造痕迹，
        // 与真头同时出现必然被拒；这里只保留 UA/Accept 一类普通头。
        val placeholder = setOf(
            "x-gorgon", "x-helios", "x-medusa", "x-argus", "x-ladon", "x-khronos",
            "x-ss-stub", "x-ss-req-ticket", "x-medias", "x-tt-dt",
        )
        val kept = signed.headers.filterKeys { it.lowercase() !in placeholder }
        return signedRequest(signed.url, signed.copy(headers = kept + real)).apply {
            if (identity.cookie.isNotBlank()) header("Cookie", identity.cookie)
        }
    }

    /** 单次请求执行：HTTP 状态、响应大小与空响应判定；重试策略由调用方决定。 */
    private fun fetchOnce(
        request: Request.Builder, client: OkHttpClient, refreshTicket: Boolean,
        rejectEmptyPlayback: Boolean = refreshTicket,
        observed: ((Int, Int?, okhttp3.Protocol) -> Unit)? = null,
    ): String {
        val next =
            request.build().let { original ->
                if (refreshTicket)
                    original
                        .newBuilder()
                        .url(
                            original.url
                                .newBuilder()
                                .setQueryParameter("_rticket", clock().toString())
                                .build()
                        )
                        .build()
                else original
            }
        return RequestScope.execute(client.newCall(next)) { response ->
            if (!response.isSuccessful) {
                observed?.invoke(response.code, null, response.protocol)
                throw ContentHttpException(response.code)
            }
            val body = response.body ?: throw IOException("内容响应为空")
            if (body.contentLength() > 16 * 1024 * 1024) throw IOException("内容响应过大")
            val input = body.byteStream()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() <= 16 * 1024 * 1024) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            val bytes = out.toByteArray()
            if (bytes.size > 16 * 1024 * 1024) throw IOException("内容响应过大")
            observed?.invoke(response.code, bytes.size, response.protocol)
            val content = String(bytes, Charsets.UTF_8)
            if (rejectEmptyPlayback && content.isBlank()) throw EmptyPlaybackResponseException()
            content
        }
    }

    /**
     * 形态「POST v1」：`/novel/player/multi_video_model/v1/`。
     * 2026-11-20 早与 11-22 之外的时段可用；由 [PlaybackShapeMemory] 决定是否优先尝试。
     */
    private fun postModelV1(
        id: String,
        identity: PlaybackDeviceSession.Profile,
        client: OkHttpClient,
        segment: String = "novel/player/multi_video_model/v1/",
    ): JSONObject {
        val payload =
            """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["$id"]}}"""
                .toByteArray()
        val request =
            playbackRequest(
                "https://${PlayRetryPlan.hosts.first()}/$segment",
                identity,
                body = payload,
            )
        val text =
            fetchPlaybackModel(request, client, PlaybackRequestTrace(), PlaybackRequestTrace.Stage.POST)
        val data =
            try {
                JSONObject(text)
            } catch (_: Exception) {
                throw IOException("播放信息格式异常")
            }
        val code = data.optInt("Code", data.optInt("code", 0))
        if (code != 0) throw IOException("播放接口暂不可用（错误码 $code）")
        val map = data.optJSONObject("data") ?: throw IOException("播放信息为空")
        val row = map.optJSONObject(id) ?: throw IOException("播放信息未包含指定剧集")
        return JSONObject().put("video_model", row.opt("video_model") ?: row)
    }

    private fun fetchPlaybackModel(
        request: Request.Builder,
        client: OkHttpClient,
        trace: PlaybackRequestTrace,
        stage: PlaybackRequestTrace.Stage,
    ): String {
        var recorded = false
        val host = request.build().url.host
        return try {
            fetchOnce(request, client, refreshTicket = false, rejectEmptyPlayback = true) { code, bytes, protocol ->
                recorded = true
                trace.response(stage, host, code, bytes, protocol)
            }
        } catch (problem: IOException) {
            if (!recorded) trace.failed(stage, host, problem)
            throw problem
        }
    }

    private fun resetPlaybackFailures() = synchronized(playbackIdentityLock) {
        emptyPlaybackRounds = 0
        emptyPlaybackRotated = false
        playbackRotationResult = null
        playbackFailureGeneration++
    }

    private fun router(url: String) = extractRouter(text(url)).getJSONObject("loaderData")

    private fun card(item: JSONObject): Series {
        val o = item.optJSONObject("video_data") ?: item
        val count =
            o.optInt(
                "episode_cnt",
                o.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0,
            )
        val tags = o.optJSONArray("tags") ?: o.optJSONArray("category_list") ?: JSONArray()
        return Series(
            o.str("series_id"),
            o.str("series_name").ifEmpty { o.str("series_title").ifEmpty { item.str("name") } },
            cleanUrl(o.str("series_cover")),
            o.str("series_intro"),
            o.str("episode_right_text").ifEmpty { if (count > 0) "全 ${count} 集" else "" },
            (0 until minOf(tags.length(), 5)).joinToString(" · ") {
                tags.optJSONObject(it)?.str("name") ?: tags.optString(it)
            },
        )
    }

    private fun valid(rows: List<Series>) =
        rows
            .filter { it.id.matches(VidFormat.PATTERN) && it.title.isNotBlank() }
            .distinctBy { it.id }

    fun comicRanking(page: Int = 1): CatalogPage {
        require(page in 1..100)
        return ComicRank.parse(text("$site/rank/hot-comic-drama?page=$page"), page)
    }

    fun rankPage(board: RankBoard, page: Int = 1): CatalogPage {
        require(page in 1..100)
        // 榜单走收紧超时的专用客户端并重试一次瞬时失败；ttwid 由内存 Cookie 罐自动携带。
        val body =
            text("$site/rank/${board.route}?page=$page", retryTransient = true, client = rankHttp)
        return ComicRank.parse(body, page, board)
    }

    fun rankSnapshot(board: RankBoard): RankSnapshot {
        val first = rankPage(board)
        val meta = first.ranking ?: throw IOException("榜单信息缺失")
        // Public boards currently expose 100 entries across five pages. Never claim
        // a complete board if the upstream size changes beyond this bounded request.
        if (meta.totalPages > 5) throw IOException("榜单页数已变化，请稍后重试")
        val rows = first.items.toMutableList()
        val positions = meta.positions.toMutableMap()
        for (page in 2..meta.totalPages) {
            val next = rankPage(board, page)
            if (next.ranking?.totalPages != meta.totalPages) throw IOException("榜单正在更新，请刷新重试")
            rows += next.items
            positions.putAll(next.ranking.positions)
        }
        return RankSnapshot(board, rows.distinctBy { it.id }, meta.copy(positions = positions))
    }

    fun home(page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(page in 1..100)
        if (type == ContentType.COMIC) return comicRanking(page)
        val data = router("$site/category?tab=1&sort_type=1" + if (page > 1) "&page=$page" else "")
        val section =
            data.optJSONObject("category_page")
                ?: data.optJSONObject("category_$")
                ?: throw IOException("首页数据结构已变化")
        val rows =
            section.optJSONArray("recommendList")
                ?: section.optJSONObject("categoryData")?.optJSONArray("recommendList")
                ?: throw IOException("首页数据暂不可用")
        val items = valid(rows.objects().map(::card))
        val lastPage = section.optJSONObject("pagination")?.optInt("totalPages", 100) ?: 100
        return CatalogPage(items, items.isNotEmpty() && page < minOf(lastPage, 100))
    }

    fun filteredDiscovery(
        selection: DiscoverySelection,
        cursor: DiscoveryCursor? = null,
    ): FilteredDiscoveryPage {
        val values = VendorConstants.device.toMutableMap()
        for (key in
            listOf(
                "version_code",
                "manifest_version_code",
                "update_version_code",
                "pv_player",
            )) values[key] = "73532"
        values["version_name"] = "7.3.5.32"
        val signed =
            signer.sign(
                "https://api5-normal-sinfonlineb.fqnovel.com/reading/distribution/category/landpage/v/",
                values,
                selection.request(cursor).toString().toByteArray(Charsets.UTF_8),
            )
        return FilteredDiscoveryParser.parse(
            text(signed.url, signed, retryTransient = true),
            cursor,
        )
    }

    fun discover(category: DramaCategory, topic: String = "", page: Int = 1): CatalogPage {
        require(
            page in 1..100 && (topic.isEmpty() || topic.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")))
        )
        val path = "/category/${category.route}" + if (topic.isBlank()) "" else "/$topic"
        val data = router("$site$path?page=$page")
        val section =
            data.optJSONObject("category_$")
                ?: data.optJSONObject("category_page")
                ?: throw IOException("分类找剧数据已变化")
        val info = DiscoveryParser.info(section, category, topic, page)
        val rows = section.optJSONArray("recommendList") ?: throw IOException("分类剧集列表缺失")
        val items = valid(rows.objects().map(::card))
        if (rows.length() > 0 && items.isEmpty()) throw IOException("分类剧集格式已变化")
        return CatalogPage(items, items.isNotEmpty() && page < info.totalPages, discovery = info)
    }

    // 按内容类型执行关键词搜索；分页状态由对应的搜索实现维护。
    fun search(keyword: String, page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(keyword.isNotBlank() && keyword.length <= 80 && page in 1..100)
        // The website search does not constrain content type. Never use it for comics.
        if (type == ContentType.COMIC) return appSearch(keyword, page, type)
        try {
            val result = appSearch(keyword, page, type)
            if (result.items.isNotEmpty() || !result.hasMore) return result
        } catch (e: Exception) {
            if (e is SearchSessionExpiredException) throw e
            /* Website fallback for short dramas only. */ }
        return searchAll(keyword, page)
    }

    /** Anonymous first-party website suggestions; pinyin matching is provided by the server. */
    // 获取服务端搜索联想，供遥控搜索输入框展示候选词。
    fun searchSuggestions(keyword: String): List<String> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()
        require(clean.length <= 80)
        return searchSuggestionRows(clean)
            .map {
                it.str("name").ifBlank {
                    it.optJSONArray("display_words")?.optString(0).orEmpty().trim()
                }
            }
            .filter { it.isNotBlank() && it.length <= 80 }
            .distinct()
            .take(8)
    }

    private fun searchSuggestionRows(keyword: String): List<JSONObject> {
        val raw = text(
            "$site/incent_resource/suggestion?app_id=8662&web_id=$suggestionWebId&query=${Signer.encode(keyword)}&count=8"
        )
        return JSONObject(raw).optJSONArray("suggest_list")?.objects()
            ?: throw IOException("搜索联想暂不可用")
    }

    // 官网完整搜索不可用时，首屏只展示联想接口提供的真实剧集。
    fun searchCatalog(keyword: String, page: Int = 1): CatalogPage {
        try {
            return searchAll(keyword, page)
        } catch (problem: ContentHttpException) {
            if (page != 1 || problem.statusCode !in setOf(403, 444)) throw problem

            val items = try {
                valid(searchSuggestionRows(keyword.trim()).mapNotNull { it.optJSONObject("video_data") }.map(::card))
            } catch (failure: Exception) {
                RequestScope.ensureActive()
                if (failure !is IOException && failure !is org.json.JSONException) throw failure
                problem.addSuppressed(failure)
                throw problem
            }
            RequestScope.ensureActive()
            if (items.isEmpty()) throw problem
            // 完整剧名优先，忽略标点和空格差异，其余结果保持服务端顺序。
            val title = keyword.replace(searchTitleSeparators, "")
            val (exact, related) = items.partition {
                title.isNotEmpty() && it.title.replace(searchTitleSeparators, "").equals(title, ignoreCase = true)
            }
            return CatalogPage((exact + related).take(8), false)
        }
    }

    /** The public website now loads cross-category results through its JSON endpoint. */
    fun searchAll(keyword: String, page: Int = 1): CatalogPage {
        require(keyword.isNotBlank() && keyword.length <= 80 && page in 1..100)
        val raw =
            text(
                "$site/api/search/result?query=${Signer.encode(keyword)}&page=$page",
                retryTransient = true,
            )
        val section =
            try {
                JSONObject(raw)
            } catch (_: Exception) {
                throw IOException("搜索响应格式已变化，请稍后重试")
            }
        if (section.has("pageNum") && section.optInt("pageNum") != page)
            throw IOException("搜索页码不匹配，请重新搜索")
        val rows = section.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
        val items = valid(rows.objects().map(::card))
        val more =
            when {
                section.has("hasMore") -> section.optBoolean("hasMore")
                section.optInt("totalPages") > 0 -> page < section.optInt("totalPages")
                else -> page < 100
            }
        return CatalogPage(items, items.isNotEmpty() && page < 100 && more)
    }

    private fun appSearch(keyword: String, page: Int, type: ContentType): CatalogPage {
        val values = VendorConstants.device.toMutableMap()
        for (k in
            listOf(
                "version_code",
                "manifest_version_code",
                "update_version_code",
                "pv_player",
            )) values[k] = "72232"
        values["version_name"] = "7.2.2.32"
        values.putAll(
            linkedMapOf(
                "query" to keyword,
                "count" to "20",
                "offset" to ((page - 1) * 20).toString(),
                "tab_type" to type.searchTab.toString(),
                "bookshelf_search_plan" to "4",
                "use_correct" to "true",
                "user_is_login" to "0",
            )
        )
        val cursor =
            synchronized(searchCursors) {
                val now = clock()
                searchCursors.entries.removeAll {
                    now - it.value.updatedAt > 300000 ||
                        (page == 1 && it.key.first == type && it.key.second == keyword)
                }
                searchCursors[Triple(type, keyword, page - 1)]
            }
        if (type == ContentType.COMIC && page > 1 && cursor == null)
            throw SearchSessionExpiredException()
        cursor?.let {
            if (it.searchId.isNotBlank()) values["search_id"] = it.searchId
            if (it.passback.isNotBlank()) values["passback"] = it.passback
            it.offset
                ?.takeIf { offset -> offset >= 0 }
                ?.let { offset -> values["offset"] = offset.toString() }
        }
        val signed =
            signer.sign(
                "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
                values,
            )
        val data = JSONObject(text(signed.url, signed))
        if (data.optInt("code", -1) != 0) throw IOException("搜索接口暂不可用")
        val tabs =
            data.optJSONArray("search_tabs")
                ?: data.optJSONObject("data")?.optJSONArray("search_tabs")
                ?: throw IOException("搜索格式异常")
        val tab =
            tabs.objects().firstOrNull { it.optInt("tab_type") == type.searchTab }
                ?: throw IOException("${type.label}搜索暂不可用")
        val list = mutableListOf<Series>()
        for (cell in (tab.optJSONArray("data") ?: JSONArray()).objects()) {
            val cells = mutableListOf(cell)
            runCatching { JSONObject(cell.str("lynx_data")).optJSONArray("cell_data")?.objects() }
                .getOrNull()
                ?.let { cells.addAll(it) }
            for (row in cells) {
                val video = row.optJSONArray("video_data")?.objects()?.firstOrNull() ?: continue
                val id =
                    video.str("series_id").ifEmpty {
                        row.str("book_id").ifEmpty { row.str("search_result_id") }
                    }
                val title =
                    row.optJSONObject("search_high_light")
                        ?.optJSONObject("title")
                        ?.str("text")
                        .orEmpty()
                        .ifEmpty { video.str("title").ifEmpty { row.str("cell_name") } }
                val count = video.optInt("episode_cnt")
                list +=
                    Series(
                        id,
                        title,
                        cleanUrl(video.str("cover").ifEmpty { video.str("cover_url") }),
                        video.str("video_desc"),
                        if (count > 0) "全 $count 集" else video.str("rec_text"),
                        video.str("sub_title"),
                    )
            }
        }
        synchronized(searchCursors) {
            searchCursors[Triple(type, keyword, page)] =
                SearchCursor(
                    tab.str("search_id"),
                    tab.str("passback"),
                    tab.str("next_offset").toIntOrNull(),
                    clock(),
                )
            while (searchCursors.size > 100) searchCursors.remove(searchCursors.keys.first())
        }
        return CatalogPage(valid(list), tab.optBoolean("has_more", false) && page < 100)
    }

    private val relatedCache = linkedMapOf<String, RelatedPlan>()

    fun related(id: String, force: Boolean = false): List<RelatedWork> = relatedPlan(id, force).works

    /** 剧终优先复用详情或跨季查询，跨季刚失败时不再重复请求。 */
    fun finale(current: Series, cacheOnly: Boolean = false): SeriesFinale {
        val plan = if (cacheOnly) synchronized(relatedCache) { relatedCache[current.id] }
            else relatedPlan(current.id, false)
        return if (plan == null) SeriesFinale() else RelatedWorks.finale(current, plan)
    }

    private fun relatedPlan(id: String, force: Boolean): RelatedPlan {
        require(id.matches(VidFormat.PATTERN))
        if (!force)
            synchronized(relatedCache) {
                relatedCache[id]?.let {
                    return it
                }
            }
        var failure: Exception? = null
        val values =
            VendorConstants.device.toMutableMap().apply {
                for (key in
                    listOf(
                        "version_code",
                        "manifest_version_code",
                        "update_version_code",
                        "pv_player",
                    )) put(key, "72232")
                put("version_name", "7.2.2.32")
                putAll(
                    mapOf(
                        "scene" to "10",
                        "from" to "detail_page_more_related",
                        "book_id" to id,
                        "new_search_middle_page" to "false",
                        "bookstore_tab_type" to "0",
                        "query_history_removed" to "false",
                        "user_is_login" to "0",
                        "bookstore_tab" to "0",
                        "search_middle_page_version" to "0",
                        "pad_column_detail" to "0",
                        "hot_word_exchange" to "false",
                        "device_level" to "3",
                        "limit" to "0",
                        "offset" to "0",
                        "is_horizontal_screen" to "false",
                        "reader_single_col_from_ip_strategy" to "false",
                    )
                )
            }
        for (host in
            listOf(
                "api5-normal-sinfonlinec.fqnovel.com",
                "api5-normal-hl.fqnovel.com",
                "api5-normal-lf.fqnovel.com",
            )) {
            try {
                val request = signer.sign("https://$host/reading/bookapi/plan/v:version/", values)
                val raw = text(request.url, request)
                if (raw.isBlank()) {
                    failure = IOException("相关作品接口暂无响应")
                    continue
                }
                val rows = RelatedWorks.parsePlan(raw, id)
                synchronized(relatedCache) {
                    relatedCache.remove(id)
                    if (relatedCache.size >= 8) relatedCache.remove(relatedCache.keys.first())
                    relatedCache[id] = rows
                }
                return rows
            } catch (problem: Exception) {
                if (Thread.currentThread().isInterrupted) throw problem
                failure = problem
            }
        }
        throw IOException("相关作品暂时无法加载，请重试", failure)
    }

    fun detail(id: String): Detail = detail(Series(id, ""))

    fun detail(series: Series): Detail {
        val id = series.id
        require(VidFormat.isValid(id))
        var record = ""
        val directory = appDirectoryEpisodes(id) { record = it }
        return resolveDetail(series, directory) {
            router("$site/detail?series_id=$id")
                .optJSONObject("detail_page")
                ?.optJSONObject("seriesDetail") ?: throw IOException("剧集详情暂不可用")
        }.copy(castRecord = record)
    }

    private val castCache = CastCache<List<CastMember>>(20, clock)
    private val profileCache = CastCache<ActorProfile>(5, clock)

    fun cast(detail: Detail): List<CastMember> {
        val roles = CastParser.roles(detail.castRecord)
        if (roles.isNotEmpty()) return roles
        val id = detail.series.id
        require(VidFormat.isValid(id))
        castCache.get(id)?.let { return it }
        val page = router("$site/detail?series_id=$id").getJSONObject("detail_page").getJSONObject("seriesDetail")
        return CastParser.actors(page).also { if (it.isNotEmpty()) castCache.put(id, it) }
    }

    fun cachedActorProfile(id: String) = profileCache.get(id)

    fun actorProfile(id: String): ActorProfile {
        require(CastParser.actorId.matches(id))
        profileCache.get(id)?.let { return it }
        val page = router("$site/character/$id").getJSONObject("character_(id)/page")
        return CastParser.profile(page, id, ::card).also { if (it.works.isNotEmpty()) profileCache.put(id, it) }
    }

    internal fun resolveDetail(series: Series, directory: List<String>, web: () -> JSONObject): Detail {
        // 电视入口已有剧集卡片，目录有效时不依赖网页，避免验证码页阻塞播放。
        val valid = directory.isNotEmpty() && directory.all(VidFormat::isValid) &&
            directory.distinct().size == directory.size
        if (valid && series.title.isNotBlank()) return Detail(series, directory)
        val page = try {
            web()
        } catch (error: Exception) {
            if (!valid || Thread.currentThread().isInterrupted) throw error
            return Detail(series, directory)
        }
        val metadata = card(page).copy(id = series.id)
        if (valid) return Detail(metadata, directory)
        val raw = page.optJSONArray("vid_list") ?: throw IOException("分集暂不可用")
        val episodes = (0 until raw.length()).map { raw.getString(it) }
        if (episodes.isEmpty() || episodes.any { !VidFormat.isValid(it) || it.startsWith("v1_") } ||
            episodes.distinct().size != episodes.size
        ) throw IOException("分集数据异常")
        return Detail(metadata, episodes)
    }

    /**
     * App 目录接口：`GET /reading/bookapi/directory/all_items/v/?book_id=…`
     * 返回 `data.item_data_list[].item_id`（数字分集 id），是当前唯一完整且可播放的分集来源。
     * 失败时返回空列表，由调用方回退到网页详情。
     */
    private fun appDirectoryEpisodes(seriesId: String, record: (String) -> Unit): List<String> =
        try {
            val profile = playbackSession.profile(http)
            val ticket = System.currentTimeMillis()
            val url =
                "https://${PlayRetryPlan.hosts.first()}/reading/bookapi/directory/all_items/v/"
                    .toHttpUrl()
                    .newBuilder()
                    .apply {
                        linkedMapOf(
                            "aid" to "8662",
                            "app_name" to "novelread",
                            "version_code" to "74532",
                            "version_name" to "7.4.5.32",
                            "channel" to "update_64",
                            "device_platform" to "android",
                            "device_type" to "25053RT47C",
                            "device_brand" to "Redmi",
                            "os_version" to "16",
                            "os_api" to "36",
                            "iid" to profile.values.getValue("iid"),
                            "cdid" to profile.values.getValue("cdid"),
                            "device_id" to profile.values.getValue("device_id"),
                            "_rticket" to ticket.toString(),
                            "book_id" to seriesId,
                        ).forEach { (k, v) -> addQueryParameter(k, v) }
                    }
                    .build()
            val signed = MobilePlayback.signer.sign(url.toString(), ByteArray(0), profile.values)
            val request =
                Request.Builder()
                    .url(signed.url)
                    .header("Accept", "application/json")
                    .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
                    .get()
                    .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val text = response.body?.string().orEmpty()
                if (text.isBlank()) return emptyList()
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
                record(root.optJSONObject("data")?.optJSONObject("book_info")?.str("record_info").orEmpty())
                val list = root.optJSONObject("data")?.optJSONArray("item_data_list") ?: return emptyList()
                (0 until list.length())
                    // 任一集缺失都不能跳过，否则后续集号和续播位置会错位。
                    .map { list.optJSONObject(it)?.optString("item_id", "") ?: return emptyList() }
            }
        } catch (problem: Exception) {
            if (Thread.currentThread().isInterrupted) throw problem
            emptyList()
        }

    /**
     * 官方 App 现行的播放模型接口：`GET /reading/bookapi/video_tab/multi_video_model/v1/`。
     *
     * 服务端对播放模型的放行策略按时间窗与「身份 × 路径」波动，注释结论均须带日期快照：
     * - 2026-11-02：旧 `POST /novel/player` 全域名 200+0 字节（无签名形态），GET video_tab 出五档。
     * - 2026-11-05：无签名请求（含本 GET）被验签阶段短路返回空；带签名 POST 曾恢复五档。
     * - 2026-11-06 `--signmatrix` 复测：无签名 GET 稳定空；签名 GET/POST 均可出五档但随身份
     *   波动；同日后续采样中，新连接仍空，同身份同一集静默一分钟后仍空，新会话首发可用。
     *   尚不能区分频率限制、签名/请求指纹校验与身份/路径限制，轮换不保证恢复。
     *   当日缺 Cookie 或 x-ss-stub 的 POST 形态均空，保留完整签名与会话形态。
     * 官方 APK（classes5.dex 的 `RpcOperation`）仍保留这条 GET 路径，参数取自
     * `GetVideoModelRequest` 的 `@SerializedName`（snake_case）；缺任一字段服务端回
     * `100103 PARAM_INVALID`。
     *
     * 失败（非 0 code、空正文、结构不符、网络异常）一律返回 null，由调用方回退签名 POST 旧接口，
     * 调用方按会话健康度、次数和绝对截止时间选择后续路径。
     */
    private fun tabVideoModel(
        id: String,
        identity: PlaybackDeviceSession.Profile,
        trace: PlaybackRequestTrace = PlaybackRequestTrace(),
        transport: OkHttpClient = http,
        strict: Boolean = false,
        compat: Boolean = false,
    ): JSONObject? {
        val extra = mapOf(
            "video_id" to id, "video_id_type" to "0", "device_level" to "1",
            "need_all_video_definition" to "1", "need_mp4_align" to "0",
            "use_os_player" to "0", "video_platform" to "1024", "source" to "0",
            "from_video_id" to "",
        ) +
            // 官方播放器的兼容路径参数（issue #56 实测形态）。仅诊断旁路按需携带，
            // 正式取源路径保持默认关闭。
            if (compat) mapOf("codec_type" to "0", "force_codec" to "h264") else emptyMap()
        // One preferred request; the legacy path retains the bounded cross-host retry budget.
        for (host in listOf(PlayRetryPlan.hosts.first())) {
            val request = playbackRequest(
                "https://$host/reading/bookapi/video_tab/multi_video_model/v1/",
                identity, extra,
            )
            val text =
                try {
                    fetchPlaybackModel(request, transport, trace, PlaybackRequestTrace.Stage.GET)
                } catch (problem: IOException) {
                    if (strict || Thread.currentThread().isInterrupted) throw problem
                    continue
                } catch (problem: RuntimeException) {
                    continue
                }
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) { trace.rejected(); continue }
            val code = root.optInt("code", root.optInt("Code", -1))
            if (code != 0) { trace.rejected(code); continue }
            val data = root.optJSONObject("data") ?: continue
            val rows = data.optJSONObject("video_model_data") ?: data
            val row = rows.optJSONObject(id) ?: continue
            val raw = row.opt("video_model") ?: continue
            val model =
                (when (raw) {
                    is JSONObject -> raw
                    is String -> runCatching { JSONObject(raw) }.getOrNull()
                    else -> null
                }) ?: continue
            if ((model.optJSONArray("video_list")?.length() ?: 0) == 0) continue
            return JSONObject().put("video_model", model)
        }
        return null
    }

    /** 诊断旁路：返回原始 video_list 各档（含 bytevc2），不参与正式播放路径；relay 探针专用。 */
    fun rawVideoModel(id: String, compat: Boolean = false): List<Rendition> {
        require(id.matches(VidFormat.PATTERN))
        val entry = tabVideoModel(id, playbackSession.profile(http), compat = compat) ?: return emptyList()
        val model = entry.optJSONObject("video_model") ?: JSONObject(entry.str("video_model"))
        return model.optJSONArray("video_list")?.objects().orEmpty().mapNotNull { row ->
            runCatching {
                val meta = row.optJSONObject("video_meta") ?: return@runCatching null
                val encryption = row.optJSONObject("encrypt_info") ?: return@runCatching null
                val codec = meta.str("codec_type").lowercase()
                val url = cleanUrl(row.str("main_url"))
                if (codec.isBlank() || (!url.startsWith("https://") && !url.startsWith("http://")))
                    return@runCatching null
                val key =
                    encryption
                        .str("spade_a")
                        .takeIf(String::isNotBlank)
                        ?.let(MediaCrypto::deriveKey)
                if (
                    key == null &&
                        encryption.opt("encrypt") !in listOf(false, 0, "0", "false")
                )
                    return@runCatching null
                Rendition(
                    qualityNumber(meta.str("definition")),
                    codec,
                    dimension(meta, "vwidth", "width"),
                    dimension(meta, "vheight", "height"),
                    url,
                    key,
                )
            }.getOrNull()
        }
    }

    fun stream(
        id: String,
        maxQuality: Int = 1080,
        supported: (Rendition) -> Boolean = { true },
    ): StreamInfo {
        val selected =
            streamLadder(id).select(maxQuality, supported)
                ?: throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        val info = selected.toStreamInfo()
        return if (selected.quality > maxQuality) info.copy(quality = info.quality + "（兼容资源）")
        else info
    }

    /** 使用已实测的新签名协议；前台八秒、后台两秒，后台不得触发设备注册。 */
    @JvmOverloads
    fun streamLadder(
        id: String, metadataAhead: List<String> = emptyList(), speculative: Boolean = false,
        collectQuality: Boolean = false,
    ): StreamLadder {
        require(id.matches(VidFormat.PATTERN))
        require(metadataAhead.size <= 2 && metadataAhead.all { it.matches(VidFormat.PATTERN) })
        RequestScope.ensureActive()
        val firstRead = synchronized(requestedPlaybackModels) { requestedPlaybackModels.add(id).also {
            while (requestedPlaybackModels.size > 64) requestedPlaybackModels.remove(requestedPlaybackModels.first())
        } }
        val handoff = if (firstRead) playbackSession.takeModel(id, playbackModelOwner, clock()) else null
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(if (speculative) 2000 else 8000)
        return RequestScope.withDeadline(deadline) {
            if (handoff != null) {
                try {
                    return@withDeadline parsePlaybackEntry(handoff, collectQuality = collectQuality)
                } catch (_: IOException) {
                    RequestScope.ensureActive()
                }
            }
            fun transport(): OkHttpClient {
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remaining <= 0) throw java.net.SocketTimeoutException("播放信息读取超时")
                return http.newBuilder().connectTimeout(minOf(remaining, 4000), TimeUnit.MILLISECONDS)
                    .readTimeout(minOf(remaining, 4000), TimeUnit.MILLISECONDS)
                    .callTimeout(remaining, TimeUnit.MILLISECONDS).build()
            }
            val identity = if (speculative) playbackSession.currentProfile()
                ?: throw IOException("后台播放准备等待前台设备注册")
                else playbackSession.profile(transport())
            fun fetch(profile: PlaybackDeviceSession.Profile, fresh: Boolean = false): Pair<JSONObject, StreamLadder> {
                // 平台在 GET / POST player / POST v1 三种形态间反复切换；
                // 按「上次成功的形态优先」依次尝试，成功即记住，避免每次改常量发版。
                val shapes = PlaybackShapeMemory.order()
                var last: IOException? = null
                return try {
                    for ((index, shape) in shapes.withIndex()) {
                        // 均分剩余预算：否则第一条形态超时会吃掉全部额度，后面两条根本试不到。
                        val left =
                            TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
                        val budget = (left / (shapes.size - index)).coerceAtLeast(600)
                        val client =
                            transport()
                                .newBuilder()
                                .callTimeout(budget, TimeUnit.MILLISECONDS)
                                .readTimeout(minOf(budget, 4000), TimeUnit.MILLISECONDS)
                                .connectTimeout(minOf(budget, 4000), TimeUnit.MILLISECONDS)
                                .let {
                                    if (fresh)
                                        it.connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
                                    else it.build()
                                }
                        try {
                            val model =
                                when (shape.path) {
                                    PlaybackPath.POST_PRELOAD ->
                                        MobilePlayback.preloadModel(
                                            id,
                                            profile.values,
                                            client,
                                            MobilePlayback.signer,
                                            clock(),
                                        )
                                    PlaybackPath.GET_VIDEO_TAB ->
                                        if (shape.signer == PlaybackSigner.V5)
                                            MobilePlayback.getVideoTab(
                                                id,
                                                profile.values,
                                                client,
                                                MobilePlayback.signer,
                                                clock(),
                                            )
                                        else
                                            tabVideoModel(id, profile, PlaybackRequestTrace(), client)
                                                ?: throw EmptyPlaybackResponseException(
                                                    "shape=${shape.label}"
                                                )
                                    PlaybackPath.POST_PLAYER ->
                                        if (shape.signer == PlaybackSigner.V5)
                                            MobilePlayback.model(
                                                id,
                                                profile.values,
                                                client,
                                                MobilePlayback.signer,
                                                clock(),
                                                segment = shape.path.segment,
                                            )
                                        else
                                            postModelV1(
                                                id,
                                                profile,
                                                client,
                                                segment = shape.path.segment,
                                            )
                                    PlaybackPath.POST_VIDEO_MODEL ->
                                        if (shape.signer == PlaybackSigner.V5)
                                            MobilePlayback.videoModelCurrent(
                                                id,
                                                profile.values,
                                                client,
                                                MobilePlayback.signer,
                                                clock(),
                                            )
                                        else postModelV1(id, profile, client, segment = shape.path.segment)
                                    PlaybackPath.POST_V1 ->
                                        if (shape.signer == PlaybackSigner.V5)
                                            MobilePlayback.model(
                                                id,
                                                profile.values,
                                                client,
                                                MobilePlayback.signer,
                                                clock(),
                                                segment = shape.path.segment,
                                            )
                                        else
                                            postModelV1(
                                                id,
                                                profile,
                                                client,
                                                segment = shape.path.segment,
                                            )
                                }
                            val ladder = parsePlaybackEntry(model, client, collectQuality)
                            RequestScope.ensureActive()
                            PlaybackShapeMemory.success(
                                shape,
                                missedBoth = !speculative && index >= PlaybackShape.fullLadder.size &&
                                    shapes.take(index).containsAll(PlaybackShape.fullLadder),
                            )
                            return model to ladder
                        } catch (error: IOException) {
                            RequestScope.ensureActive()
                            PlaybackShapeMemory.failure(shape)
                            last = error
                        } finally {
                            if (fresh) client.connectionPool.evictAll()
                        }
                    }
                    throw last ?: IOException("播放接口暂不可用")
                } catch (error: IOException) {
                    throw error
                }
            }
            var owner = identity
            val (model, ladder) = try { fetch(identity) } catch (error: EmptyPlaybackResponseException) {
                RequestScope.ensureActive()
                val mayRotate = synchronized(playbackIdentityLock) {
                    if (!speculative && (!emptyPlaybackRotated || clock() - playbackRotationAt >= 30_000)) {
                        emptyPlaybackRotated = true
                        playbackRotationAt = clock()
                        true
                    } else false
                }
                if (!mayRotate || !playbackSession.rotate(transport(), identity)) throw error
                owner = playbackSession.profile(transport())
                fetch(owner, fresh = true)
            }
            RequestScope.ensureActive()
            owner.offerModel(id, model, playbackModelOwner, clock())
            ladder
        }
    }

    /** 保留旧传输供离线协议回归使用；正式播放只走上面的 v5 入口。 */
    @JvmOverloads
    internal fun legacyStreamLadder(id: String, metadataAhead: List<String> = emptyList(), speculative: Boolean = false): StreamLadder {
        require(id.matches(VidFormat.PATTERN))
        require(metadataAhead.size <= 2 && metadataAhead.all { it.matches(VidFormat.PATTERN) })
        val firstRead = synchronized(requestedPlaybackModels) {
            val first = requestedPlaybackModels.add(id)
            while (requestedPlaybackModels.size > 64) requestedPlaybackModels.remove(requestedPlaybackModels.first())
            first
        }
        // 后续模型仅在内存保留 60 秒，领取即移除；失败重试不会反复复用同一个旧地址。
        val cached =
            synchronized(upcomingPlaybackModels) {
                val now = clock()
                upcomingPlaybackModels.entries.removeAll { now - it.value.savedAt !in 0..60_000 }
                upcomingPlaybackModels.remove(id)?.entry
            } ?: playbackSession.takeModel(id, playbackModelOwner, clock()).takeIf { firstRead }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(if (speculative) 2000 else 8000)
        val entry =
            cached
                ?: RequestScope.withDeadline(deadline) {
                    val ids = (listOf(id) + metadataAhead).distinct()
                    // GET video_tab 优先（官方 App 现行路径，2026-11-05 起对无签名请求短路返回
                    // 空正文）；失败时回退签名 POST 旧接口，两条路径共用同一注册身份。
                    val trace = PlaybackRequestTrace()
                    fun transport(fresh: Boolean = false): OkHttpClient {
                        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        if (remaining <= 0) throw java.net.SocketTimeoutException("播放信息读取超时")
                        return http.newBuilder()
                            .connectTimeout(minOf(remaining, 4000), TimeUnit.MILLISECONDS)
                            .readTimeout(minOf(remaining, 4000), TimeUnit.MILLISECONDS)
                            .callTimeout(remaining, TimeUnit.MILLISECONDS)
                            .apply { if (fresh) connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)) }
                            .build()
                    }
                    val previousIdentity = playbackSession.profile(transport())
                    // 后台不消耗前台失败额度，也不触发注册；前台按已知失效状态恢复一次。
                    fun refreshIdentity(previous: PlaybackDeviceSession.Profile): PlaybackDeviceSession.Profile {
                        RequestScope.ensureActive()
                        val rotationGeneration = synchronized(playbackIdentityLock) {
                            // 失败注册五秒后允许后续前台调用再试；替代身份仍失败则至少冷却三十秒。
                            // 只在后续请求中重新开放额度，不新增后台定时循环。
                            val cooldown = if (playbackRotationResult == false) 5_000L else 30_000L
                            if (emptyPlaybackRotated && playbackRotationResult != null &&
                                clock() - playbackRotationAt >= cooldown) {
                                emptyPlaybackRotated = false
                                playbackRotationResult = null
                            }
                            if (!speculative && !emptyPlaybackRotated) {
                                emptyPlaybackRotated = true
                                playbackRotationAt = clock()
                                playbackFailureGeneration
                            } else null
                        }
                        if (rotationGeneration != null) {
                            try {
                                val ready = playbackSession.rotate(transport(), previous)
                                RequestScope.ensureActive()
                                synchronized(playbackIdentityLock) {
                                    if (playbackFailureGeneration == rotationGeneration) {
                                        playbackRotationResult = ready
                                        playbackRotationAt = clock()
                                    }
                                }
                            } catch (error: IOException) {
                                synchronized(playbackIdentityLock) {
                                    if (playbackFailureGeneration == rotationGeneration) {
                                        emptyPlaybackRotated = false
                                        playbackRotationResult = null
                                        playbackFailureGeneration++
                                    }
                                }
                                throw error
                            }
                        }
                        return playbackSession.profile(transport())
                    }
                    val shouldRefresh = !speculative && (synchronized(playbackIdentityLock) {
                        emptyPlaybackRounds >= IDENTITY_ROTATE_ROUNDS
                    } || previousIdentity.routes.exhausted(clock()))
                    var identity = if (shouldRefresh) refreshIdentity(previousIdentity) else previousIdentity
                    val plan = identity.routes.plan(clock(), speculative)
                    val pendingRoutes = java.util.ArrayDeque(plan)
                    val payload =
                        """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":${JSONArray(ids)}}}"""
                            .toByteArray()
                    var current: JSONObject? = null
                    var responseMap: JSONObject? = null
                    var lastError: IOException? = null
                    var allEmpty = plan.isNotEmpty()
                    var postCount = 0
                    var emptyPosts = 0
                    var attempts = 0
                    while (attempts < (if (speculative) 1 else 4)) {
                        if (pendingRoutes.isEmpty()) {
                            // 已知路径全部为空时，在本轮剩余额度内恢复身份，不先弹错误再重跑整轮。
                            if (!speculative && identity.routes.exhausted(clock())) {
                                val replacement = refreshIdentity(identity)
                                if (replacement !== identity) {
                                    identity = replacement
                                    pendingRoutes.addAll(identity.routes.plan(clock(), false))
                                }
                            }
                            if (pendingRoutes.isEmpty()) break
                        }
                        val route = pendingRoutes.removeFirst()
                        val attempt = attempts++
                        val client = transport(fresh = attempt > 0)
                        if (!route.get) postCount++
                        try {
                            val row = if (route.get) {
                                tabVideoModel(id, identity, trace, client, strict = true)
                                    ?: throw IOException("首选播放信息格式或业务状态异常")
                            } else {
                                val request = playbackRequest(
                                    "https://${route.host}/novel/player/multi_video_model/v1/",
                                    identity, body = payload,
                                )
                                val body = fetchPlaybackModel(request, client, trace, PlaybackRequestTrace.Stage.POST)
                                val data = try { JSONObject(body) } catch (_: Exception) {
                                    throw IOException("播放信息格式异常")
                                }
                                val code = data.optInt("Code", data.optInt("code", 0))
                                if (code != 0) throw IOException("播放接口暂不可用（错误码 $code）")
                                val map = data.optJSONObject("data") ?: throw IOException("播放信息为空")
                                responseMap = map
                                map.optJSONObject(id) ?: throw IOException("播放信息未包含指定剧集")
                            }
                            // 只有模型结构有效才记为健康，HTTP 200 或非空正文不能代表播放成功。
                            val model = row.optJSONObject("video_model") ?: runCatching { JSONObject(row.str("video_model")) }.getOrNull()
                            if (model == null || (model.optJSONArray("video_list")?.length() ?: 0) == 0 && !model.has("fallback_api"))
                                throw IOException("播放信息格式异常")
                            current = row
                            RequestScope.ensureActive()
                            identity.offerModel(id, row, playbackModelOwner, clock())
                            identity.routes.success(route, clock())
                            if (!speculative) resetPlaybackFailures()
                            break
                        } catch (error: IOException) {
                            RequestScope.ensureActive()
                            lastError = error
                            val empty = error is EmptyPlaybackResponseException
                            allEmpty = allEmpty && empty
                            if (!route.get && empty) emptyPosts++
                            if (route.get || empty || PlayRetryPlan.temporary(error)) identity.routes.failed(route, clock(), empty)
                            // GET 结构不符仍可换备用接口；POST 明确业务/格式错误不继续盲试。
                            if (!route.get && !PlayRetryPlan.temporary(error)) throw error
                        } finally {
                            if (attempt > 0) client.connectionPool.evictAll()
                        }
                    }
                    if (current == null) {
                        RequestScope.ensureActive()
                        if (!speculative) synchronized(playbackIdentityLock) {
                            emptyPlaybackRounds = if (allEmpty || postCount > 0 && emptyPosts == postCount) emptyPlaybackRounds + 1 else 0
                        }
                        val error = lastError
                        if (error == null || error is EmptyPlaybackResponseException) {
                            val rotation = synchronized(playbackIdentityLock) {
                                if (!emptyPlaybackRotated) "" else " rotated=1 reg=" +
                                    when (playbackRotationResult) { true -> "ok"; false -> "failed"; null -> "pending" }
                            }
                            throw EmptyPlaybackResponseException(
                                (if (plan.isEmpty()) "route=cooldown" else trace.summary()) + rotation,
                            )
                        }
                        throw error
                    }
                    val map = responseMap ?: JSONObject()
                    synchronized(upcomingPlaybackModels) {
                        ids.drop(1).forEach { next ->
                            map.optJSONObject(next)
                                ?.takeIf { row ->
                                    val model = row.opt("video_model")
                                    (model is JSONObject ||
                                        model is String && model.isNotBlank()) &&
                                        row.toString().toByteArray(Charsets.UTF_8).size <=
                                            256 * 1024
                                }
                                ?.let {
                                    upcomingPlaybackModels[next] =
                                        UpcomingPlaybackModel(it, clock())
                                }
                        }
                        while (upcomingPlaybackModels.size > 6) upcomingPlaybackModels.remove(
                            upcomingPlaybackModels.keys.first()
                        )
                    }
                    current
                }
        if (cached != null && !speculative) resetPlaybackFailures()
        return parsePlaybackEntry(entry)
    }

    /** 新旧传输共用解析和解密，避免更换接口时放宽电视编码及内容密钥校验。 */
    private fun parsePlaybackEntry(
        entry: JSONObject, client: OkHttpClient = http, collectQuality: Boolean = false,
    ): StreamLadder {
        val model = entry.optJSONObject("video_model")
            ?: runCatching { JSONObject(entry.str("video_model")) }.getOrNull()
            ?: throw IOException("播放信息格式异常")
        // The current model already carries plain media URLs, dimensions and CENC keys.
        // Only use the legacy fallback endpoint when this shape has no usable rendition.
        val inlineRows = model.optJSONArray("video_list")?.objects().orEmpty()
        val inline =
            inlineRows.mapNotNull { row ->
                runCatching {
                        val meta = row.optJSONObject("video_meta") ?: return@runCatching null
                        val encryption =
                            row.optJSONObject("encrypt_info") ?: return@runCatching null
                        val codec = meta.str("codec_type").lowercase()
                        val url = cleanUrl(row.str("main_url"))
                        if (
                            codec.isBlank() ||
                                codec in setOf("bytevc2", "bvc2") ||
                                (!url.startsWith("https://") && !url.startsWith("http://"))
                        )
                            return@runCatching null
                        val width = dimension(meta, "vwidth", "width") ?: return@runCatching null
                        val height = dimension(meta, "vheight", "height") ?: return@runCatching null
                        val key =
                            encryption
                                .str("spade_a")
                                .takeIf(String::isNotBlank)
                                ?.let(MediaCrypto::deriveKey)
                        if (
                            key == null &&
                                encryption.opt("encrypt") !in listOf(false, 0, "0", "false")
                        )
                            return@runCatching null
                        Rendition(
                            qualityNumber(meta.str("definition")),
                            codec,
                            width,
                            height,
                            url,
                            key,
                        )
                    }
                    .getOrNull()
            }
        // 只看本次响应里的元数据，不额外查询片源。
        val excluded = if (collectQuality) mutableListOf<Int>() else null
        fun recordExcluded(meta: JSONObject, field: String) {
            if (meta.str("codec_type").lowercase() in setOf("bytevc2", "bvc2")) {
                val value = meta.str(field).ifBlank {
                    val w = dimension(meta, "vwidth", "width") ?: Int.MAX_VALUE
                    val h = dimension(meta, "vheight", "height") ?: Int.MAX_VALUE
                    minOf(w, h).takeIf { it != Int.MAX_VALUE }?.toString().orEmpty()
                }
                excluded?.add(qualityNumber(value))
            }
        }
        if (excluded != null) inlineRows.forEach { row ->
            row.optJSONObject("video_meta")?.let { recordExcluded(it, "definition") }
        }
        fun ladder(rows: List<Rendition>) = StreamLadder(rows).apply {
            excludedBytevc2 = excluded.orEmpty()
            // 缩略图元数据异常不能影响播放或触发额外的片源重试。
            storyboard = runCatching { SeekStoryboard.parse(model) }.getOrNull()
        }
        if (inline.isNotEmpty()) return ladder(inline)
        val raw = model.opt("fallback_api") ?: run {
            // 非空 video_list 解析后没有任何可用档位（典型为全档 bytevc2）：属于确定性不可播。
            if (inlineRows.isNotEmpty()) throw NoPlayableQualityException()
            throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        }
        val fallback =
            when (raw) {
                is JSONObject -> raw.str("fallback_api")
                is JSONArray -> raw.optString(0)
                else ->
                    runCatching { JSONObject(raw.toString()).str("fallback_api") }
                        .getOrDefault(raw.toString())
            }
        val fallbackUrl = fallback.toHttpUrlOrNull()?.takeIf { it.isHttps }
            ?: throw IOException("播放地址格式异常")
        var info =
            readPlaybackFallback(fallbackUrl.toString(), client)
                ?: throw IOException("没有播放资源")
        var videoList = info.optJSONObject("video_list") ?: throw IOException("没有可用清晰度")
        val offered = videoList.keys().asSequence().mapNotNull(videoList::optJSONObject).toList()
        if (excluded != null) offered.forEach { recordExcluded(it, "quality_desc") }
        if (offered.isNotEmpty() && offered.all {
                it.str("main_url").isNotBlank() &&
                    it.str("codec_type").lowercase() in setOf("bytevc2", "bvc2")
            }) {
            // 官方播放器有 force_codec 和 codec_type=0 的兼容路径。仅全档 bytevc2 时
            // 额外读取一次；参数名不保证返回 h264，必须继续按实际模型与视频轨道选档。
            val compatible = fallbackUrl.newBuilder()
                .setQueryParameter("codec_type", "0")
                .setQueryParameter("force_codec", "h264")
                .build().toString()
            info = readPlaybackFallback(compatible, client)
                ?: throw IOException("没有播放资源")
            videoList = info.optJSONObject("video_list") ?: throw IOException("没有可用清晰度")
        }
        // ByteVC2 resources can expose playable audio but no video track in Android's MP4
        // extractor.
        // Keep missing legacy codec labels usable, but never select a known incompatible variant.
        val rows =
            videoList
                .keys()
                .asSequence()
                .mapNotNull { k -> videoList.optJSONObject(k)?.let { k to it } }
                .filter {
                    it.second.str("main_url").isNotEmpty() &&
                        it.second.str("codec_type").lowercase() !in setOf("bytevc2", "bvc2")
                }
                .map { (k, o) ->
                    Triple(
                        qualityNumber(
                            o.str("quality_desc").ifEmpty {
                                o.str("height").ifEmpty {
                                    o.str("vheight").ifEmpty { o.str("quality").ifEmpty { k } }
                                }
                            }
                        ),
                        k,
                        o,
                    )
                }
                .sortedByDescending { it.first }
                .toList()
        val seed = info.str("key_seed")
        // A broken rendition entry must not take down otherwise playable siblings.
        val renditions =
            rows.mapNotNull { (quality, _, o) ->
                runCatching {
                        var url = cleanUrl(o.str("main_url"))
                        if (seed.isNotEmpty()) url = MediaCrypto.decryptUrl(url, decode64(seed))
                        if (!url.startsWith("https://") && !url.startsWith("http://"))
                            return@runCatching null
                        Rendition(
                            quality,
                            o.str("codec_type").lowercase(),
                            dimension(o, "vwidth", "width"),
                            dimension(o, "vheight", "height"),
                            url,
                            o.str("spade_a").takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey),
                        )
                    }
                    .getOrNull()
            }
        if (renditions.isEmpty()) {
            // 供给返回了档位但解析后没有可用档位（全档 bytevc2 等）：按确定性不可播向上传递。
            if (videoList.length() > 0) throw NoPlayableQualityException()
            throw IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        }
        return ladder(renditions)
    }

    private fun readPlaybackFallback(url: String, client: OkHttpClient): JSONObject? {
        val response = text(url, client = client)
        val root = runCatching { JSONObject(response) }.getOrNull()
            ?: throw IOException("播放信息格式异常")
        return root.optJSONObject("video_info")?.optJSONObject("data")
    }

    private fun dimension(o: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            val value = o.optInt(key, 0)
            if (value > 0) return value
        }
        return null
    }

    companion object {
        fun extractRouter(html: String): JSONObject {
            val marker = html.indexOf("_ROUTER_DATA")
            if (marker < 0) throw IOException("页面没有内容数据")
            val first = html.indexOf('{', marker)
            if (first < 0) throw IOException("页面数据格式错误")
            var depth = 0
            var quoted = false
            var escaped = false
            for (i in first until html.length) {
                val ch = html[i]
                if (quoted) {
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true else if (ch == '"') quoted = false
                    continue
                }
                when (ch) {
                    '"' -> quoted = true
                    '{',
                    '[' -> depth++
                    '}',
                    ']' -> {
                        depth--
                        if (depth == 0) return JSONObject(html.substring(first, i + 1))
                    }
                }
            }
            throw IOException("页面数据不完整")
        }

        fun qualityNumber(value: String): Int =
            Regex("2160|1440|1080|720|576|540|480|360").find(value)?.value?.toInt()
                ?: mapOf("1920" to 1080, "1280" to 720, "1024" to 576, "854" to 480, "640" to 360)[
                    value]
                ?: value.toIntOrNull()
                ?: 0
    }
}
