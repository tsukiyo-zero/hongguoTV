// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// TV 主页面入口：协调栏目切换、详情和正式播放；具体界面组件及数据请求由协作对象负责。

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity : Activity() {
    private val decoderPrefs by lazy { getSharedPreferences("native-playback-v1", 0) }

    /** 播放形态记忆：恢复上次成功的一条，并把它写回偏好。 */
    private fun initPlaybackShape() {
        com.hongguotv.core.PlaybackShapeMemory.restore(
            com.hongguotv.core.PlaybackShape.parse(decoderPrefs.getString("playback-shape", null))
        )
        com.hongguotv.core.PlaybackShapeMemory.onChange = { shape ->
            decoderPrefs.edit()
                .apply {
                    if (shape == null) remove("playback-shape") else putString("playback-shape", shape.label)
                }
                .apply()
        }
    }
    /** 当前实际初始化的视频解码器名；null 表示尚未起播或未上报。 */
    private var activeDecoder: String? = null
    private val bg = TvStyle.background
    private val surface = TvStyle.surface
    private val accent = TvStyle.accent
    private val white = TvStyle.text
    private val muted = TvStyle.muted
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private val repository = ContentRepository(playbackSession = PlaybackDeviceSession.shared)
    // 榜单专用并行加载通道：最多四榜各自在途、互不取消，与全局单飞 work() 隔离。
    private val rankWorker = Executors.newFixedThreadPool(3)
    private val networkCleanup = Executors.newSingleThreadExecutor()
    private val prefetchWorker = Executors.newSingleThreadExecutor()
    private var prefetchHttp: okhttp3.OkHttpClient? = null
    // 下一集伴机预创建槽：与当前播放会话隔离，避免自动连播等待新会话创建。
    private val nextRelaySlot =
        NextRelaySlot({ android.os.SystemClock.elapsedRealtime() })
    @Volatile private var nextRelayKey = ""
    private var relayPrefetchAttempts = 0
    private var relayPrefetchAttemptAt = 0L
    // 当前伴机会话是否已转码完成：完成后伴机 CPU 空闲，可提前预创建下一集。
    @Volatile private var relayCurrentCompleted = false
    // 预加载 worker 正在为哪一集执行伴机预创建；用于速度警告抑制。
    @Volatile private var relayPrefetchActiveKey = ""
    // 直连预取常规次数耗尽后，是否已在末尾窗口执行最终重试。
    private var prefetchFinalAttemptDone = false
    // 已加入播放器队列的下一集伴机会话。
    private var queuedRelay: NextRelaySession? = null
    private var queuedRelayEpisode = -1
    // 当前伴机源重试与队列切换所需信息，随会话更新。
    private var relayCurrentHlsUrl = ""
    private var relayCurrentQualityLabel = ""
    private var relayCurrentStartPosition = 0L
    // 预创建会话接管时旧会话延迟到新源开始后再删除，避免切集瞬间提前停掉旧流。
    private var pendingRelayStopAfterSwitch: Pair<String, String>? = null
    // 自动连播未命中预加载时的加载提示，避免长时间纯黑无反馈。
    private var autoNextPreparingHint = false
    private val showAutoNextHint =
        Runnable {
            if (screen == "player" && waitingForFirstFrame && !playError && !panel &&
                hideAutoplayOverlay
            ) {
                hideAutoplayOverlay = false
                autoNextPreparingHint = true
                playbackText.text = "正在准备下一集…"
                hud.visibility = View.VISIBLE
                updateClock()
            }
        }
    private var playbackHttp: okhttp3.OkHttpClient? = null

    // 伴机兜底（bytevc2 锁定集）：会话与尝试标记随每次 playEpisode 重置。
    private var relayAttempted = false
    // relayRequestId 标识本轮创建意图；老伴机 200 前没有真实 ID，不能提前登记为可删除会话。
    private val relaySessionLock = Any()
    @Volatile private var relayRequestId: String? = null
    @Volatile private var relaySessionId: String? = null
    @Volatile private var relaySessionHost: String? = null
    private var relaySourceStartedRequest: String? = null
    // 伴机解码失败的一次性重建恢复标记：同一集最多自动重建播放器/会话一次，避免循环重试。
    private var relayFreshRecoveryUsed = false
    private var reusableRelayWait: ReusableRelayWait? = null
    // 本次 playEpisode 已消费的复用资格只交给随后的伴机兜底；直接播放成功后立即废弃并删除。
    private var relayReuseForFailure: ReusableRelayWait? = null
    private var relaySlowCount = 0
    private var relaySlowHintShown = false
    // 伴机 HLS 时间轴 0 对应的集内毫秒（直接播放或老伴机为 0），统一进度换算基准。
    private var relayBaseOffsetMs = 0L
    // 伴机起播一次性锚定：时间轴就绪后跳到目标相对位置，避免直播默认起播跳秒。
    private var relayAnchorPending = false
    private var relayAnchorTargetMs = 0L
    // 异步等待期间阻止通用“正在获取地址”文案覆盖排队位置；起播或失败后恢复原更新逻辑。
    private var relayWaiting = false
    private var relaySpeedWatch: Runnable? = null
    private val relayStore by lazy { RelayStore(this) }
    private val relayHttp: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    // 删除任务使用守护单线程；Activity 销毁只停止接收新任务，不打断最后的 DELETE。
    private val relayStopWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "relay-stop").apply { isDaemon = true }
    }
    private val relayStopQueue by lazy {
        RelayStopQueue(
            execute = { task ->
                try {
                    relayStopWorker.execute(task)
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    // 销毁后迟到的创建成功仍需删除：由守护线程执行同一队列任务，不能丢弃 pending。
                    Thread(task, "relay-stop-late").apply { isDaemon = true }.start()
                }
            },
            stop = { host, id -> RelayClient(relayHttp, host, relayStore.token).stop(id) },
        )
    }
    private val preparedNext =
        PreparedSlot<RemoteVideo>({ android.os.SystemClock.elapsedRealtime() })
    private var prefetchJob: java.util.concurrent.Future<*>? = null
    private var prefetchScope: RequestScope? = null

    private data class PendingEpisodePreparation(
        val key: String,
        val job: java.util.concurrent.Future<*>,
        val scope: RequestScope,
        val http: okhttp3.OkHttpClient,
    )

    private var promotedPreparation: PendingEpisodePreparation? = null
    private var lastPlaybackFailure = ""
    private var lastPlaybackDetail: String? = null
    private var autoRecoveredPlay = false
    private var queuedNext: RemoteVideo? = null
    private var queuedHttp: okhttp3.OkHttpClient? = null
    private var queuedEpisode = -1
    private var episodeDuration = 0L
    private var prefetchedFor = ""
    private var readySince = 0L
    private lateinit var artwork: ArtworkLoader

    private data class DeferredUi(val apply: () -> Unit, val discard: () -> Unit = {})

    private var deferredWork: DeferredUi? = null
    private var initialCatalogPending = true
    private var restoreStoppedPage = false
    private var pendingDetail: Series? = null
    // 仅在当前详情中保留云端续播信息，并按账号会话隔离，不预先导入本机历史。
    private var detailCloudProgress: CloudProgress? = null
    private var detailCloudScope = -1
    private var seasonGeneration = 0
    private var seasonBanner: TextView? = null
    private var nextSeasonWork: RelatedWork? = null
    private var seasonSuppressed = false
    private var seasonPending = false
    private var detailAutoplay = true
    private var libraryLoadError: Throwable? = null
    private var workScope: RequestScope? = null
    private var workJob: java.util.concurrent.Future<*>? = null
    private var playerListener: Player.Listener? = null
    private lateinit var playbackTitle: TextView
    private var directPlayback = false
    private var pendingResumeLatest = false
    private var collection: String? = null
    private var collectionReturn: CatalogState? = null
    private var collectionFocus = ""
    private var collectionBack: View? = null
    private val pageSize = 20
    private var continuousCatalog: ContinuousCatalogView? = null
    private val continuousPositions = linkedMapOf<String, ContinuousCatalogView.Position>()
    private var continuousKey = ""
    private var catalogScroll: ScrollView? = null
    private var catalogBody: LinearLayout? = null
    private var homePosition: HomeScreen.Position? = null
    private var catalogPageKey = ""
    private val scrollPositions = mutableMapOf<String, Int>()
    private val catalogCards = linkedMapOf<String, View>()
    private val cardImages = linkedMapOf<String, Pair<ImageView, String>>()
    private var prefetchAttemptAt = 0L
    private var prefetchAttempts = 0
    private val homeFeedState = DramaFeedState()
    private var homeFeed: HomeFeedScreen? = null
    private var homeFeedIdentity = ""
    private var homeScreen: HomeScreen? = null
    private var selectionPreview: SeriesPreview? = null
    private var homeFromCache = false
    private var homeUpdateCount = 0
    private var launchStarted = android.os.SystemClock.elapsedRealtime()
    private val activityStarted = launchStarted
    private var homeContentLogged = false
    private lateinit var library: Library
    private var searchDraft: String? = null
    private var searchSuggestions: SearchSuggestionsView? = null
    private var tvSearchPanel: TvSearchPanel? = null
    private var tvSearchOpen = false
    private val discoveryBrowser = DiscoveryBrowserState()
    private var discoveryScreen: DiscoveryScreen? = null
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater

    private data class DetailVisit(
        val detail: Detail,
        val episode: Int,
        val group: Int,
        val cloudProgress: CloudProgress?,
        val cloudScope: Int,
    )

    private val detailTrail = java.util.ArrayDeque<DetailVisit>()
    private var relatedSection: RelatedWorksView? = null
    private var accountFavoriteButton: TextView? = null
    private var reservationOnline = true
    private val reservationFilters = mutableListOf<View>()
    private var accountHistoryScope = 0
    private lateinit var cloudAccount: AccountController
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer = SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped = false
    private var playerView: PlayerView? = null
    private val social by lazy {
        TvSocial(
            this,
            { player },
            {
                if (screen == "player" || screen == "detail")
                    detail?.let { data ->
                        data.episodes.getOrNull(episodeIndex)?.let { data.series.id to it }
                    }
                else null
            },
        )
    }
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges = mutableMapOf<String, TextView>()
    private var favoriteStatus: TextView? = null
    private var favoriteCheck: TextView? = null
    private var homeUpdates: TextView? = null
    private val resumeCards = mutableListOf<View>()
    private var episodePanel: EpisodePanel? = null
    private val recovery = RecoveryBudget()
    private var retryPending = false
    private var autoRecovery = false
    private var recoveryScheduledAt = 0L
    private var recoveryDelayMillis = 0L

    /**
     * 恢复等待期的逐秒倒计时（issue #41 后续）：慢段单次等待最长 105 秒，静态文案看起来像死机。
     * 只按剩余毫秒刷新文本，调度权仍在 scheduleRecovery/retryRunnable；remaining 归零即停，
     * 由 retryRunnable 接管。
     */
    private val recoveryCountdown =
        object : Runnable {
            override fun run() {
                if (!retryPending) return
                val remaining =
                    recoveryScheduledAt + recoveryDelayMillis - android.os.SystemClock.uptimeMillis()
                if (remaining <= 0) return
                showRecoveryStatus(remaining)
                main.postDelayed(this, 1000)
            }
        }
    private var startPosition = 0L
    private var retryPosition = 0L
    private var requestedAutoplay = true
    private var waitingForFirstFrame = false
    private var hideAutoplayOverlay = false
    private var recoveryDisplayActive = false
    private var allowSlowRecovery = false
    private var playbackPreparationUntil = 0L
    private var recoveryAction: TextView? = null
    private var retryAutoplay = true
    private var foreground = false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered = false
    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            private fun changed() {
                main.post {
                    if (connectivity.isActiveNetworkMetered || !networkAvailable()) cancelPrefetch()
                    if (foreground && screen == "player" && playError && autoRecovery)
                        scheduleRecovery()
                }
            }

            override fun onAvailable(network: Network) {
                changed()
            }

            override fun onLost(network: Network) {
                changed()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                changed()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                changed()
            }
        }
    private val retryRunnable = Runnable {
        retryPending = false
        if (foreground && screen == "player" && playError && autoRecovery) {
            if (!networkAvailable()) scheduleRecovery()
            else if (!allowSlowRecovery && android.os.SystemClock.elapsedRealtime() >= playbackPreparationUntil) scheduleRecovery()
            else if (recovery.consume()) {
                android.util.Log.i(
                    "HongguoTV",
                    "Automatic playback recovery ${recovery.attempts}/${recovery.total} at ${retryPosition}ms",
                )
                autoRecoveredPlay = true
                playEpisode(episodeIndex, retryPosition, retryAutoplay, recovering = true)
            }
        }
    }
    private lateinit var root: FrameLayout
    private var generation = 0
    private var screen = "catalog"
    private var tab = 0
    private var startupApplied = false
    private var settingsGroup = 0
    private val settingsPositions = IntArray(4)
    private var settingsSidebar = emptyList<View>()
    private var settingsRows = emptyList<View>()
    private lateinit var librarySources: LibrarySources
    private val sourceButtons = mutableListOf<View>()
    private var page = 1
    private var query = ""
    private var catalog = emptyList<Series>()
    private var hasMore = false
    private var catalogFocus = ""

    private data class CatalogState(
        val page: Int,
        val items: List<Series>,
        val hasMore: Boolean,
        val ranking: ComicRanking?,
    )

    private val rankBrowser = RankBrowserState()
    private var ranking: ComicRanking? = null
    private var rankRefresh: View? = null
    private var rankSubtitle: TextView? = null
    private val tabState = mutableMapOf<Int, CatalogState>()
    private val tabFocus = mutableMapOf<Int, String>()
    private val nav = mutableListOf<View>()
    private val typeButtons = mutableMapOf<ContentType, View>()
    private var searchInput: View? = null
    private var searchButton: View? = null
    private val searchActions = mutableListOf<View>()
    private var historyManage: View? = null
    private var detail: Detail? = null
    private var episodeIndex = 0
    private var group = 0
    private var synopsisExpanded = false
    private var player: ExoPlayer? = null
    private var playerDecoderMode = DecoderMode.AUTO
    private var video: RemoteVideo? = null
    private var playbackReady = false
    private var pausedForLifecycle = false
    private lateinit var hud: LinearLayout
    private lateinit var playbackText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    private var panel = false
    private var playbackClock: TextClock? = null
    private var transportPlay: TextView? = null
    private var sleepButton: TextView? = null
    private var relayDialog: AlertDialog? = null
    private val seekSeconds get() = SeekSteps.valid(decoderPrefs.getInt("seek-seconds", 10))
    private var seekFeedbackUntil = 0L
    private var seekFeedback = ""
    private var pendingSeek: Long? = null
    private var playError = false
    private var lastSaved = 0L
    private var quality = ""
    private var attemptedQuality = 0
    private var currentTrack: VideoTracks.Track? = null
    private var currentRendition: Rendition? = null
    private var currentTiers: List<Rendition> = emptyList()
    private var autoDowngrades = 0
    private val tick =
        object : Runnable {
            override fun run() {
                if (!foreground || isDestroyed) return
                if (screen == "player") {
                    if (sleepTimer.poll()) stopForSleep()
                    updateClock()
                    if (hud.visibility == View.VISIBLE) updatePlaybackText()
                    maybePrefetch()
                    maybePrepareSeason()
                    updateSeasonBanner()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (player?.isPlaying == true && now - lastSaved > 5000) {
                        saveProgress()
                        lastSaved = now
                    }
                }
                main.postDelayed(this, 1000)
            }
        }
    private val hideHud = Runnable {
        if (screen == "player" && player?.isPlaying == true && !playError && !waitingForFirstFrame && root.hasWindowFocus())
            hidePlaybackOverlay()
    }
    private val seekRunnable = Runnable {
        pendingSeek?.let { player?.seekTo(relayPlayerPosition(relayBaseOffsetMs, it)) }
        pendingSeek = null
    }

    private fun dp(value: Number) = (value.toFloat() * resources.displayMetrics.density).toInt()

    private fun widthDp() = resources.displayMetrics.widthPixels / resources.displayMetrics.density

    private fun lp(
        w: Int = LinearLayout.LayoutParams.MATCH_PARENT,
        h: Int = LinearLayout.LayoutParams.WRAP_CONTENT,
    ) = LinearLayout.LayoutParams(w, h)

    private fun rounded(color: Int, border: Int = Color.TRANSPARENT) =
        TvStyle.shape(this, color, border)

    private fun text(value: String, size: Float = 16f, color: Int = white) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun focusStyle(view: View, selected: Boolean = false) {
        view.id = View.generateViewId()
        view.isSelected = selected
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        fun paint(focused: Boolean) {
            view.background = TvStyle.card(this, focused, selected)
        }
        paint(false)
        view.setOnFocusChangeListener { _, focused -> paint(focused) }
    }

    // 统一创建可点击的文字按钮；将界面样式、焦点效果与业务回调连接起来。
    private fun button(label: String, selected: Boolean = false, onClick: () -> Unit): TextView =
        text(label, 15f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(42)
            if (selected) setTextColor(accent)
            focusStyle(this, selected)
            setOnClickListener { onClick() }
        }

    private fun addButton(
        parent: LinearLayout,
        label: String,
        selected: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val view = button(label, selected, onClick)
        parent.addView(
            view,
            lp().apply {
                width = LinearLayout.LayoutParams.WRAP_CONTENT
                rightMargin = dp(8)
            },
        )
        return view
    }

    // 启动入口：创建根容器，初始化账户、更新和媒体控制，再异步读取本机记录。
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        initPlaybackShape()
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        librarySources = LibrarySources(this)
        library = Library(this)
        artwork = ArtworkLoader(this)
        tvTools = TvTools(this)
        root = FrameLayout(this).apply { background = TvVisual.backdrop(this@MainActivity) }
        setContentView(root)
        CodecCapabilities.init(this)
        CodecCapabilities.logDeviceCapabilities()
        cloudAccount =
            AccountController(this) { remote ->
                openDetail(remote.series, true, cloudProgress = remote)
            }
        cloudAccount.onHistoryChanged = {
            if (homeFeedIdentity != cloudAccount.recommendationIdentity) {
                homeFeedState.refresh(resetRecommendations = true)
                homeFeedIdentity = cloudAccount.recommendationIdentity
                if (homeFeed != null || (screen == "catalog" && tab == 0 && library.isLoaded)) {
                    val focusedTab = nav.indexOfFirst { it.hasFocus() }
                    showCatalog(focusNav = focusedTab >= 0)
                    if (focusedTab >= 0) nav.getOrNull(focusedTab)?.requestFocus()
                }
            }
            homeFeed?.refreshAccountLabel()
            relatedSection?.refreshLabels()
            detail?.series?.let {
                accountFavoriteButton?.text = cloudAccount.favoriteActionLabel(it.id)
            }
            if (
                screen == "detail" &&
                    relatedSection != null &&
                    cloudAccount.signedIn &&
                    cloudAccount.reservationState(false).message == "尚未读取预约记录"
            )
                cloudAccount.refreshReservations()
            if (accountHistoryScope != cloudAccount.historyScope) {
                accountHistoryScope = cloudAccount.historyScope
                listOf(3, 4, 5).forEach {
                    tabState.remove(it)
                    tabFocus.remove(it)
                }
                if (accountCatalog()) {
                    page = 1
                    catalogFocus = ""
                }
            }
            if (screen == "catalog" && accountCatalog() && library.isLoaded) {
                val focusedTab = nav.indexOfFirst { it.hasFocus() }
                val focusSource = sourceButtons.indexOfFirst { it.hasFocus() }
                val focusFilter = reservationFilters.indexOfFirst { it.hasFocus() }
                val focusManage = historyManage?.hasFocus() == true
                showCatalog(focusNav = focusedTab >= 0)
                if (focusedTab >= 0) nav.getOrNull(focusedTab)?.requestFocus()
                else if (focusSource >= 0) sourceButtons.getOrNull(focusSource)?.requestFocus()
                else if (focusFilter >= 0) reservationFilters.getOrNull(focusFilter)?.requestFocus()
                else if (focusManage) historyManage?.requestFocus()
                if (cloudAccount.signedIn) {
                    if (
                        tab == 5 &&
                            cloudAccount.reservationState(reservationOnline).message == "尚未读取预约记录"
                    )
                        cloudAccount.refreshReservations()
                    if (isAccountFavorites() && cloudAccount.favoriteState().message == "尚未读取账户收藏")
                        cloudAccount.refreshFavorites()
                }
            }
        }
        updater =
            AppUpdater(this) {
                foreground &&
                    library.isLoaded &&
                    screen == "catalog" &&
                    homeFeed == null &&
                    !tvTools.showing &&
                    !cloudAccount.showing
            }
        connectivity = getSystemService(ConnectivityManager::class.java)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 24)
                connectivity.registerDefaultNetworkCallback(networkCallback)
            else
                connectivity.registerNetworkCallback(
                    android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    networkCallback,
                )
            networkRegistered = true
        }
        favoriteMonitor = FavoriteMonitor(library, repository) { refreshFavoriteLabels() }
        mediaSession =
            TvMediaSession(
                this,
                { if (foreground && screen == "player") requestPlayback(true) },
                { if (foreground && screen == "player") requestPlayback(false) },
                { position -> if (foreground && screen == "player") seekTo(position) },
                { direction -> skipEpisode(direction) },
                { if (foreground && screen == "player") returnToDetail() },
            )
        message(base(), "正在读取本机记录…")
        loadLibrary()
    }

    private fun showLibraryError(problem: Throwable) {
        val body = base()
        error(body, problem) {
            message(base(), "正在读取本机记录…")
            loadLibrary()
        }
    }

    // 本机记录加载成功后才展示内容；失败时保留错误并在前台提供重试入口。
    private fun loadLibrary() {
        libraryLoadError = null
        library.loadAsync(
            onFailure = { problem ->
                if (!isDestroyed) {
                    libraryLoadError = problem
                    if (foreground) showLibraryError(problem)
                }
            }
        ) {
            if (!isDestroyed && !startupApplied) {
                tab = library.initialTab()
                startupApplied = true
            }
            if (!isDestroyed && foreground) {
                showCatalog(load = true)
                refreshAccountSection()
                favoriteMonitor.check()
            }
        }
    }

    // 创建页面公共容器；清除旧视图后设置边距，可按需添加标题和返回按钮。
    private fun base(title: String? = null): LinearLayout {
        root.removeAllViews()
        root.background = TvVisual.backdrop(this)
        val container = column()
        val horizontal = dp(widthDp() * .05f)
        val vertical = (resources.displayMetrics.heightPixels * .05f).toInt()
        container.setPadding(horizontal, vertical, horizontal, vertical)
        root.addView(container, FrameLayout.LayoutParams(-1, -1))
        if (title != null) {
            val heading = row()
            addButton(heading, "‹ 返回") { goBack() }
            heading.addView(
                text(title, 22f).apply { setTypeface(null, Typeface.BOLD) },
                lp(0, dp(44)).apply { weight = 1f },
            )
            container.addView(heading)
        }
        return container
    }

    private fun loadCover(view: ImageView, url: String) {
        var ancestor: View? = view
        var focused = false
        while (ancestor != null && ancestor !== root) {
            if (ancestor.isFocused) {
                focused = true
                break
            }
            ancestor = ancestor.parent as? View
        }
        artwork.load(
            view,
            url,
            if (focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE,
        )
    }

    private fun cancelWork() {
        deferredWork?.discard?.invoke()
        deferredWork = null
        workScope?.cancel()
        workScope = null
        workJob?.cancel(true)
        workJob = null
        cancelPromotedPreparation()
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }

    private fun invalidatePage() {
        cancelNextSeason()
        generation++
        cancelWork()
        artwork.cancelPage()
    }

    private fun releaseCatalogViews() {
        settingsSidebar = emptyList()
        settingsRows = emptyList()
        searchSuggestions?.close()
        searchSuggestions = null
        tvSearchPanel = null
        discoveryScreen?.close()
        discoveryScreen = null
        continuousCatalog?.let { view ->
            view.capture()?.let { continuousPositions[continuousKey] = it }
            view.close()
        }
        continuousCatalog = null
        while (continuousPositions.size > 20) continuousPositions.remove(
            continuousPositions.keys.first()
        )
        homeFeed?.close()
        homeFeed = null
        relatedSection = null
        accountFavoriteButton = null
        homeScreen?.let { homePosition = it.capturePosition() }
        catalogScroll?.let { scrollPositions[catalogPageKey] = it.scrollY }
        catalogBody = null
        homeScreen = null
        selectionPreview = null
        catalogScroll = null
        nav.clear()
        sourceButtons.clear()
        typeButtons.clear()
        searchInput = null
        searchButton = null
        searchActions.clear()
        historyManage = null
        historyNote = null
        rankRefresh = null
        rankSubtitle = null
        collectionBack = null
        favoriteBadges.clear()
        favoriteStatus = null
        favoriteCheck = null
        homeUpdates = null
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
    }

    // 后台执行耗时任务；回到主线程前校验页面代次，避免旧请求覆盖新页面。
    private fun <T> work(action: () -> T, done: (T) -> Unit, failed: (Throwable) -> Unit) {
        cancelWork()
        val ticket = generation
        val scope = RequestScope()
        workScope = scope
        workJob =
            io.submit {
                try {
                    val result = scope.run(action)
                    main.post {
                        val discard = {
                            if (result is java.io.Closeable) result.close()
                            Unit
                        }
                        if (isDestroyed || generation != ticket) discard()
                        else if (foreground) done(result)
                        else {
                            deferredWork?.discard?.invoke()
                            deferredWork = DeferredUi({ done(result) }, discard)
                        }
                    }
                } catch (e: Exception) {
                    main.post {
                        if (!isDestroyed && generation == ticket) {
                            if (foreground) failed(e) else deferredWork = DeferredUi({ failed(e) })
                        }
                    }
                }
            }
    }

    private fun message(parent: LinearLayout, label: String) {
        parent.addView(text(label, 17f, muted).apply { setPadding(0, dp(28), 0, dp(18)) })
    }

    private fun error(parent: LinearLayout, problem: Throwable, focusRetry: Boolean = true, retry: () -> Unit) {
        message(parent, "暂时无法加载，请检查网络后重试。")
        val detail =
            networkErrorText(problem) ?: problem.message.orEmpty().replace(Regex("https?://\\S+"), "[地址]").take(160)
        parent.addView(text(detail, 13f, muted))
        val button = addButton(parent, "重试", onClick = retry)
        if (focusRetry) button.requestFocus()
    }

    // 保留当前栏目状态；用方向键切换后，焦点继续留在新栏目的顶栏。
    private fun switchTab(next: Int) {
        val keepNav = next != tab && nav.getOrNull(next)?.hasFocus() == true
        if (tab == 1) {
            saveDiscoveryDraft()
            continuousCatalog?.capture()?.let { catalogFocus = it.id }
        }
        leaveCollection()
        tabState[tab] = CatalogState(page, catalog, hasMore, ranking)
        tabFocus[tab] = catalogFocus
        tab = next
        val saved = tabState[next]
        page = saved?.page ?: 1
        catalog = saved?.items ?: emptyList()
        hasMore = saved?.hasMore ?: false
        ranking = saved?.ranking
        catalogFocus = tabFocus[next].orEmpty()
        showCatalog(load = next <= 2 && catalog.isEmpty(), focusNav = keepNav)
        refreshAccountSection()
    }

    private fun switchContentType(type: ContentType) {
        if (library.contentType == type) return
        leaveCollection()
        (searchInput as? EditText)?.let { query = it.text.toString().trim() }
        library.contentType = type
        tabState.remove(0)
        tabFocus.remove(0)
        releaseCatalogViews()
        page = 1
        catalog = emptyList()
        hasMore = false
        ranking = null
        catalogFocus = ""
        homePosition = null
        showCatalog(load = (tab == 0 || query.isNotBlank()), focusType = true)
    }

    private fun leaveCollection() {
        if (collection == null) return
        collection = null
        collectionReturn?.let {
            page = it.page
            catalog = it.items
            hasMore = it.hasMore
            ranking = it.ranking
        }
        catalogFocus = collectionFocus
        collectionReturn = null
    }

    private fun showCollection(kind: String) {
        collectionReturn = CatalogState(page, catalog, hasMore, ranking)
        collectionFocus = catalogFocus
        collection = kind
        page = 1
        catalogFocus = ""
        showCatalog()
    }

    private fun inlineHomeFilters() =
        tab == 0 && resources.configuration.fontScale <= 1.2f && widthDp() >= 1200

    private fun isAccountHistory() = tab == 4 && librarySources.accountHistory

    private fun isAccountFavorites() = tab == 3 && librarySources.accountFavorites

    private fun isLocalHistory() = tab == 4 && !librarySources.accountHistory

    private fun isLocalFavorites() = tab == 3 && !librarySources.accountFavorites

    private fun accountCatalog() = isAccountHistory() || isAccountFavorites() || tab == 5

    private fun refreshAccountSection() {
        if (isAccountHistory() && !cloudAccount.historyReady) cloudAccount.refreshHistory()
        if (isAccountFavorites()) {
            cloudAccount.refreshFavorites()
            if (!cloudAccount.historyReady) cloudAccount.refreshHistory()
        }
        if (tab == 5) {
            cloudAccount.refreshReservations()
            if (!cloudAccount.historyReady) cloudAccount.refreshHistory()
        }
    }

    private var historyNote: TextView? = null
    private val historyFilters = mutableMapOf<Boolean, HistoryFilter>()
    private fun historyFilter() = historyFilters[isAccountHistory()] ?: HistoryFilter.ALL

    private fun viewingHint(id: String) = ViewingHint.latest(
        library.progress(id)?.let { ViewingHint.local(it, library.watched(id)) },
        cloudAccount.progress(id)?.let { ViewingHint.cloud(it) },
    )

    private fun cardProgress(series: Series) =
        if (library.watched(series.id)) "整剧已看完" else viewingHint(series.id)?.badge.orEmpty()

    private fun latestResume(): ViewingHint? =
        (library.history().asSequence().map { it.series.id } +
            cloudAccount.historyRows().asSequence().map { it.series.id })
            .distinct()
            .filterNot { library.watched(it) }
            .mapNotNull(::viewingHint)
            .filterNot { it.finished }
            .maxByOrNull { it.updatedAt }

    private fun collectionEpisodeLabel(series: Series): String {
        val remote = isAccountFavorites() || isAccountHistory() || tab == 5
        val cloud = if (remote) cloudAccount.progress(series.id) else null
        val local = if (!remote) library.progress(series.id) else null
        val update = if (!remote) library.favoriteUpdate(series.id) else null
        val total =
            maxOf(
                EpisodeSummary.total(series.badge),
                EpisodeSummary.total(cloud?.series?.badge.orEmpty()),
                EpisodeSummary.total(local?.series?.badge.orEmpty()),
                cloud?.episodeCount ?: 0,
                update?.total ?: 0,
            )
        return EpisodeSummary.label(
            total,
            cloud?.episodeIndex ?: local?.episodeIndex,
            account = remote,
            ready = cloudAccount.historyReady,
            loading = cloudAccount.historyLoading,
            markedWatched = !remote && library.watched(series.id),
            pending = tab == 5 && !reservationOnline,
            added = update?.added ?: 0,
        )
    }

    private fun addLibraryOption(
        parent: LinearLayout,
        label: String,
        selected: Boolean,
        options: List<View>,
        select: () -> Unit,
    ): TextView {
        val option = addButton(parent, label, selected) { if (!selected) select() }
        if (selected) return option
        val paint = option.onFocusChangeListener
        option.setOnFocusChangeListener { view, focused ->
            paint?.onFocusChange(view, focused)
            // 等焦点移动完成再重建列表，已离开或已被替换的按钮不再触发切换。
            if (focused) main.post {
                if (screen == "catalog" && option in options && option.hasFocus()) select()
            }
        }
        return option
    }

    private fun switchLibrarySource(account: Boolean) {
        if (tab == 3) librarySources.accountFavorites = account
        else librarySources.accountHistory = account
        page = 1
        catalogFocus = ""
        catalog = emptyList()
        tabState.remove(tab)
        tabFocus.remove(tab)
        showCatalog()
        sourceButtons.getOrNull(if (account) 1 else 0)?.requestFocus()
        refreshAccountSection()
    }

    private fun localCatalog() = tab in 3..5 || collection != null

    private fun localItems(): List<Series> =
        when (collection) {
            "hot" -> collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }
            "later" -> library.later()
            "updates" ->
                library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0) > 0 }
            "resume" ->
                library.history().filterNot { library.watched(it.series.id) }.map { it.series }
            else ->
                when {
                    isAccountFavorites() -> cloudAccount.favoriteState().rows.map { it.series }
                    isAccountHistory() -> cloudAccount.historyRows().filter {
                        historyFilter().accepts(ViewingHint.cloud(it).finished)
                    }.map { it.series }
                    tab == 5 ->
                        cloudAccount.reservationState(reservationOnline).rows.map { it.series }
                    isLocalFavorites() -> library.favorites()
                    else -> library.history().filter {
                        historyFilter().accepts(ViewingHint.local(it, library.watched(it.series.id)).finished)
                    }.map { it.series }
                }
        }

    // 内容页总入口：构建顶部导航，再根据当前栏目挂载首页、搜索或其他列表。
    private fun showCatalog(
        load: Boolean = false,
        focusNav: Boolean = false,
        focusType: Boolean = false,
    ) {
        val loadRemote = load && !localCatalog()
        relatedSection = null
        detailTrail.clear()
        reservationFilters.clear()
        initialCatalogPending = false
        restoreStoppedPage = false
        pendingDetail = null
        // Never cache a new page number with the previous page's results while a request is
        // pending.
        if (loadRemote) {
            val cached =
                if (tab == 0 && page == 1) library.cachedHome(library.contentType) else null
            catalog = cached?.items ?: emptyList()
            hasMore = cached?.hasMore ?: false
            ranking = null
            homeFromCache = cached != null
        }
        invalidatePage()
        screen = "catalog"
        releaseCatalogViews()
        val container = base()
        if (tab != 0 && foreground && library.isLoaded && !favoriteMonitor.running)
            main.post { if (foreground && screen == "catalog") favoriteMonitor.check() }
        val top = row().apply { setPadding(0, 0, 0, dp(8)) }
        val brand = row()
        brand.addView(
            ImageView(this).apply { setImageResource(com.hongguotv.nativeapp.R.drawable.app_icon) },
            lp(dp(28), dp(28)).apply { rightMargin = dp(9) },
        )
        brand.addView(
            text("果映 TV", if (widthDp() < 800) 17f else 22f).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        )
        top.addView(brand, lp(dp(if (widthDp() < 800) 105 else 140), dp(44)))
        listOf("首页", "找剧", "排行榜", "收藏", "观看历史", "账户预约", "设置").forEachIndexed { index, label ->
            val item = addButton(top, label, index == tab) { switchTab(index) }
            item.textSize = if (widthDp() < 1000) 13f else 15f
            item.setPadding(dp(9), dp(10), dp(9), dp(10))
            fun paint(focused: Boolean) {
                item.background = TvVisual.tab(this, focused, index == tab)
                item.setTextColor(if (index == tab) TvStyle.accent else if (focused) white else muted)
                item.setTypeface(null, if (focused || index == tab) Typeface.BOLD else Typeface.NORMAL)
            }
            paint(false)
            val selectTab = Runnable {
                if (screen == "catalog" && nav.getOrNull(index) === item && item.hasFocus() && index != tab)
                    switchTab(index)
            }
            item.setOnFocusChangeListener { _, focused ->
                paint(focused)
                main.removeCallbacks(selectTab)
                // 只加载停留的栏目，逐项经过时仍立即显示焦点。
                if (focused && index != tab) main.postDelayed(selectTab, 150L)
            }
            nav += item
        }
        nav.forEachIndexed { index, item ->
            item.nextFocusLeftId = nav.getOrNull(index - 1)?.id ?: item.id
            item.nextFocusRightId = nav.getOrNull(index + 1)?.id ?: item.id
        }
        container.addView(top)
        container.addView(
            View(this).apply { setBackgroundColor(TvStyle.outline) },
            lp(-1, dp(1)).apply { bottomMargin = dp(6) },
        )
        if (tab == 6) {
            val body = column()
            container.addView(body, lp(-1, 0).apply { weight = 1f })
            settings(body)
            if (focusNav) nav[tab].requestFocus()
            return
        }
        if (tab == 0) {
            favoriteMonitor.stop()
            homeFeedIdentity = cloudAccount.recommendationIdentity
            if (cloudAccount.recommendationLoading) {
                container.addView(text("正在恢复账号推荐…", 18f, muted))
                val recent = library.history().firstOrNull { !library.watched(it.series.id) }
                val entry = addButton(container, recent?.let { "本机继续观看 · ${it.series.title}" } ?: "查看观看历史") {
                    if (recent != null) openDetail(recent.series, resume = true)
                    else switchTab(4)
                }
                entry.nextFocusUpId = nav[0].id
                nav[0].nextFocusDownId = entry.id
                if (focusNav) nav[0].requestFocus() else entry.requestFocus()
                return
            }
            val feed =
                HomeFeedScreen(
                    this,
                    homeFeedState,
                    nav.toList(),
                    { openDetail(it, resume = true, resumeLatest = true) },
                    ::accountFavoriteAction,
                    cloudAccount::favoriteActionLabel,
                    PublicFeedBackend(
                        library.maxQuality,
                        account = cloudAccount.recommendationCredentials(),
                        startupCache = cloudAccount.recommendationStartupCache(),
                    ),
                    autoPreview = library.homeAutoplay,
                    resumeHint = ::latestResume,
                    artwork = artwork,
                )
            homeFeed = feed
            container.addView(feed, lp(-1, 0).apply { weight = 1f })
            feed.start(foreground, focusNav)
            return
        }
        if (tab == 2) {
            val ranks =
                RankingScreen(
                    this,
                    rankBrowser,
                    nav,
                    tvTools,
                    ::loadCover,
                    { item -> openDetail(item, false) },
                    { item, anchor -> quickActions(item, anchor) },
                    { board, done ->
                        // 榜单加载走独立并行通道：不与全局 work() 互相取消，快速切换
                        // 多个榜单时各自的读取都会完成并写入会话缓存。
                        rankWorker.submit {
                            val result = runCatching { repository.rankSnapshot(board) }
                            main.post {
                                if (isDestroyed) return@post
                                result.fold(
                                    { done(it, null) },
                                    { done(null, it.message ?: "网络暂不可用") },
                                )
                            }
                        }
                    },
                )
            ranks.progressLabel = ::cardProgress
            container.addView(ranks, lp(-1, 0).apply { weight = 1f })
            ranks.start(load, focusNav)
            return
        }
        if (tab == 0) {
            val types = row().apply { setPadding(0, dp(8), 0, dp(6)) }
            if (!inlineHomeFilters()) types.addView(text("片库", 12f, muted), lp(dp(42), -2))
            ContentType.entries.forEach { type ->
                typeButtons[type] =
                    addButton(types, type.label, library.contentType == type) {
                            switchContentType(type)
                        }
                        .apply {
                            isSelected = library.contentType == type
                            nextFocusUpId = nav[tab].id
                        }
            }
            if (inlineHomeFilters()) {
                top.addView(Space(this), lp(0, 1).apply { weight = 1f })
                typeButtons.values.forEach { view ->
                    (view as TextView).apply {
                        textSize = 12f
                        minHeight = dp(34)
                        setPadding(dp(12), dp(7), dp(12), dp(7))
                    }
                }
                types.setPadding(0, 0, 0, 0)
                top.addView(types)
            } else {
                if (tab == 0)
                    types.addView(
                        text("长按确认 · 管理片单", 12f, muted).apply { setPadding(dp(14), 0, 0, 0) }
                    )
                container.addView(types)
            }
            nav.forEach { it.nextFocusDownId = typeButtons.getValue(library.contentType).id }
        }
        if (tab == 1) {
            if (tvSearchOpen || query.isNotBlank()) {
                val panel =
                    TvSearchPanel(
                        this,
                        searchDraft ?: query,
                        library.searches().map { it.query },
                        nav[tab],
                        repository::searchSuggestions,
                        ::runSearch,
                        { anchor -> tvTools.phoneInput(anchor) { query, _ -> query?.let { runSearch(it) } } },
                        ::returnToDiscovery,
                    )
                tvSearchPanel = panel
                searchInput = panel.input
                searchButton = panel.searchButton
                searchSuggestions = panel.suggestions
                panel.resultEntry = { continuousCatalog?.grid?.takeIf { catalog.isNotEmpty() } }
                container.addView(panel, lp(-1, 0).apply { weight = 1f })
                nav.forEach { it.nextFocusDownId = panel.entry().id }
                if (query.isBlank()) {
                    message(panel.results, "输入关键词后选择联想词，或按「搜索」查看剧集")
                    if (focusNav) nav[tab].requestFocus() else panel.entry().requestFocus()
                    return
                }
            } else {
                val searchRow = row()
                val input =
                    EditText(this).apply {
                        id = View.generateViewId()
                        hint = "输入剧名、关键词或拼音"
                        setText(searchDraft ?: query)
                        textSize = 16f
                        setTextColor(white)
                        setHintTextColor(muted)
                        isSingleLine = true
                        maxLines = 1
                        filters = arrayOf(android.text.InputFilter.LengthFilter(80))
                        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                    }
                searchRow.addView(
                    input,
                    lp(0, dp(45)).apply {
                        weight = 1f
                        rightMargin = dp(10)
                    },
                )
                fun search() {
                    val next = input.text.toString().trim()
                    if (next.isBlank()) {
                        returnToDiscovery()
                        return
                    }
                    runSearch(next)
                }
                searchInput = input
                searchButton = addButton(searchRow, "搜索") { search() }
                input.nextFocusUpId = nav[tab].id
                searchButton?.nextFocusUpId = input.nextFocusUpId
                lateinit var recent: TextView
                recent = addButton(searchRow, "历史") { showSearchHistory(recent) }
                recent.nextFocusUpId = input.nextFocusUpId
                lateinit var phone: TextView
                phone =
                    addButton(searchRow, "手机输入") {
                        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                            .hideSoftInputFromWindow(input.windowToken, 0)
                        tvTools.phoneInput(phone) { query, _ -> query?.let { runSearch(it) } }
                    }
                phone.nextFocusUpId = input.nextFocusUpId
                val keyboard =
                    addButton(searchRow, "屏幕键盘") {
                            saveDiscoveryDraft()
                            tvSearchOpen = true
                            showCatalog()
                        }
                        .apply { nextFocusUpId = input.nextFocusUpId }
                searchActions.addAll(listOf(recent, phone, keyboard))
                if (query.isNotBlank())
                    searchActions +=
                        addButton(searchRow, "返回分类") { returnToDiscovery() }
                            .apply { nextFocusUpId = input.nextFocusUpId }

                nav.forEach { it.nextFocusDownId = input.id }
                input.setOnEditorActionListener { _, _, _ ->
                    search()
                    true
                }
                container.addView(searchRow)
                searchSuggestions =
                    SearchSuggestionsView(
                            this,
                            input,
                            listOfNotNull(searchButton) + searchActions,
                            {
                                if (query.isBlank()) discoveryScreen?.entry()
                                else
                                    continuousCatalog?.grid
                                        ?: catalogBody
                                            ?.getFocusables(View.FOCUS_DOWN)
                                            ?.firstOrNull()
                            },
                            repository::searchSuggestions,
                            ::runSearch,
                        )
                        .also { container.addView(it) }
                if (query.isBlank()) {
                    val browser =
                        DiscoveryScreen(
                            this,
                            discoveryBrowser,
                            input,
                            ::loadCover,
                            { openDetail(it, false) },
                            ::quickActions,
                            { selection, cursor, done ->
                                work(
                                    { repository.filteredDiscovery(selection, cursor) },
                                    { done(it, null) },
                                    { done(null, it) },
                                )
                            },
                        )
                    browser.progressLabel = ::cardProgress
                    discoveryScreen = browser
                    browser.navigationChanged = { searchSuggestions?.updateNavigation() }
                    container.addView(browser, lp(-1, 0).apply { weight = 1f })
                    browser.start(!focusNav)
                    searchSuggestions?.updateNavigation()
                    if (focusNav) nav[tab].requestFocus()
                    return
                }
                container.addView(
                    text("关键词搜索覆盖全部剧集 · 返回分类可组合筛选", 12f, muted).apply {
                        setPadding(0, dp(6), 0, dp(5))
                    }
                )
            }
        } else if (tab > 2) {
            val heading = row().apply { setPadding(0, dp(12), 0, dp(6)) }
            heading.addView(
                text(
                        when (tab) {
                            3 -> "我的收藏"
                            4 -> "观看历史"
                            else -> "账户预约"
                        },
                        25f,
                    )
                    .apply { setTypeface(null, Typeface.BOLD) },
                lp(0, -2).apply { weight = 1f },
            )
            if (isLocalFavorites())
                favoriteCheck =
                    addButton(heading, "检查更新") { favoriteMonitor.check(force = true) }
                        .apply { nextFocusUpId = nav[tab].id }
            var filterButton: TextView? = null
            if (tab == 4) {
                filterButton = addButton(heading, "筛选 · ${historyFilter().label}") {
                    val source = isAccountHistory()
                    val states = if (source) cloudAccount.historyRows().map { ViewingHint.cloud(it).finished }
                    else library.history().map { ViewingHint.local(it, library.watched(it.series.id)).finished }
                    val labels = HistoryFilter.values().map { filter ->
                        "${filter.label} · ${states.count { filter.accepts(it) }} 部"
                    }
                    tvTools.choose(if (source) "账户历史 · 已加载记录" else "本机历史", labels, filterButton, {
                        historyFilters[source] = HistoryFilter.values()[it]
                        page = 1
                        catalogFocus = ""
                        showCatalog()
                    }, selected = historyFilter().ordinal)
                }.apply { nextFocusUpId = nav[tab].id }
                historyManage = filterButton
            }
            if (isLocalHistory() && library.history().isNotEmpty()) {
                historyManage =
                    addButton(heading, "管理本机记录") {
                            val rows = library.history()
                            tvTools.choose(
                                "选择要管理的本机观看记录",
                                rows.map { it.series.title },
                                historyManage,
                                { index -> manageHistory(rows[index].series, historyManage) },
                                "清空本机记录",
                            ) {
                                tvTools.confirm(
                                    "清空本机观看记录",
                                    "只删除这台电视的观看进度，账户历史和本机收藏均保留。",
                                    historyManage,
                                ) {
                                    library.clearHistory()
                                    catalogFocus = ""
                                    showCatalog()
                                }
                            }
                        }
                        .apply { nextFocusUpId = nav[tab].id }
            }
            if (accountCatalog()) {
                historyManage =
                    addButton(
                            heading,
                            if (!cloudAccount.signedIn) "登录红果"
                            else
                                when {
                                    isAccountFavorites() -> "刷新收藏"
                                    isAccountHistory() -> "刷新历史"
                                    else -> "刷新预约"
                                },
                        ) {
                            if (!cloudAccount.signedIn) cloudAccount.show()
                            else if (isAccountHistory()) cloudAccount.refreshHistory()
                            else refreshAccountSection()
                        }
                        .apply { nextFocusUpId = nav[tab].id }
                addButton(heading, "账号管理") { cloudAccount.show() }
                    .apply { nextFocusUpId = nav[tab].id }
            }
            container.addView(heading)
            if (tab == 3 || tab == 4) {
                val sources = row().apply { setPadding(0, dp(4), 0, dp(8)) }
                val account =
                    if (tab == 3) librarySources.accountFavorites else librarySources.accountHistory
                listOf(false, true).forEach { remote ->
                    sourceButtons +=
                        addLibraryOption(
                                sources,
                                if (tab == 3) if (remote) "账户收藏" else "本机收藏"
                                else if (remote) "账户历史" else "本机历史",
                                account == remote,
                                sourceButtons,
                            ) {
                                switchLibrarySource(remote)
                            }
                            .apply {
                                nextFocusUpId =
                                    historyManage?.id ?: favoriteCheck?.id ?: nav[tab].id
                            }
                }
                sourceButtons.forEach { it.nextFocusDownId = it.id }
                sourceButtons[0].nextFocusLeftId = sourceButtons[0].id
                sourceButtons[0].nextFocusRightId = sourceButtons[1].id
                sourceButtons[1].nextFocusLeftId = sourceButtons[0].id
                sourceButtons[1].nextFocusRightId = sourceButtons[1].id
                filterButton?.let { filter ->
                    filter.nextFocusDownId = sourceButtons[if (account) 1 else 0].id
                    sourceButtons[0].nextFocusUpId = filter.id
                }
                container.addView(sources)
                nav.forEach { it.nextFocusDownId = sourceButtons[if (account) 1 else 0].id }
                favoriteCheck?.nextFocusDownId = sourceButtons[if (account) 1 else 0].id
                historyManage?.nextFocusDownId = sourceButtons[if (account) 1 else 0].id
                val note =
                    when {
                        isAccountFavorites() ->
                            "${cloudAccount.accountLabel} · ${cloudAccount.favoriteState().message}\n与手机红果同步；长按剧集可管理账户收藏"
                        isAccountHistory() ->
                            "${cloudAccount.accountLabel} · ${cloudAccount.historyStatus}\n向下浏览加载更多，筛选数量按已加载记录统计"
                        isLocalHistory() -> "只保存在这台电视，管理和清空不影响账户历史"
                        else -> "只保存在这台电视，不自动上传或合并到账户收藏"
                    }
                container.addView(text(note, 13f, muted).apply {
                    if (isAccountHistory()) historyNote = this
                    setPadding(0, 0, 0, dp(6))
                })
            }
            if (tab == 5) {
                val state = cloudAccount.reservationState(reservationOnline)
                container.addView(
                    text(
                            "${cloudAccount.accountLabel} · ${state.message}\n每类读取最近 20 部预约，以下数量为当前已加载数",
                            13f,
                            muted,
                        )
                        .apply { setPadding(0, 0, 0, dp(6)) }
                )
                val filters = row()
                for (online in listOf(true, false)) {
                    val category = cloudAccount.reservationState(online)
                    val count = if (category.loaded) category.rows.size.toString() else "—"
                    reservationFilters +=
                        addLibraryOption(
                                filters,
                                "${if(online) "已上线" else "待上线"} · $count",
                                reservationOnline == online,
                                reservationFilters,
                            ) {
                                reservationOnline = online
                                page = 1
                                catalogFocus = ""
                                showCatalog()
                                reservationFilters.getOrNull(if (online) 0 else 1)?.requestFocus()
                            }
                            .apply { nextFocusUpId = historyManage!!.id }
                }
                reservationFilters.forEach {
                    it.nextFocusLeftId = reservationFilters.first().id
                    it.nextFocusRightId = reservationFilters.last().id
                    it.nextFocusDownId = it.id
                }
                container.addView(filters)
                historyManage?.nextFocusDownId =
                    reservationFilters[if (reservationOnline) 0 else 1].id
                nav.forEach { it.nextFocusDownId = historyManage!!.id }
            }
            if (isLocalFavorites()) {
                favoriteStatus =
                    text(favoriteMonitor.status, 13f, muted).apply { setPadding(0, 0, 0, dp(6)) }
                container.addView(favoriteStatus)
            }
        }
        val body = column()
        catalogBody = body
        (tvSearchPanel?.results ?: container).addView(body, lp(-1, 0).apply { weight = 1f })
        if (localCatalog()) {
            catalog = localItems()
            ranking = null
            page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
            hasMore = page * pageSize < catalog.size
        }
        if (loadRemote) {
            if (tab == 0) catalogGrid(body, focusNav, focusType, loading = true)
            else {
                message(body, "正在加载…")
                if (focusNav) nav[tab].requestFocus()
                else if (tvSearchPanel != null) tvSearchPanel?.entry()?.requestFocus()
                else if (focusType) typeButtons[library.contentType]?.requestFocus()
                else nav[tab].requestFocus()
            }
            val requestTab = tab
            val requestPage = page
            val requestQuery = query
            val requestType = library.contentType
            work(
                {
                    val result =
                        when (requestTab) {
                            0 -> repository.home(requestPage, requestType)
                            2 -> repository.comicRanking(requestPage)
                            else -> repository.searchCatalog(requestQuery, requestPage)
                        }
                    result
                },
                { result ->
                    if (requestTab == 0 && requestPage == 1)
                        library.cacheHome(requestType, result.items, result.hasMore)
                    if (
                        requestTab == 0 &&
                            requestPage == 1 &&
                            (homeFromCache || tvTools.showing || updater.showing)
                    ) {
                        homeScreen?.refresh?.text = "热门已更新 · 按确认查看"
                        homeScreen?.refresh?.setOnClickListener {
                            catalog = result.items
                            hasMore = result.hasMore
                            ranking = result.ranking
                            showCatalog()
                        }
                    } else {
                        catalog = result.items
                        hasMore = result.hasMore
                        ranking = result.ranking
                        val keepNav = nav.any { it.hasFocus() }
                        val keepType = typeButtons.values.any { it.hasFocus() }
                        val keepInput = searchInput?.hasFocus() == true
                        val keepSuggestion =
                            tvSearchPanel?.findFocus() ?: searchSuggestions?.findFocus()
                        rankSubtitle?.text =
                            ranking?.updatedText?.ifBlank { "来源：红果漫剧热播榜" } ?: "来源：红果漫剧热播榜"
                        body.removeAllViews()
                        catalogGrid(body, keepNav, keepType || focusType)
                        if (keepInput) searchInput?.requestFocus()
                        else if (keepSuggestion != null) keepSuggestion.requestFocus()
                    }
                },
                { problem ->
                    if (requestTab == 0 && requestPage == 1) {
                        homeScreen?.refresh?.text =
                            if (catalog.isNotEmpty()) "当前显示上次内容 · 联网后按确认刷新" else "热门暂时无法加载 · 按确认重试"
                        homeScreen?.refresh?.setOnClickListener { showCatalog(true) }
                        return@work
                    }
                    catalog = emptyList()
                    hasMore = false
                    ranking = null
                    rankSubtitle?.text = "榜单加载失败"
                    if (problem is SearchSessionExpiredException) {
                        page = 1
                        catalogFocus = ""
                        Toast.makeText(this, "搜索结果已过期，已回到第 1 页刷新", Toast.LENGTH_LONG).show()
                        showCatalog(true)
                    } else {
                        body.removeAllViews()
                        error(body, problem, focusRetry = nav.none { it.hasFocus() }) { showCatalog(true) }
                        searchSuggestions?.updateNavigation()
                        if (resumeCards.isNotEmpty()) resumeCards.first().requestFocus()
                    }
                },
            )
        } else catalogGrid(body, focusNav, focusType)
    }

    private fun catalogGrid(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean = false,
        loading: Boolean = false,
    ) {
        if (tab == 0 && page == 1 && collection == null) {
            renderHome(body, focusNav, focusType, loading)
            return
        }
        resumeCards.clear()
        catalogCards.clear()
        cardImages.clear()
        collectionBack = null
        if (collection != null) {
            val heading = row()
            collectionBack =
                addButton(heading, "‹ 返回首页") {
                        leaveCollection()
                        showCatalog()
                    }
                    .apply {
                        nextFocusUpId = typeButtons[library.contentType]?.id ?: nav[tab].id
                        nextFocusDownId = id
                    }
            heading.addView(
                text(
                    when (collection) {
                        "later" -> "稍后看"
                        "updates" -> "收藏有更新"
                        "hot" -> "热门发现"
                        else -> "接着看"
                    },
                    22f,
                )
            )
            body.addView(heading)
            typeButtons.values.forEach { it.nextFocusDownId = collectionBack!!.id }
        }
        catalogPageKey =
            "$tab:${if (tab == 4) historyFilter().name else ""}:${collection.orEmpty()}:$page:$query:${if(accountCatalog()) cloudAccount.historyScope else 0}:$reservationOnline:${if(tab==3) librarySources.accountFavorites else if(tab==4) librarySources.accountHistory else false}"
        if (tab == 1 && collection == null) {
            renderContinuousDiscovery(body, focusNav, focusType)
            return
        }
        val preview = SeriesPreview(this)
        selectionPreview = preview
        body.addView(preview)
        if (tab == 4 && catalog.isEmpty()) preview.visibility = View.GONE
        if (tab == 4 && (catalog.isNotEmpty() || cloudAccount.historyAvailable && isAccountHistory())) {
            renderHistory(body, preview, focusNav)
            return
        }
        val scroll =
            ScrollView(this).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                clipToPadding = false
            }
        catalogScroll = scroll
        val list = column()
        scroll.addView(list)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        var restoringScroll = true
        val displayed =
            if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
            else if (tab == 0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        if (displayed.isEmpty()) {
            val empty =
                when {
                    tab == 1 -> if (query.isBlank()) "该分类暂无剧集，可切换题材或输入关键词搜索" else "没有找到相关剧集，换个关键词试试"
                    isAccountFavorites() ->
                        if (!cloudAccount.signedIn) "登录红果后查看账户收藏，本机收藏仍可使用"
                        else if (cloudAccount.favoriteState().loading) "正在读取账户收藏…"
                        else if (!cloudAccount.favoriteState().loaded) "账户收藏读取失败，请按上方刷新重试"
                        else "暂无已读取的账户收藏，可在手机收藏后刷新"
                    isLocalFavorites() -> "在剧集详情中加入本机收藏，喜欢的剧就会出现在这里"
                    isAccountHistory() ->
                        if (!cloudAccount.signedIn) "登录红果后查看账户历史，本机历史仍可使用"
                        else if (cloudAccount.historyLoading) "正在读取账户观看历史…"
                        else if (!cloudAccount.historyReady) "账户历史读取失败，请按上方刷新重试"
                        else if (historyFilter() != HistoryFilter.ALL) "暂无符合筛选条件的账户记录"
                        else "当前账号暂无云端观看记录"
                    isLocalHistory() && historyFilter() != HistoryFilter.ALL -> "暂无符合筛选条件的本机记录"
                    isLocalHistory() -> "在这台电视播放过的剧集会自动保存在这里"
                    tab == 5 ->
                        if (!cloudAccount.signedIn) "登录红果账号后，在这里同步手机预约"
                        else if (cloudAccount.reservationState(reservationOnline).loading)
                            "正在读取预约记录…"
                        else if (!cloudAccount.reservationState(reservationOnline).loaded)
                            "预约读取失败，请按上方刷新预约重试"
                        else if (reservationOnline) "当前没有已上线的预约" else "当前没有待上线的预约"
                    else -> "本页没有更多内容"
                }
            message(list, if (loading) "正在加载推荐…" else empty)
            if ((tab <= 2 || localCatalog()) && page > 1)
                addButton(list, "上一页") {
                    page--
                    showCatalog(!localCatalog())
                }
            if ((tab <= 2 || localCatalog()) && hasMore)
                addButton(list, "下一页") {
                    page++
                    showCatalog(!localCatalog())
                }
            if (resumeCards.isNotEmpty()) {
                typeButtons.values.forEach { it.nextFocusDownId = resumeCards.first().id }
                resumeCards.forEach { it.nextFocusDownId = it.id }
            }
            if (focusType) typeButtons[library.contentType]?.requestFocus()
            else if (collectionBack != null && !focusNav) collectionBack?.requestFocus()
            else if (sourceButtons.isNotEmpty() && !focusNav)
                sourceButtons[if (isAccountHistory() || isAccountFavorites()) 1 else 0]
                    .requestFocus()
            else if (focusNav || resumeCards.isEmpty()) nav[tab].requestFocus()
            else resumeCards.first().requestFocus()
            return
        }
        val cards = mutableListOf<View>()
        val count = 6
        val gap = dp(14)
        val width =
            ((resources.displayMetrics.widthPixels * .9f - gap * (count - 1)) / count).toInt()
        displayed.chunked(count).forEach { items ->
            val line = row()
            line.gravity = Gravity.TOP
            items.forEachIndexed { columnIndex, item ->
                val card = column()
                card.setPadding(dp(4), dp(4), dp(4), dp(9))
                focusStyle(card)
                card.contentDescription = item.title
                card.tag = item.id
                catalogCards[item.id] = card
                val position = if (tab == 2) ranking?.positions?.get(item.id) else null
                val artwork = FrameLayout(this)
                card.addView(artwork, lp(-1, ((width - dp(8)) / TvStyle.POSTER_ASPECT).toInt()))
                val image =
                    ImageView(this).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                artwork.addView(image, FrameLayout.LayoutParams(-1, -1))
                loadCover(image, item.cover)
                cardImages[item.id] = image to item.cover
                if (tab == 2) {
                    val rankLabel = position?.rank?.let { "第 $it 名" } ?: "名次暂无"
                    artwork.addView(
                        text(rankLabel, 15f).apply {
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(8), dp(5), dp(8), dp(5))
                            background =
                                rounded(
                                    if ((position?.rank ?: Int.MAX_VALUE) <= 3) accent
                                    else Color.rgb(28, 31, 39)
                                )
                        },
                        FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START),
                    )
                    card.contentDescription =
                        "$rankLabel，${item.title}，${position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"}"
                }
                card.addView(
                    text(item.title, 14f).apply {
                        maxLines = 2
                        minLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(3), dp(7), dp(3), 0)
                    },
                    lp(-1, -2).apply { weight = 1f },
                )
                val cloud = if (isAccountHistory()) cloudAccount.progress(item.id) else null
                val progress =
                    cloud?.let {
                        WatchProgress(
                            it.series,
                            it.episodeId,
                            it.episodeIndex,
                            it.position,
                            it.duration,
                            false,
                            it.updatedAt,
                        )
                    }
                        ?: if (isLocalHistory() || collection == "resume") library.progress(item.id)
                        else null
                val summary =
                    when {
                        tab == 5 -> collectionEpisodeLabel(item) + "\n" + selectionStatus(item)
                        tab == 3 -> collectionEpisodeLabel(item)
                        tab == 4 ->
                            collectionEpisodeLabel(item) +
                                (progress?.let { " · ${formatTime(it.position)}" } ?: "")
                        tab == 2 -> position?.heat?.ifBlank { "热度暂无" } ?: "热度暂无"
                        else -> item.badge
                    }
                val badge =
                    text(summary, 12f, if (tab == 2 || isLocalFavorites()) accent else muted)
                        .apply {
                            maxLines = if (tab == 5) 3 else if (tab == 3 || tab == 4) 2 else 1
                            minLines = maxLines
                            minHeight =
                                dp(if (tab == 5) 50 else if (tab == 3 || tab == 4) 34 else 19)
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(3), 0, 0, 0)
                        }
                card.addView(badge, lp(-1, -2))
                if (isLocalFavorites()) favoriteBadges[item.id] = badge
                card.setOnClickListener {
                    if (reservationNotice(item, card)) return@setOnClickListener
                    catalogFocus = item.id
                    openDetail(
                        item,
                        isLocalHistory() ||
                            isAccountHistory() ||
                            collection == "resume" ||
                            collection == "updates",
                        cloudProgress =
                            if (isAccountHistory()) cloudAccount.progress(item.id) else null,
                    )
                }
                card.setOnLongClickListener {
                    catalogFocus = item.id
                    quickActions(item, card)
                    true
                }
                card.setOnKeyListener { _, key, event ->
                    if (key == KeyEvent.KEYCODE_MENU) {
                        if (event.action == KeyEvent.ACTION_UP) {
                            catalogFocus = item.id
                            quickActions(item, card)
                        }
                        true
                    } else false
                }
                card.setOnFocusChangeListener { _, focused ->
                    card.background = TvStyle.card(this, focused)
                    if (focused) {
                        catalogFocus = item.id
                        loadCover(image, item.cover)
                        preview.show(item, selectionStatus(item))
                        if (!restoringScroll)
                            scroll.post {
                                scroll.smoothScrollTo(
                                    0,
                                    when {
                                        line.top < scroll.scrollY -> line.top
                                        line.bottom > scroll.scrollY + scroll.height ->
                                            (line.bottom - scroll.height).coerceAtLeast(0)
                                        else -> scroll.scrollY
                                    },
                                )
                            }
                    }
                }
                // The row measures its tallest card, then stretches siblings to keep badges
                // aligned.
                line.addView(
                    card,
                    lp(width, -1).apply { if (columnIndex < count - 1) rightMargin = gap },
                )
                cards += card
            }
            list.addView(line, lp(-1, -2).apply { bottomMargin = dp(10) })
        }
        val paging = row()
        paging.gravity = Gravity.CENTER
        var prev: View? = null
        var next: View? = null
        if (tab <= 2 || localCatalog()) {
            prev =
                addButton(paging, "上一页") {
                        if (page > 1) {
                            page--
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = page > 1
                        isFocusable = page > 1
                        alpha = if (page > 1) 1f else .4f
                    }
            paging.addView(
                text(
                        if (localCatalog())
                            "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页"
                        else if (tab == 2 && ranking != null) "第 $page / ${ranking!!.totalPages} 页"
                        else "第 $page 页",
                        14f,
                        muted,
                    )
                    .apply { gravity = Gravity.CENTER },
                lp(dp(if (tab == 2) 135 else 95), dp(44)),
            )
            next =
                addButton(paging, "下一页") {
                        if (hasMore) {
                            page++
                            catalogFocus = ""
                            showCatalog(!localCatalog())
                        }
                    }
                    .apply {
                        isEnabled = hasMore
                        isFocusable = hasMore
                        alpha = if (hasMore) 1f else .4f
                    }
            if (collection == "hot" && !hasMore && collectionReturn?.hasMore == true) {
                next =
                    addButton(paging, "下一批热门") {
                        collection = null
                        collectionReturn = null
                        page = 2
                        catalogFocus = ""
                        showCatalog(true)
                    }
            }
            list.addView(paging, lp(-1, dp(50)))
        }
        cards.forEachIndexed { index, card ->
            card.nextFocusLeftId = if (index % count == 0) card.id else cards[index - 1].id
            card.nextFocusRightId =
                if (index % count == count - 1 || index == cards.lastIndex) card.id
                else cards[index + 1].id
            card.nextFocusUpId =
                if (index < count)
                    (searchInput?.id
                        ?: sourceButtons
                            .getOrNull(if (isAccountHistory() || isAccountFavorites()) 1 else 0)
                            ?.id
                        ?: collectionBack?.id
                        ?: reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id
                        ?: typeButtons[library.contentType]?.id
                        ?: rankRefresh?.id
                        ?: favoriteCheck?.id
                        ?: historyManage?.id
                        ?: resumeCards.getOrNull(minOf(index, 2))?.id
                        ?: nav[tab].id)
                else cards[index - count].id
            card.nextFocusDownId =
                if (index + count < cards.size) cards[index + count].id
                else if (index / count < cards.lastIndex / count) cards.last().id
                else
                    next?.takeIf { it.isFocusable }?.id
                        ?: prev?.takeIf { it.isFocusable }?.id
                        ?: card.id
        }
        nav.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: typeButtons[library.contentType]?.id
                    ?: rankRefresh?.id
                    ?: favoriteCheck?.id
                    ?: historyManage?.id
                    ?: cards.first().id
        }
        rankRefresh?.nextFocusDownId = cards.first().id
        historyManage?.nextFocusDownId =
            reservationFilters.getOrNull(if (reservationOnline) 0 else 1)?.id ?: cards.first().id
        reservationFilters.forEach { it.nextFocusDownId = cards.first().id }
        favoriteCheck?.nextFocusDownId = cards.first().id
        collectionBack?.nextFocusDownId = cards.first().id
        resumeCards.forEachIndexed { index, v ->
            v.nextFocusDownId = cards[minOf(index, cards.lastIndex)].id
        }
        if (resumeCards.isNotEmpty())
            cards.take(count).forEachIndexed { index, v ->
                v.nextFocusUpId = resumeCards[minOf(index, resumeCards.lastIndex)].id
            }
        else
            homeUpdates?.let { updates ->
                updates.nextFocusUpId = typeButtons[library.contentType]?.id ?: nav[0].id
                updates.nextFocusDownId = cards.first().id
                cards.take(count).forEach { it.nextFocusUpId = updates.id }
            }
        typeButtons.values.forEach {
            it.nextFocusDownId =
                searchInput?.id
                    ?: collectionBack?.id
                    ?: resumeCards.firstOrNull()?.id
                    ?: homeUpdates?.id
                    ?: cards.first().id
        }
        if (sourceButtons.isNotEmpty()) {
            val selected = sourceButtons[if (isAccountHistory() || isAccountFavorites()) 1 else 0]
            nav.forEach { it.nextFocusDownId = selected.id }
            sourceButtons.forEach { it.nextFocusDownId = cards.first().id }
            favoriteCheck?.nextFocusDownId = selected.id
            historyManage?.nextFocusDownId = selected.id
        }
        searchInput?.nextFocusDownId = cards.first().id
        searchButton?.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id
        searchActions.forEach { it.nextFocusDownId = cards[minOf(4, cards.lastIndex)].id }
        if (focusType) typeButtons[library.contentType]?.requestFocus()
        else if (focusNav) nav[tab].requestFocus()
        else if (
            resumeCards.isNotEmpty() &&
                (catalogFocus.isEmpty() || catalogFocus.startsWith("resume:"))
        )
            (resumeCards.firstOrNull { it.tag == catalogFocus } ?: resumeCards.first())
                .requestFocus()
        else cards[displayed.indexOfFirst { it.id == catalogFocus }.coerceAtLeast(0)].requestFocus()
        val savedScroll = scrollPositions[catalogPageKey]
        scroll.post {
            if (catalogScroll !== scroll) return@post
            cards.forEach { view ->
                val card = view as LinearLayout
                val image = card.getChildAt(0)
                val textHeight =
                    card.paddingTop +
                        card.paddingBottom +
                        (1 until card.childCount).sumOf { card.getChildAt(it).measuredHeight }
                val target =
                    minOf(
                        ((width - dp(8)) / TvStyle.POSTER_ASPECT).toInt(),
                        (scroll.height - textHeight - dp(4)).coerceAtLeast(dp(48)),
                    )
                if (image.layoutParams.height != target)
                    image.layoutParams = image.layoutParams.apply { height = target }
            }
            scroll.post settle@{
                if (catalogScroll !== scroll) return@settle
                savedScroll?.let { scroll.scrollTo(0, it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y =
                        when {
                            line.top < scroll.scrollY -> line.top
                            line.bottom > scroll.scrollY + scroll.height ->
                                if (line.height >= scroll.height) line.top
                                else line.bottom - scroll.height
                            else -> scroll.scrollY
                        }
                    scroll.scrollTo(0, y.coerceAtLeast(0))
                }
                restoringScroll = false
            }
        }
    }

    private fun renderHistory(body: LinearLayout, preview: SeriesPreview, focusNav: Boolean) {
        val remote = isAccountHistory()
        val upper = sourceButtons[if (remote) 1 else 0]
        continuousKey = "history:${cloudAccount.historyScope}:$remote:${historyFilter()}"
        lateinit var browser: ContinuousCatalogView
        fun endLabel() = when {
            remote && cloudAccount.historyLimited -> "服务未返回更多不同记录"
            catalog.isEmpty() -> "暂无符合筛选条件的记录"
            else -> "已全部加载"
        }
        fun loadOlder() {
            cloudAccount.appendHistory { problem ->
                if (continuousCatalog !== browser) return@appendHistory
                if (problem != null) {
                    browser.fail(problem)
                    return@appendHistory
                }
                historyNote?.text = "${cloudAccount.accountLabel} · ${cloudAccount.historyStatus}\n向下浏览加载更多，筛选数量按已加载记录统计"
                val previous = catalog.size
                catalog = localItems()
                if (catalog.size == previous && cloudAccount.historyAvailable) {
                    loadOlder()
                    return@appendHistory
                }
                browser.historyEnd = endLabel()
                browser.append(catalog.drop(previous), cloudAccount.historyAvailable)
                if (previous == 0) {
                    preview.visibility = if (catalog.isEmpty()) View.GONE else View.VISIBLE
                    sourceButtons.forEach { it.nextFocusDownId = if (catalog.isEmpty()) it.id else browser.grid.id }
                    if (catalog.isNotEmpty()) browser.next.nextFocusUpId = browser.grid.id
                }
            }
        }
        browser = ContinuousCatalogView(this, 6, upper, { item, recycled ->
            val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(this)
            val hint = if (remote) cloudAccount.progress(item.id)?.let { ViewingHint.cloud(it) }
                else library.progress(item.id)?.let { ViewingHint.local(it, library.watched(item.id)) }
            card.show(item, progressText = hint?.let { "第 ${it.index + 1} 集 · ${formatTime(it.position)}" }.orEmpty())
            loadCover(card.image, item.cover)
            card
        }, { item ->
            catalogFocus = item.id
            preview.show(item, selectionStatus(item))
        }, { item ->
            catalogFocus = item.id
            openDetail(item, true, cloudProgress = if (remote) cloudAccount.progress(item.id) else null)
        }, { item, anchor ->
            catalogFocus = item.id
            quickActions(item, anchor)
        }, ::loadOlder)
        continuousCatalog = browser
        body.addView(browser, lp(-1, 0).apply { weight = 1f })
        val position = catalogFocus.takeIf { it.isNotBlank() }?.let { id ->
            continuousPositions[continuousKey]?.takeIf { it.id == id } ?: ContinuousCatalogView.Position(id, 0)
        }
        val available = remote && cloudAccount.historyAvailable
        browser.historyEnd = endLabel()
        browser.show(catalog, available, position)
        sourceButtons.forEach { it.nextFocusDownId = if (catalog.isEmpty()) browser.next.id else browser.grid.id }
        browser.next.nextFocusUpId = if (catalog.isEmpty()) upper.id else browser.grid.id
        if (focusNav) nav[tab].requestFocus()
        else if (catalog.isEmpty()) upper.requestFocus() else browser.enter()
        if (available && catalog.size < 6) browser.requestMore(false)
    }

    private fun renderContinuousDiscovery(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
    ) {
        val requestQuery = query
        continuousKey = requestQuery
        val upper = searchInput ?: nav[tab]
        lateinit var browser: ContinuousCatalogView
        browser =
            ContinuousCatalogView(
                this,
                if (tvSearchPanel != null) {
                    if (widthDp() < 800) 2 else if (widthDp() < 1200) 3 else 4
                } else 6,
                upper,
                { item, recycled ->
                    val card = recycled as? CatalogPosterCard ?: CatalogPosterCard(this)
                    card.show(item, progressText = cardProgress(item))
                    loadCover(card.image, item.cover)
                    card
                },
                { item -> catalogFocus = item.id },
                { item ->
                    catalogFocus = item.id
                    openDetail(item, false)
                },
                { item, anchor ->
                    catalogFocus = item.id
                    quickActions(item, anchor)
                },
                {
                    val nextPage = page + 1
                    if (nextPage > 100) {
                        hasMore = false
                        browser.append(emptyList(), false)
                    } else
                        work(
                            { repository.searchAll(requestQuery, nextPage) },
                            { result ->
                                if (continuousCatalog === browser) {
                                    val seen = catalog.mapTo(HashSet()) { it.id }
                                    catalog = catalog + result.items.filter { seen.add(it.id) }
                                    page = nextPage
                                    hasMore = result.hasMore && page < 100
                                    browser.append(result.items, hasMore)
                                }
                            },
                            { problem ->
                                if (continuousCatalog === browser) {
                                    browser.fail(problem)
                                    if (problem is SearchSessionExpiredException)
                                        tvTools.confirm(
                                            "搜索结果已过期",
                                            "当前列表已保留，是否重新搜索？",
                                            browser.next,
                                        ) {
                                            runSearch(requestQuery)
                                        }
                                }
                            },
                        )
                },
            )
        continuousCatalog = browser
        body.addView(browser, lp(-1, 0).apply { weight = 1f })
        val position =
            catalogFocus
                .takeIf { it.isNotBlank() }
                ?.let { id ->
                    continuousPositions[continuousKey]?.takeIf { it.id == id }
                        ?: ContinuousCatalogView.Position(id, 0)
                }
        browser.show(catalog, hasMore && page < 100, position)
        nav.forEach { it.nextFocusDownId = searchInput?.id ?: upper.id }
        searchInput?.nextFocusDownId = browser.grid.id
        searchButton?.nextFocusDownId = browser.grid.id
        searchActions.forEach { it.nextFocusDownId = browser.grid.id }
        searchSuggestions?.updateNavigation()
        tvSearchPanel?.let { panel ->
            panel.updateNavigation()
            browser.setSideEntry(panel.middleEntry() ?: panel.entry())
            nav.forEach { it.nextFocusDownId = panel.entry().id }
        }
        if (focusNav) nav[tab].requestFocus()
        else if (focusType) upper.requestFocus() else browser.enter()
    }

    private fun reservationNotice(series: Series, anchor: View): Boolean {
        if (tab != 5) return false
        val row =
            cloudAccount.reservationState(reservationOnline).rows.firstOrNull {
                it.series.id == series.id
            } ?: return true
        if (row.online) return false
        tvTools.info(series.title, reservationDescription(row) + "\n上线后可在「已上线」中打开观看。", anchor)
        return true
    }

    private fun reservationDescription(row: CloudReservation): String {
        if (row.online) return "已上线 · 可观看"
        if (row.publishText.isNotBlank()) return "待上线 · ${row.publishText}"
        return if (row.publishAt > 0)
            "待上线 · 预计 " +
                java.text
                    .SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(row.publishAt))
        else "待上线 · 上线时间暂未公布"
    }

    private fun selectionStatus(series: Series): String {
        if (tab == 5)
            return cloudAccount
                .reservationState(reservationOnline)
                .rows
                .firstOrNull { it.series.id == series.id }
                ?.let(::reservationDescription)
                .orEmpty()
        if (isAccountHistory())
            return cloudAccount
                .progress(series.id)
                ?.let { "账号进度 · 第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                .orEmpty()
        val progress = library.progress(series.id)
        return listOf(
                if (library.favorite(series.id)) "已在本机收藏" else "",
                if (library.queued(series.id)) "稍后看" else "",
                if (library.watched(series.id)) "整剧已看完"
                else
                    progress
                        ?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }
                        .orEmpty(),
            )
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }

    private fun renderHome(
        body: LinearLayout,
        focusNav: Boolean,
        focusType: Boolean,
        loading: Boolean,
    ) {
        homeUpdateCount = library.updatedFavorites()
        val preview = SeriesPreview(this)
        selectionPreview = preview
        body.addView(preview)
        val top = if (inlineHomeFilters()) nav[0] else typeButtons.getValue(library.contentType)
        val home =
            HomeScreen(
                this,
                top,
                ::loadCover,
                { item, label ->
                    preview.show(
                        item,
                        if (label.startsWith("第 ")) selectionStatus(item)
                        else
                            listOf(label, selectionStatus(item))
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                    )
                },
                { item, resume -> openDetail(item, resume) },
                ::quickActions,
                { catalogFocus = it },
            )
        homeScreen = home
        body.addView(home, lp(-1, 0).apply { weight = 1f })
        val hot = catalog.filterNot { it.id in library.hidden() }
        home.render(
            homeShelves(),
            catalogFocus,
            !focusNav && !focusType,
            if (hasMore) {
                {
                    page = 2
                    catalogFocus = ""
                    showCatalog(true)
                }
            } else null,
            homePosition,
        )
        home.refresh.text =
            if (loading) if (homeFromCache) "已显示上次内容 · 正在更新热门…" else "正在更新热门…" else "刷新热门"
        home.refresh.setOnClickListener { showCatalog(true) }
        typeButtons.values.forEach { it.nextFocusDownId = home.firstId() }
        if (inlineHomeFilters()) nav.forEach { it.nextFocusDownId = home.firstId() }
        if (focusNav) nav[0].requestFocus()
        else if (focusType) typeButtons.getValue(library.contentType).requestFocus()
        if (hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged = true
            body.post {
                android.util.Log.i(
                    "HongguoTV",
                    "Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}",
                )
            }
        }
        if (launchStarted > 0) {
            val started = launchStarted
            launchStarted = 0
            body.post {
                android.util.Log.i(
                    "HongguoTV",
                    "Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}",
                )
            }
        }
    }

    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent = library.history().filterNot { library.watched(it.series.id) }
        val updates = library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0) > 0 }
        val later = library.later()
        val hidden = library.hidden()
        val hot = catalog.filterNot { it.id in hidden }
        return listOf(
            HomeScreen.Shelf(
                "resume",
                "接着看",
                recent.take(8).map { p ->
                    HomeScreen.Entry(
                        p.series,
                        "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",
                        true,
                        if (p.duration > 0) (p.position * 100 / p.duration).toInt().coerceIn(0, 100)
                        else null,
                    )
                },
                if (recent.size > 8) {
                    { showCollection("resume") }
                } else null,
            ),
            HomeScreen.Shelf(
                "updates",
                "收藏有更新",
                updates.take(8).map { HomeScreen.Entry(it, library.favoriteLabel(it.id), true) },
                if (updates.size > 8) {
                    { showCollection("updates") }
                } else null,
            ),
            HomeScreen.Shelf(
                "later",
                "稍后看",
                later.take(10).map { HomeScreen.Entry(it, "稍后看 · 长按管理") },
                if (later.size > 10) {
                    { showCollection("later") }
                } else null,
            ),
            HomeScreen.Shelf(
                "hot",
                "热门发现 · ${library.contentType.label}",
                hot.take(10).map { HomeScreen.Entry(it, it.badge.ifBlank { "查看剧集" }) },
                if (hot.size > 10) {
                    { showCollection("hot") }
                } else null,
            ),
        )
    }

    private fun refreshLibraryCards(changedId: String, removed: Boolean = false) {
        if (screen != "catalog") return
        val home = homeScreen
        if (home != null) {
            home.updateShelves(homeShelves(), requestFocus = true)
            home.refreshSelection()
            return
        }
        if (tab == 4) {
            showCatalog()
            return
        }
        if (removed && (localCatalog() || tab == 0)) {
            val oldIds = catalogCards.keys.toList()
            val index = oldIds.indexOf(changedId).coerceAtLeast(0)
            if (localCatalog()) {
                catalog = localItems()
                page = page.coerceIn(1, maxOf(1, (catalog.size + pageSize - 1) / pageSize))
                hasMore = page * pageSize < catalog.size
            }
            val remaining =
                if (localCatalog()) catalog.drop((page - 1) * pageSize).take(pageSize)
                else catalog.filterNot { it.id in library.hidden() }
            catalogFocus =
                remaining
                    .getOrNull(index.coerceAtMost((remaining.size - 1).coerceAtLeast(0)))
                    ?.id
                    .orEmpty()
            val y = catalogScroll?.scrollY ?: 0
            scrollPositions[catalogPageKey] = y
            artwork.cancelPage()
            favoriteBadges.clear()
            catalogBody?.let { body ->
                body.removeAllViews()
                catalogGrid(body, false)
            }
        } else {
            catalog
                .firstOrNull { it.id == changedId }
                ?.let { selectionPreview?.show(it, selectionStatus(it)) }
            library
                .favorites()
                .firstOrNull { it.id == changedId }
                ?.let { favoriteBadges[changedId]?.text = collectionEpisodeLabel(it) }
        }
    }

    private fun quickActions(series: Series, anchor: View) {
        if (reservationNotice(series, anchor)) return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions +=
            (if (
                library.progress(series.id) != null ||
                    isAccountHistory() && cloudAccount.progress(series.id) != null
            )
                "继续观看"
            else "直接播放") to
                {
                    openDetail(
                        series,
                        true,
                        cloudProgress =
                            if (isAccountHistory()) cloudAccount.progress(series.id) else null,
                    )
                }
        actions += "查看剧集详情" to { openDetail(series) }
        actions +=
            cloudAccount.favoriteActionLabel(series.id) to { accountFavoriteAction(series, anchor) }
        actions +=
            (if (library.favorite(series.id)) "取消本机收藏" else "加入本机收藏") to
                {
                    val added = library.toggle(series)
                    Toast.makeText(this, if (added) "已加入本机收藏" else "已取消本机收藏", Toast.LENGTH_SHORT)
                        .show()
                    refreshLibraryCards(
                        series.id,
                        !added && (isLocalFavorites() || collection == "updates"),
                    )
                    if (added) favoriteMonitor.check()
                }
        if (isLocalHistory()) actions += "管理观看记录" to { manageHistory(series, anchor) }
        tvTools.choose(
            series.title,
            actions.map { it.first },
            anchor,
            { actions[it].second() },
            compact = true,
        )
    }

    private fun accountFavoriteAction(series: Series, anchor: View?) {
        if (!cloudAccount.signedIn) {
            cloudAccount.show()
            return
        }
        if (cloudAccount.favoriteState().loading) {
            Toast.makeText(this, "账户收藏正在处理，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        if (cloudAccount.favoriteNeedsRefresh(series.id)) {
            cloudAccount.refreshFavorites()
            return
        }
        val add = !cloudAccount.accountFavorite(series.id)
        val scope = cloudAccount.historyScope
        tvTools.confirm(
            if (add) "加入账户收藏" else "取消账户收藏",
            "${if(add) "将《${series.title}》加入" else "将《${series.title}》从"}${cloudAccount.accountLabel}的红果收藏${if(add) "，手机端也会同步显示" else "中移除"}。本机收藏保持独立。",
            anchor,
        ) {
            if (scope != cloudAccount.historyScope || !cloudAccount.signedIn) return@confirm
            cloudAccount.changeFavorite(series, add) { message ->
                tvTools.info("账户收藏", message, anchor)
            }
        }
    }

    private fun refreshFavoriteLabels() {
        if (screen != "catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id, label) ->
            val value =
                library.favorites().firstOrNull { it.id == id }?.let(::collectionEpisodeLabel)
                    ?: library.favoriteLabel(id)
            if (label.text.toString() != value) label.text = value
        }
        favoriteStatus?.text = favoriteMonitor.status
        favoriteCheck?.text = if (favoriteMonitor.running) "正在检查…" else "检查更新"
        homeUpdates?.text = "收藏更新 ${library.updatedFavorites()} 部"
        val home = homeScreen
        if (
            screen == "catalog" &&
                tab == 0 &&
                page == 1 &&
                collection == null &&
                home != null &&
                library.updatedFavorites() != homeUpdateCount
        ) {
            // A stable resume key can be restored without moving the user's selection.
            if (
                !tvTools.showing &&
                    !updater.showing &&
                    currentFocus?.tag?.toString()?.startsWith("resume:") == true
            ) {
                homeUpdateCount = library.updatedFavorites()
                home.updateShelves(homeShelves())
            } else {
                home.refresh.text = "收藏更新 ${library.updatedFavorites()} 部 · 按确认查看"
                home.refresh.setOnClickListener { showCatalog() }
            }
        }
    }

    // 分类与内容并列显示；焦点位置仅在当前应用会话内记忆。
    private fun settings(parent: LinearLayout) {
        parent.addView(Space(this), lp(1, dp(20)))
        val layout = row().apply { gravity = Gravity.TOP }
        parent.addView(layout, lp(-1, 0).apply { weight = 1f })
        val sidebar = column()
        layout.addView(sidebar, lp(dp(170), -1).apply { rightMargin = dp(22) })
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFillViewport = false }
        val content = column().apply {
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = TvVisual.panel(this@MainActivity)
        }
        scroll.addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
        layout.addView(scroll, lp(0, -1).apply { weight = 1f })
        val categories = listOf("播放", "外观与操作", "账户", "应用与更新")
        val entries = mutableListOf<View>()
        fun setting(label: String, action: () -> Unit): TextView {
            val view = SettingsValueView(this).apply {
                text = label
                textSize = 16f
                minimumHeight = dp(46)
                focusStyle(this)
                setPadding(dp(20), dp(8), dp(18), dp(8))
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused ->
                    background = TvVisual.row(this@MainActivity, focused)
                    invalidate()
                }
                setOnClickListener { action() }
            }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(4) })
            entries += view
            return view
        }
        fun toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
            val view = row().apply {
                focusStyle(this)
                setPadding(dp(20), dp(11), dp(14), dp(11))
                minimumHeight = dp(46)
                background = TvVisual.row(this@MainActivity, false)
                setOnFocusChangeListener { _, focused -> background = TvVisual.row(this@MainActivity, focused) }
            }
            view.addView(text(label, 15f), lp(0, -2).apply { weight = 1f })
            val control = SettingsSwitch(this).apply {
                isChecked = checked
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                thumbTintList = android.content.res.ColorStateList.valueOf(white)
                trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, TvStyle.outline))
            }
            view.addView(control)
            view.setOnFocusChangeListener { _, focused ->
                view.background = TvVisual.row(this@MainActivity, focused)
                (view.getChildAt(0) as? TextView)?.setTextColor(if (focused) Color.WHITE else TvVisual.primary)
                control.rowFocused = focused
            }
            fun describe() { view.contentDescription = "$label，${if (control.isChecked) "开启" else "关闭"}，按确定切换" }
            describe()
            view.setOnClickListener { control.isChecked = !control.isChecked; change(control.isChecked); describe() }
            content.addView(view, lp(-1, -2).apply { bottomMargin = dp(8) })
            entries += view
        }
        lateinit var render: (Int) -> Unit
        val buttons = categories.mapIndexed { index, title ->
            button(title, onClick = {
                if (settingsGroup != index) render(index)
                settingsRows.getOrNull(settingsPositions[index].coerceAtMost(settingsRows.lastIndex))?.requestFocus()
            }).apply {
                tag = "settings-category-$index"
                minHeight = dp(52)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(22), dp(10), dp(12), dp(10))
                sidebar.addView(this, lp(-1, -2).apply { bottomMargin = dp(8) })
                setOnFocusChangeListener { _, focused ->
                    if (focused) render(index)
                    background = TvVisual.row(this@MainActivity, focused, settingsGroup == index, category = true)
                    setTextColor(if (focused || settingsGroup == index) TvVisual.focusedValue else muted)
                }
            }
        }
        settingsSidebar = buttons
        render = { index ->
            settingsGroup = index
            entries.clear()
            content.removeAllViews()
            scroll.scrollTo(0, 0)
            content.addView(text(categories[index], 20f).apply { setTypeface(null, Typeface.BOLD) })
            content.addView(View(this).apply { setBackgroundColor(Color.argb(18, 255, 255, 255)) }, lp(-1, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(10) })
            when (index) {
                0 -> {
                    lateinit var qualityButton: TextView
                    qualityButton = setting("默认清晰度  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton, false) }
                    lateinit var speed: TextView
                    speed = setting("默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(speed, false) }
                    lateinit var frame: TextView
                    frame = setting("画面模式  ·  ${library.frameMode.label}") { showFramePicker(frame, false) }
                    lateinit var decode: TextView
                    decode =
                        setting("解码方式  ·  ${DecoderMode.read(decoderPrefs).label}") {
                            val modes = DecoderMode.entries
                            tvTools.choose(
                                "解码方式",
                                modes.map { it.label },
                                decode,
                                { choice ->
                                    val picked = modes.getOrElse(choice) { DecoderMode.AUTO }
                                    DecoderMode.write(decoderPrefs, picked)
                                    // 设置页没有播放器实例，只能下次起播生效。
                                    decode.text = "解码方式  ·  ${picked.label}（下次播放生效）"
                                },
                            )
                        }
                    lateinit var step: TextView
                    step = setting("快进快退  ·  $seekSeconds 秒") {
                        tvTools.choose("快进快退", SeekSteps.seconds.map { "$it 秒" }, step, {
                            decoderPrefs.edit().putInt("seek-seconds", SeekSteps.seconds[it]).apply()
                            step.text = "快进快退  ·  $seekSeconds 秒"
                        }, selected = SeekSteps.seconds.indexOf(seekSeconds))
                    }
                    toggle("自动连播", library.autoNext) { library.autoNext = it }
                    toggle("跨季自动连播（需开启自动连播）", library.seasonAutoplay) { library.seasonAutoplay = it }
                }
                1 -> {
                    val labels = listOf("首页", "找剧", "排行榜", "收藏", "观看历史", "账户预约", "设置")
                    lateinit var startup: TextView
                    startup = setting("启动页面  ·  ${labels[library.startupPage]}") {
                        tvTools.choose("启动页面", labels, startup, { choice ->
                            library.startupPage = choice
                            startup.text = "启动页面  ·  ${labels[choice]}"
                        }, selected = library.startupPage)
                    }
                    toggle("首页自动试播", library.homeAutoplay) { library.homeAutoplay = it }
                    val clocks = listOf("关闭", "操作时显示", "始终显示")
                    lateinit var clock: TextView
                    clock = setting("播放时钟  ·  ${clocks[library.clockMode]}") {
                        tvTools.choose("播放时钟", clocks, clock, { choice ->
                            library.clockMode = choice
                            clock.text = "播放时钟  ·  ${clocks[choice]}"
                        }, selected = library.clockMode)
                    }
                }
                2 -> {
                    content.addView(text(if (cloudAccount.signedIn) "当前已登录红果账户" else "当前未登录，可继续使用本机收藏与历史", 15f, muted).apply { setPadding(0, 0, 0, dp(14)) })
                    setting("登录与账户管理") { cloudAccount.show() }
                }
                3 -> {
                    lateinit var updates: TextView
                    updates = setting("版本与更新  ·  ${BuildConfig.VERSION_NAME}") { updater.show(updates) }
                    lateinit var about: TextView
                    about = setting("关于果映 TV") {
                        tvTools.info("关于果映 TV", "hongguoTV · 非官方客户端\n作者：tsukiyo-zero\n版本：${BuildConfig.VERSION_NAME}\n项目：https://github.com/tsukiyo-zero/hongguoTV\n\n本应用与红果官方无隶属关系。", about)
                    }
                    lateinit var license: TextView
                    license = setting("开源许可") {
                        tvTools.info("开源许可", "本原生版以 GPL-3.0 发布。\n内容协议与加密处理移植自 drpys（22261ad）。\nAndroidX Media3 / OkHttp：Apache-2.0\nKotlin：Apache-2.0\nBouncy Castle：MIT\n完整源码和许可证见 GitHub：tsukiyo-zero/hongguoTV。", license)
                    }
                }
            }
            settingsRows = entries.toList()
            settingsRows.forEachIndexed { position, view ->
                view.nextFocusLeftId = buttons[index].id
                view.nextFocusRightId = view.id
                view.nextFocusUpId = settingsRows.getOrNull(position - 1)?.id ?: nav[tab].id
                view.nextFocusDownId = settingsRows.getOrNull(position + 1)?.id ?: view.id
                val paint = view.onFocusChangeListener
                view.setOnFocusChangeListener { target, focused ->
                    paint?.onFocusChange(target, focused)
                    if (focused) settingsPositions[index] = position
                }
            }
            buttons.forEachIndexed { category, view ->
                view.nextFocusRightId = settingsRows[settingsPositions[index].coerceAtMost(settingsRows.lastIndex)].id
                view.nextFocusUpId = buttons.getOrNull(category - 1)?.id ?: nav[tab].id
                view.nextFocusDownId = buttons.getOrNull(category + 1)?.id ?: view.id
                view.background = TvVisual.row(this@MainActivity, view.hasFocus(), category == index, category = true)
                view.setTextColor(if (view.hasFocus() || category == index) TvVisual.focusedValue else muted)
            }
            nav.forEach { it.nextFocusDownId = buttons[index].id }
        }
        render(settingsGroup)
        parent.addView(text("↑↓ 选择  ·  → 进入选项  ·  ← 返回分类  ·  返回：分类 / 顶部导航", 12f, Color.rgb(112, 122, 140)).apply { setPadding(0, dp(12), 0, 0) })
        settingsRows.getOrNull(settingsPositions[settingsGroup].coerceAtMost(settingsRows.lastIndex))?.requestFocus()
    }

    private fun saveDiscoveryDraft() {
        (searchInput as? EditText)?.let { searchDraft = it.text.toString() }
    }

    private fun returnToDiscovery() {
        query = ""
        searchDraft = ""
        tvSearchOpen = false
        page = 1
        catalog = emptyList()
        hasMore = false
        catalogFocus = ""
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchInput?.windowToken, 0)
        showCatalog(load = false)
    }

    // 统一接收键盘、历史等来源的搜索词，保存历史并重置到第一页。
    private fun runSearch(value: String) {
        val clean = value.trim().take(80)
        if (clean.isEmpty()) {
            returnToDiscovery()
            return
        }
        (searchInput as? EditText)?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
        }
        library.rememberSearch(clean, ContentType.SHORT)
        tvSearchOpen = true
        searchDraft = clean
        query = clean
        tab = 1
        page = 1
        catalogFocus = ""
        showCatalog(true)
    }

    private fun showSearchHistory(anchor: View) {
        val history = library.searches().distinctBy { it.query }
        if (history.isEmpty()) {
            tvTools.info("搜索历史", "搜索过的剧名会保存在这里，最多保留 20 条。", anchor)
            return
        }
        tvTools.choose(
            "搜索历史",
            history.map { it.query },
            anchor,
            { index -> runSearch(history[index].query) },
            "清空历史",
        ) {
            tvTools.confirm("清空搜索历史", "清除本机保存的搜索词？", anchor) { library.clearSearches() }
        }
    }

    private fun manageHistory(series: Series, anchor: View?) {
        tvTools.choose(
            series.title,
            listOf("继续观看", if (library.watched(series.id)) "恢复未看状态" else "标记整剧已看", "删除这条记录"),
            anchor,
            { index ->
                when (index) {
                    0 -> openDetail(series, true)
                    1 -> {
                        library.setWatched(series.id, !library.watched(series.id))
                        catalogFocus = series.id
                        showCatalog()
                    }
                    2 ->
                        tvTools.confirm("删除本机观看记录", "删除《${series.title}》的本机观看进度？收藏会保留。", anchor) {
                            library.removeHistory(series.id)
                            showCatalog()
                        }
                }
            },
        )
    }

    // 作品详情入口：衔接来源页面、详情数据与后续观看操作。
    private fun openDetail(
        series: Series,
        resume: Boolean = false,
        autoplay: Boolean = true,
        cloudProgress: CloudProgress? = null,
        fromRelated: Boolean = false,
        resumeLatest: Boolean = false,
    ) {
        if (screen == "catalog" && tab == 1) saveDiscoveryDraft()
        if (!fromRelated) detailTrail.clear()
        relatedSection = null
        val accountScope = cloudAccount.historyScope
        detailCloudScope = accountScope
        detailCloudProgress =
            cloudProgress ?: if (!resume || resumeLatest) cloudAccount.progress(series.id) else null
        pendingDetail = series
        pendingResumeLatest = resumeLatest
        detailAutoplay = autoplay
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        directPlayback = resume
        detail = null
        synopsisExpanded = false
        val body = base(series.title)
        message(body, "正在加载剧集…")
        work(
            { repository.detail(series) },
            { result ->
                detail = result
                library.observeFavorite(
                    series.id,
                    result.episodes.size,
                    System.currentTimeMillis(),
                    acknowledge = true,
                )
                if (
                    cloudProgress != null &&
                        (accountScope != cloudAccount.historyScope || !cloudAccount.signedIn)
                ) {
                    showCatalog()
                    return@work
                }
                val progress = detailProgress(result, preferCloud = cloudProgress != null)
                val target =
                    ResumePlayback.target(
                        result.episodes,
                        progress?.episodeId,
                        progress?.position ?: 0,
                        progress?.completed == true,
                    )
                episodeIndex = target.index
                group = episodeIndex / 20
                if (resume) playEpisode(target.index, target.position, autoplay = detailAutoplay)
                else showDetail(false)
            },
            { problem ->
                error(body, problem) {
                    if (cloudProgress != null && accountScope != cloudAccount.historyScope)
                        showCatalog()
                    else openDetail(series, resume, detailAutoplay, cloudProgress, fromRelated, resumeLatest)
                }
            },
        )
    }

    private fun detailProgress(data: Detail, preferCloud: Boolean = false): WatchProgress? =
        ResumePlayback.progress(
            data,
            library.progress(data.series.id),
            detailCloudProgress?.takeIf {
                cloudAccount.signedIn && detailCloudScope == cloudAccount.historyScope
            },
            preferCloud,
        )

    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage()
        releaseCatalogViews()
        screen = "detail"
        val data = detail ?: return showCatalog()
        val body = base("剧集详情")
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val content = column()
        scroll.addView(content)
        body.addView(scroll, lp(-1, 0).apply { weight = 1f })
        val hero = row()
        hero.gravity = Gravity.TOP
        hero.setPadding(0, dp(12), 0, dp(12))
        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        hero.addView(image, lp(dp(123), dp(174)).apply { rightMargin = dp(24) })
        loadCover(image, data.series.cover)
        val info = column()
        hero.addView(info, lp(0, -2).apply { weight = 1f })
        info.addView(
            text(data.series.title, 26f).apply {
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        info.addView(
            text("${data.episodes.size} 集  ·  ${data.series.tags}", 13f, muted).apply {
                maxLines = 1
                setPadding(0, dp(8), 0, dp(8))
            }
        )
        val description = data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis =
            text(description, 14f, muted).apply {
                setLineSpacing(dp(3).toFloat(), 1f)
                maxLines = if (synopsisExpanded) 20 else 2
                ellipsize = TextUtils.TruncateAt.END
            }
        info.addView(synopsis)
        val actions = row()
        actions.setPadding(0, dp(12), 0, 0)
        info.addView(actions)
        val progress = detailProgress(data)
        val resumeIndex =
            progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 } } ?: 0
        val watched = library.watched(data.series.id)
        val continueTarget =
            ResumePlayback.target(
                data.episodes,
                progress?.episodeId,
                progress?.position ?: 0,
                progress?.completed == true,
            )
        val play =
            addButton(
                actions,
                if (watched) "重新观看"
                else if (progress != null) "继续第 ${continueTarget.index+1} 集" else "开始观看",
            ) {
                // 点击时重新读取进度，避免账号切换后仍使用界面创建时捕获的旧账号记录。
                val current = detailProgress(data)
                val target =
                    ResumePlayback.target(
                        data.episodes,
                        current?.episodeId,
                        current?.position ?: 0,
                        current?.completed == true,
                    )
                playEpisode(if (watched) 0 else target.index, if (watched) 0 else target.position)
            }
        lateinit var detailComments: TextView
        detailComments =
            addButton(actions, "评论 · 第 ${episodeIndex+1} 集") { social.showComments(detailComments) }
        val secondary = row().apply { setPadding(0, dp(8), 0, 0) }
        info.addView(secondary)
        accountFavoriteButton =
            addButton(secondary, cloudAccount.favoriteActionLabel(data.series.id)) {
                accountFavoriteAction(data.series, accountFavoriteButton)
            }
        lateinit var favorite: TextView
        favorite =
            addButton(secondary, if (library.favorite(data.series.id)) "已在本机收藏" else "加入本机收藏") {
                favoriteMonitor.stop()
                val saved = library.toggle(data.series)
                if (saved)
                    library.observeFavorite(
                        data.series.id,
                        data.episodes.size,
                        System.currentTimeMillis(),
                        acknowledge = true,
                    )
                favorite.text = if (saved) "已在本机收藏" else "加入本机收藏"
            }
        lateinit var synopsisButton: TextView
        synopsisButton =
            addButton(secondary, if (synopsisExpanded) "收起简介" else "完整简介") {
                val previousScroll = scroll.scrollY
                synopsisExpanded = !synopsisExpanded
                synopsis.maxLines = if (synopsisExpanded) 20 else 2
                synopsisButton.text = if (synopsisExpanded) "收起简介" else "完整简介"
                scroll.post { scroll.scrollTo(0, previousScroll) }
            }
        content.addView(hero)
        val groupRow = row()
        groupRow.setPadding(0, dp(3), 0, dp(5))
        val maxGroup = data.episodes.lastIndex / 20
        group = group.coerceIn(0, maxGroup)
        val previous =
            addButton(groupRow, "‹ 上一组") {
                    if (group > 0) {
                        group--
                        showDetail(true)
                    }
                }
                .apply {
                    isEnabled = group > 0
                    isFocusable = group > 0
                    alpha = if (group > 0) 1f else .4f
                }
        groupRow.addView(
            text("第 ${group*20+1}—${minOf((group+1)*20,data.episodes.size)} 集", 16f).apply {
                gravity = Gravity.CENTER
            },
            lp(dp(190), dp(42)),
        )
        addButton(groupRow, "下一组 ›") {
                if (group < maxGroup) {
                    group++
                    showDetail(true)
                }
            }
            .apply {
                isEnabled = group < maxGroup
                isFocusable = group < maxGroup
                alpha = if (group < maxGroup) 1f else .4f
            }
        lateinit var jump: TextView
        jump =
            addButton(groupRow, "跳转集数") {
                tvTools.episodePicker(data.episodes.size, episodeIndex, jump, { playEpisode(it) }) { target ->
                    episodeIndex = target
                    group = target / 20
                    showDetail(true)
                }
            }
        content.addView(groupRow)
        content.addView(
            text("橙色为当前集 · 上次为续播位置 · 方向键选择，确定播放", 12f, muted).apply { setPadding(0, 0, 0, dp(6)) }
        )
        val episodes = mutableListOf<View>()
        (group * 20 until minOf((group + 1) * 20, data.episodes.size))
            .toList()
            .chunked(10)
            .forEach { numbers ->
                val line = row()
                numbers.forEach { index ->
                    val item =
                        button(
                            "${index+1}" +
                                (if (index == episodeIndex) "\n当前"
                                else if (index == resumeIndex && progress != null)
                                    if (progress.completed) "\n已看" else "\n上次"
                                else ""),
                            index == episodeIndex,
                        ) {
                            val current = detailProgress(data)
                            playEpisode(
                                index,
                                if (
                                    current?.episodeId == data.episodes[index] && !current.completed
                                )
                                    current.position
                                else 0,
                            )
                        }
                    item.textSize = 12f
                    item.setPadding(dp(2), dp(3), dp(2), dp(3))
                    item.contentDescription = "第 ${index+1} 集"
                    line.addView(
                        item,
                        lp(0, dp(42)).apply {
                            weight = 1f
                            rightMargin = dp(6)
                        },
                    )
                    episodes += item
                }
                repeat(10 - numbers.size) {
                    line.addView(
                        Space(this),
                        lp(0, dp(42)).apply {
                            weight = 1f
                            rightMargin = dp(6)
                        },
                    )
                }
                content.addView(line, lp(-1, dp(49)))
            }
        episodes.forEachIndexed { i, v ->
            v.nextFocusLeftId = if (i % 10 == 0) v.id else episodes[i - 1].id
            v.nextFocusRightId =
                if (i % 10 == 9 || i == episodes.lastIndex) v.id else episodes[i + 1].id
            if (i >= 10) v.nextFocusUpId = episodes[i - 10].id
            v.nextFocusDownId = if (i + 10 < episodes.size) episodes[i + 10].id else v.id
        }
        val primary = listOf(play, detailComments)
        play.setTextColor(accent)
        val secondaryActions = listOf(accountFavoriteButton!!, favorite, synopsisButton)
        secondaryActions.forEach {
            it.textSize = 13f
            it.setTextColor(muted)
        }
        primary.forEachIndexed { i, v ->
            v.nextFocusLeftId = primary.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = primary.getOrNull(i + 1)?.id ?: v.id
            v.nextFocusDownId = secondaryActions[minOf(i, secondaryActions.lastIndex)].id
        }
        secondaryActions.forEachIndexed { i, v ->
            v.nextFocusUpId = primary[minOf(i, primary.lastIndex)].id
            v.nextFocusLeftId = secondaryActions.getOrNull(i - 1)?.id ?: v.id
            v.nextFocusRightId = secondaryActions.getOrNull(i + 1)?.id ?: v.id
            v.nextFocusDownId = jump.id
        }
        episodes.take(10).forEach { it.nextFocusUpId = jump.id }
        lateinit var section: RelatedWorksView
        fun loadRelated(force: Boolean = false) {
            section.loading()
            work(
                { repository.related(data.series.id, force) },
                { rows -> section.show(RelatedWorks.ordered(data.series, rows)) },
                { section.failed() },
            )
        }
        section =
            RelatedWorksView(
                this,
                episodes,
                ::loadCover,
                cloudAccount::reservationLabel,
                { related, anchor ->
                    if (related.upcoming) {
                        if (!cloudAccount.signedIn) cloudAccount.show()
                        else
                            tvTools.choose(
                                related.series.title,
                                listOf(cloudAccount.reservationLabel(related)),
                                anchor,
                                { _ ->
                                    val scope = cloudAccount.historyScope
                                    cloudAccount.reserve(related) { message ->
                                        if (
                                            screen == "detail" &&
                                                detail?.series?.id == data.series.id &&
                                                scope == cloudAccount.historyScope
                                        )
                                            tvTools.info("预约状态", message, anchor)
                                    }
                                },
                            )
                    } else {
                        if (detailTrail.size >= 10) detailTrail.removeFirst()
                        detailTrail.addLast(
                            DetailVisit(
                                data,
                                episodeIndex,
                                group,
                                detailCloudProgress,
                                detailCloudScope,
                            )
                        )
                        openDetail(related.series, fromRelated = true)
                    }
                },
                { loadRelated(true) },
            )
        relatedSection = section
        content.addView(section)
        if (cloudAccount.signedIn && cloudAccount.reservationState(false).message == "尚未读取预约记录")
            cloudAccount.refreshReservations()
        loadRelated()
        if (
            cloudAccount.signedIn &&
                !cloudAccount.favoriteState().loaded &&
                !cloudAccount.favoriteState().loading
        )
            cloudAccount.refreshFavorites()
        if (focusEpisode)
            episodes
                .getOrNull((episodeIndex - group * 20).coerceIn(0, episodes.lastIndex))
                ?.requestFocus()
        else play.requestFocus()
    }

    // 正式播放入口：准备指定剧集的播放资源与播放器状态。
    private fun playEpisode(
        index: Int,
        position: Long = 0,
        autoplay: Boolean = true,
        recovering: Boolean = false,
        autoDowngrade: Boolean = false,
        automaticNext: Boolean = false,
        forceRelay: Boolean = false,
    ) {
        cancelNextSeason()
        seasonSuppressed = false
        updater.interrupt()
        social.reset()
        val data = detail ?: return
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        // 新的切集开始前先结束上一次接管遗留的旧会话，避免延迟停止项残留。
        flushPendingRelayStop()
        var playbackStarted = android.os.SystemClock.elapsedRealtime()
        val keepRecoveryStatus = recovering || (screen == "player" && playError && index == episodeIndex)
        val reuse =
            screen == "player" && player != null && playerView != null && (!playError || recovering)
        library.setWatched(data.series.id, false)
        val selectedIndex = index.coerceIn(0, data.episodes.lastIndex)
        val selectedEpisodeId = data.episodes[selectedIndex]
        val maxQuality = library.maxQuality
        val preparedRelay =
            if (position == 0L && !recovering) {
                nextRelaySlot.takeMatching(selectedEpisodeId, maxQuality)
            } else {
                null
            }
        if (preparedRelay == null) stopNextRelayEntry(nextRelaySlot.clear())
        if (
            position == 0L &&
                autoplay &&
                !recovering &&
                !playError &&
                preparedRelay == null &&
                queuedEpisode == selectedIndex &&
                queuedNext != null &&
                player?.hasNextMediaItem() == true &&
                // 伴机切集必须走下面的 relayStopAsync；队列快捷返回不能绕过 DELETE。
                relayRequestId == null && relaySessionId == null
        ) {
            requestedAutoplay = true
            pausedForLifecycle = false
            player?.seekToNextMediaItem()
            player?.play()
            return
        }
        val prepareKey = "$selectedEpisodeId:$maxQuality"
        // 切到正在准备的下一集时接管原任务，不能先 take/clear 再取消，否则会重新请求同一集。
        val pending =
            if (position == 0L && !recovering) claimPendingPreparation(prepareKey) else null
        val prefetched =
            if (position == 0L && !recovering && pending == null) preparedNext.take(prepareKey)
            else null
        val claimedHttp =
            if (prefetched != null) prefetchHttp.also { prefetchHttp = null } else null
        android.util.Log.i(
            "HongguoTV",
            "Episode transition target=${selectedIndex+1} cached=${prefetched!=null} warmupAttempts=$prefetchAttempts warmupRunning=${prefetchJob?.isDone==false}",
        )
        saveProgress()
        library.flush()
        invalidatePage()
        // 只有超时后同集、同清晰度的重试可以跳过 DELETE；其余重建一律结束旧会话。
        val requestedEpisodeForReuse = data.episodes[selectedIndex]
        val reusable =
            if (preparedRelay == null) {
                selectReusableRelayWait(
                    reusableRelayWait,
                    requestedEpisodeForReuse,
                    maxQuality,
                )
            } else {
                null
            }
        reusableRelayWait = null
        relayReuseForFailure = reusable
        if (preparedRelay != null) {
            // 预创建会话接管：旧会话延迟到新源开始后再停止。
            flushPendingRelayStop()
            pendingRelayStopAfterSwitch = adoptPreparedRelay(preparedRelay)
        } else if (reusable != null) {
            adoptRelayReuse(reusable)
        } else {
            relayStopAsync()
        }
        relayStopQueue.retryPending()
        favoriteMonitor.stop()
        releaseCatalogViews()
        if (reuse) {
            cancelRecovery()
            cancelPrefetchState(keepPrepared = pending != null)
            tvTools.close()
            episodePanel?.dismiss()
            episodePanel = null
            playerListener?.let { player?.removeListener(it) }
            playerListener = null
            player?.stop()
            player?.clearMediaItems()
            video?.close()
            video = null
            closeTransport(playbackHttp)
            playbackHttp = null
            main.removeCallbacks(hideHud)
            main.removeCallbacks(seekRunnable)
            pendingSeek = null
        } else releasePlayer(
            keepPrepared = pending != null,
            preservedRelayReuse = reusable,
            preserveAdoptedRelay = preparedRelay != null,
        )
        artwork.cancelPage(clearMemory = true)
        playbackHttp = claimedHttp
        video = prefetched
        var firstReady = true
        var firstFrame = true
        if (!recovering) {
            recovery.reset()
            allowSlowRecovery = false
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + 20_000
            autoRecoveredPlay = false
        }
        autoRecovery = false
        readySince = 0
        startPosition = position.coerceAtLeast(0)
        requestedAutoplay = autoplay
        if (autoplay) sleepStopped = false
        screen = "player"
        episodeIndex = selectedIndex
        group = episodeIndex / 20
        panel = false
        playError = false
        waitingForFirstFrame = true
        hideAutoplayOverlay = automaticNext && !keepRecoveryStatus
        if (hideAutoplayOverlay) main.postDelayed(showAutoNextHint, 300)
        recoveryDisplayActive = keepRecoveryStatus
        relayAttempted = false
        if (!recovering) relayFreshRecoveryUsed = false
        relaySlowHintShown = false
        relayWaiting = false
        relaySourceStartedRequest = null
        relayBaseOffsetMs = 0L
        relayAnchorPending = false
        relayAnchorTargetMs = 0L
        stopRelaySpeedWatch()
        playbackReady = false
        episodeDuration = 0
        quality = ""
        attemptedQuality = 0
        currentTrack = null
        currentRendition = null
        currentTiers = emptyList()
        if (!autoDowngrade) autoDowngrades = 0
        pausedForLifecycle = !autoplay
        player?.playWhenReady = requestedAutoplay
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        nextRelayKey = ""
        relayPrefetchAttempts = 0
        relayPrefetchAttemptAt = 0
        relayCurrentCompleted = false
        prefetchFinalAttemptDone = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!reuse) {
            root.removeAllViews()
            root.setBackgroundColor(Color.BLACK)
            val view =
                PlayerView(this).apply {
                    useController = false
                    resizeMode = frameResizeMode()
                    isFocusable = false
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(Color.BLACK)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                }
            playerView = view
            root.addView(view, FrameLayout.LayoutParams(-1, -1))
            social.attach(root)
            playbackClock = TextClock(this).apply {
                format12Hour = "HH:mm"
                format24Hour = "HH:mm"
                textSize = 18f
                setTextColor(white)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = rounded(Color.argb(150, 11, 15, 21))
                isFocusable = false
            }.also { clock ->
                root.addView(clock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    topMargin = (resources.displayMetrics.heightPixels * .05f).toInt()
                    rightMargin = dp(widthDp() * .05f)
                })
            }
            hud =
                column().apply {
                    setPadding(
                        dp(widthDp() * .05f),
                        dp(20),
                        dp(widthDp() * .05f),
                        (resources.displayMetrics.heightPixels * .05f).toInt(),
                    )
                    background =
                        GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(Color.TRANSPARENT, Color.argb(240, 11, 15, 21)),
                        )
                }
            playbackTitle =
                text("", 23f).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTypeface(null, Typeface.BOLD)
                }
            hud.addView(playbackTitle)
            playbackText = text("", 15f, muted).apply { setPadding(0, dp(10), 0, dp(9)) }
            hud.addView(playbackText)
            progressBar =
                ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progressTintList = android.content.res.ColorStateList.valueOf(accent)
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(surface)
                }
            hud.addView(progressBar, lp(-1, dp(4)))
            hud.addView(
                text("确认 暂停/播放    左右 快退/快进    ↓ 选集    ↑ 操作菜单    菜单 更多", 13f, muted).apply {
                    setPadding(0, dp(12), 0, 0)
                }
            )
            controls =
                column().apply {
                    setPadding(0, dp(12), 0, 0)
                    visibility = View.GONE
                }
            hud.addView(controls)
            root.addView(
                ScrollView(this).apply {
                    isVerticalScrollBarEnabled = false
                    addView(hud)
                },
                FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM),
            )
        }
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        playbackText.text = preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, false) +
            (if (recoveryDisplayActive) diagnosticSuffix() else "")
        progressBar.progress = 0
        progressBar.visibility = View.VISIBLE
        main.removeCallbacks(hideHud)
        hud.visibility = if (hideAutoplayOverlay) View.GONE else View.VISIBLE
        updateClock()
        controls.removeAllViews()
        controls.visibility = if (recoveryDisplayActive) View.VISIBLE else View.GONE
        if (recoveryDisplayActive) {
            addButton(controls, "取消恢复") { stopPreparingPlayback() }
            addButton(controls, "返回选集") { returnToDetail(true) }
        }
        transportPlay = null
        sleepButton = null
        syncMediaSession()
        if (forceRelay && relayStore.enabled) {
            // 伴机解码失败后的重建恢复：跳过直连探测，直接按当前位置创建新的伴机会话。
            relayAttempted = true
            attemptRelayPlayback(position, autoplay)
            return
        }
        if (preparedRelay != null) {
            // 预创建会话已接管：原预取任务只负责创建会话，不再需要，取消并释放其传输。
            pending?.let {
                it.scope.cancel()
                it.job.cancel(true)
                closeTransport(it.http)
            }
            startPreparedRelayPlayback(preparedRelay, position, autoplay)
            return
        }
        val requestedId = data.episodes[episodeIndex]
        val ticket = generation
        var usedPending = false
        work(
            {
                val remaining = if (allowSlowRecovery) 20_000L else
                    playbackPreparationUntil - android.os.SystemClock.elapsedRealtime()
                if (remaining <= 0) throw java.net.SocketTimeoutException("播放准备超时")
                RequestScope.withDeadline(System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remaining)) {
                    val prepared =
                        prefetched
                            ?: pending?.let {
                                awaitPreparedEpisode(it, remaining).also { ready -> usedPending = ready != null }
                            }
                    prepared?.let { OpenedStream(it, null, emptyList(), it.trackInfo()) }
                        ?: openStream(
                            repository.http,
                            repository,
                            requestedId,
                            maxQuality,
                            CodecCapabilities::supports,
                            metadataAhead = data.episodes.drop(selectedIndex + 1).take(2),
                        ) {
                            it == null || CodecCapabilities.supports(it)
                        }
                        ?: throw java.io.IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
                }
            },
            { opened ->
                // 本轮若带着超时复用资格但直接播放成功，就不再需要该伴机会话，立即清理。
                discardUnusedRelayReuse()
                if (promotedPreparation === pending) promotedPreparation = null
                if (pending != null) {
                    if (usedPending) playbackHttp = pending.http else closeTransport(pending.http)
                }
                val remote = opened.video
                video = remote
                quality = playedQualityLabel(opened, maxQuality)
                attemptedQuality = opened.rendition?.quality ?: 0
                currentTrack = opened.track
                currentRendition = opened.rendition
                currentTiers = opened.tiers
                val p =
                    ensurePlayer()
                p.setPlaybackSpeed(library.playbackSpeed)
                val listener =
                    createDirectListener(
                        p = p,
                        ticket = ticket,
                        data = data,
                        preloaded = prefetched != null,
                        reused = reuse,
                        startedAt = playbackStarted,
                    )
                playerListener = listener
                p.addListener(listener)
                val source = episodeSource(remote, requestedId)
                p.setMediaSource(source)
                p.seekTo(position.coerceAtLeast(0))
                p.prepare()
                p.playWhenReady =
                    foreground && requestedAutoplay && !pausedForLifecycle && episodePanel == null
            },
            { problem ->
                cancelPromotedPreparation()
                playerFailure(problem)
            },
        )
        // work() 会先取消上一项工作，因此在它建立新任务之后绑定本次接管资源。
        promotedPreparation = pending
    }

    /** 构造直连播放监听器；初始直连起播与伴机→直连队列切换共用。 */
    private fun createDirectListener(
        p: ExoPlayer,
        ticket: Int,
        data: Detail,
        preloaded: Boolean,
        reused: Boolean,
        startedAt: Long,
    ): Player.Listener {
        var firstReady = true
        var firstFrame = true
        var playbackStarted = startedAt
        return object : Player.Listener {
            private fun active() =
                player === p &&
                    generation == ticket &&
                    p.currentMediaItem?.mediaId == data.episodes.getOrNull(episodeIndex)

            override fun onPlaybackStateChanged(state: Int) {
                if (!active()) return
                if (state == Player.STATE_READY) {
                    if (!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                        playerFailure(
                            PlaybackException(
                                "资源没有可解码的视频轨道",
                                null,
                                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                            )
                        )
                        return
                    }
                    playbackReady = true
                    episodeDuration = p.duration.coerceAtLeast(0)
                    if (firstReady) {
                        firstReady = false
                        readySince = android.os.SystemClock.elapsedRealtime()
                        android.util.Log.i(
                            "HongguoTV",
                            "Playback ready episode=${episodeIndex+1} preloaded=$preloaded reused=$reused elapsedMs=${readySince-playbackStarted}",
                        )
                    }
                    if (hud.visibility == View.VISIBLE) updatePlaybackText()
                }
                syncMediaSession()
                if (state == Player.STATE_ENDED) {
                    saveProgress(true)
                    if (sleepTimer.episodeEnded()) stopForSleep()
                    else if (
                        foreground &&
                            requestedAutoplay &&
                            !pausedForLifecycle &&
                            library.autoNext &&
                            episodeIndex < data.episodes.lastIndex
                    )
                        playEpisode(episodeIndex + 1, automaticNext = true)
                    else {
                        val continueSeason = requestedAutoplay
                        requestedAutoplay = false
                        p.pause()
                        playbackText.text = "本集已结束"
                        showPanel()
                        if (continueSeason && foreground && !pausedForLifecycle && !sleepStopped &&
                            library.autoNext && episodeIndex == data.episodes.lastIndex
                        ) finishSeason(data)
                    }
                }
            }

            override fun onRenderedFirstFrame() {
                if (active() && firstFrame) {
                    firstFrame = false
                    playbackFirstFrame()
                    android.util.Log.i(
                        "HongguoTV",
                        "Playback first frame episode=${episodeIndex+1} preloaded=$preloaded reused=$reused elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}",
                    )
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                if (active()) {
                    if (hud.visibility == View.VISIBLE) showHud()
                    syncMediaSession()
                }
            }

            override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
                if (active()) syncMediaSession()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                val transitionReason =
                    reason in
                        listOf(
                            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                            Player.DISCONTINUITY_REASON_SEEK,
                        )
                if (player === p && generation == ticket && transitionReason) {
                    if (
                        queuedNext != null &&
                            newPosition.mediaItem?.mediaId == data.episodes.getOrNull(queuedEpisode)
                    ) {
                        if (
                            advanceQueuedEpisode(
                                oldPosition.positionMs,
                                reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                            )
                        ) {
                            playbackStarted = android.os.SystemClock.elapsedRealtime()
                            firstReady = true
                            firstFrame = true
                        }
                    } else if (
                        queuedRelay != null &&
                            newPosition.mediaItem?.mediaId == data.episodes.getOrNull(queuedRelayEpisode)
                    ) {
                        if (
                            advanceQueuedRelayFromDirect(
                                oldPosition.positionMs,
                                reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                            )
                        ) {
                            return
                        }
                    }
                }
                if (active()) syncMediaSession()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (active()) playerFailure(error)
            }
        }
    }

    private fun claimPendingPreparation(key: String): PendingEpisodePreparation? {
        if (prefetchedFor != key || preparedNext.isFresh(key)) return null
        val job = prefetchJob?.takeIf { !it.isDone } ?: return null
        val scope = prefetchScope ?: return null
        val http = prefetchHttp ?: return null
        prefetchJob = null
        prefetchScope = null
        prefetchHttp = null
        prefetchedFor = ""
        return PendingEpisodePreparation(key, job, scope, http)
    }

    private fun awaitPreparedEpisode(pending: PendingEpisodePreparation, remainingMillis: Long): RemoteVideo? {
        try {
            pending.job.get(remainingMillis.coerceAtLeast(1), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            pending.scope.cancel()
            pending.job.cancel(true)
            closeTransport(pending.http)
            throw java.net.SocketTimeoutException("预加载等待超时")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("播放准备已取消")
        } catch (_: java.util.concurrent.ExecutionException) {
            // 预加载失败只影响本次投机任务；正式播放仍可正常重新获取一次。
        } catch (_: java.util.concurrent.CancellationException) {
            throw java.io.InterruptedIOException("播放准备已取消")
        }
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("播放准备已取消")
        return preparedNext.take(pending.key)
    }

    private fun cancelPromotedPreparation() {
        val pending = promotedPreparation ?: return
        promotedPreparation = null
        pending.scope.cancel()
        pending.job.cancel(true)
        preparedNext.clear()
        closeTransport(pending.http)
    }

    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if (http == null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute {
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    private fun cancelPrefetch() {
        cancelPrefetchState(keepPrepared = false)
    }

    private fun cancelPrefetchState(keepPrepared: Boolean) {
        clearQueuedEpisode()
        clearQueuedRelay()
        stopNextRelayEntry(nextRelaySlot.clear())
        prefetchScope?.cancel()
        prefetchScope = null
        if (!keepPrepared) preparedNext.clear()
        prefetchJob?.cancel(true)
        prefetchJob = null
        closeTransport(prefetchHttp)
        prefetchHttp = null
        prefetchedFor = ""
    }

    private fun maybePrefetch() {
        val p = player ?: return
        val data = detail ?: return
        // 清理过期的下一集伴机预创建会话，避免占用伴机名额。
        stopNextRelayEntry(nextRelaySlot.takeExpired())
        if (
            !foreground ||
                !p.isPlaying ||
                !library.autoNext ||
                playError ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                queuedRelay != null ||
                episodeIndex >= data.episodes.lastIndex
        )
            return
        val id = data.episodes[episodeIndex + 1]
        val quality = library.maxQuality
        val key = "$id:$quality"
        queuePreparedRelay(id, quality)
        if (
            preparedNext.isFresh(key) ||
                nextRelaySlot.peekFresh(id, quality) != null ||
                queuedRelay != null ||
                prefetchJob?.isDone == false
        )
            return
        val now = android.os.SystemClock.elapsedRealtime()
        val windowMs =
            PrefetchPolicy.relayWindowMs(
                relayPlaying = relaySessionId != null,
                relayCompleted = relayCurrentCompleted,
            )
        if (
            readySince == 0L ||
                !PrefetchPolicy.canStart(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    now - readySince,
                    p.bufferedPosition - p.currentPosition,
                    windowMs,
                )
        )
            return
        val relayNeeded = nextRelayKey == key
        // 常规预取每集只保留首次 speculative 尝试；失败后等到末尾窗口再做一次
        // non-speculative 重试（8 秒预算 + 身份轮换），避免短剧高频扫源触发空响应/限流。
        val finalRetry =
            !relayNeeded &&
                prefetchAttempts >= 1 &&
                !prefetchFinalAttemptDone &&
                now - prefetchAttemptAt >= 5_000 &&
                PrefetchPolicy.nearEnd(
                    p.currentPosition,
                    p.duration,
                    p.playbackParameters.speed,
                    PrefetchPolicy.FINAL_RETRY_WINDOW_MS,
                )
        val attemptsAllowed =
            if (relayNeeded) {
                relayPrefetchAttempts < 3 &&
                    (relayPrefetchAttempts == 0 || now - relayPrefetchAttemptAt >= 10_000)
            } else {
                prefetchAttempts == 0 || finalRetry
            }
        if (
            !attemptsAllowed ||
                connectivity.isActiveNetworkMetered ||
                !networkAvailable()
        )
            return
        val metadataAhead = data.episodes.drop(episodeIndex + 2).take(2)
        cancelPrefetch()
        prefetchedFor = key
        if (relayNeeded) {
            relayPrefetchAttempts++
            relayPrefetchAttemptAt = now
        } else {
            prefetchAttemptAt = now
            prefetchAttempts++
            if (finalRetry) {
                prefetchFinalAttemptDone = true
                android.util.Log.i(
                    "HongguoTV",
                    "Next episode final prefetch retry target=${episodeIndex + 2} nonSpeculative=true",
                )
            }
        }
        val ticket = preparedNext.begin(key)
        val relayTicket = nextRelaySlot.begin()
        stopNextRelayEntry(relayTicket.second)
        val relayRequestId = newRelaySessionId()
        val http = newPrefetchTransport()
        prefetchHttp = http
        val scope = RequestScope()
        prefetchScope = scope
        prefetchJob =
            prefetchWorker.submit {
                var remote: RemoteVideo? = null
                var directHandled = false
                try {
                    if (!relayNeeded) {
                        try {
                            val video =
                                scope.run {
                                    val opened =
                                        // 播放地址复用当前 Repository 的设备身份和会话；仅视频传输独立取消。
                                        openStream(
                                            http,
                                            repository,
                                            id,
                                            quality,
                                            CodecCapabilities::supports,
                                            initialBytes = 32 * 1024,
                                            metadataAhead = metadataAhead,
                                            // 末尾最终重试改走非 speculative：8 秒预算并允许空响应身份轮换。
                                            speculative = !finalRetry,
                                        ) {
                                            it == null || CodecCapabilities.supports(it)
                                        } ?: throw java.io.IOException("没有电视可播放的清晰度")
                                    val openedVideo = opened.video
                                    remote = openedVideo
                                    // 预取开头媒体数据，换集时直接命中内存前缀，不再等待首个网络分段。
                                    try {
                                        openedVideo.warm(PrefetchPolicy.WARM_BYTES)
                                    } catch (problem: Exception) {
                                        // 取消必须继续上抛；普通预热失败保留已准备的头与索引。
                                        RequestScope.ensureActive()
                                        android.util.Log.i(
                                            "HongguoTV",
                                            "Next episode media warm skipped: ${problem.javaClass.simpleName}",
                                        )
                                    }
                                    openedVideo
                                }
                            if (preparedNext.complete(ticket, key, video)) {
                                android.util.Log.i(
                                    "HongguoTV",
                                    "Next episode header ready warmedBytes=${video.cachedBytes(0)}; handing media buffering to playback queue",
                                )
                                main.post { queuePreparedEpisode(key) }
                            }
                            directHandled = true
                        } catch (problem: NoPlayableQualityException) {
                            RequestScope.ensureActive()
                            if (!relayStore.enabled) throw problem
                            // 下一集只能走伴机：记住该集并立即开始预创建会话，不等下一次轮询。
                            nextRelayKey = key
                            relayPrefetchAttempts = 1
                            relayPrefetchAttemptAt = android.os.SystemClock.elapsedRealtime()
                            android.util.Log.i(
                                "HongguoTV",
                                "Next episode direct unavailable; preparing relay session",
                            )
                        }
                    }
                    if (!directHandled && relayStore.enabled) {
                        relayPrefetchActiveKey = key
                        try {
                            val relay = relayPrecreate(id, quality, relayRequestId, relayTicket.first, scope)
                            android.util.Log.i(
                                "HongguoTV",
                                "Next relay session episode=${relay.episodeId} state=${relay.state} quality=${relay.qualityLabel}",
                            )
                        } finally {
                            if (relayPrefetchActiveKey == key) relayPrefetchActiveKey = ""
                        }
                    }
                } catch (problem: Exception) {
                    remote?.close()
                    android.util.Log.i(
                        "HongguoTV",
                        "Next episode preparation unavailable: ${problem.javaClass.simpleName}",
                    )
                }
            }
    }

    private fun newPrefetchTransport(): okhttp3.OkHttpClient =
        repository.http
            .newBuilder()
            .dispatcher(okhttp3.Dispatcher())
            .connectionPool(okhttp3.ConnectionPool())
            .build()

    private fun episodeSource(remote: RemoteVideo, id: String) =
        ProgressiveMediaSource.Factory { VideoDataSource(remote) }
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(id)
                    .setUri("hongguotv://episode/$id")
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build()
            )

    private fun queuePreparedEpisode(key: String) {
        val p = player ?: return
        val data = detail ?: return
        val next = episodeIndex + 1
        if (
            !foreground ||
                screen != "player" ||
                playError ||
                !library.autoNext ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                queuedRelay != null ||
                next !in data.episodes.indices ||
                key != "${data.episodes[next]}:${library.maxQuality}" ||
                p.mediaItemCount != 1 ||
                p.currentMediaItem?.mediaId != data.episodes[episodeIndex]
        )
            return
        val remote = preparedNext.take(key) ?: return
        queuedNext = remote
        queuedHttp = prefetchHttp
        prefetchHttp = null
        queuedEpisode = next
        p.addMediaSource(episodeSource(remote, data.episodes[next]))
        android.util.Log.i("HongguoTV", "Next episode added to playback queue target=${next+1}")
    }

    private fun clearQueuedEpisode() {
        val p = player
        if (queuedNext != null && p != null && p.currentMediaItemIndex + 1 < p.mediaItemCount)
            p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount)
        queuedNext?.close()
        queuedNext = null
        queuedEpisode = -1
        closeTransport(queuedHttp)
        queuedHttp = null
    }

    /** 把已就绪的下一集伴机 HLS 源加入当前播放器队列，避免结尾 stop/clear 重建。 */
    private fun queuePreparedRelay(id: String, quality: Int) {
        val p = player ?: return
        val data = detail ?: return
        if (
            !foreground ||
                screen != "player" ||
                playError ||
                !library.autoNext ||
                sleepStopped ||
                sleepTimer.episodesLeft == 1 ||
                queuedNext != null ||
                queuedRelay != null ||
                episodeIndex >= data.episodes.lastIndex ||
                data.episodes[episodeIndex + 1] != id ||
                quality != library.maxQuality ||
                p.mediaItemCount != 1 ||
                p.currentMediaItem?.mediaId != data.episodes[episodeIndex]
        )
            return
        val relay = nextRelaySlot.takeReady(id, quality) ?: return
        p.addMediaSource(relayMediaSource(id, relay.hlsUrl))
        queuedRelay = relay
        queuedRelayEpisode = episodeIndex + 1
        relaySlowCount = 0
        android.util.Log.i(
            "HongguoTV",
            "Next relay added to playback queue target=${episodeIndex + 2} session=${relay.sessionId}",
        )
    }

    /** 清理尚未自动切换的队列下一集伴机源，并停止对应会话。 */
    private fun clearQueuedRelay() {
        val queued = queuedRelay
        val p = player
        if (queued != null && p != null && p.currentMediaItemIndex + 1 < p.mediaItemCount) {
            p.removeMediaItems(p.currentMediaItemIndex + 1, p.mediaItemCount)
        }
        queuedRelay = null
        queuedRelayEpisode = -1
        if (queued != null) stopNextRelayEntry(queued)
    }

    /** 队列切换公共收尾：保存旧集进度、更新集数标题、移除旧媒体项并重置预加载与恢复状态。 */
    private fun finishQueuedTransition(
        p: ExoPlayer,
        data: Detail,
        oldPositionMs: Long,
        oldDurationMs: Long,
        completed: Boolean,
        nextEpisode: Int,
        nextQuality: String,
        configureMedia: () -> Unit,
    ) {
        val old =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                oldPositionMs.coerceAtLeast(0),
                maxOf(oldDurationMs, oldPositionMs),
                completed,
                System.currentTimeMillis(),
            )
        library.save(old)
        cloudAccount.upload(
            CloudProgress(
                old.series,
                old.episodeId,
                old.episodeIndex,
                old.position,
                old.duration,
                old.updatedAt,
            ),
            data.episodes.size,
            true,
        )
        social.reset()
        episodeIndex = nextEpisode
        group = episodeIndex / 20
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        quality = nextQuality
        pendingSeek = null
        startPosition = 0
        playbackReady = p.playbackState == Player.STATE_READY
        readySince = android.os.SystemClock.elapsedRealtime()
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        nextRelayKey = ""
        relayPrefetchAttempts = 0
        relayPrefetchAttemptAt = 0
        prefetchFinalAttemptDone = false
        relayFreshRecoveryUsed = false
        relayCurrentCompleted = false
        cancelRecovery()
        recovery.reset()
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        controls.removeAllViews()
        controls.visibility = View.GONE
        panel = false
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        hideAutoplayOverlay = completed
        if (completed) hidePlaybackOverlay()
        transportPlay = null
        configureMedia()
        saveProgress()
        syncMediaSession()
        if (completed && sleepTimer.episodeEnded()) stopForSleep()
    }

    /** 直连→伴机队列切换：不停止播放器，关闭旧直连资源并安装伴机监听器。 */
    private fun advanceQueuedRelayFromDirect(oldPlayerPositionMs: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedRelay ?: return false
        if (
            queuedRelayEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedRelayEpisode)
        )
            return false
        val oldPosition = oldPlayerPositionMs.coerceAtLeast(0)
        val oldDuration = maxOf(episodeDuration, oldPosition)
        val ticket = generation
        finishQueuedTransition(
            p,
            data,
            oldPosition,
            oldDuration,
            completed,
            queuedRelayEpisode,
            "伴机转码 ${next.qualityLabel}",
        ) {
            val previousVideo = video
            val previousHttp = playbackHttp
            video = null
            playbackHttp = null
            previousVideo?.close()
            closeTransport(previousHttp)
            queuedRelay = null
            queuedRelayEpisode = -1
            val oldSessionId = relaySessionId
            val oldHost = relaySessionHost ?: relayStore.host
            synchronized(relaySessionLock) {
                relayRequestId = next.requestId
                relaySessionId = next.sessionId
                relaySessionHost = next.host
            }
            if (!oldSessionId.isNullOrBlank() && oldSessionId != next.sessionId) {
                enqueueRelayStop(oldHost, oldSessionId)
            }
            relayCurrentHlsUrl = next.hlsUrl
            relayCurrentQualityLabel = next.qualityLabel
            relayCurrentStartPosition = 0L
            relayBaseOffsetMs = next.baseOffsetMs.coerceAtLeast(0L)
            relayAnchorPending = false
            relayAnchorTargetMs = 0L
            relayCurrentCompleted = false
            relaySlowHintShown = false
            relayAttempted = true
            relayWaiting = false
            relaySourceStartedRequest = next.requestId
            reusableRelayWait = null
            relayReuseForFailure = null
            episodeDuration = relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0))
            playerListener?.let { p.removeListener(it) }
            val relayListener = createRelayListener(p, ticket, data)
            playerListener = relayListener
            p.addListener(relayListener)
            startRelaySpeedWatch(ticket)
            android.util.Log.i(
                "HongguoTV",
                "Relay queue transition from direct episode=${episodeIndex+1} session=${next.sessionId}",
            )
        }
        return true
    }

    /** 伴机→直连队列切换：不停止播放器，停止旧伴机会话并安装直连监听器。 */
    private fun advanceQueuedDirectFromRelay(oldPlayerPositionMs: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedNext ?: return false
        if (
            queuedEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedEpisode)
        )
            return false
        val oldPosition = relayEpisodePosition(relayBaseOffsetMs, oldPlayerPositionMs)
        val oldDuration = maxOf(episodeDuration, oldPosition)
        val ticket = generation
        val nextHttp = queuedHttp
        finishQueuedTransition(
            p,
            data,
            oldPosition,
            oldDuration,
            completed,
            queuedEpisode,
            next.info.quality,
        ) {
            val oldSessionId = relaySessionId
            val oldHost = relaySessionHost ?: relayStore.host
            synchronized(relaySessionLock) {
                relayRequestId = null
                relaySessionId = null
                relaySessionHost = null
            }
            if (!oldSessionId.isNullOrBlank()) enqueueRelayStop(oldHost, oldSessionId)
            stopRelaySpeedWatch()
            relayBaseOffsetMs = 0L
            relayAnchorPending = false
            relayAnchorTargetMs = 0L
            relayCurrentHlsUrl = ""
            relayCurrentQualityLabel = ""
            relayCurrentStartPosition = 0L
            relayCurrentCompleted = false
            relaySlowHintShown = false
            relayWaiting = false
            relayReuseForFailure = null
            reusableRelayWait = null
            video = next
            playbackHttp = nextHttp
            queuedNext = null
            queuedHttp = null
            queuedEpisode = -1
            attemptedQuality = 0
            currentTrack = runCatching { next.trackInfo() }.getOrNull()
            currentRendition = null
            currentTiers = emptyList()
            episodeDuration = p.duration.coerceAtLeast(0)
            playerListener?.let { p.removeListener(it) }
            val directListener =
                createDirectListener(
                    p = p,
                    ticket = ticket,
                    data = data,
                    preloaded = true,
                    reused = true,
                    startedAt = android.os.SystemClock.elapsedRealtime(),
                )
            playerListener = directListener
            p.addListener(directListener)
            android.util.Log.i(
                "HongguoTV",
                "Playback queue transition from relay episode=${episodeIndex+1}",
            )
        }
        return true
    }

    /** Queue transition only: no stop, clearMediaItems, setMediaSource or prepare. */
    private fun advanceQueuedEpisode(oldPosition: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedNext ?: return false
        if (
            queuedEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedEpisode)
        )
            return false
        val old =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                oldPosition.coerceAtLeast(0),
                maxOf(episodeDuration, oldPosition),
                completed,
                System.currentTimeMillis(),
            )
        library.save(old)
        cloudAccount.upload(
            CloudProgress(
                old.series,
                old.episodeId,
                old.episodeIndex,
                old.position,
                old.duration,
                old.updatedAt,
            ),
            data.episodes.size,
            true,
        )
        val previous = video
        val previousHttp = playbackHttp
        social.reset()
        video = next
        playbackHttp = queuedHttp
        episodeIndex = queuedEpisode
        group = episodeIndex / 20
        queuedNext = null
        queuedHttp = null
        queuedEpisode = -1
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        previous?.close()
        closeTransport(previousHttp)
        quality = next.info.quality
        pendingSeek = null
        startPosition = 0
        playbackReady = p.playbackState == Player.STATE_READY
        episodeDuration = p.duration.coerceAtLeast(0)
        readySince = android.os.SystemClock.elapsedRealtime()
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        nextRelayKey = ""
        relayPrefetchAttempts = 0
        relayPrefetchAttemptAt = 0
        prefetchFinalAttemptDone = false
        relayCurrentCompleted = false
        relayFreshRecoveryUsed = false
        cancelRecovery()
        recovery.reset()
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        controls.removeAllViews()
        controls.visibility = View.GONE
        panel = false
        // 自动队列续播保持画面干净，手动切集仍沿用原有提示。
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        hideAutoplayOverlay = completed
        if (completed) hidePlaybackOverlay()
        transportPlay = null
        saveProgress()
        syncMediaSession()
        android.util.Log.i("HongguoTV", "Playback queue transition episode=${episodeIndex+1}")
        if (completed && sleepTimer.episodeEnded()) stopForSleep()
        return true
    }

    /** 伴机队列自动切换：不停止播放器，只更新会话、进度与预加载状态。 */
    private fun advanceQueuedRelayEpisode(oldPlayerPositionMs: Long, completed: Boolean): Boolean {
        val p = player ?: return false
        val data = detail ?: return false
        val next = queuedRelay ?: return false
        if (
            queuedRelayEpisode != episodeIndex + 1 ||
                p.currentMediaItem?.mediaId != data.episodes.getOrNull(queuedRelayEpisode)
        )
            return false
        val advance =
            relayQueuedAdvance(
                oldPlayerPositionMs = oldPlayerPositionMs,
                episodeDurationMs = episodeDuration,
                oldBaseOffsetMs = relayBaseOffsetMs,
                oldSessionId = relaySessionId,
                oldHost = relaySessionHost ?: relayStore.host,
                nextBaseOffsetMs = next.baseOffsetMs,
            )
        val old =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                advance.oldEpisodePositionMs,
                advance.oldDurationMs,
                completed,
                System.currentTimeMillis(),
            )
        library.save(old)
        cloudAccount.upload(
            CloudProgress(
                old.series,
                old.episodeId,
                old.episodeIndex,
                old.position,
                old.duration,
                old.updatedAt,
            ),
            data.episodes.size,
            true,
        )
        synchronized(relaySessionLock) {
            relayRequestId = next.requestId
            relaySessionId = next.sessionId
            relaySessionHost = next.host
        }
        advance.oldSessionId?.let { enqueueRelayStop(advance.oldHost, it) }
        relayCurrentHlsUrl = next.hlsUrl
        relayCurrentQualityLabel = next.qualityLabel
        relayCurrentStartPosition = 0L
        relayBaseOffsetMs = advance.newBaseOffsetMs
        relayAnchorPending = false
        relayAnchorTargetMs = 0L
        relayCurrentCompleted = false
        relaySlowHintShown = false
        social.reset()
        episodeIndex = queuedRelayEpisode
        group = episodeIndex / 20
        queuedRelay = null
        queuedRelayEpisode = -1
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        quality = "伴机转码 ${next.qualityLabel}"
        pendingSeek = null
        startPosition = 0
        playbackReady = p.playbackState == Player.STATE_READY
        episodeDuration = relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0))
        readySince = android.os.SystemClock.elapsedRealtime()
        prefetchAttempts = 0
        prefetchAttemptAt = 0
        nextRelayKey = ""
        relayPrefetchAttempts = 0
        relayPrefetchAttemptAt = 0
        prefetchFinalAttemptDone = false
        relayFreshRecoveryUsed = false
        cancelRecovery()
        recovery.reset()
        playbackTitle.text = "${data.series.title}  ·  第 ${episodeIndex+1} 集"
        controls.removeAllViews()
        controls.visibility = View.GONE
        panel = false
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        hideAutoplayOverlay = completed
        if (completed) hidePlaybackOverlay()
        transportPlay = null
        startRelaySpeedWatch(generation)
        saveProgress()
        syncMediaSession()
        android.util.Log.i(
            "HongguoTV",
            "Relay queue transition episode=${episodeIndex+1} session=${next.sessionId}",
        )
        if (completed && sleepTimer.episodeEnded()) stopForSleep()
        return true
    }

    private fun networkAvailable(): Boolean =
        connectivity
            .getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    private fun currentPosition(): Long =
        pendingSeek ?: player?.currentPosition?.takeIf { playbackReady }
            ?.let { relayEpisodePosition(relayBaseOffsetMs, it) } ?: startPosition

    private fun cancelRecovery() {
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(recoveryCountdown)
        retryPending = false
        autoRecovery = false
    }

    private fun showRecoveryStatus(remainingMillis: Long) {
        playbackText.text =
            recoveryStatusText(
                failure = lastPlaybackFailure,
                autoplay = retryAutoplay,
                slow = recovery.slow,
                attempt = recovery.attempts + 1,
                total = if (allowSlowRecovery) recovery.total else RecoveryBudget.FAST_ATTEMPTS,
                remainingMillis = remainingMillis,
                positionText = formatTime(retryPosition),
            ) + diagnosticSuffix()
    }

    private fun scheduleRecovery() {
        if (!foreground || !playError || !autoRecovery || retryPending) return
        if (!recovery.remaining || (!allowSlowRecovery &&
            (recovery.slow || android.os.SystemClock.elapsedRealtime() >= playbackPreparationUntil))) {
            autoRecovery = false
            playbackText.text = (if (recovery.remaining)
                "$lastPlaybackFailure\n快速恢复暂未成功，可立即重试、换集或选择继续等待。"
                else recoveryExhaustedText(lastPlaybackFailure)) + diagnosticSuffix()
            recoveryAction?.apply {
                text = if (recovery.remaining) "继续等待恢复" else "恢复次数已用尽"
                isEnabled = recovery.remaining
            }
            return
        }
        if (!networkAvailable()) {
            playbackText.text =
                "$lastPlaybackFailure\n网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}" +
                    diagnosticSuffix()
            return
        }
        val plannedDelay = recovery.delayMillis ?: return
        val delay = if (allowSlowRecovery) plannedDelay else minOf(plannedDelay,
            (playbackPreparationUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
        recoveryScheduledAt = android.os.SystemClock.uptimeMillis()
        recoveryDelayMillis = delay
        showRecoveryStatus(delay)
        retryPending = true
        main.postDelayed(retryRunnable, delay)
        main.postDelayed(recoveryCountdown, 1000)
    }

    /** 错误页末尾的脱敏诊断行（issue #38）：机型/系统/版本/失败阶段/恢复计数，便于截图定位。 */
    private fun diagnosticSuffix(): String =
        try {
            "\n" +
                diagnosticLine(
                    model = Build.MODEL,
                    androidVersion = Build.VERSION.RELEASE,
                    appVersion = BuildConfig.VERSION_NAME,
                    buildType = if (BuildConfig.DEBUG) "debug" else "",
                    failure = lastPlaybackFailure,
                    recoveryAttempts = recovery.attempts,
                    total = recovery.total,
                    detail = lastPlaybackDetail,
                )
        } catch (_: Exception) {
            ""
        }

    /**
     * Detects growing audio/video drift (video frame processing offset stays signed) and re-seeks
     * to the current position once per cooldown window: a seek flushes the audio processors and
     * clock basis, which users confirmed restores sync; a pause does not.
     */
    private fun playbackDriftListener(p: ExoPlayer): AnalyticsListener {
        val guard = PlaybackSyncGuard()
        return object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                activeDecoder = decoderName
            }

            override fun onVideoFrameProcessingOffset(
                eventTime: AnalyticsListener.EventTime,
                totalProcessingOffsetUs: Long,
                frameCount: Int,
            ) {
                val window = guard.offer(totalProcessingOffsetUs, frameCount, p.isPlaying) ?: return
                android.util.Log.i("HongguoTV", "Video frame offset ${window.averageUs/1000}ms")
                if (window.resync)
                    main.post {
                        if (
                            player === p &&
                                playbackReady &&
                                p.isPlaying &&
                                pendingSeek == null &&
                                !playError
                        ) {
                            android.util.Log.w(
                                "HongguoTV",
                                "Resync after audio/video drift ${window.averageUs/1000}ms at ${formatTime(p.currentPosition)}",
                            )
                            p.seekTo(p.currentPosition)
                        }
                    }
            }
        }
    }

    /** 播放设置里的只读状态行：当前实际解码器、硬/软解判定与本机候选数量。 */
    private fun decoderStatusLine(): String {
        val mode = DecoderMode.read(decoderPrefs)
        val base = DecoderMode.describe(activeDecoder, mode)
        val stats = decoderCandidates()
        // 候选统计用来区分「过滤器没生效」和「本机确实没有硬解」。
        val lines = mutableListOf(base)
        stats?.let { (hevc, avc) ->
            lines += "本机 HEVC：硬 ${hevc.first} / 软 ${hevc.second}　H.264：硬 ${avc.first} / 软 ${avc.second}"
            if (mode == DecoderMode.HARDWARE && hevc.first == 0)
                lines += if (avc.first > 0) "HEVC 硬解不可用，选档已优先 H.264"
                else "本机没有可用的硬件解码器，只能软解"
        }
        return lines.joinToString("\n")
    }

    private var decoderStats: Pair<Pair<Int, Int>, Pair<Int, Int>>? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun decoderCandidates(): Pair<Pair<Int, Int>, Pair<Int, Int>>? {
        decoderStats?.let { return it }
        fun count(mime: String): Pair<Int, Int>? =
            runCatching {
                    androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                        .getDecoderInfos(mime, false, false)
                }
                .getOrNull()
                ?.let { infos ->
                    val soft = infos.count { it.softwareOnly }
                    (infos.size - soft) to soft
                }

        val hevc = count(android.media.MediaFormat.MIMETYPE_VIDEO_HEVC) ?: return null
        val avc = count(android.media.MediaFormat.MIMETYPE_VIDEO_AVC) ?: return null
        return (hevc to avc).also { decoderStats = it }
    }

    private fun playedQualityLabel(opened: OpenedStream, maxQuality: Int): String {
        val rendition = opened.rendition ?: return opened.video.info.quality
        val label = if (rendition.quality > 0) "${rendition.quality}P" else "自动"
        if (rendition.quality > maxQuality) return label + "（兼容资源）"
        val ideal = opened.tiers.filter { it.quality in 1..maxQuality }.maxOfOrNull { it.quality }
        return if (ideal != null && rendition.quality < ideal) label + "（自动降清）" else label
    }

    /** 懒建播放器（正式路径与伴机路径共用）；已存在则原样返回。 */
    private fun ensurePlayer(): ExoPlayer =
        player
            ?: run {
                val load =
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(15000, 30000, 1000, 2000)
                        .setTargetBufferBytes(12 * 1024 * 1024)
                        .build()
                val mode = DecoderMode.read(decoderPrefs)
                val renderers = playbackRenderersFactory(this, mode)
                ExoPlayer.Builder(this, renderers).setLoadControl(load).build().also {
                    playerDecoderMode = mode
                    player = it
                    playerView?.player = it
                    it.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        true,
                    )
                    it.setHandleAudioBecomingNoisy(true)
                    it.addAnalyticsListener(playbackDriftListener(it))
                }
            }

    /** 当前创建意图是否仍有效；sessionId 非空时还要求它属于同一轮伴机会话。 */
    private fun isRelayRequestCurrent(requestId: String, sessionId: String? = null): Boolean =
        synchronized(relaySessionLock) {
            relayRequestId == requestId &&
                (sessionId == null || relaySessionId == sessionId)
        }

    /** 新伴机在 POST 前绑定预生成 ID；若切集已使请求失效，则不再发出创建请求。 */
    private fun bindNewRelayRequest(requestId: String, host: String): Boolean =
        synchronized(relaySessionLock) {
            if (relayRequestId != requestId) false
            else {
                relaySessionId = requestId
                relaySessionHost = host
                true
            }
        }

    /**
     * 2xx 创建成功后以服务端实际 ID 为准。老伴机可能返回不同 ID；若页面已离开，
     * 立即把迟到会话交给停止队列，避免旧回调把它重新绑定到新播放器。
     */
    private fun registerCreatedRelaySession(
        requestId: String,
        actualSessionId: String,
        host: String,
    ): Boolean {
        val current =
            synchronized(relaySessionLock) {
                if (relayRequestId == requestId) {
                    relaySessionId = actualSessionId
                    relaySessionHost = host
                    true
                } else {
                    false
                }
            }
        if (!current) enqueueRelayStop(host, actualSessionId)
        return current
    }

    private data class RelayTarget(
        val host: String,
        val client: RelayClient,
        val newProtocol: Boolean,
        val protocolVersion: Int,
        val pick: Rendition,
        val label: String,
    )

    /**
     * 解析伴机地址、健康状态、能力与可转码档位；正式兜底与下一集预创建共用。
     * 保留原有选档规则与用户可见文案，不修改当前播放会话状态。
     */
    private fun relayTarget(episodeId: String): RelayTarget {
        val host = relayStore.host
        if (host.isBlank()) throw RelayException("伴机地址未配置，请在播放设置里填写")
        val client = RelayClient(relayHttp, host, relayStore.token)
        val health = client.health() ?: throw RelayException("伴机不可达（$host），请确认其电脑已启动伴机")
        if (!health.optBoolean("ffmpegOk", false))
            throw RelayException("伴机缺少 VVC 解码器，请在其电脑上安装 ffmpeg 7+")
        // 不再读取 /health 的全局 session：多会话下其他设备的状态与本端无关。
        val protocolVersion = health.optInt("protocolVersion", 0)
        val newProtocol = protocolVersion >= 2
        val caps =
            health.optJSONArray("caps")?.let { json ->
                (0 until json.length()).mapNotNull { json.optString(it).takeIf(String::isNotEmpty) }
            }
        val pick =
            RelaySourcePicker.pick(
                repository.rawVideoModel(episodeId),
                runCatching { repository.streamLadder(episodeId).renditions }.getOrDefault(emptyList()),
            ) ?: throw RelayException("伴机没有可转码的档位")
        if (!RelaySourcePicker.capsAllow(caps, pick.codec))
            throw RelayException("伴机版本过旧，请升级伴机后重试")
        val label =
            buildString {
                append(if (pick.quality > 0) "${pick.quality}P源" else "自动源")
                // 实际输出几何：与伴机转码共用 RelayGeometry，显示值与实际输出同源一致。
                val sourceW = pick.width ?: 0
                val sourceH = pick.height ?: 0
                val output = RelayGeometry.outputSize(sourceW, sourceH)
                when {
                    output != null -> append(" · 输出 ${output.width}×${output.height}")
                    sourceH > 0 && sourceW > 0 -> append(" · 输出 $sourceW×$sourceH")
                }
            }
        return RelayTarget(host, client, newProtocol, protocolVersion, pick, label)
    }

    /**
     * 在后台为下一集创建伴机会话并等待就绪；不修改当前播放的 relayRequestId/relaySessionId。
     * 会话创建成功后立即写入下一集槽的 PREPARING 状态，等待超时保留供换集时复用；
     * 失败时清理本任务仍持有的会话并抛出异常。
     */
    private fun relayPrecreate(
        episodeId: String,
        maxQuality: Int,
        requestId: String,
        ticket: Long,
        scope: RequestScope,
    ): NextRelaySession =
        scope.run {
            val target = relayTarget(episodeId)
            val keyB64 =
                target.pick.key?.let {
                    android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                }
            RequestScope.ensureActive()
            val created =
                target.client.createSession(
                    target.pick.url,
                    keyB64,
                    if (target.pick.quality > 0) "${target.pick.quality}P" else "自动",
                    target.pick.codec,
                    sessionId = if (target.newProtocol) requestId else null,
                    async = target.newProtocol,
                )
            // 创建成功后先登记/停止迟到会话，再处理取消，避免已创建的会话泄漏。
            if (created.code == 401) {
                throw RelaySessionRejectedException(
                    created.error ?: "伴机令牌不匹配，请在播放设置核对令牌",
                )
            }
            if (created.code == 409) {
                throw RelaySessionRejectedException(
                    if (!target.newProtocol) "当前伴机仅支持单会话，请升级伴机"
                    else "伴机会话创建冲突：${created.error ?: "会话 ID 已被占用"}",
                )
            }
            if (created.code == 429) {
                throw RelaySessionRejectedException("伴机等待队列已满，请稍后重试")
            }
            if (created.code == 404 || created.code == 410) {
                throw RelaySessionRejectedException("伴机会话已失效，请重新重试")
            }
            if (created.code != 200 && created.code != 202) {
                val detail = created.error?.takeIf(String::isNotBlank)?.let { "：$it" }.orEmpty()
                throw RelayException("伴机会话创建失败（HTTP ${created.code}）$detail")
            }
            val sessionId = created.sessionId ?: throw RelayException("伴机会话响应缺少 sessionId")
            val hlsUrl = created.hlsUrl ?: throw RelayException("伴机会话响应缺少 hlsUrl")
            val preparing =
                NextRelaySession(
                    episodeId = episodeId,
                    maxQuality = maxQuality,
                    requestId = requestId,
                    sessionId = sessionId,
                    host = target.host,
                    hlsUrl = hlsUrl,
                    qualityLabel = target.label,
                    state = NextRelayState.PREPARING,
                    createdAtMs = android.os.SystemClock.elapsedRealtime(),
                )
            val stored = nextRelaySlot.store(ticket, preparing)
            stored.displaced?.let(::stopNextRelayEntry)
            if (!stored.stored) {
                // 槽已取消或替换：迟到会话必须停止，不能再被播放器接管。
                enqueueRelayStop(target.host, sessionId)
                throw java.io.InterruptedIOException("下一集伴机预创建已取消")
            }
            if (created.code == 200 && !target.newProtocol) {
                // 老伴机同步创建即就绪；未预生成 ID 时以服务端返回的实际 ID 为准。
                val ready = preparing.copy(state = NextRelayState.READY)
                val readyStore = nextRelaySlot.store(ticket, ready)
                readyStore.displaced?.let(::stopNextRelayEntry)
                if (!readyStore.stored) {
                    enqueueRelayStop(target.host, sessionId)
                    throw java.io.InterruptedIOException("下一集伴机预创建已取消")
                }
                return@run ready
            }
            val readyPlayback =
                try {
                    awaitRelayReady(
                        target.client,
                        requestId,
                        sessionId,
                        hlsUrl,
                        target.label,
                        generation,
                        reusedSession = false,
                        active = { nextRelaySlot.holds(ticket, sessionId) },
                        onWaiting = {},
                    )
                } catch (timeout: RelayWaitTimeoutException) {
                    // 等待超时不是失败：保留 PREPARING 会话，换集时继续等待。
                    android.util.Log.i(
                        "HongguoTV",
                        "Next relay still preparing episode=$episodeId; keeping session",
                    )
                    return@run preparing
                } catch (problem: Exception) {
                    // 只有槽仍归本任务时才清理；被主线程接管或已清理时不能重复删除。
                    val owned = nextRelaySlot.removeIfHolds(ticket, sessionId)
                    if (owned != null &&
                        problem !is RelaySessionInvalidatedException &&
                        problem !is RelaySessionRejectedException
                    ) {
                        enqueueRelayStop(target.host, sessionId)
                    }
                    throw problem
                }
            val ready =
                preparing.copy(
                    state = NextRelayState.READY,
                    baseOffsetMs = readyPlayback.baseOffsetMs,
                )
            if (!nextRelaySlot.upgradeReady(ticket, ready)) {
                // 等待期间已被切集接管或清理，本任务不再触碰会话。
                throw java.io.InterruptedIOException("下一集伴机会话已被接管")
            }
            probeNextRelaySource(hlsUrl)
            ready
        }

    /** 下一集伴机源就绪后尽力预读播放列表与首个分段；失败只记录日志，不影响接管。 */
    private fun probeNextRelaySource(hlsUrl: String) {
        val token = relayStore.token
        fun fetch(url: String, readBody: (okhttp3.ResponseBody?) -> Unit) {
            val builder = okhttp3.Request.Builder().url(url)
            if (token.isNotBlank()) builder.header("X-Relay-Token", token)
            relayHttp.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                readBody(response.body)
            }
        }
        try {
            var playlist = ""
            fetch(hlsUrl) { body -> playlist = body?.string().orEmpty() }
            val segment =
                playlist
                    .lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: throw java.io.IOException("播放列表暂无分段")
            val segmentUrl = java.net.URI(hlsUrl).resolve(segment).toString()
            fetch(segmentUrl) { body ->
                body?.byteStream()?.use { stream -> stream.read(ByteArray(4096)) }
            }
        } catch (problem: Exception) {
            android.util.Log.i(
                "HongguoTV",
                "Next relay probe skipped: ${problem.javaClass.simpleName}",
            )
        }
    }

    /**
     * 解析伴机可转码档并起转码会话；失败抛 RelayException。
     * 两级选档（core RelaySourcePicker）：bytevc2 最高档优先（现行 VVC 管道），否则
     * streamLadder 最高档——接管「单档 1080P 竖屏 bytevc1」等硬解播不了的新供给形态。
     * 伴机 /health caps 缺失（老伴机）视为仅 bytevc2，此时不发起会话以免必败。
     * protocolVersion>=2 才使用预生成 ID、异步创建和状态轮询；老伴机保持同步 200 协议。
     */
    private fun relayOpen(
        episodeId: String,
        requestId: String,
        reuse: ReusableRelayWait?,
        ticket: Int,
        startPositionMs: Long,
    ): RelayPlayback {
        val target = relayTarget(episodeId)
        val host = target.host
        val client = target.client
        val newProtocol = target.newProtocol
        val protocolVersion = target.protocolVersion
        val pick = target.pick
        val label = target.label
        if (reuse != null) {
            if (!newProtocol)
                throw RelayException("当前伴机不支持复用等待会话，请升级伴机后重试")
            if (!isRelayRequestCurrent(requestId, reuse.sessionId))
                throw java.io.InterruptedIOException("伴机会话请求已取消")
            val hlsUrl = "http://$host/hls/${reuse.sessionId}/index.m3u8"
            try {
                return awaitRelayReady(
                    client,
                    requestId,
                    reuse.sessionId,
                    hlsUrl,
                    label,
                    ticket,
                    reusedSession = true,
                )
            } catch (invalid: RelaySessionInvalidatedException) {
                if (!isRelayRequestCurrent(requestId, reuse.sessionId))
                    throw java.io.InterruptedIOException("伴机会话请求已取消")
                // 旧会话已 FAILED/STOPPED/404/410：不删除、不再复用，继续用本轮新 ID 创建。
                synchronized(relaySessionLock) {
                    if (relayRequestId == requestId) {
                        relaySessionId = null
                        relaySessionHost = null
                    }
                }
            }
        }

        val keyB64 =
            pick.key?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        if (!isRelayRequestCurrent(requestId))
            throw java.io.InterruptedIOException("伴机会话请求已取消")
        if (newProtocol && !bindNewRelayRequest(requestId, host))
            throw java.io.InterruptedIOException("伴机会话请求已取消")
        RequestScope.ensureActive()
        val created =
            client.createSession(
                pick.url,
                keyB64,
                if (pick.quality > 0) "${pick.quality}P" else "自动",
                pick.codec,
                sessionId = if (newProtocol) requestId else null,
                async = newProtocol,
                offsetSec =
                    if (relayShouldSendOffset(protocolVersion, startPositionMs)) {
                        startPositionMs / 1000.0
                    } else {
                        null
                    },
            )
        // 老伴机 200 可能返回另一个实际 ID；只有成功响应才登记，409 中的占用 ID 绝不能删除。
        if (created.code in 200..299) {
            created.sessionId?.let { registerCreatedRelaySession(requestId, it, host) }
        }
        RequestScope.ensureActive()
        if (created.code == 401) {
            throw RelaySessionRejectedException(
                created.error ?: "伴机令牌不匹配，请在播放设置核对令牌",
            )
        }
        if (!newProtocol && created.code == 409) {
            throw RelaySessionRejectedException("当前伴机仅支持单会话，请升级伴机")
        }
        if (created.code == 409) {
            throw RelaySessionRejectedException(
                "伴机会话创建冲突：${created.error ?: "会话 ID 已被占用"}",
            )
        }
        if (created.code == 429) {
            throw RelaySessionRejectedException("伴机等待队列已满，请稍后重试")
        }
        if (created.code == 404 || created.code == 410) {
            throw RelaySessionRejectedException("伴机会话已失效，请重新重试")
        }
        if (created.code != 200 && created.code != 202) {
            val detail = created.error?.takeIf(String::isNotBlank)?.let { "：$it" }.orEmpty()
            throw RelayException("伴机会话创建失败（HTTP ${created.code}）$detail")
        }
        val sessionId = created.sessionId ?: throw RelayException("伴机会话响应缺少 sessionId")
        val hlsUrl = created.hlsUrl ?: throw RelayException("伴机会话响应缺少 hlsUrl")
        if (!isRelayRequestCurrent(requestId, sessionId))
            throw java.io.InterruptedIOException("伴机会话请求已取消")
        if (created.code == 200 && !newProtocol) return RelayPlayback(sessionId, hlsUrl, label)
        return awaitRelayReady(
            client,
            requestId,
            sessionId,
            hlsUrl,
            label,
            ticket,
            reusedSession = false,
        )
    }

    /**
     * 每秒查询本端会话：排队 120 秒，PREPARING/STARTING 共用 60 秒。
     * 超时只抛专用异常并保留会话；网络错误连续 5 次后进入既有错误面板。
     */
    private fun awaitRelayReady(
        client: RelayClient,
        requestId: String,
        sessionId: String,
        hlsUrl: String,
        qualityLabel: String,
        ticket: Int,
        reusedSession: Boolean,
        active: () -> Boolean = { isRelayRequestCurrent(requestId, sessionId) },
        onWaiting: (String) -> Unit = { waitingText ->
            main.post {
                if (generation == ticket && isRelayRequestCurrent(requestId, sessionId)) {
                    playbackText.text = waitingText
                }
            }
        },
    ): RelayPlayback {
        val policy = RelayWaitPolicy()
        val waitStartedAt = android.os.SystemClock.elapsedRealtime()
        var preparingSince: Long? = null
        var consecutiveNetworkErrors = 0
        while (true) {
            RequestScope.ensureActive()
            if (!active())
                throw java.io.InterruptedIOException("伴机会话请求已取消")
            val result = client.sessionStatus(sessionId)
            RequestScope.ensureActive()
            if (!active())
                throw java.io.InterruptedIOException("伴机会话请求已取消")
            val status = result.status
            if (status == null) {
                when (result.code) {
                    401 -> throw RelaySessionRejectedException(
                        result.error ?: "伴机令牌不匹配，请在播放设置核对令牌",
                    )
                    404, 410 -> throw RelaySessionInvalidatedException("伴机会话已失效，请重新重试")
                    in 500..599, 0 -> {
                        consecutiveNetworkErrors++
                        if (consecutiveNetworkErrors >= 5)
                            throw RelayException("伴机状态查询连续失败，请检查伴机网络后重试")
                    }
                    else -> throw RelayException("伴机会话状态查询失败（HTTP ${result.code}）")
                }
            } else {
                consecutiveNetworkErrors = 0
                if (reusedSession && shouldDiscardReusableWait(result.code, status)) {
                    throw RelaySessionInvalidatedException("原等待会话已结束，将使用新会话重试")
                }
                if (status.phase == RelayPhase.FAILED) {
                    throw RelayException("伴机转码失败：${status.failReason ?: "未知错误"}")
                }
                if (status.phase == RelayPhase.STOPPED) {
                    throw RelayException("伴机会话已停止，请重新重试")
                }
                // ready 是起播的唯一依据；RUNNING 但没有分段时仍继续等待。
                if (status.ready) {
                    return RelayPlayback(
                        sessionId,
                        hlsUrl,
                        qualityLabel,
                        relayBaseOffsetMsOf(status.startOffsetSec),
                    )
                }
                val now = android.os.SystemClock.elapsedRealtime()
                when (status.phase) {
                    RelayPhase.QUEUED -> {
                        if (policy.expired("QUEUED", now - waitStartedAt))
                            throw RelayWaitTimeoutException("伴机排队等待超时，可重试并继续使用已受理的会话")
                    }
                    RelayPhase.PREPARING, RelayPhase.STARTING -> {
                        // 两个阶段之间切换不重新计时，合计准备窗口最多 60 秒。
                        val started = preparingSince ?: now.also { preparingSince = it }
                        if (policy.expired(status.phase.name, now - started))
                            throw RelayWaitTimeoutException("伴机准备或启动超时，可重试并继续使用已有会话进度")
                    }
                    else -> Unit
                }
                val waitingText = relayWaitingText(status)
                onWaiting(waitingText)
            }
            val delayMs =
                if (status == null) minOf(5_000L, 1_000L * consecutiveNetworkErrors) else 1_000L
            try {
                Thread.sleep(delayMs.coerceAtLeast(200L))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("伴机会话等待已取消")
            }
        }
    }

    /** 构造伴机 HLS 媒体源；正式起播与队列预加载共用同一配置。 */
    private fun relayMediaSource(id: String, hlsUrl: String): androidx.media3.exoplayer.source.MediaSource =
        androidx.media3.exoplayer.hls.HlsMediaSource.Factory(
            androidx.media3.datasource.DefaultDataSource.Factory(this),
        )
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(id)
                    .setUri(hlsUrl)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build(),
            )

    /** 把当前播放器切到伴机 HLS（复用既有进度/界面机制）；须在主线程调用。 */
    private fun startRelaySource(
        p: ExoPlayer,
        hlsUrl: String,
        id: String,
        position: Long,
        qualityLabel: String,
    ) {
        p.stop()
        p.clearMediaItems()
        playbackReady = false
        playError = false
        panel = false
        relayWaiting = false
        quality = "伴机转码 $qualityLabel"
        progressBar.visibility = View.VISIBLE
        playbackText.text = "正在由伴机转码…"
        controls.removeAllViews()
        controls.visibility = View.GONE
        val source = relayMediaSource(id, hlsUrl)
        val relativeTarget = relayPlayerPosition(relayBaseOffsetMs, position)
        relayAnchorTargetMs = relativeTarget
        relayAnchorPending = true
        p.setMediaSource(source)
        p.seekTo(relativeTarget)
        p.prepare()
        // 倍速偏好对伴机源同样生效：此前切换伴机后会回落 1 倍速，需手动重按倍速。
        p.setPlaybackSpeed(library.playbackSpeed)
        p.playWhenReady = foreground && requestedAutoplay && !pausedForLifecycle
        flushPendingRelayStop()
    }

    /** 预创建会话仍处于 PREPARING 时继续等待，不重新创建会话。 */
    private fun awaitPreparedRelayReady(
        prepared: NextRelaySession,
        ticket: Int,
    ): RelayPlayback {
        val client = RelayClient(relayHttp, prepared.host, relayStore.token)
        return awaitRelayReady(
            client,
            prepared.requestId,
            prepared.sessionId,
            prepared.hlsUrl,
            prepared.qualityLabel,
            ticket,
            reusedSession = true,
            active = { generation == ticket },
            onWaiting = { waitingText ->
                main.post {
                    if (generation == ticket) playbackText.text = waitingText
                }
            },
        )
    }

    /** 构造伴机播放监听器；初始/预创建伴机起播与直连→伴机队列切换共用。 */
    private fun createRelayListener(p: ExoPlayer, ticket: Int, data: Detail): Player.Listener =
        object : Player.Listener {
            private fun active() =
                player === p &&
                    generation == ticket &&
                    relaySessionId != null &&
                    p.currentMediaItem?.mediaId == data.episodes.getOrNull(episodeIndex)

            private fun anchorRelayStartIfNeeded() {
                // setMediaSource/seekTo 阶段的占位时间轴仍处于 IDLE，不能提前消费锚定；
                // 等 prepare 后真实 HLS 时间轴就绪（BUFFERING/READY）再一次性跳转。
                if (!relayAnchorPending || p.currentTimeline.isEmpty ||
                    p.playbackState == Player.STATE_IDLE
                )
                    return
                relayAnchorPending = false
                p.seekTo(relayAnchorTargetMs)
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (active()) anchorRelayStartIfNeeded()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                val transitionReason =
                    reason in
                        listOf(
                            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                            Player.DISCONTINUITY_REASON_SEEK,
                        )
                if (player === p && generation == ticket && transitionReason) {
                    if (
                        queuedRelay != null &&
                            newPosition.mediaItem?.mediaId == data.episodes.getOrNull(queuedRelayEpisode)
                    ) {
                        advanceQueuedRelayEpisode(
                            oldPosition.positionMs,
                            reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                        )
                    } else if (
                        queuedNext != null &&
                            newPosition.mediaItem?.mediaId == data.episodes.getOrNull(queuedEpisode)
                    ) {
                        if (
                            advanceQueuedDirectFromRelay(
                                oldPosition.positionMs,
                                reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                            )
                        ) {
                            return
                        }
                    }
                }
                if (active()) syncMediaSession()
            }

            override fun onRenderedFirstFrame() {
                if (!active()) return
                if (waitingForFirstFrame) playbackFirstFrame()
                android.util.Log.i(
                    "HongguoTV",
                    "Relay first frame episode=${episodeIndex + 1} session=$relaySessionId",
                )
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (!active()) return
                anchorRelayStartIfNeeded()
                if (state == Player.STATE_READY) {
                    playbackReady = true
                    episodeDuration =
                        relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0))
                    // 伴机源同样记录稳定起点，供下一集预加载判断当前播放已稳定。
                    if (readySince == 0L) readySince = android.os.SystemClock.elapsedRealtime()
                    if (hud.visibility == View.VISIBLE) updatePlaybackText()
                }
                syncMediaSession()
                if (state == Player.STATE_ENDED) {
                    saveProgress(true)
                    if (sleepTimer.episodeEnded()) stopForSleep()
                    else if (
                        foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext &&
                            !sleepStopped &&
                            episodeIndex + 1 < data.episodes.size
                    ) {
                        playEpisode(episodeIndex + 1, automaticNext = true)
                    } else if (foreground && requestedAutoplay && !pausedForLifecycle &&
                        !sleepStopped && library.autoNext && episodeIndex == data.episodes.lastIndex) {
                        finishSeason(data)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!active()) return
                // 伴机解码失败（媒体服务崩溃/解码器异常）：不在原播放器上重试同一源，
                // 释放播放器后从当前位置重建伴机会话，每集最多自动恢复一次，避免重复中断与音画不同步。
                if (error.errorCode in 3000..4999 && !relayFreshRecoveryUsed && relayStore.enabled) {
                    relayFreshRecoveryUsed = true
                    val retryPosition = currentPosition().coerceAtLeast(0)
                    android.util.Log.w(
                        "HongguoTV",
                        "Relay decode failure (${error.errorCode}); rebuilding player at ${formatTime(retryPosition)}",
                    )
                    stopRelaySpeedWatch()
                    releasePlayer(keepPrepared = false)
                    playEpisode(
                        episodeIndex,
                        retryPosition,
                        requestedAutoplay,
                        recovering = true,
                        forceRelay = true,
                    )
                    return
                }
                playerFailure(error)
            }
        }

    /** 伴机会话就绪后的统一起播：绑定监听器、切 HLS、启动性能监测。须在主线程调用。 */
    private fun beginRelayPlayback(
        result: RelayPlayback,
        requestedId: String,
        requestId: String,
        position: Long,
        ticket: Int,
        alreadyRegistered: Boolean,
    ) {
        val data = detail ?: return
        if (generation != ticket || !isRelayRequestCurrent(requestId, result.sessionId)) return
        // 同一请求的状态轮询只返回一次成功；额外回调不得重复 setMediaSource/prepare。
        if (relaySourceStartedRequest == requestId) return
        relaySourceStartedRequest = requestId
        relayWaiting = false
        // 成功以服务端返回的实际 ID 为准；老伴机 200 的 ID 可能与预生成意图不同。
        if (!alreadyRegistered) registerCreatedRelaySession(requestId, result.sessionId, relayStore.host)
        reusableRelayWait = null
        relayReuseForFailure = null
        relayBaseOffsetMs = result.baseOffsetMs
        relayCurrentHlsUrl = result.hlsUrl
        relayCurrentQualityLabel = result.qualityLabel
        relayCurrentStartPosition = position
        relayCurrentCompleted = false
        // 正式路径监听器可能仍挂着（硬解失败路径），换上伴机专用监听避免双重处理。
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        val p = ensurePlayer()
        val relayListener = createRelayListener(p, ticket, data)
        playerListener = relayListener
        p.addListener(relayListener)
        startRelaySource(p, result.hlsUrl, requestedId, position, result.qualityLabel)
        startRelaySpeedWatch(ticket)
        android.util.Log.i(
            "HongguoTV",
            "Relay playback started episode=${episodeIndex + 1} position=$position quality=${result.qualityLabel}",
        )
    }

    /** 接管下一集预创建会话：READY 直接起播，PREPARING 继续等待；失败回退现有伴机兜底。 */
    private fun startPreparedRelayPlayback(
        prepared: NextRelaySession,
        position: Long,
        autoplay: Boolean,
    ) {
        val ticket = generation
        val requestedId = prepared.episodeId
        if (prepared.state == NextRelayState.READY) {
            relayAttempted = true
            relayWaiting = false
            beginRelayPlayback(
                RelayPlayback(
                    prepared.sessionId,
                    prepared.hlsUrl,
                    prepared.qualityLabel,
                    baseOffsetMs = prepared.baseOffsetMs,
                ),
                requestedId,
                prepared.requestId,
                position,
                ticket,
                alreadyRegistered = true,
            )
            return
        }
        relayWaiting = true
        playbackText.text = "正在准备下一集伴机转码…"
        progressBar.visibility = View.VISIBLE
        work(
            { awaitPreparedRelayReady(prepared, ticket) },
            { result ->
                if (generation != ticket || !isRelayRequestCurrent(prepared.requestId, result.sessionId)) return@work
                relayAttempted = true
                relayWaiting = false
                beginRelayPlayback(
                    result,
                    requestedId,
                    prepared.requestId,
                    position,
                    ticket,
                    alreadyRegistered = true,
                )
            },
            { problem ->
                if (generation != ticket) return@work
                relayWaiting = false
                relayReuseForFailure = null
                reusableRelayWait = null
                if (problem is RelaySessionInvalidatedException ||
                    problem is RelaySessionRejectedException
                ) {
                    clearRelayRequest()
                } else {
                    relayStopAsync()
                }
                flushPendingRelayStop()
                if (!relayAttempted) {
                    relayAttempted = true
                    attemptRelayPlayback(position, autoplay)
                } else {
                    playerFailure(problem)
                }
            },
        )
    }

    /** 伴机兜底入口（playerFailure 面板前调用）：起会话成功则切 HLS，失败回落错误面板。 */
    private fun attemptRelayPlayback(position: Long, autoplay: Boolean) {
        val data = detail
        if (data == null) {
            playerFailure(RelayException("伴机不可用"))
            return
        }
        relayWaiting = true
        playbackText.text = "正在由伴机转码…"
        progressBar.visibility = View.VISIBLE
        val requestedId = data.episodes[episodeIndex]
        val ticket = generation
        val requestId = newRelaySessionId()
        // 只有本轮 playEpisode 从超时记录中取出的资格可复用；实际播放失败后的普通重建已清空它。
        val reuse = relayReuseForFailure?.takeIf {
            it.episodeId == requestedId && it.maxQuality == library.maxQuality
        }
        relayReuseForFailure = null
        if (reuse != null) adoptRelayReuse(reuse) else relayStopAsync()
        synchronized(relaySessionLock) {
            relayRequestId = requestId
            if (reuse == null) {
                relaySessionId = null
                relaySessionHost = null
            }
        }
        work(
            { relayOpen(requestedId, requestId, reuse, ticket, position) },
            { result ->
                beginRelayPlayback(
                    result,
                    requestedId,
                    requestId,
                    position,
                    ticket,
                    alreadyRegistered = false,
                )
            },
            { problem ->
                if (generation != ticket || !isRelayRequestCurrent(requestId)) return@work
                relayWaiting = false
                if (problem is RelayWaitTimeoutException) {
                    // 超时不是播放失败：保留 ID，不发 DELETE；同集同档位的手动/自动重试可继续等待。
                    val sessionId = relaySessionId
                    if (!sessionId.isNullOrBlank()) {
                        reusableRelayWait = ReusableRelayWait(requestedId, library.maxQuality, sessionId)
                    }
                } else {
                    reusableRelayWait = null
                    relayReuseForFailure = null
                    if (problem is RelaySessionRejectedException ||
                        problem is RelaySessionInvalidatedException
                    ) {
                        // 409 可能是其他内容/占用会话，404/410 也已不可停止；只清除本端意图。
                        clearRelayRequest()
                    } else {
                        // 其他创建/状态失败按生命周期清理当前 ID，停止失败由队列保留重试。
                        relayStopAsync()
                    }
                }
                // 伴机失败：回落既有错误面板（relayAttempted 已置位，不会循环重试伴机）。
                playerFailure(problem)
            },
        )
    }

    /** 主线程登记复用 ID；后台轮询和播放器回调据此校验同一轮意图。 */
    private fun adoptRelayReuse(reuse: ReusableRelayWait) {
        synchronized(relaySessionLock) {
            // 使上一轮创建/轮询立即失效；真正发起兜底时再设置本轮 requestId。
            relayRequestId = null
            relaySessionId = reuse.sessionId
            relaySessionHost = relayStore.host
        }
    }

    /** 直接播放成功后放弃复用资格；当前 ID 必须删除，不能把后台转码任务留到空闲回收。 */
    private fun discardUnusedRelayReuse() {
        val unused = relayReuseForFailure ?: return
        relayReuseForFailure = null
        reusableRelayWait = null
        relayStopAsync()
    }

    /** 停止并丢弃下一集预创建槽中的会话；无会话或空 ID 时忽略。 */
    private fun stopNextRelayEntry(entry: NextRelaySession?) {
        if (entry == null) return
        enqueueRelayStop(entry.host, entry.sessionId)
    }

    private fun flushPendingRelayStop() {
        val pending = pendingRelayStopAfterSwitch ?: return
        pendingRelayStopAfterSwitch = null
        enqueueRelayStop(pending.first, pending.second)
    }

    /** 把下一集预创建会话接管为当前播放会话；返回需要在切换后停止的旧会话。 */
    private fun adoptPreparedRelay(prepared: NextRelaySession): Pair<String, String>? =
        synchronized(relaySessionLock) {
            val old =
                relaySessionId?.takeIf(String::isNotBlank)?.let { id ->
                    (relaySessionHost ?: relayStore.host) to id
                }
            relayRequestId = prepared.requestId
            relaySessionId = prepared.sessionId
            relaySessionHost = prepared.host
            old
        }

    /** 将指定 endpoint+id 放入可靠删除队列；失败记录由队列保留并可在下次播放时重试。 */
    private fun enqueueRelayStop(host: String, sessionId: String) {
        if (host.isBlank() || sessionId.isBlank()) return
        relayStopQueue.enqueue(host, sessionId)
    }

    /** 仅摘除本端请求和会话引用，不发送 DELETE；用于服务端明确拒绝或已失效的 ID。 */
    private fun clearRelayRequest() {
        synchronized(relaySessionLock) {
            relayRequestId = null
            relaySessionId = null
            relaySessionHost = null
        }
    }

    /** 结束当前伴机会话：先在锁内摘除意图和 ID，再异步删除，避免误删下一轮新会话。 */
    private fun relayStopAsync() {
        val (sessionId, host) =
            synchronized(relaySessionLock) {
                val current = relaySessionId to relaySessionHost
                relayRequestId = null
                relaySessionId = null
                relaySessionHost = null
                current
            }
        // 老伴机 200 前没有实际会话 ID，不能把本地随机 requestId 当成服务端 ID 发 DELETE。
        val id = sessionId ?: return
        val stopHost = host ?: relayStore.host
        enqueueRelayStop(stopHost, id)
    }

    /** 下一集伴机正在预创建、会话槽已有准备结果或已入队时，不累计速度警告。 */
    private fun relayNextPreparingForWarning(): Boolean {
        val data = detail
        val nextFresh =
            if (data != null && episodeIndex < data.episodes.lastIndex) {
                val nextId = data.episodes[episodeIndex + 1]
                nextRelaySlot.peekFresh(nextId, library.maxQuality) != null
            } else {
                false
            }
        return shouldSuppressRelaySpeedWarning(
            prefetchActive = relayPrefetchActiveKey.isNotBlank(),
            slotFresh = nextFresh,
            queuedRelay = queuedRelay != null,
        )
    }

    /** 轻量性能监控：每 10 秒只查询当前会话速度，连续两次低于当前倍速才提示一次。 */
    private fun startRelaySpeedWatch(ticket: Int) {
        stopRelaySpeedWatch()
        val poll =
            object : Runnable {
                override fun run() {
                    val sessionId = relaySessionId ?: return
                    if (generation != ticket) return
                    val host = relaySessionHost ?: relayStore.host
                    Thread {
                            val status =
                                runCatching {
                                        RelayClient(relayHttp, host, relayStore.token)
                                            .sessionStatus(sessionId)
                                            .status
                                            ?.takeIf {
                                                it.phase == RelayPhase.RUNNING ||
                                                    it.phase == RelayPhase.COMPLETED
                                            }
                                    }
                                    .getOrNull()
                            main.post {
                                if (generation != ticket || relaySessionId != sessionId) return@post
                                if (status != null) {
                                    relayCurrentCompleted = status.phase == RelayPhase.COMPLETED
                                }
                                if (relayNextPreparingForWarning()) {
                                    relaySlowCount = 0
                                    main.postDelayed(this, 10_000)
                                    return@post
                                }
                                // 计数包含本次采样：第一次低速由 0→1，第二次由 1→2 时提示。
                                val low = status?.let {
                                    relaySpeedWarning(
                                        it.speed.toFloat(),
                                        library.playbackSpeed,
                                        relaySlowCount + 1,
                                    )
                                } == true
                                if (low) {
                                    relaySlowCount++
                                    if (relaySlowCount >= 2 && !relaySlowHintShown) {
                                        relaySlowHintShown = true
                                        playbackText.text = "转码速度低于当前倍速，可能频繁缓冲"
                                        // HUD 可能已自动隐藏或被下一秒状态刷新，Toast 确保警告实际可见。
                                        Toast.makeText(
                                            this@MainActivity,
                                            "转码速度低于当前倍速，可能频繁缓冲",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                } else {
                                    // 网络失败或状态不可用也打断“连续低速”计数。
                                    relaySlowCount = 0
                                }
                                main.postDelayed(this, 10_000)
                            }
                        }.apply { isDaemon = true }.start()
                }
            }
        relaySpeedWatch = poll
        main.postDelayed(poll, 8_000)
    }

    private fun stopRelaySpeedWatch() {
        relaySpeedWatch?.let { main.removeCallbacks(it) }
        relaySpeedWatch = null
        relaySlowCount = 0
    }

    /** 伴机设置：开关 + 局域网地址 + 连接测试。 */
    private fun showRelaySettings(anchor: TextView) {
        if (relayDialog != null) return
        val container =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(16), dp(24), 0)
            }
        val toggle =
            Switch(this).apply {
                isChecked = relayStore.enabled
                text = "启用伴机代解码（仅 bytevc2 兜底）"
            }
        val hostInput =
            EditText(this).apply {
                hint = "伴机地址，如 192.168.1.100:46521"
                setText(relayStore.host)
                setSingleLine(true)
            }
        val tokenInput =
            EditText(this).apply {
                hint = "伴机令牌（伴机电脑启动日志可查）"
                setText(relayStore.token)
                setSingleLine(true)
            }
        container.addView(toggle)
        container.addView(hostInput)
        container.addView(tokenInput)
        val searchStatus =
            TextView(this).apply {
                setTextColor(muted)
                textSize = 13f
                setPadding(0, dp(6), 0, 0)
            }
        val toolsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val searchButton = Button(this).apply { text = "搜索伴机" }
        val qrButton = Button(this).apply { text = "扫码输入" }
        searchButton.setOnClickListener {
            it.isEnabled = false
            searchStatus.text = "正在搜索局域网伴机（约 5 秒）…"
            val started =
                RelayDiscovery.discover(this@MainActivity, 5_000) { hosts ->
                    searchButton.isEnabled = true
                    when {
                        hosts.isEmpty() ->
                            searchStatus.text = "未发现伴机：请确认其电脑已启动伴机，或改用扫码/手动输入"
                        hosts.size == 1 -> {
                            hostInput.setText(hosts.first())
                            searchStatus.text = "已找到伴机 ${hosts.first()}"
                        }
                        else -> {
                            searchStatus.text = "发现 ${hosts.size} 台伴机，请选择"
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("发现多台伴机")
                                .setItems(hosts.toTypedArray()) { _, picked ->
                                    hostInput.setText(hosts[picked])
                                    searchStatus.text = "已选用 ${hosts[picked]}"
                                }
                                .show()
                        }
                    }
                }
            if (!started) {
                searchButton.isEnabled = true
                searchStatus.text = "此设备不支持自动发现，请改用扫码或手动输入"
            }
        }
        qrButton.setOnClickListener {
            tvTools.phoneInput(
                anchor,
                inputTitle = "手机输入伴机地址",
                pageTitle = "在电视上输入",
                pagePrompt = "输入伴机的局域网地址与令牌；电视上已填写的项可留空（示例 192.168.1.100:46521）。",
                inputPlaceholder =
                    hostInput.text.toString().trim().takeIf { it.isNotEmpty() }
                        ?.let { "留空沿用电视地址 $it" } ?: "伴机地址",
                extraFieldLabel = "伴机令牌",
                extraFieldPlaceholder =
                    if (tokenInput.text.toString().isNotBlank()) "留空沿用电视令牌"
                    else "8 位，伴机电脑启动日志可查",
            ) { host, token ->
                // 手机页留空字段沿用电视上已填内容：搜索到地址后只补令牌也能提交。
                val resolved =
                    resolveRelaySettingsInput(
                        host,
                        token,
                        hostInput.text.toString(),
                        tokenInput.text.toString(),
                    )
                when {
                    resolved == null ->
                        Toast.makeText(this@MainActivity, "无法确定伴机地址，请检查手机输入或地址栏", Toast.LENGTH_SHORT).show()
                    resolved.token.isBlank() ->
                        Toast.makeText(this@MainActivity, "令牌不能为空（伴机电脑启动日志可查）", Toast.LENGTH_SHORT).show()
                    else -> {
                        hostInput.setText(resolved.host)
                        tokenInput.setText(resolved.token)
                        searchStatus.text = "已填入 ${resolved.host}"
                    }
                }
            }
        }
        toolsRow.addView(searchButton, LinearLayout.LayoutParams(0, -2, 1f))
        toolsRow.addView(qrButton, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(toolsRow, LinearLayout.LayoutParams(-1, -2))
        container.addView(searchStatus)
        val dialog =
            AlertDialog.Builder(this)
                .setTitle("伴机代解码")
                .setView(container)
                .setPositiveButton("保存", null)
                .setNeutralButton("测试连接", null)
                .setNegativeButton("取消", null)
                .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (toggle.isChecked && (normalized == null || tokenInput.text.toString().isBlank())) {
                    val reason = if (normalized == null) "地址格式不对（示例 192.168.1.100:46521）" else "启用伴机需填写令牌（见伴机电脑启动日志）"
                    Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                relayStore.enabled = toggle.isChecked
                if (normalized != null) relayStore.host = normalized
                relayStore.token = tokenInput.text.toString().trim()
                relayDialog?.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val normalized = RelayClient.normalizeHost(hostInput.text.toString())
                if (normalized == null) {
                    Toast.makeText(this, "地址格式不对（示例 192.168.1.100:46521）", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                Toast.makeText(this, "正在连接 $normalized …", Toast.LENGTH_SHORT).show()
                val token = tokenInput.text.toString().trim()
                Thread {
                    val health = RelayClient(relayHttp, normalized, token).health()
                    val message =
                        when {
                            health == null -> "伴机不可达，请确认其电脑已启动伴机"
                            !health.optBoolean("ffmpegOk", false) -> "已连接，但伴机缺少 VVC 解码器（需 ffmpeg 7+）"
                            else -> "连接成功：果映伴机 ${health.optString("version")}"
                        }
                    runOnUiThread {
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        dialog.setOnDismissListener {
            relayDialog = null
            if (anchor.isAttachedToWindow) anchor.requestFocus()
        }
        relayDialog = dialog
        dialog.show()
    }

    private fun playerFailure(problem: Throwable) {
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        flushPendingRelayStop()
        // 已稳定出画面后的新故障开启新的快速恢复窗口，不能沿用几分钟前的启动截止时间。
        if (!waitingForFirstFrame && !playError) {
            playbackPreparationUntil = android.os.SystemClock.elapsedRealtime() + 20_000
            allowSlowRecovery = false
            recovery.reset()
        }
        lastPlaybackFailure = playbackFailureSummary(problem, DecoderMode.read(decoderPrefs))
        lastPlaybackDetail = diagnosticDetail(problem)
        retryPosition = currentPosition().coerceAtLeast(0)
        retryAutoplay = requestedAutoplay && !sleepStopped
        saveProgress()
        cancelRecovery()
        cancelPrefetch()
        // 确定性失败（本集无任何可解码档，bytevc2 锁定集）：重试与降档都只会得到同一结果，
        // 不再进入自动恢复预算，不给降档按钮；手动重试保留（供给可能随服务端转码翻转）。
        val noPlayableQuality =
            generateSequence(problem) { it.cause }.take(8).any { it is NoPlayableQualityException }
        // The device claimed support it doesn't have (MediaCodecList over-reporting): learn the
        // runtime verdict and retry one tier lower automatically instead of surfacing the panel.
        if (
            !noPlayableQuality &&
                problem is PlaybackException &&
                problem.errorCode in
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException
                            .ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        ) {
            val track = currentTrack
            val rendition = currentRendition
            when {
                track != null ->
                    CodecCapabilities.learnFailure(track.fourcc, track.width, track.height, playerDecoderMode)
                rendition != null ->
                    CodecCapabilities.learnFailure(
                        rendition.codec,
                        rendition.width,
                        rendition.height,
                        playerDecoderMode,
                    )
            }
            if (shouldAutoDowngrade(autoDowngrades, 2, currentTiers, attemptedQuality)) {
                autoDowngrades++
                android.util.Log.w(
                    "HongguoTV",
                    "Auto downgrading after decoder failure (attempt $autoDowngrades, was ${attemptedQuality}P)",
                )
                playEpisode(episodeIndex, retryPosition, retryAutoplay, autoDowngrade = true)
                return
            }
        }
        // 伴机兜底：bytevc2 锁定集（阶梯耗尽）或硬解失败时，面板展示前先试一次局域网伴机
        // 转码；成功则把当前播放器切到伴机 HLS，失败原样落入下方错误面板，行为向后兼容。
        val relayEligible =
            noPlayableQuality ||
                (problem is PlaybackException && problem.errorCode in 3000..4999)
        if (!relayAttempted && relayStore.enabled && relayEligible) {
            relayAttempted = true
            attemptRelayPlayback(retryPosition, retryAutoplay)
            return
        }
        // 本轮不会进入伴机兜底：直接播放已经失败，超时复用资格必须作废并正常删除。
        if (relayReuseForFailure != null) {
            relayReuseForFailure = null
            reusableRelayWait = null
            relayStopAsync()
        }
        playError = true
        player?.pause()
        progressBar.visibility = View.GONE
        hud.visibility = View.VISIBLE
        controls.removeAllViews()
        controls.visibility = View.VISIBLE
        panel = true
        val decoding = problem is PlaybackException && problem.errorCode in 3000..4999
        val retryable =
            if (problem is PlaybackException)
                problem.errorCode in 2000..2999 ||
                    problem.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
            else problem is java.io.IOException && !noPlayableQuality
        // 按钮直接指向阶梯里真实存在的更低档：没有就明说，不再让用户循环点一个必然重放
        // 同一流（如本集仅剩电视解不了的 1080P）的按钮。
        val lowerTier =
            if (noPlayableQuality) null else nextLowerQuality(attemptedQuality, currentTiers)
        playbackText.text =
            when {
                noPlayableQuality -> lastPlaybackFailure
                decoding && lowerTier != null -> "电视无法解码当前视频，可尝试更低清晰度。"
                decoding -> "电视无法解码当前视频，本集没有更低清晰度可用。"
                else -> "$lastPlaybackFailure · 可手动重试"
            } + diagnosticSuffix()
        val actions = row()
        controls.addView(actions)
        val retryButton = addButton(actions, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        if (recovery.attempts == 0) retryButton.requestFocus()
        if (noPlayableQuality) {
            // 强制硬解下没有可用档位时，就地给出改解码方式的入口，省得回设置页找。
            addButton(actions, "改解码方式") {
                val modes = DecoderMode.entries
                tvTools.choose(
                    "解码方式",
                    modes.map { it.label },
                    actions,
                    { index ->
                        val picked = modes.getOrElse(index) { DecoderMode.AUTO }
                        DecoderMode.write(decoderPrefs, picked)
                        playEpisode(episodeIndex, retryPosition, retryAutoplay)
                    },
                    selected = modes.indexOf(DecoderMode.read(decoderPrefs)),
                )
            }
        }
        lowerTier?.let { lower ->
            addButton(actions, "尝试 ${lower}P") {
                library.maxQuality = lower
                playEpisode(episodeIndex, retryPosition, retryAutoplay)
            }
        }
        addButton(actions, "返回选集") { returnToDetail(true) }
        if (retryable && !sleepStopped) {
            recoveryAction = addButton(controls, "停止自动重试") {
                if (autoRecovery) {
                    cancelRecovery()
                    playbackText.text = "$lastPlaybackFailure\n自动恢复已停止，观看位置已保留。" + diagnosticSuffix()
                    recoveryAction?.text = "继续等待恢复"
                } else {
                    allowSlowRecovery = true
                    autoRecovery = true
                    recoveryAction?.text = "停止自动重试"
                    scheduleRecovery()
                }
            }
            autoRecovery = true
            scheduleRecovery()
        }
        android.util.Log.w(
            "HongguoTV",
            "Playback failure: ${problem.javaClass.simpleName}; reason=$lastPlaybackFailure" +
                (if (problem is PlaybackException) " code=${problem.errorCodeName}" else ""),
        )
    }

    private fun hidePlaybackOverlay() {
        main.removeCallbacks(hideHud)
        if (waitingForFirstFrame && !playError && !hideAutoplayOverlay) {
            hud.visibility = View.VISIBLE
            return
        }
        panel = false
        controls.visibility = View.GONE
        controls.clearFocus()
        hud.visibility = View.GONE
        updateClock()
    }

    // 只有真正输出首帧才清除恢复原因，READY 不代表屏幕已经出画面。
    private fun playbackFirstFrame() {
        main.removeCallbacks(showAutoNextHint)
        if (autoNextPreparingHint) {
            autoNextPreparingHint = false
            hideAutoplayOverlay = true
        }
        waitingForFirstFrame = false
        recoveryDisplayActive = false
        allowSlowRecovery = false
        controls.removeAllViews()
        controls.visibility = View.GONE
        panel = false
        if (autoRecoveredPlay) {
            autoRecoveredPlay = false
            Toast.makeText(this, "已恢复播放", Toast.LENGTH_SHORT).show()
        }
        if (hideAutoplayOverlay) {
            hideAutoplayOverlay = false
            hidePlaybackOverlay()
        } else showHud()
    }

    private fun stopPreparingPlayback() {
        invalidatePage()
        cancelRecovery()
        player?.stop()
        video?.close()
        video = null
        waitingForFirstFrame = false
        recoveryDisplayActive = false
        playError = true
        progressBar.visibility = View.GONE
        playbackText.text = "$lastPlaybackFailure\n恢复已取消，观看位置已保留。" + diagnosticSuffix()
        controls.removeAllViews()
        addButton(controls, "立即重试") { playEpisode(episodeIndex, retryPosition, retryAutoplay) }
        addButton(controls, "返回选集") { returnToDetail(true) }
    }

    private fun updateClock() {
        playbackClock?.visibility = if (screen == "player" && library.clockMode != 0 &&
            (library.clockMode == 2 || hud.visibility == View.VISIBLE)) View.VISIBLE else View.GONE
    }

    private fun showHud() {
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        if (screen != "player") return
        hideAutoplayOverlay = false
        hud.visibility = View.VISIBLE
        updateClock()
        updatePlaybackText()
        main.removeCallbacks(hideHud)
        if (player?.isPlaying == true) main.postDelayed(hideHud, if (panel) 8000 else 4500)
    }

    private fun updatePlaybackText() {
        transportPlay?.text = if (player?.playWhenReady == true) "暂停" else "播放"
        sleepButton?.text = "定时 ${sleepTimer.label()}"
        if (screen != "player" || playError) return
        // 伴机状态文案由轮询线程投递；不能让每秒 tick 的通用准备文案把它覆盖。
        if (relayWaiting) return
        if (waitingForFirstFrame && !sleepStopped) {
            playbackText.text = if (!requestedAutoplay && playbackReady)
                (if (recoveryDisplayActive) "$lastPlaybackFailure\n" else "") + "已准备好 · 保持暂停，按播放开始"
                else preparingPlaybackText(recoveryDisplayActive, lastPlaybackFailure, video != null) +
                    (if (recoveryDisplayActive) diagnosticSuffix() else "")
            return
        }
        if (sleepStopped) {
            playbackText.text = "定时停止已生效 · 观看位置已保存 · 按播放可继续"
            return
        }
        if (!playbackReady) {
            playbackText.text =
                (if (!requestedAutoplay) "准备后保持暂停 · " else "") +
                    if (video == null) "正在获取播放地址…" else "正在缓冲…"
            return
        }
        val p = player ?: return
        val duration = relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0))
        val position = pendingSeek ?: relayEpisodePosition(relayBaseOffsetMs, p.currentPosition)
        val state =
            when {
                android.os.SystemClock.uptimeMillis() < seekFeedbackUntil -> seekFeedback
                p.playbackState == Player.STATE_BUFFERING -> "缓冲中"
                p.playbackState == Player.STATE_ENDED -> "本集已结束"
                !p.playWhenReady -> "已暂停"
                else -> "正在播放"
            }
        playbackText.text =
            "$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  ${PlaybackSpeed.label(p.playbackParameters.speed)}" +
                (if (sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")
        progressBar.progress =
            if (duration > 0) (position * 1000 / duration).toInt().coerceIn(0, 1000) else 0
    }

    private fun requestPlayback(play: Boolean) {
        requestedAutoplay = play
        pausedForLifecycle = !play
        if (play) sleepStopped = false
        if (!play) {
            player?.pause()
            retryAutoplay = false
            saveProgress()
        } else if (playError) {
            playEpisode(episodeIndex, retryPosition, true)
            return
        } else if (episodePanel == null) {
            if (player?.playbackState == Player.STATE_ENDED) player?.seekTo(0)
            player?.play()
        }
        if (!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud()
        updatePlaybackText()
        syncMediaSession()
        if (panel && episodePanel == null) showPanel()
    }

    private fun togglePlayback() =
        requestPlayback(
            !(if (playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay)
        )

    private fun seekTo(position: Long) {
        val p = player ?: return
        if (!playbackReady || p.duration <= 0) return
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        val relative = relayPlayerPosition(relayBaseOffsetMs, position)
        p.seekTo(relative.coerceIn(0, (p.duration - 500).coerceAtLeast(0)))
        updatePlaybackText()
        syncMediaSession()
        showHud()
    }

    private fun skipEpisode(direction: Int) {
        if (!foreground || screen != "player") return
        val count = detail?.episodes?.size ?: return
        val target = episodeIndex + direction
        if (target in 0 until count) playEpisode(target)
    }

    private fun syncMediaSession() {
        if (!foreground || screen != "player") {
            mediaSession.deactivate()
            return
        }
        val data = detail ?: return
        val p = player
        val state =
            when {
                playError -> android.media.session.PlaybackState.STATE_ERROR
                sleepStopped || !requestedAutoplay || (p != null && !p.playWhenReady) ->
                    android.media.session.PlaybackState.STATE_PAUSED
                p == null || !playbackReady || p.playbackState == Player.STATE_BUFFERING ->
                    android.media.session.PlaybackState.STATE_BUFFERING
                p.playbackState == Player.STATE_ENDED ->
                    android.media.session.PlaybackState.STATE_STOPPED
                p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
                else -> android.media.session.PlaybackState.STATE_PAUSED
            }
        mediaSession.update(
            data.series.title,
            episodeIndex,
            relayEpisodePosition(relayBaseOffsetMs, p?.duration?.coerceAtLeast(0) ?: 0),
            currentPosition(),
            library.playbackSpeed,
            state,
            episodeIndex > 0,
            episodeIndex < data.episodes.lastIndex,
        )
    }

    private fun stopForSleep() {
        cancelNextSeason()
        sleepStopped = true
        requestedAutoplay = false
        retryAutoplay = false
        pausedForLifecycle = true
        cancelRecovery()
        cancelPrefetch()
        player?.pause()
        saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text = "定时停止已生效 · 观看位置已保存 · 按播放可继续"
        showHud()
        if (!playError && episodePanel == null) showPanel()
        syncMediaSession()
        Toast.makeText(this, "定时停止已生效", Toast.LENGTH_LONG).show()
    }

    private fun showSleepPicker(anchor: TextView) {
        val labels =
            listOf("关闭定时停止", "15 分钟后", "30 分钟后", "60 分钟后", "90 分钟后", "本集播完", "再播完 3 集", "再播完 5 集")
        tvTools.choose(
            "定时停止 · ${sleepTimer.label()}",
            labels,
            anchor,
            { choice ->
                when (choice) {
                    0 -> sleepTimer.cancel()
                    in 1..4 -> sleepTimer.afterMinutes(listOf(15, 30, 60, 90)[choice - 1])
                    else -> sleepTimer.afterEpisodes(listOf(1, 3, 5)[choice - 5])
                }
                if (sleepTimer.episodesLeft == 1) cancelPrefetch()
                if (anchor.tag != "playback-settings") anchor.text = "定时 ${sleepTimer.label()}"
                updatePlaybackText()
                showHud()
            },
        )
    }

    private fun frameResizeMode() =
        when (library.frameMode) {
            VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
        }

    private fun showFramePicker(anchor: TextView, inPlayer: Boolean) {
        tvTools.choose(
            "全局画面模式",
            listOf("完整画面 · 保留比例与全部内容", "等比铺满 · 会裁掉部分画面与字幕", "拉伸铺满 · 画面比例会改变"),
            anchor,
            { index ->
                library.frameMode = VideoFrameMode.entries[index]
                playerView?.resizeMode = frameResizeMode()
                if (anchor.tag != "playback-settings")
                    anchor.text = (if (inPlayer) "画面 " else "画面模式  ·  ") + library.frameMode.label
            },
            selected = library.frameMode.ordinal,
        )
    }

    private fun seek(direction: Int, repeat: Int) {
        val p = player ?: return
        if (!playbackReady) return
        val duration = relayEpisodePosition(relayBaseOffsetMs, p.duration)
        if (duration <= 0) return
        val step = SeekSteps.millis(seekSeconds, repeat)
        val basePosition = pendingSeek ?: relayEpisodePosition(relayBaseOffsetMs, p.currentPosition)
        pendingSeek =
            (basePosition + direction * step).coerceIn(
                0,
                (duration - 500).coerceAtLeast(0),
            )
        main.removeCallbacks(seekRunnable)
        seekFeedback = SeekSteps.feedback(pendingSeek!! - relayEpisodePosition(relayBaseOffsetMs, p.currentPosition))
        seekFeedbackUntil = android.os.SystemClock.uptimeMillis() + 1000
        main.postDelayed(seekRunnable, 250)
        updatePlaybackText()
        showHud()
    }

    private fun showPanel() {
        seasonBanner?.visibility = View.GONE
        if (playError) return
        panel = true
        showHud()
        controls.visibility = View.VISIBLE
        controls.removeAllViews()

        val transport = row()
        controls.addView(transport)
        val play =
            addButton(transport, if (player?.playWhenReady == true) "暂停" else "播放") {
                    togglePlayback()
                }
                .also { transportPlay = it }
        val previous = addButton(transport, "上一集") { if (episodeIndex > 0) playEpisode(episodeIndex - 1) }
            .apply {
                isEnabled = episodeIndex > 0
                isFocusable = episodeIndex > 0
                alpha = if (episodeIndex > 0) 1f else .4f
            }
        val next = addButton(transport, "下一集") {
                if (episodeIndex < (detail?.episodes?.lastIndex ?: 0)) playEpisode(episodeIndex + 1)
            }
            .apply {
                val enabled = episodeIndex < (detail?.episodes?.lastIndex ?: 0)
                isEnabled = enabled
                isFocusable = enabled
                alpha = if (enabled) 1f else .4f
            }
        lateinit var episodes: TextView
        episodes = addButton(transport, "选集") { showEpisodePanel(episodes) }
        val options = row().apply { setPadding(0, dp(6), 0, 0) }
        controls.addView(options)
        lateinit var commentsButton: TextView
        commentsButton = addButton(options, "评论") { social.showComments(commentsButton) }
        lateinit var danmakuButton: TextView
        danmakuButton = addButton(options, "弹幕设置") { social.settings(danmakuButton) }
        lateinit var more: TextView
        more =
            addButton(options, "播放设置") {
                    tvTools.choose(
                        "播放设置",
                        listOf(
                            decoderStatusLine(),
                            "倍速 ${PlaybackSpeed.label(library.playbackSpeed)}",
                            "清晰度 ${library.maxQuality}P",
                            "画面 ${library.frameMode.label}",
                            "解码 ${DecoderMode.read(decoderPrefs).label}",
                            "定时 ${sleepTimer.label()}",
                            "伴机代解码 ${if (relayStore.enabled) "开" else "关"}",
                            "从头播放",
                            "重置设备能力记录",
                        ),
                        more,
                        { choice ->
                            main.post {
                                if (screen == "player" && more.isAttachedToWindow)
                                    when (choice) {
                                        0 -> {} // 只读状态行，不响应
                                        1 -> showSpeedPicker(more)
                                        2 -> showQualityPicker(more, true)
                                        3 -> showFramePicker(more, true)
                                        4 -> {
                                            // 选择列表 + 立即按新模式重建播放器（保留当前播放位置）。
                                            val modes = DecoderMode.entries
                                            tvTools.choose(
                                                "解码方式",
                                                modes.map { it.label },
                                                more,
                                                { index ->
                                                    val picked = modes.getOrElse(index) { DecoderMode.AUTO }
                                                    DecoderMode.write(decoderPrefs, picked)
                                                    val position = currentPosition()
                                                    val playing = player?.playWhenReady ?: requestedAutoplay
                                                    val episode = episodeIndex
                                                    // 重建会释放播放器并关闭当前弹窗，放到弹窗回调之后执行，
                                                    // 避免在 choose 的回调栈里重入关闭自身。
                                                    main.post {
                                                        if (!isFinishing && currentFocus != null)
                                                            playbackText.text = "解码方式：${picked.label}，正在重建播放器…"
                                                        releasePlayer(keepPrepared = true)
                                                        playEpisode(episode, position, playing)
                                                    }
                                                },
                                                selected = modes.indexOf(DecoderMode.read(decoderPrefs)),
                                            )
                                        }
                                        5 -> showSleepPicker(more)
                                        6 -> showRelaySettings(more)
                                        7 -> {
                                            seekTo(0)
                                            hidePanel()
                                        }
                                        8 -> {
                                            val count = CodecCapabilities.learnedCount()
                                            CodecCapabilities.resetLearned()
                                            android.util.Log.i(
                                                "HongguoTV",
                                                "Decoder capability lessons reset ($count entries)",
                                            )
                                            playbackText.text =
                                                if (count > 0) "已清除 $count 条设备能力记录，重新按解码器实际能力选流"
                                                else "暂无设备能力记录"
                                        }
                                    }
                            }
                        },
                    )
                }
                .apply { tag = "playback-settings" }
        // 横向跳过不可用的上下集按钮，纵向在两排操作之间切换。
        val transportButtons = listOf(play, previous, next, episodes).filter { it.isEnabled }
        val optionButtons = listOf(commentsButton, danmakuButton, more)
        for (buttons in listOf(transportButtons, optionButtons)) {
            buttons.forEachIndexed { index, button ->
                button.nextFocusLeftId = buttons.getOrNull(index - 1)?.id ?: button.id
                button.nextFocusRightId = buttons.getOrNull(index + 1)?.id ?: button.id
            }
        }
        play.nextFocusDownId = commentsButton.id
        previous.nextFocusDownId = commentsButton.id
        next.nextFocusDownId = danmakuButton.id
        episodes.nextFocusDownId = more.id
        commentsButton.nextFocusUpId = play.id
        danmakuButton.nextFocusUpId = if (next.isEnabled) next.id else episodes.id
        more.nextFocusUpId = episodes.id
        if (nextSeasonWork != null) addButton(controls, "取消本次跨季连播") {
            seasonSuppressed = true
            cancelNextSeason()
            showPanel()
        }
        play.requestFocus()
        showHud()
    }

    private fun showSpeedPicker(anchor: TextView, inPlayer: Boolean = true) {
        val speeds = PlaybackSpeed.options
        tvTools.choose("全局默认倍速", speeds.map(PlaybackSpeed::label), anchor, { index ->
            library.playbackSpeed = speeds[index]
            if (inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
            if (anchor.tag != "playback-settings")
                anchor.text = (if (inPlayer) "倍速 " else "默认倍速  ·  ") + PlaybackSpeed.label(library.playbackSpeed)
            if (inPlayer) { updatePlaybackText(); showHud() }
        }, selected = speeds.indexOf(library.playbackSpeed))
    }

    private fun showQualityPicker(anchor: TextView, inPlayer: Boolean) {
        val options = PlaybackQuality.options
        tvTools.choose("全局默认清晰度", options.map { "${it}P" }, anchor, { index ->
            val target = options[index]
            val changed = library.maxQuality != target
            library.maxQuality = target
            if (anchor.tag != "playback-settings")
                anchor.text = (if (inPlayer) "清晰度 " else "默认清晰度  ·  ") + "${target}P"
            if (inPlayer && changed)
                playEpisode(episodeIndex, currentPosition(), player?.playWhenReady ?: requestedAutoplay)
        }, selected = options.indexOf(library.maxQuality))
    }

    private fun showEpisodePanel(anchor: View) {
        val data = detail ?: return
        if (episodePanel != null) return
        val ticket = generation
        val overlayWasVisible = hud.visibility == View.VISIBLE
        requestedAutoplay = player?.playWhenReady ?: requestedAutoplay
        player?.pause()
        saveProgress()
        var resumeOnClose = true
        val chooseEpisode: (Int) -> Unit = { selected ->
            if (selected == episodeIndex) episodePanel?.dismiss()
            else {
                resumeOnClose = false
                episodePanel?.dismiss()
                playEpisode(selected)
            }
        }
        val next =
            EpisodePanel(
                this,
                data.episodes.size,
                episodeIndex,
                { current, view, located ->
                    tvTools.episodePicker(data.episodes.size, current, view, chooseEpisode, located)
                },
                chooseEpisode,
                {
                    episodePanel = null
                    if (resumeOnClose && foreground && generation == ticket && screen == "player") {
                        if (requestedAutoplay && !sleepStopped && !pausedForLifecycle)
                            player?.play()
                        if (anchor.isAttachedToWindow) anchor.requestFocus()
                        if (overlayWasVisible) showHud() else hidePlaybackOverlay()
                    }
                },
                lastWatched =
                    library.progress(data.series.id)?.let {
                        data.episodes.indexOf(it.episodeId).takeIf { n -> n >= 0 }
                    },
                lastCompleted = library.progress(data.series.id)?.completed == true,
            )
        episodePanel = next
        next.show()
    }

    private fun hidePanel() {
        if (playError) return
        panel = false
        controls.visibility = View.GONE
        controls.clearFocus()
        showHud()
    }

    private fun formatTime(millis: Long): String {
        val seconds = (millis.coerceAtLeast(0) / 1000)
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    // 保存正式观看进度；首页试播使用独立状态，不从此处写入观看记录。
    private fun saveProgress(completed: Boolean = false) {
        val p = player ?: return
        val data = detail ?: return
        if (!playbackReady || episodeIndex !in data.episodes.indices) return
        val progress =
            WatchProgress(
                data.series,
                data.episodes[episodeIndex],
                episodeIndex,
                relayEpisodePosition(relayBaseOffsetMs, p.currentPosition.coerceAtLeast(0)),
                relayEpisodePosition(relayBaseOffsetMs, p.duration.coerceAtLeast(0)),
                completed || p.playbackState == Player.STATE_ENDED,
                System.currentTimeMillis(),
            )
        library.save(progress)
        cloudAccount.upload(
            CloudProgress(
                progress.series,
                progress.episodeId,
                progress.episodeIndex,
                progress.position,
                progress.duration,
                progress.updatedAt,
            ),
            data.episodes.size,
            completed || !p.isPlaying || !foreground,
        )
    }

    private fun cancelNextSeason() {
        seasonGeneration++
        seasonPending = false
        seasonBanner?.let { (it.parent as? ViewGroup)?.removeView(it) }
        seasonBanner = null
        nextSeasonWork = null
    }

    private fun maybePrepareSeason() {
        val current = detail ?: return
        val p = player ?: return
        if (episodeIndex == current.episodes.lastIndex && p.duration > 0 &&
            p.currentPosition >= p.duration / 2 && p.isPlaying && !playError) offerNextSeason(current)
    }

    private fun updateSeasonBanner() {
        seasonBanner?.visibility = if (screen == "player" && !panel &&
            episodePanel == null && !tvTools.showing && !playError && !sleepStopped) View.VISIBLE else View.GONE
    }

    private fun offerNextSeason(current: Detail) {
        if (!library.seasonAutoplay || !library.autoNext || seasonSuppressed || seasonPending || !foreground) return
        seasonPending = true
        val token = ++seasonGeneration
        work({ RelatedWorks.nextSeason(current.series, repository.related(current.series.id)) }, { next ->
            if (token != seasonGeneration || !foreground || detail?.series?.id != current.series.id) return@work
            nextSeasonWork = next
            if (next != null) {
                val banner = text("本季结束后播放《${next.series.title}》 · 取消请按 ↑ 操作菜单", 13f).apply {
                    setPadding(dp(14), dp(9), dp(14), dp(9))
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    background = TvStyle.shape(this@MainActivity, Color.argb(175, 12, 18, 28))
                }
                seasonBanner = banner
                root.addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    setMargins(dp(24), 0, dp(24), dp(20))
                })
                updateSeasonBanner()
            }
        }, { if (token == seasonGeneration) nextSeasonWork = null })
    }

    private fun finishSeason(current: Detail) {
        val next = nextSeasonWork ?: return
        if (!foreground || seasonSuppressed || !library.seasonAutoplay || !library.autoNext ||
            sleepStopped || pausedForLifecycle || detail?.series?.id != current.series.id) return
        val token = seasonGeneration
        playbackText.text = "正在加载下一季…"
        work({ repository.detail(next.series) }, { result ->
            if (token == seasonGeneration && foreground && !seasonSuppressed) {
                detailCloudProgress = null
                detail = result
                episodeIndex = 0
                group = 0
                playEpisode(0, 0, true)
            }
        }, { if (token == seasonGeneration) {
            cancelNextSeason()
            playbackText.text = "下一季暂时无法加载，请稍后手动选择"
            showPanel()
        } })
    }

    private fun releasePlayer(
        keepPrepared: Boolean = false,
        preservedRelayReuse: ReusableRelayWait? = null,
        preserveAdoptedRelay: Boolean = false,
    ) {
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        flushPendingRelayStop()
        cancelNextSeason()
        social.reset()
        cancelRecovery()
        cancelPrefetchState(keepPrepared)
        if (preservedRelayReuse != null) {
            // playEpisode 重建播放器但仍要复用等待会话；不能在这里重复停止刚保留的 ID。
            reusableRelayWait = null
            relayReuseForFailure = preservedRelayReuse
        } else {
            // 退出、切后台、主动释放或改解码方式后，不允许下一次播放继承旧复用资格。
            reusableRelayWait = null
            relayReuseForFailure = null
            // 切集已接管预创建会话时保留该会话，由后续起播流程负责；其余场景照常结束旧会话。
            if (!preserveAdoptedRelay) relayStopAsync()
        }
        mediaSession.deactivate()
        tvTools.close()
        val wasForeground = foreground
        foreground = false
        val oldPanel = episodePanel
        episodePanel = null
        oldPanel?.dismiss()
        foreground = wasForeground
        main.removeCallbacks(hideHud)
        main.removeCallbacks(seekRunnable)
        pendingSeek = null
        relayBaseOffsetMs = 0L
        relayAnchorPending = false
        relayAnchorTargetMs = 0L
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        video?.close()
        video = null
        playerView?.player = null
        playerView = null
        player?.release()
        player = null
        // 解码器随播放器销毁，重建后由 onVideoDecoderInitialized 重新上报。
        activeDecoder = null
        playbackReady = false
        transportPlay = null
        sleepButton = null
        closeTransport(playbackHttp)
        playbackHttp = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun returnToDetail(forceDetail: Boolean = false) {
        sleepTimer.cancel()
        sleepStopped = false
        saveProgress()
        library.flush()
        invalidatePage()
        releasePlayer()
        if (directPlayback && !forceDetail) showCatalog()
        else {
            directPlayback = false
            showDetail(true)
        }
    }

    private fun goBack() {
        if (!library.isLoaded) {
            finish()
            return
        }
        if (screen == "catalog" && tab == 6) {
            if (settingsRows.any { it.hasFocus() }) { settingsSidebar.getOrNull(settingsGroup)?.requestFocus(); return }
            if (settingsSidebar.any { it.hasFocus() }) { nav[6].requestFocus(); return }
        }
        if (screen == "catalog" && tab == 0 && homeFeed?.back() == true) return
        if (screen == "catalog" && tab == 1 && tvSearchPanel != null) {
            returnToDiscovery()
            return
        }
        if (screen == "catalog" && tab == 1 && query.isBlank() && !nav[1].hasFocus()) {
            discoveryScreen?.backToTop()
            nav[1].requestFocus()
            return
        }
        when (screen) {
            "player" ->
                if (waitingForFirstFrame) returnToDetail()
                else if (hud.visibility == View.VISIBLE && !playError) hidePlaybackOverlay()
                else returnToDetail()
            "detail" -> {
                val previous = detailTrail.pollLast()
                if (previous == null) showCatalog()
                else {
                    detail = previous.detail
                    detailCloudProgress = previous.cloudProgress
                    detailCloudScope = previous.cloudScope
                    episodeIndex = previous.episode
                    group = previous.group
                    showDetail(false)
                }
            }
            else ->
                if (tab == 1 && query.isNotBlank()) returnToDiscovery()
                else if (collection != null) {
                    leaveCollection()
                    showCatalog()
                } else if (nav.any { it.hasFocus() }) {
                    if (tab != 0) {
                        switchTab(0)
                        nav[0].requestFocus()
                    } else finish()
                } else nav.getOrNull(tab)?.requestFocus()
        }
    }

    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed() = goBack()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 快速移到目标栏目后立即按下，先切换再由新页面处理方向键。
        if (screen == "catalog" && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            val target = nav.indexOfFirst { it.hasFocus() }
            if (target >= 0 && target != tab) {
                switchTab(target)
                val entryId = nav.getOrNull(target)?.nextFocusDownId ?: View.NO_ID
                if (entryId != View.NO_ID && root.findViewById<View>(entryId)?.requestFocus() == true)
                    return true
            }
        }
        if (screen == "player") {
            if (panel && !playError && event.action == KeyEvent.ACTION_DOWN) showHud()
            val key = event.keyCode
            if (key == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) goBack()
                return true
            }
            if (
                key in
                    listOf(
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_NEXT,
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                        KeyEvent.KEYCODE_MEDIA_STOP,
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                        KeyEvent.KEYCODE_MEDIA_REWIND,
                    )
            ) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                    when (key) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                        KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1)
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1)
                        KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1, 0)
                        KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1, 0)
                        else -> togglePlayback()
                    }
                return true
            }
            if (!panel) {
                if (
                    key in
                        listOf(
                            KeyEvent.KEYCODE_DPAD_LEFT,
                            KeyEvent.KEYCODE_DPAD_RIGHT,
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_DPAD_UP,
                            KeyEvent.KEYCODE_DPAD_DOWN,
                            KeyEvent.KEYCODE_MENU,
                        )
                ) {
                    if (event.action == KeyEvent.ACTION_DOWN)
                        when (key) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1, event.repeatCount)
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) togglePlayback()
                            KeyEvent.KEYCODE_DPAD_DOWN ->
                                if (event.repeatCount == 0) showEpisodePanel(hud)
                            KeyEvent.KEYCODE_DPAD_UP,
                            KeyEvent.KEYCODE_MENU -> if (event.repeatCount == 0) showPanel()
                            else -> showHud()
                        }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!library.isLoaded) return
        when (screen) {
            "player" -> {
                val position = currentPosition()
                val autoplay = player?.playWhenReady == true && !pausedForLifecycle
                playEpisode(episodeIndex, position, autoplay)
            }
            "detail" -> if (detail != null) showDetail(false)
            else -> showCatalog()
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        social.foreground(true)
        main.removeCallbacks(tick)
        main.post(tick)
        updater.resume()
        if (library.isLoaded) {
            if (initialCatalogPending) showCatalog(load = true)
            else if (restoreStoppedPage) {
                restoreStoppedPage = false
                when (screen) {
                    "player" -> playEpisode(episodeIndex, startPosition, autoplay = false)
                    "detail" ->
                        if (detail != null) showDetail(false)
                        else
                            pendingDetail?.let {
                                // 后台期间详情请求可能被取消；重试时保留显式云端续播来源。
                                val cloud = detailCloudProgress
                                if (
                                    directPlayback &&
                                        cloud != null &&
                                        (!cloudAccount.signedIn ||
                                            detailCloudScope != cloudAccount.historyScope)
                                ) {
                                    showCatalog()
                                } else {
                                    openDetail(
                                        it,
                                        directPlayback,
                                        autoplay = false,
                                        cloudProgress = cloud.takeIf { directPlayback && !pendingResumeLatest },
                                        resumeLatest = pendingResumeLatest,
                                    )
                                }
                            } ?: showCatalog()
                    else ->
                        showCatalog(
                            load =
                                !localCatalog() &&
                                    catalog.isEmpty() &&
                                    (tab == 0 || tab == 2 || tab == 1)
                        )
                }
            } else {
                val waiting = deferredWork
                deferredWork = null
                waiting?.apply?.invoke()
            }
            homeFeed?.resume()
            if (screen == "catalog" && tab != 0) favoriteMonitor.check()
            if (screen == "player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }

    override fun onPause() {
        main.removeCallbacks(showAutoNextHint)
        autoNextPreparingHint = false
        flushPendingRelayStop()
        cancelNextSeason()
        searchSuggestions?.cancel()
        social.foreground(false)
        updater.pause()
        homeFeed?.pause()
        foreground = false
        main.removeCallbacks(tick)
        cancelRecovery()
        cancelPrefetch()
        mediaSession.deactivate()
        sleepTimer.cancel()
        favoriteMonitor.stop()
        detailAutoplay = false
        requestedAutoplay = false
        pausedForLifecycle = true
        player?.pause()
        saveProgress()
        library.flush()
        super.onPause()
    }

    // 应用离开前台时暂停播放及后台活动，防止页面不可见时继续消耗资源。
    override fun onStop() {
        homeFeed?.close()
        homeFeed = null
        restoreStoppedPage = true
        generation++
        cancelWork()
        tvTools.close()
        if (screen == "player") {
            startPosition = currentPosition()
            saveProgress()
            releasePlayer()
        }
        artwork.cancelPage(clearMemory = true)
        library.flush()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::artwork.isInitialized) artwork.trimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }

    // 页面销毁时释放播放器、请求和工作线程，避免资源继续持有旧 Activity。
    override fun onDestroy() {
        generation++
        cancelWork()
        if (networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        social.destroy()
        favoriteMonitor.destroy()
        tvTools.destroy()
        updater.destroy()
        saveProgress()
        cloudAccount.destroy()
        releasePlayer()
        // 退出前再尝试所有历史待删项；任务已交给守护线程，不在主线程等待网络结果。
        relayStopQueue.retryPending()
        library.close()
        artwork.close()
        releaseCatalogViews()
        mediaSession.release()
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        rankWorker.shutdownNow()
        prefetchWorker.shutdownNow()
        networkCleanup.shutdown()
        // 只关闭队列入口，不 shutdownNow，也不 awaitTermination，让最后的伴机 DELETE 尽量完成。
        relayStopWorker.shutdown()
        Thread(
                {
                    repository.http.dispatcher.cancelAll()
                    repository.http.connectionPool.evictAll()
                    repository.http.dispatcher.executorService.shutdown()
                },
                "hongguotv-network-cleanup",
            )
            .start()
        super.onDestroy()
    }
}
