package com.iptv.player.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.iptv.player.R
import com.iptv.player.config.PlaylistLoader
import com.iptv.player.config.HttpCompat
import com.iptv.player.config.PlaybackSettings
import com.iptv.player.config.UiLayoutPrefs
import com.iptv.player.data.Channel
import com.iptv.player.data.FavoriteManager
import com.iptv.player.data.M3uParser
import com.iptv.player.data.Source
import com.iptv.player.data.SourceRepository
import com.iptv.player.epg.EpgManager
import com.iptv.player.player.BlackBarDetector
import com.iptv.player.player.VlcCore
import com.iptv.player.player.VlcFallbackPlayer
import com.iptv.player.player.PlayerManager
import com.iptv.player.player.PlaybackTrackInfo
import com.iptv.player.player.StallDetector
import com.iptv.player.update.UpdateInfo
import com.iptv.player.update.UpdateManager
import com.iptv.player.util.LogoHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.TimeZone

class MainActivity : AppCompatActivity(), SettingsDialogController.Host, PlaybackController.Host {

    private lateinit var repo: SourceRepository
    private lateinit var adapter: ChannelAdapter
    override lateinit var playSettings: PlaybackSettings
    /** 1.89 新增：收藏与界面布局偏好（都是独立存储，不碰原有配置） */
    private lateinit var favorites: FavoriteManager
    private lateinit var uiLayoutPrefs: UiLayoutPrefs
    /** 当前列表页签：直播 / 收藏 */
    private enum class ListTab { LIVE, FAVORITE }
    private var listTab = ListTab.LIVE
    private var searchQuery = ""

    /** 播放页控制器：起播 / 换源 / 内核切换都由它负责 */
    private lateinit var playback: PlaybackController
    private var channels: List<Channel> = emptyList()
    private var filteredChannels: List<Channel> = emptyList()
    override var currentChannel: Channel? = null
    override var focusedChannel: Channel? = null
    private var currentGroup = "ALL"
    /** 分组顺序，供左右滑动切换 */
    private var groupKeys = listOf("ALL")
    /** 直播源管理弹窗引用：异步添加完成后需要刷新它的列表 */
    private var sourceDialog: SourceManagerDialog? = null
    private lateinit var epgManager: EpgManager
    private var isLandscapePlayback = false
    /** 当前线路标签，例如「线路 1/2」，状态栏各处复用 */
    override var currentLineLabel = "直播"
    private val uiHandler = Handler(Looper.getMainLooper())
    /**
     * 统一延时调度：信息条/状态栏自动收起、长按判定、EPG 浮层与焦点卡节目单
     * 都通过带 token 的调度器排期，同名任务自动覆盖，销毁时统一清理。
     */
    private val uiScheduler = UiScheduler()
    /** 焦点卡 EPG：防抖 + 序号校验，避免快速滑动时旧频道结果覆盖新频道 */
    private var heroEpgSeq = 0
    /**
     * TV 频道卡片「当前节目」后台预加载任务。
     * 列表一次可能有上百个频道，但卡片只从缓存读节目名（不逐个发网络请求），
     * 所以这里在后台按频道名批量拉取并写入 EPG 缓存，加载完一格刷新一格。
     * 切分组/搜索/退出时取消旧任务，避免旧列表的结果错刷到新列表。
     */
    private var epgPreloadJob: kotlinx.coroutines.Job? = null
    private var lastHeroScrollMs = 0L
    private var heroTouchX = 0f
    private var heroTouchY = 0f

    // ===== 订阅源定时刷新 =====
    /** 循环定时任务本身；间隔档位变化时先撤销再重新排期 */
    private var sourceRefreshRunnable: Runnable? = null
    /** 本次开启应用以来成功完成的刷新轮数（仅内存，进程退出即归零，不落盘） */
    private var sourceRefreshCount = 0
    /** 刷新任务序号：档位变化/退出时递增，让进行中的旧任务结果作废 */
    private var sourceRefreshSeq = 0
    /** 上一轮刷新的结果描述，显示在设置页，便于判断是否真的更新成功 */
    private var sourceRefreshLastResult = "尚未刷新"
    /** 直播页上/下滑或遥控上/下键换台的防抖时间戳 */
    private var lastLiveSwitchMs = 0L
    /** 直播页长按确认键呼出的频道选择浮层 */
    private var pickerDialog: ChannelPickerDialog? = null
    /** 本次长按是否已经弹出过频道表（用于吃掉随后的抬起事件，避免重复触发点击） */
    private var pickerLongPressFired = false
    /** 更新下载任务：进度框点「取消」时中断 */
    private var updateJob: kotlinx.coroutines.Job? = null

    /** 扫码添加直播源：等待相机返回的临时回调（同一时刻只允许一次） */
    private var pendingScanCallback: ((String) -> Unit)? = null
    /**
     * 相机扫码。源管理对话框是 Dialog，拿不到 registerForActivityResult 所需的
     * 生命周期宿主链接，所以统一由 Activity 发起，结果再回传给发起方。
     */
    private val scanQrLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = pendingScanCallback
            pendingScanCallback = null
            // 用户按返回/点取消退出扫码时不提示：那是主动取消，不是错误
            if (result.resultCode == Activity.RESULT_OK) {
                val content = result.data?.getStringExtra(QrScanActivity.EXTRA_RESULT)
                if (!content.isNullOrBlank()) cb?.invoke(content)
            }
        }
    /** 直播页上下划动换台手势（在 dispatchTouchEvent 中统一分发，确保收到完整序列） */
    private lateinit var liveSwipe: GestureDetector
    /** 顶部信息条当前是否处于「显示」状态 */
    private var overlayVisible = true

    // 视图
    private lateinit var pageList: View
    // 必须是 FrameLayout：换内核时要往里插一张「旧画面」覆盖层（addView 只有 ViewGroup 有）
    override lateinit var pagePlayer: FrameLayout
    /** 1.89 新增：我的页 + 两套导航 + 搜索栏 */
    private lateinit var pageMine: View
    private lateinit var phoneNav: View
    private lateinit var tvNav: View
    private lateinit var etSearch: EditText
    private lateinit var btnSearchClear: Button
    private lateinit var btnMiniPlay: Button
    /** TV 设计图新增视图：顶部信息行、搜索图标、底部状态栏 */
    private lateinit var headerRow: View
    private lateinit var tvHeaderCount: TextView
    private lateinit var tvClock: TextView
    private lateinit var btnSearchIcon: ImageView
    private lateinit var tvStatusBar: View
    override lateinit var tvStatusFocus: TextView
    override lateinit var tvStatusProgram: TextView
    override lateinit var tvStatusLines: TextView
    /** 左侧栏左下角的「正在播放」频道名（TV 专用） */
    private lateinit var tvNavPlayingLabel: TextView
    private lateinit var tvNavPlayingName: TextView
    private lateinit var heroDivider: View
    private lateinit var sectionRow: View
    private lateinit var recyclerView: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStats: TextView
    /** 调试行：与 tvStats 分开，避免被 setStatus() 的状态文字覆盖 */
    override lateinit var tvDebug: TextView
    override lateinit var tvPlayerTitle: TextView
    private lateinit var tvChannelCount: TextView
    private lateinit var groupContainer: LinearLayout
    private lateinit var groupScroller: android.widget.HorizontalScrollView
    private lateinit var heroCard: View
    private lateinit var tvHeroTitle: TextView
    private lateinit var tvHeroSub: TextView
    private lateinit var tvHeroEpg: TextView
    private lateinit var tvHeroEpgNext: TextView
    private lateinit var ivHeroLogo: ImageView
    private lateinit var dotStatus: View
    override lateinit var statsBar: View
    /** 顶部信息条整体（含半透明渐变底）与其中的按钮行 */
    private lateinit var topPanel: View
    private lateinit var btnRow: View
    override lateinit var pbLoading: ProgressBar
    // 节目单
    private lateinit var epgPanel: View
    private lateinit var tvEpgTime: TextView
    private lateinit var tvEpgNow: TextView
    private lateinit var tvEpgNext: TextView
    private lateinit var btnFullscreen: Button
    /** 手动换源按钮：弹出当前频道全部线路由用户指定 */
    override lateinit var btnSwitchLine: Button
    /** 音轨 / 内嵌字幕选择按钮 */
    private lateinit var btnTracks: Button
    /** 调试行的两部分文案：卡顿统计与轨道信息分开更新，避免互相覆盖 */
    override var debugStatsText = ""
    override var debugTrackText = ""
    /** 播放视图容器：SurfaceView / TextureView 二选一 */
    override lateinit var videoHost: FrameLayout

    /**
     * 自动去黑边当前生效的方式（运行时状态，不落盘；换台/换源都重新判断）。
     *
     * 1.60 起不再用「放大到 xx%」这种中间量：一是百分比在 SurfaceView 上不可靠，
     * 二是手机和电视的屏幕形状差太多，同一个百分比在两边观感完全相反。
     * 现在只保留三种结果：不动 / 裁切铺满 / 拉伸铺满，选哪个由 decideCrop() 按设备算。
     */
    private var cropMode = CropMode.NONE
    /**
     * 片源自带黑边时的视图放大百分比（0 = 未启用）。
     *
     * 与 [cropMode] 分开：轨道比例和屏幕一致时 ZOOM 没有任何裁剪效果，
     * 只能把 PlayerView 整体放大、让外围黑边被父容器裁掉。
     */
    private var contentCropPct = 0
    /** 本轮采样次数（限制重试，避免暗场频道反复采样耗电） */
    private var autoCropTries = 0
    /** 上一次采样算出的比例差，用于「连续两次一致才动手」的确认 */
    private var autoCropCandidatePct = 0
    private var autoCropStableHits = 0
    /** 已把采样任务排进消息队列（Handler.hasCallbacks 要 API 29，这里自己记） */
    private var autoCropScheduled = false
    /** 本轮已经判定完成（有黑边已放大 / 确认无黑边），避免播放器反复 READY 时重复采样 */
    private var autoCropDone = false
    private val autoCropRunnable = Runnable { detectBlackBars() }

    /**
     * 当前视频的显示尺寸（已按像素宽高比折算），来自轨道信息。
     *
     * 为什么需要它：4:3 老频道在 16:9 屏上左右留黑，这是**比例**问题，不是像素问题。
     * Exo 的做法是把 SurfaceView 本身按 4:3 缩小居中，所以对 SurfaceView 做像素采样
     * 只能拿到纯视频内容、根本看不到黑边 —— 这就是「去黑边好像没作用」的根因。
     * 拿到 (宽, 高) 就能直接算出要放大多少，既准又即时。
     */
    override var lastVideoW = 0
    override var lastVideoH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        // 最终 UI 方案：手机方案 1 / TV 方案 F 双主题。
        // 必须在 super.onCreate 与 setContentView 之前设置，否则 drawable 的 ?attr 会解析到错误的色板。
        // 布局切换原本就会 recreate()，所以手动切布局后颜色会随主题一起变。
        val tvTheme = UiLayoutPrefs(this).isTvLayout(
            resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
                Configuration.UI_MODE_TYPE_TELEVISION
        )
        setTheme(if (tvTheme) R.style.Theme_IPTVPlayer_Tv else R.style.Theme_IPTVPlayer)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repo = SourceRepository(this)
        epgManager = EpgManager(this)
        playSettings = PlaybackSettings(this)
        favorites = FavoriteManager(this)
        uiLayoutPrefs = UiLayoutPrefs(this)
        // 证书策略必须在创建任何网络客户端之前生效
        HttpCompat.allowInsecureTls = playSettings.insecureTls

        pageList = findViewById(R.id.pageList)
        measureStatusBar()
        pagePlayer = findViewById(R.id.pagePlayer)
        pageMine = findViewById(R.id.pageMine)
        phoneNav = findViewById(R.id.phoneNav)
        tvNav = findViewById(R.id.tvNav)
        etSearch = findViewById(R.id.etSearch)
        btnSearchClear = findViewById(R.id.btnSearchClear)
        btnMiniPlay = findViewById(R.id.btnMiniPlay)
        headerRow = findViewById(R.id.headerRow)
        tvHeaderCount = findViewById(R.id.tvHeaderCount)
        tvClock = findViewById(R.id.tvClock)
        btnSearchIcon = findViewById(R.id.btnSearchIcon)
        tvStatusBar = findViewById(R.id.tvStatusBar)
        tvStatusFocus = findViewById(R.id.tvStatusFocus)
        tvStatusProgram = findViewById(R.id.tvStatusProgram)
        tvStatusLines = findViewById(R.id.tvStatusLines)
        tvNavPlayingLabel = findViewById(R.id.tvNavPlayingLabel)
        tvNavPlayingName = findViewById(R.id.tvNavPlayingName)
        heroDivider = findViewById(R.id.heroDivider)
        sectionRow = findViewById(R.id.sectionRow)
        recyclerView = findViewById(R.id.recyclerView)
        tvEmpty = findViewById(R.id.tvEmpty)
        progressBar = findViewById(R.id.progressBar)
        tvStats = findViewById(R.id.tvStats)
        tvPlayerTitle = findViewById(R.id.tvPlayerTitle)
        tvChannelCount = findViewById(R.id.tvChannelCount)
        groupContainer = findViewById(R.id.groupContainer)
        groupScroller = findViewById(R.id.groupScroller)
        heroCard = findViewById(R.id.heroCard)
        tvHeroTitle = findViewById(R.id.tvHeroTitle)
        tvHeroSub = findViewById(R.id.tvHeroSub)
        tvHeroEpg = findViewById(R.id.tvHeroEpg)
        tvHeroEpgNext = findViewById(R.id.tvHeroEpgNext)
        ivHeroLogo = findViewById(R.id.ivHeroLogo)
        dotStatus = findViewById(R.id.dotStatus)
        statsBar = findViewById(R.id.statsBar)
        tvDebug = findViewById(R.id.tvDebug)
        topPanel = findViewById(R.id.topPanel)
        btnRow = findViewById(R.id.btnRow)
        pbLoading = findViewById(R.id.pbLoading)
        epgPanel = findViewById(R.id.epgPanel)
        tvEpgTime = findViewById(R.id.tvEpgTime)
        tvEpgNow = findViewById(R.id.tvEpgNow)
        tvEpgNext = findViewById(R.id.tvEpgNext)
        btnFullscreen = findViewById(R.id.btnFullscreen)
        btnSwitchLine = findViewById(R.id.btnSwitchLine)
        btnTracks = findViewById(R.id.btnTracks)
        videoHost = findViewById(R.id.videoHost)

        // 播放页控制器：视图与设置就绪后创建，此后所有起播 / 换源 / 内核切换都交给它
        playback = PlaybackController(this, this)

        // 列数随屏幕自适应；手动布局偏好优先级高于系统 uiMode
        val columns = gridColumns()
        adapter = ChannelAdapter(
            onChannelClick = { openChannel(it) },
            onChannelFocus = { updateHero(it) },
            // TV 遥控器焦点落在卡片主体上，方向键到不了星标（按 OK 直接开频道），
            // 所以 TV 收藏走「长按卡片 → 菜单选收藏/取消收藏」；手机仍可直接点星标。
            onChannelLongClick = { showChannelActions(it) },
            favorites = favorites,
            onFavoriteClick = { toggleFavorite(it) },
            programOf = { cachedProgram(it) },
            // TV 收藏走长按菜单，卡片上不放星标：4 列时把 32dp（24dp 星标 + 8dp 间距）
            // 全部让给频道名，文字区 67dp → 99dp，「上海东方卫视高清」也能完整显示。
            // 手机仍保留星标直接点收藏。
            showStar = !isTvUi()
        )
        recyclerView.layoutManager = GridLayoutManager(this, columns)
        recyclerView.adapter = adapter

        // 触摸设备：焦点卡跟随列表滚动；TV：只认遥控器焦点，避免滚动抢焦点
        if (!isTv()) {
            recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy == 0) return
                    val now = System.currentTimeMillis()
                    if (now - lastHeroScrollMs < 250L) return
                    lastHeroScrollMs = now
                    updateHeroFromFirstVisible()
                }

                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        updateHeroFromFirstVisible()
                        // 手机只预取首屏附近的 EPG：滚到哪补到哪，不一次性打上百个请求
                        val first = (rv.layoutManager as? GridLayoutManager)?.findFirstVisibleItemPosition()
                            ?: RecyclerView.NO_POSITION
                        if (first != RecyclerView.NO_POSITION) preloadCardEpg(first, 20)
                    }
                }
            })

            // 左右滑动频道列表：切换上一个/下一个分组；上下滑动仍由 RecyclerView 自己处理
            val groupSwipe = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float
                ): Boolean {
                    if (e1 == null) return false
                    val dx = e2.x - e1.x
                    val dy = e2.y - e1.y
                    if (kotlin.math.abs(dx) < 90f || kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.5f) {
                        return false
                    }
                    switchGroupBy(if (dx < 0) 1 else -1)
                    return true
                }
            })
            recyclerView.setOnTouchListener { _, event ->
                groupSwipe.onTouchEvent(event)
                false // 不拦截 RecyclerView 的上下滚动
            }
        }

        findViewById<Button>(R.id.btnConfig).setOnClickListener { showSourceManager() }
        findViewById<Button>(R.id.btnBack).setOnClickListener { closePlayer() }
        findViewById<Button>(R.id.btnAbout).setOnClickListener { showAboutDialog() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettingsDialog() }
        btnFullscreen.setOnClickListener { toggleFullscreen() }
        btnSwitchLine.setOnClickListener { switchSourceManually() }
        btnTracks.setOnClickListener { showPlaybackTrackDialog() }
        // TV 播放页用遥控左右键替代「返回 / 换源」：左键返回列表，右键切当前频道下一条线路。
        // 手机（包括手动切到手机布局的设备）保持原按钮不变。
        if (isTvUi()) {
            findViewById<View>(R.id.btnBack).visibility = View.GONE
            btnSwitchLine.visibility = View.GONE
        }
        setupNewNavigation()

        // 软解内核预热：libvlc 首次加载要 1–3 秒，放在主线程就是切台时整机卡死。
        // 这里等首页稳定后在后台线程先把它建好，真正需要兜底时直接复用，几乎零等待。
        if (playSettings.audioCompat) {
            uiHandler.postDelayed({ VlcCore.warmUp(this) }, 2_500L)
        }
        if (!isPhone()) btnFullscreen.visibility = View.GONE
        // 触摸设备支持左右滑动切换焦点频道；TV 用方向键移动焦点，不拦截触摸
        if (!isTv()) {
            heroCard.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        heroTouchX = event.x
                        heroTouchY = event.y
                        false
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.x - heroTouchX
                        val dy = event.y - heroTouchY
                        if (kotlin.math.abs(dx) > 60f && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.4f) {
                            stepHero(if (dx < 0) 1 else -1)
                            true // 消费这次 UP，避免误触发点击播放
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
        }
        heroCard.setOnClickListener { focusedChannel?.let { openChannel(it) } }

        // 直播页上下划动换台（触屏设备：手机/带触摸的盒子）。
        // 不在此拦截事件，PlayerView 控制条、单击显示控制等仍照常工作。
        // 只在明显的垂直滑动时才换台，避免误触。
        if (!isTv()) {
            liveSwipe = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float
                ): Boolean {
                    if (e1 == null) return false
                    val dx = e2.x - e1.x
                    val dy = e2.y - e1.y
                    if (kotlin.math.abs(dy) < 90f || kotlin.math.abs(dy) < kotlin.math.abs(dx) * 1.5f) {
                        return false
                    }
                    // 上滑 → 下一个频道，下滑 → 上一个频道
                    switchLiveChannel(if (dy < 0) 1 else -1)
                    return true
                }
            })
        }

        rebuildChannelsFromSources()

        // 保证「频道网格至少露出三行」：大屏尺寸已在 dimens 里压缩过，
        // 这里再按真实可视高度兜一次底（不同电视窗口高度、系统字体缩放都会吃掉空间）
        ensureThreeRowsVisible()

        // 启动时静默检查更新（无新版本或网络不通时无任何打扰）
        checkForUpdate()

        // 订阅源定时刷新：按设置档位排期，默认关闭时什么都不做
        scheduleSourceRefresh()

        // 启动时按需重拉一次订阅：服务端排序变化（降权/新增源）只能靠重新
        // 下载列表带进来，否则客户端会一直播旧顺序。
        refreshSubscriptionOnStart()

        // TV 右上角时钟：进入界面先刷一次，之后每分钟更新
        if (isTvUi()) uiHandler.postDelayed(clockRunnable, 60_000L)
    }

    // ==================== 1.89 导航 / 收藏 / 搜索 / 布局切换 ====================

    /** 当前是否使用电视布局：手动偏好优先，否则跟随设备 uiMode */
    override fun isTvUi(): Boolean = uiLayoutPrefs.isTvLayout(
        resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
            Configuration.UI_MODE_TYPE_TELEVISION
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 频道网格列数：
     *  - 手机/折叠屏内屏固定 1 列（列表行）；
     *  - TV 固定 4 列（用户要求 4×4）。
     *
     * 【为什么不再按宽度算、也不读 R.integer.grid_columns】
     * 1) 之前是 availableDp / 156f，960dp 窗口算出来正好 5 列 —— 所以改
     *    values-television/integers.xml 完全没用，那份资源根本没被读过。
     * 2) values-television 目录只在系统 uiMode == TELEVISION 时才生效，
     *    而本应用支持「手动切 TV 布局」，此时系统 uiMode 仍是默认值，
     *    读 R.integer.grid_columns 拿到的还是手机那份（3），同样不可靠。
     * 结论：列数必须由代码直接决定，不能依赖资源限定符。
     */
    /**
     * TV 网格固定 4 列 × 4 行：一屏正好 16 个，遥控器按一下就是整屏翻。
     * 列数用于 GridLayoutManager，行数用于 [applyTvGridRowHeight] 等分行高。
     */
    private val tvGridSide = 4

    private fun gridColumns(): Int = if (isTvUi()) tvGridSide else 1

    /**
     * TV 网格行高：把列表可视区高度按 4 等分，保证一屏正好 4 行**完整**显示。
     *
     * 之前 card_height 固定 80dp + 上下 margin 各 10dp，一行占 100dp，4 行要 400dp；
     * 而 1080p 电视（density 2.0 → 540dp 高）扣掉顶部标题行、分组标签、底部状态栏后，
     * 列表只剩约 330dp —— 第 4 行必然被状态栏压掉一半，就是用户截图里那个现象。
     *
     * 不写死新的固定值，是因为电视分辨率/密度差异很大（720p、1080p、4K），
     * 固定值在另一台机器上又会错位。这里量一次实际高度再等分，任何机器都刚好 4 行。
     */
    private fun applyTvGridRowHeight() {
        val tv = isTvUi()
        // TV：4 行铺满可视区，不需要额外底部留白。
        // recyclerView 是 clipToPadding=false，留着 72dp 反而让最后一行能再往上滚一段，
        // 「正好 4 行」就不成立了。手机保持原样。
        val bottomPad = if (tv) 0 else resources.getDimensionPixelSize(R.dimen.list_bottom_pad)
        if (recyclerView.paddingBottom != bottomPad) {
            recyclerView.setPadding(
                recyclerView.paddingLeft, recyclerView.paddingTop,
                recyclerView.paddingRight, bottomPad
            )
        }
        if (!tv) {
            adapter.itemHeightPx = 0
            return
        }
        // onCreate 里调用时还没测量，post 常常拿到 height=0；
        // 所以再挂一个布局回调兜底（只挂一次），拿到真实高度后再算。
        if (!gridRowHeightListenerAdded) {
            gridRowHeightListenerAdded = true
            recyclerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                applyTvRowHeightNow()
            }
        }
        recyclerView.post { applyTvRowHeightNow() }
    }

    private var gridRowHeightListenerAdded = false

    private fun applyTvRowHeightNow() {
        if (!isTvUi()) return
        val h = recyclerView.height -
            recyclerView.paddingTop - recyclerView.paddingBottom
        if (h <= 0) return
        val margin = resources.getDimensionPixelSize(R.dimen.card_margin)
        // 运行时兜底：行高按可视高度等分后再夹一次上下限。
        // 下限 56dp 防止小窗/异常固件把卡片压成一条缝；上限 140dp 防止超大屏把
        // 4 行撑成「巨型卡片」，一屏反而看不到更多频道。
        val cardH = (h / tvGridSide - margin * 2).coerceIn(dp(56), dp(140))
        if (adapter.itemHeightPx != cardH) {
            adapter.itemHeightPx = cardH
            adapter.notifyDataSetChanged()
        }
    }

    /**
     * 手机底部导航固定 56dp，但全面屏的手势条还会额外占一段系统 insets。
     * 不处理的话「收藏 / 直播源」贴住手势条，列表最后两条被导航挡住。
     * 导航自己向下让出 bar，列表底部补 24dp + 56dp + bar。
     */
    private fun applyPhoneNavInsets() {
        val nav = findViewById<View>(R.id.phoneNav)
        val rv = findViewById<RecyclerView>(R.id.recyclerView)
        val basePad = resources.getDimensionPixelSize(R.dimen.list_bottom_pad)
        ViewCompat.setOnApplyWindowInsetsListener(nav) { v, insets ->
            val bar = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.updatePadding(bottom = bar)
            rv.updatePadding(bottom = basePad + bar)
            insets
        }
        ViewCompat.requestApplyInsets(nav)
    }

    /** 把两套导航接到同一组动作上，并按布局偏好显示对应的一套 */
    private fun setupNewNavigation() {
        val goLive = View.OnClickListener { showListTab(ListTab.LIVE) }
        val goFav = View.OnClickListener { showListTab(ListTab.FAVORITE) }
        val goSource = View.OnClickListener { showSourceManager() }
        val goMine = View.OnClickListener { showMinePage() }

        findViewById<Button>(R.id.navLive).setOnClickListener(goLive)
        findViewById<Button>(R.id.navFavorite).setOnClickListener(goFav)
        findViewById<Button>(R.id.navSource).setOnClickListener(goSource)
        findViewById<Button>(R.id.navMine).setOnClickListener(goMine)

        findViewById<Button>(R.id.tvNavLive).setOnClickListener(goLive)
        findViewById<Button>(R.id.tvNavFavorite).setOnClickListener(goFav)
        findViewById<Button>(R.id.tvNavSource).setOnClickListener(goSource)
        findViewById<Button>(R.id.tvNavMine).setOnClickListener(goMine)

        applyPhoneNavInsets()

        // TV 左侧导航的胶囊底/选中态/白色焦点框画在外层 FrameLayout 上（MaterialButton 会吞掉
        // android:background）。这里显式打开状态合并，保证按钮拿到焦点时外壳同步得到 state_focused，
        // 不依赖样式里那条 android:addStatesFromChildren 是否被解析。
        listOf(R.id.tvNavLive, R.id.tvNavFavorite, R.id.tvNavSource, R.id.tvNavMine).forEach { id ->
            (findViewById<View>(id).parent as? ViewGroup)?.setAddStatesFromChildren(true)
        }

        findViewById<Button>(R.id.btnMineSettings).setOnClickListener { showSettingsDialog() }
        findViewById<Button>(R.id.btnMineAbout).setOnClickListener { showAboutDialog() }

        // 「我的」页两端统一：去掉大标题，布局入口收进设置弹窗（与手机端同理）。
        // TV 端字号保持原样（20sp），只有手机端缩小到 16sp。
        findViewById<View>(R.id.tvMineTitle).visibility = View.GONE
        // 注意要隐藏外层包装（画胶囊底板的那层），只隐藏按钮本身会留下一个空的胶囊框
        findViewById<View>(R.id.rowMineLayout).visibility = View.GONE
        findViewById<View>(R.id.btnMineLayout).visibility = View.GONE
        findViewById<View>(R.id.tvLayoutMode).visibility = View.GONE
        if (!isTvUi()) {
            findViewById<Button>(R.id.btnMineSettings).textSize = 16f
            findViewById<Button>(R.id.btnMineAbout).textSize = 16f
        }

        btnSearchClear.setOnClickListener {
            etSearch.setText("")
            etSearch.clearFocus()
            // TV：清除搜索后收起搜索栏，把焦点还给右上角图标，避免停在隐藏控件上
            if (isTvUi()) {
                findViewById<View>(R.id.searchBar).visibility = View.GONE
                btnSearchIcon.requestFocus()
            }
        }
        // TV 搜索入口：右上角放大镜 → 展开搜索栏并聚焦输入框
        btnSearchIcon.setOnClickListener {
            findViewById<View>(R.id.searchBar).visibility = View.VISIBLE
            etSearch.requestFocus()
        }
        etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                if (q == searchQuery) return
                searchQuery = q
                btnSearchClear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                applyFilter(currentGroup)
            }
        })
        etSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                v.clearFocus()
                true
            } else false
        }

        btnMiniPlay.setOnClickListener {
            currentChannel?.let {
                if (playback.fallbackPlayer != null) toggleFallbackPlayback()
                else playback.playerManager?.player?.let { p ->
                    if (p.isPlaying) p.pause() else p.play()
                }
                updateMiniPlayButton()
            }
        }

        applyLayoutMode()
    }

    /** 真实状态栏高度：手机列表页要据此让开时间/信号，写死 dp 在不同机型上必然压字 */
    private var statusBarInsetTop = 0

    /**
     * 读取系统状态栏高度。
     * 手机端列表页顶部是搜索框，若只留 18dp 会被状态栏时间盖住（用户实测）；
     * 用系统真实值而不是固定 dp，刘海屏/高状态栏机型同样正确。
     * 播放页走另一套全屏逻辑，不受这里影响。
     */
    private fun measureStatusBar() {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        statusBarInsetTop = if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /**
     * TV 底部状态栏左侧缩进：列表页有左侧导航，从 132+24=156dp 起；
     * 播放页导航隐藏，回到 24dp。方案 4.1 明确区分这两种情况。
     */
    private fun applyTvStatusBarInset() {
        if (!isTvUi()) return
        val left = if (pagePlayer.visibility == View.VISIBLE) {
            resources.getDimensionPixelSize(R.dimen.tv_status_pad)
        } else {
            resources.getDimensionPixelSize(R.dimen.tv_nav_width) +
                resources.getDimensionPixelSize(R.dimen.page_padding)
        }
        tvStatusBar.updatePadding(left = left)
    }

    /** 按布局偏好显隐两套导航、决定搜索栏位置、重建网格列数 */
    private fun applyLayoutMode() {
        val tv = isTvUi()
        phoneNav.visibility = if (tv) View.GONE else View.VISIBLE
        tvNav.visibility = if (tv) View.VISIBLE else View.GONE
        // TV 设计图：取消迷你播放条与分区标题行，改由顶部信息行 + 底部状态栏承载信息；
        // 手机的 hero 焦点卡、搜索框完全不动。
        findViewById<View>(R.id.tvPageTitle).visibility = if (tv) View.GONE else View.VISIBLE
        headerRow.visibility = if (tv) View.VISIBLE else View.GONE
        // 底部按键提示在直播域内常驻：频道列表页、播放页都要有（播放页提示的是左右键换源/返回），
        // 只有「我的」页没有，所以这里只排除「我的」页。
        tvStatusBar.visibility = if (tv && pageMine.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        applyTvStatusBarInset()
        // 播放页左下角的「节目单」浮层必须抬到 TV 底部状态栏之上。
        // 状态栏在根布局里、且声明在 pagePlayer 之后，绘制层级高于播放页内容，
        // 68dp 的栏会把 20dp 边距处的浮层压掉大半 —— 现象就是「手机能看到节目单、TV 看不到」。
        (epgPanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val want = if (tv) {
                resources.getDimensionPixelSize(R.dimen.tv_status_height) + dp(16)
            } else {
                dp(20)
            }
            if (lp.bottomMargin != want) {
                lp.bottomMargin = want
                epgPanel.layoutParams = lp
            }
        }
        updateKeyHints()   // 播放页/列表页的按键提示文案不同，切页后必须重设
        heroCard.visibility = if (tv) View.GONE else View.VISIBLE
        heroDivider.visibility = if (tv) View.GONE else View.VISIBLE
        sectionRow.visibility = if (tv) View.GONE else View.VISIBLE
        // TV：搜索框默认收起，点右上角放大镜再展开；手机：搜索框常驻
        findViewById<View>(R.id.searchBar).visibility = if (tv) View.GONE else View.VISIBLE
        recyclerView.layoutManager = GridLayoutManager(this, gridColumns())
        adapter.submitList(filteredChannels, phoneLayout = !tv, playingName = currentChannel?.name)
        // 一屏 4 行完整显示：行高按可视区高度等分，不写死固定值
        applyTvGridRowHeight()
        // 左侧栏左下角：进入列表页时先显示当前焦点（或列表第一个）频道，之后随焦点实时刷新
        updateNavPlaying(focusedChannel ?: filteredChannels.firstOrNull())
        updateNavSelection()
        updateClock()
        // 给侧边/底部导航让出空间：保留原有 page_padding，只额外加导航宽度。
        // 顶部额外叠加真实状态栏高度（仅手机布局，TV 无状态栏）。
        val base = resources.getDimensionPixelSize(R.dimen.page_padding)
        val topPad = resources.getDimensionPixelSize(R.dimen.page_padding_top) +
            if (tv) 0 else statusBarInsetTop
        val statusH = if (tv) resources.getDimensionPixelSize(R.dimen.tv_status_height) else 0
        pageList.setPadding(
            base + if (tv) resources.getDimensionPixelSize(R.dimen.tv_nav_width) else 0,
            topPad,
            base,
            base + (if (tv) 0 else resources.getDimensionPixelSize(R.dimen.phone_nav_height)) + statusH
        )
        // 「我的」页同样铺满根布局，必须一起让开，否则 TV 左侧导航会压住设置/关于按钮。
        // 额外留 12dp：焦点光晕和白色描边不会被左侧导航栏盖住，文字第一个字也不会被切。
        val mineStart = base + if (tv) resources.getDimensionPixelSize(R.dimen.tv_nav_width) + dp(12) else 0
        pageMine.setPadding(
            mineStart,
            resources.getDimensionPixelSize(R.dimen.page_padding_top) +
                if (tv) 0 else statusBarInsetTop,
            base,
            base + (if (tv) 0 else resources.getDimensionPixelSize(R.dimen.phone_nav_height)) + statusH
        )
        // 布局刷新（设置变更/切页）若发生在播放中，上面会把它重新设为 VISIBLE；
        // 这里重新计一次 5 秒，避免这排字从此一直留在画面上。
        if (tv && pagePlayer.visibility == View.VISIBLE) showTvStatusBar()
    }

    /** 布局切换前记录正在看的频道，返回播放页时按设计图回到原来的频道位置 */
    override var channelBeforePlay: Channel? = null
    /** TV 右上角时钟：每分钟刷新一次 */
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            uiHandler.postDelayed(this, 60_000L)
        }
    }

    /** TV 右上角系统时间：设计图右上角「20:41」，手机端不显示 */
    private fun updateClock() {
        if (!isTvUi()) return
        val fmt = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
        tvClock.text = fmt.format(java.util.Date())
    }

    private fun updateNavSelection() {
        val tab = listTab
        val mine = pageMine.visibility == View.VISIBLE
        val pairs = listOf(
            R.id.navLive to (!mine && tab == ListTab.LIVE),
            R.id.navFavorite to (!mine && tab == ListTab.FAVORITE),
            R.id.tvNavLive to (!mine && tab == ListTab.LIVE),
            R.id.tvNavFavorite to (!mine && tab == ListTab.FAVORITE),
            R.id.navMine to mine,
            R.id.tvNavMine to mine
        )
        pairs.forEach { (id, selected) -> findViewById<Button>(id).isSelected = selected }
    }

    /**
     * TV 底部按键提示随页面切换。
     * 列表页与播放页的按键语义完全不同：列表页左右键是「移焦点」，
     * 播放页左右键是「左键返回、右键换源」——不分开写就会像现在这样误导用户。
     */
    private fun updateKeyHints() {
        if (!isTvUi()) return
        val playing = pagePlayer.visibility == View.VISIBLE
        findViewById<TextView>(R.id.tvHintOk).text =
            getString(if (playing) R.string.tv_hint_ok_playing else R.string.tv_hint_ok)
        findViewById<TextView>(R.id.tvHintMove).text =
            getString(if (playing) R.string.tv_hint_move_playing else R.string.tv_hint_move)
        findViewById<TextView>(R.id.tvHintLr).text =
            getString(if (playing) R.string.tv_hint_lr_playing else R.string.tv_hint_group)
        findViewById<TextView>(R.id.tvHintBack).text =
            getString(if (playing) R.string.tv_hint_switch_playing else R.string.tv_hint_back)
    }

    /** 切到直播 / 收藏页签；收藏页禁用分组筛选，只按收藏 + 搜索过滤 */
    private fun showListTab(tab: ListTab) {
        listTab = tab
        pageMine.visibility = View.GONE
        pageList.visibility = View.VISIBLE
        if (pagePlayer.visibility == View.VISIBLE) closePlayer()
        applyFilter("ALL")
        recyclerView.scrollToPosition(0)
        updateNavSelection()
        applyLayoutMode()   // 切回直播页时恢复 TV 底部状态栏、收起搜索栏
    }

    private fun showMinePage() {
        pageList.visibility = View.GONE
        pageMine.visibility = View.VISIBLE
        uiScheduler.cancel(TOKEN_TV_STATUS_HIDE)
        tvStatusBar.visibility = View.GONE   // 设计图底部状态栏属于直播频道页
        updateNavSelection()                  // 「我的」胶囊标记为当前页，和遥控器焦点分开显示
    }

    private fun toggleFavorite(channel: Channel) {
        val nowFav = favorites.toggle(channel)
        adapter.notifyFavoriteChanged(channel)
        toast(getString(if (nowFav) R.string.favorite_added else R.string.favorite_removed, channel.name))
        if (listTab == ListTab.FAVORITE) applyFilter(currentGroup)
    }

    /** 当前节目：优先用已缓存的 EPG（标题 + 开始时间）；没有就退回分组名 */
    override fun cachedProgram(channel: Channel): String = try {
        val program = epgManager.peekNowProgram(channel.name, channel.tvgId)
        if (program != null && program.title.isNotBlank()) {
            val fmt = java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
                timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            }
            "${program.title} · ${fmt.format(java.util.Date(program.start))}"
        } else {
            channel.group
        }
    } catch (e: Exception) {
        channel.group
    }

    /** 迷你卡的播放/暂停图标跟随真实播放状态 */
    override fun updateMiniPlayButton() {
        val p = playback.playerManager?.player
        val playing = playback.fallbackPlayer != null || (p != null && p.isPlaying)
        btnMiniPlay.text = getString(if (playing) R.string.mini_pause else R.string.mini_play)
        btnMiniPlay.visibility = if (currentChannel != null) View.VISIBLE else View.GONE
    }

    /** 焦点卡原始高度：被压缩过之后要能还原（例如旋转屏幕、字体缩放变化后再量一次） */
    private var heroBaseHeight = 0

    /**
     * 三行兜底：量一次频道网格的可视高度，装不下三行就把焦点卡按差额压矮
     * （最多压到一张频道卡的高度）。只压不涨，所以不会把布局越改越奇怪。
     */
    private fun ensureThreeRowsVisible() {
        // TV 设计图已经按 5×4 网格压缩过尺寸，且焦点大卡已取消，不再需要动态压卡
        if (isTvUi()) return
        val lp = heroCard.layoutParams ?: return
        if (heroBaseHeight == 0) heroBaseHeight = lp.height
        if (lp.height != heroBaseHeight) {
            lp.height = heroBaseHeight
            heroCard.layoutParams = lp
        }
        recyclerView.post {
            if (pageList.visibility != View.VISIBLE) return@post
            val cardH = resources.getDimensionPixelSize(R.dimen.card_height)
            val margin = resources.getDimensionPixelSize(R.dimen.card_margin)
            val rowH = cardH + margin * 2
            // 手机端屏幕 taller，目标 5 行（用户要求一屏至少看到 5 个频道）；
            // TV 沿用原来的 3 行预算，避免动到电视端已经调好的布局。
            val targetRows = if (isTvUi()) 3 else 5
            val need = rowH * targetRows - recyclerView.height
            if (need <= 0) return@post
            val cur = heroCard.layoutParams.height
            val newH = (cur - need).coerceAtLeast(cardH)
            if (newH < cur) {
                heroCard.layoutParams = heroCard.layoutParams.apply { height = newH }
            }
        }
    }

    /**
     * 遥控上下键换台、TV 左右键换源/返回：只在直播播放页生效，列表页完全交给系统焦点导航。
     * 同时支持标准方向键(DPAD_UP/DOWN)与部分盒子的频道键(CHANNEL_UP/DOWN)。
     * 有弹窗打开时不拦截，避免抢走对话框的按键焦点。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (pagePlayer.visibility != View.VISIBLE ||
            sourceDialog?.isShowing == true || pickerDialog?.isShowing == true
        ) {
            return super.dispatchKeyEvent(event)
        }
        // 顶部信息条收起后，按任意键先把它唤出来（并重新开始计时），再照常处理这次按键。
        // 这样「按一下 → 看见返回/换源」的直觉成立，也不用专门加一个「显示菜单」键。
        if (event.action == KeyEvent.ACTION_DOWN) {
            showOverlay()
            showTvStatusBar()
        }
        // TV 播放页：左键返回列表，右键切换当前频道的下一条线路。
        // 手机端完全不拦截方向键左右，保持原有焦点导航与按钮行为不变。
        if (isTvUi() && (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) closePlayer()
                else switchSourceNext()
            }
            return true
        }
        // 长按确认键呼出频道表：按下开始计时，抬起时若已弹出则把这次抬起吃掉，
        // 避免同一次长按又「点」到顶部栏按钮或播放器控制条。
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        ) {
            // 软解内核（VLC）接管时没有 PlayerView 控制条，所以短按确认键被借去当
            // 「暂停/继续」。但顶部栏的返回/换源/全屏也是按钮，焦点停在按钮上时
            // 这一下必须是「点这个按钮」——否则会出现「点换源反而变成已暂停」。
            // 只要焦点在按钮上，就整段交给系统焦点导航，不做任何拦截。
            if (playback.fallbackPlayer != null && isFocusOnTopBarButton()) {
                return super.dispatchKeyEvent(event)
            }
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    pickerLongPressFired = false
                    uiScheduler.postDelayed(TOKEN_PICKER_LONG_PRESS, PICKER_LONG_PRESS_MS) {
                        pickerLongPressFired = true
                        showChannelPicker()
                    }
                }
                KeyEvent.ACTION_UP -> {
                    uiScheduler.cancel(TOKEN_PICKER_LONG_PRESS)
                    if (pickerLongPressFired) {
                        pickerLongPressFired = false
                        return true
                    }
                    // 兜底内核没有 PlayerView 控制条：短按确认键直接暂停/继续
                    if (playback.fallbackPlayer != null) {
                        toggleFallbackPlayback()
                        return true
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }
        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                switchLiveChannel(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                switchLiveChannel(1)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** 直播页呼出频道选择表（再长按一次收起）：切换频道不退出播放页，画面直接接上 */
    private fun showChannelPicker() {
        pickerDialog?.let { if (it.isShowing) { it.dismiss(); return } }
        val list = filteredChannels.ifEmpty { channels }
        if (list.isEmpty()) return
        val groupLabel = if (currentGroup == "ALL") {
            getString(R.string.group_all) + " · " + list.size + " " + getString(R.string.channel_count)
        } else {
            currentGroup + " · " + list.size + " " + getString(R.string.channel_count)
        }
        pickerDialog = ChannelPickerDialog(
            this, list, currentChannel, groupLabel,
            // 列数与主网格保持一致（TV 4 列 / 手机 3 列）；不能读 R.integer.grid_columns，
            // 手动切 TV 布局时那份资源仍是手机值。
            columns = if (isTvUi()) gridColumns() else 3,
            tv = isTvUi()
        ) { picked ->
            if (picked !== currentChannel) openChannel(picked)
        }.also { it.show() }
    }

    /**
     * 直播页上下划动换台：在事件分发入口把触摸喂给手势识别器。
     * 只在播放页可见、且是触屏设备时处理；始终不消费事件（返回 super），
     * 因此 PlayerView 的单击显示控制条、控制条按钮点击都不受影响。
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::liveSwipe.isInitialized && pagePlayer.visibility == View.VISIBLE) {
            liveSwipe.onTouchEvent(event)
            // 触摸一下就把顶部信息条唤回来（音量/状态/返回按钮都在里面）
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                showOverlay()
                showTvStatusBar()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    /** 检查新版本并弹窗提示 */
    private fun checkForUpdate() {
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                UpdateManager.checkUpdate(this@MainActivity)
            }
            if (info != null && !UpdateManager.isIgnored(this@MainActivity, info.version)) {
                showUpdateDialog(info)
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        val current = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
        val head = getString(R.string.update_version_switch, current, info.version)
        val msg = if (info.notes.isNotBlank()) {
            "$head\n\n${info.notes.take(300)}"
        } else {
            "$head\n\n" + getString(R.string.update_found_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_title))
            .setMessage(msg)
            .setPositiveButton(R.string.update_btn_install) { _, _ -> downloadAndInstall(info) }
            .setNegativeButton(R.string.update_btn_later) { _, _ ->
                UpdateManager.ignoreVersion(this, info.version)
            }
            .setCancelable(true)
            .show()
    }

    /**
     * 下载并安装。
     *
     * 电视盒子上踩过的坑：点「立即更新」后界面毫无反应（10MB 的包经加速器要几十秒），
     * 用户以为卡死；失败时也只有一句 toast，无从自救。所以这里补上：
     * 1) 带百分比的进度框，可取消；
     * 2) 下载/安装失败时弹出手动方案（加速器直链 + 已保存的安装包路径）。
     */
    private fun downloadAndInstall(info: UpdateInfo) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d + 0.5f).toInt()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(2))
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val label = TextView(this).apply {
            text = "0%"
            textSize = 15f
        }
        box.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)))
        box.addView(
            label,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_downloading_titled, info.version))
            .setView(box)
            .setNegativeButton(R.string.update_btn_cancel) { _, _ -> updateJob?.cancel() }
            .setCancelable(false)
            .create()
        dialog.show()

        updateJob = lifecycleScope.launch {
            val apk = withContext(Dispatchers.IO) {
                UpdateManager.download(this@MainActivity, info) { p ->
                    runOnUiThread {
                        bar.progress = p
                        label.text = "$p%"
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            dialog.dismiss()
            if (apk == null) {
                toast(getString(R.string.update_download_fail))
                showManualUpdateDialog(info, null)
                return@launch
            }
            when (UpdateManager.install(this@MainActivity, apk)) {
                UpdateManager.InstallResult.DISPATCHED -> {
                    toast(getString(R.string.update_opening_installer))
                    watchInstallLaunch(info, apk)
                }
                // 权限页已打开，同时给出手动方案（安装包已经下载好，不必重下）
                else -> showManualUpdateDialog(info, apk.absolutePath)
            }
        }
    }

    /**
     * 发起安装后盯一眼：8 秒后如果还停留在本界面，说明安装界面根本没起来。
     *
     * 手机（Android 10+）上，会话安装的确认界面是靠广播里启动的，会被后台启动限制静默拦掉；
     * 所以第一轮改由前台 Activity 直接发 Intent 拉起系统安装器（这条路不受该限制），
     * 再不行才落到手动安装对话框，保证任何机型都不会"什么也不发生"。
     */
    private fun watchInstallLaunch(info: UpdateInfo, apk: java.io.File, attempt: Int = 0) {
        uiHandler.postDelayed({
            if (isFinishing || isDestroyed || !hasWindowFocus()) return@postDelayed
            if (attempt == 0) {
                when (UpdateManager.retryInstallWithIntent(this, apk)) {
                    UpdateManager.InstallResult.DISPATCHED -> {
                        toast(getString(R.string.update_opening_installer))
                        watchInstallLaunch(info, apk, 1)
                    }
                    else -> showManualUpdateDialog(info, apk.absolutePath)
                }
            } else {
                showManualUpdateDialog(info, apk.absolutePath)
            }
        }, 8_000L)
    }

    /** 自动安装失败时的兜底提示：可复制的加速器直链 + 已保存的安装包路径 */
    private fun showManualUpdateDialog(info: UpdateInfo, apkPath: String?) {
        val link = UpdateManager.manualDownloadUrl(info.apkUrl)
        val msg = buildString {
            append(getString(R.string.update_manual_intro))
            append("\n\n1. ")
            append(getString(R.string.update_manual_link_hint))
            append("\n")
            append(link)
            if (!apkPath.isNullOrBlank()) {
                append("\n\n2. ")
                append(getString(R.string.update_manual_path_hint))
                append("\n")
                append(apkPath)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_manual_title))
            .setMessage(msg)
            .setPositiveButton(R.string.update_btn_copy_link) { _, _ -> copyLink(link) }
            .setNegativeButton(R.string.update_btn_close, null)
            .show()
    }

    private fun copyLink(link: String) {
        try {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("IPTV update url", link))
            toast(getString(R.string.update_link_copied))
        } catch (t: Throwable) {
            toast(link)
        }
    }

    /**
     * 依据所有「已启用」的直播源重建频道列表。
     * 同名频道会合并线路；用户手动改过的台标在重建时保留。
     */
    private fun rebuildChannelsFromSources() {
        // 先记下手动台标，重建后回填，避免开关直播源导致用户设置丢失
        val oldOverrides = repo.loadChannels()
            .associateBy { it.normalizedName() }
            .mapValues { it.value.logoOverride }

        val sources = repo.getPlaylistSources().filter { it.enabled }
        channels = M3uParser.merge(sources.map { M3uParser.parse(it.raw, it.url) })
        channels.forEach { ch ->
            oldOverrides[ch.normalizedName()]?.let { ov ->
                if (ov.isNotBlank()) ch.logoOverride = ov
            }
        }
        repo.saveChannels(channels)

        buildGroups()
        // 当前分组可能因为删除直播源而消失，回落到「全部」
        if (currentGroup != "ALL" && channels.none { it.group == currentGroup }) currentGroup = "ALL"
        applyFilter(currentGroup)
    }

    /**
     * 静默应用刷新结果：把最新解析出的线路就地写回内存里的 Channel 对象。
     *
     * 关键：保持 Channel 对象引用不变，只替换它的 sources 内容。列表适配器、
     * filteredChannels 与 PlayerManager 持有的都是同一批对象，于是用户下一次
     * 换台时 openChannel() 取到的就是最新地址——等于"换台一瞬间直接换掉"。
     *
     * 全程不重建列表、不切分组、不刷适配器、不弹提示、不碰播放器，
     * 正在观看的这一路完全不被打扰，真正做到不知不觉。
     */
    private fun applyRefreshedChannelsSilently(fresh: List<Channel>) {
        if (fresh.isEmpty()) return

        // 用户手动设置过的台标要保留，不能被订阅源刷新冲掉
        val overrides = channels.associateBy { it.normalizedName() }.mapValues { it.value.logoOverride }
        fresh.forEach { ch ->
            overrides[ch.normalizedName()]?.let { ov -> if (ov.isNotBlank()) ch.logoOverride = ov }
        }

        val freshByName = fresh.associateBy { it.normalizedName() }
        val merged = channels.toMutableList()
        // 同名频道：就地替换线路（保持对象引用），解析为空的跳过以免误伤正在播放的频道
        merged.forEach { old ->
            val new = freshByName[old.normalizedName()] ?: return@forEach
            if (new.sources.isEmpty()) return@forEach
            old.sources.clear()
            old.sources.addAll(new.sources)
            old.logo = new.logo
            old.tvgId = new.tvgId
        }
        // 订阅源里新增的频道加进内存，下一次 applyFilter 时会自然出现在列表里
        val oldNames = merged.map { it.normalizedName() }.toSet()
        fresh.forEach { ch -> if (ch.normalizedName() !in oldNames) merged.add(ch) }

        channels = merged
        repo.saveChannels(channels)
    }

    /**
     * 排期订阅源定时刷新。档位 0=关闭时不排任何任务。
     * 每次调用都先撤销旧任务并递增序号，避免改档位后旧循环还在跑。
     */
    override fun scheduleSourceRefresh() {
        sourceRefreshRunnable?.let { uiHandler.removeCallbacks(it) }
        sourceRefreshRunnable = null
        sourceRefreshSeq++ // 让进行中的旧刷新协程结果作废
        val minutes = playSettings.sourceRefreshMin
        if (minutes <= 0) return
        val periodMs = minutes * 60_000L
        val runnable = object : Runnable {
            override fun run() {
                val seq = sourceRefreshSeq
                if (seq != sourceRefreshSeq) return
                performSourceRefresh(seq)
                // 无论本轮成功失败，按当前档位继续排下一轮
                val nextMin = playSettings.sourceRefreshMin
                if (nextMin > 0 && seq == sourceRefreshSeq) {
                    uiHandler.postDelayed(this, nextMin * 60_000L)
                }
            }
        }
        sourceRefreshRunnable = runnable
        uiHandler.postDelayed(runnable, periodMs)
    }

    /**
     * 启动时按需刷新订阅：距上次拉取超过 10 分钟就重拉一次。
     *
     * 为什么需要：服务端的线路排序（降权、新增源）只体现在新下载的列表里，
     * 客户端不改数据就永远播旧顺序。定时刷新默认是关的，所以这里兜一层。
     * 10 分钟内反复启动不会重复下载；下载失败由 performSourceRefresh 内部
     * 保留旧缓存，不会把源刷空。
     */
    private fun refreshSubscriptionOnStart() {
        val prefs = getSharedPreferences("iptv_start_refresh", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last_at", 0L) < 10 * 60_000L) return
        if (repo.getPlaylistSources().none { it.enabled && it.url.startsWith("http", true) }) return
        prefs.edit().putLong("last_at", now).apply()
        performSourceRefresh(sourceRefreshSeq)
    }

    /**
     * 服务端提示订阅已过期（上报回执带 refresh）：立刻跑一轮刷新。
     * 与定时刷新共用同一套逻辑，成功后会静默 resync 正在播放的频道。
     */
    override fun refreshPlaylistNow() {
        performSourceRefresh(sourceRefreshSeq)
    }

    /**
     * 执行一轮订阅源刷新：只下载 URL 类型且已启用的源。
     * 下载失败或解析不到频道时保留本地缓存（什么都不写），绝不把源清空。
     * 成功后静默就地更新内存里的频道线路，不重建列表、不弹提示、不打断观看；
     * 新地址在下一次换台那一刻生效。
     */
    override fun performSourceRefresh(seq: Int) {
        val targets = repo.getPlaylistSources().filter { it.enabled && it.url.startsWith("http", true) }
        if (targets.isEmpty()) {
            sourceRefreshLastResult = "没有可刷新的在线源"
            return
        }
        lifecycleScope.launch {
            var updated = 0
            var failReason = ""
            // 解析 1800+ 行的聚合源在主线程会明显卡顿，整段下载+解析都放在 IO
            var fresh: List<Channel> = emptyList()
            withContext(Dispatchers.IO) {
                for (s in targets) {
                    if (seq != sourceRefreshSeq) return@withContext
                    val result = PlaylistLoader.load(s.url, true)
                    if (result.isFailure) {
                        if (failReason.isBlank()) {
                            failReason = "下载失败：${result.exceptionOrNull()?.message ?: "网络异常"}"
                        }
                        continue
                    }
                    val raw = result.getOrNull() ?: continue
                    // 解析不到频道视为失败，保留旧 raw，不用空内容覆盖缓存
                    if (M3uParser.parse(raw, s.url).isEmpty()) {
                        if (failReason.isBlank()) failReason = "内容解析不到频道"
                        continue
                    }
                    repo.updatePlaylistSource(s.id, raw = raw)
                    updated++
                }
                if (updated > 0) {
                    val enabled = repo.getPlaylistSources().filter { it.enabled }
                    fresh = M3uParser.merge(enabled.map { M3uParser.parse(it.raw, it.url) })
                }
            }
            if (seq != sourceRefreshSeq) return@launch
            if (updated > 0 && fresh.isNotEmpty()) {
                // 只有真正拉到新内容才计数，避免「显示刷新了但什么都没变」的假成功
                sourceRefreshCount++
                sourceRefreshLastResult = "成功更新 $updated 个源"
                // 静默就地更新：只把最新线路写回内存里的频道对象，不重建列表、不弹提示。
                applyRefreshedChannelsSilently(fresh)
                // 正在观看：若当前这条线路已被新数据淘汰，就地换到新线路（不退出播放页）。
                // 线路还在则只修正索引，用户完全无感。
                if (pagePlayer.visibility == View.VISIBLE) {
                    currentChannel?.let { ch -> resyncPlayingSilently(ch) }
                }
            } else {
                sourceRefreshLastResult = if (failReason.isBlank()) "内容无变化" else failReason
            }
        }
    }

    /**
     * 观看中静默同步线路：数据已在 applyRefreshedChannelsSilently 里就地换好，
     * 这里只负责让播放器跟上，并保证状态栏不会残留旧错误提示。
     */
    private fun resyncPlayingSilently(channel: Channel) {
        val pm = playback.playerManager ?: return
        // VLC 兜底内核接管期间（MP2/AC3 等软解频道）不动 Exo，否则会和兜底内核抢画面。
        // 这类频道本来就走独立内核，等下次正常换台再同步即可。
        if (playback.fallbackPlayer != null) return
        val switched = pm.resyncPlayingChannel(channel)
        if (switched) {
            // 真的换了线路：更新线路标签，状态回到「连接中」，让用户知道画面会重连一次
            val total = channel.sources.size
            val idx = pm.playingSourceIndex
            currentLineLabel = if (total > 1 && idx >= 0) "线路 ${idx + 1}/$total" else "直播"
            setStatus("$currentLineLabel · 订阅源已更新，正在连接…", R.color.yellow)
        }
    }

    /** 根据频道分组生成标签栏 */
    private fun buildGroups() {
        groupContainer.removeAllViews()
        val groups = mutableListOf("ALL")
        channels.forEach { ch ->
            val g = ch.group.ifBlank { "默认" }
            if (!groups.contains(g)) groups.add(g)
        }
        groups.forEach { g ->
            val label = if (g == "ALL") getString(R.string.group_all) else g
            // 用 TextView 而不是 Button：主题是 MaterialComponents，Button(this) 实际是
            // MaterialButton，自带约 24dp 的 insetLeft/insetRight，minWidth=0 和 setPadding
            // 都管不到它，标签会被撑到 ~80dp，手机上第四个「其它」被挤出屏幕。
            // TextView 没有这套 inset，padding 就是真实宽度，标签按「文字 + padding」测量，
            // 四个 2 字标签约 46dp×4 + 间距，360dp 手机上可完整显示，仍可横向滑动。
            val chip = TextView(this).apply {
                setBackgroundResource(R.drawable.bg_chip)
                text = label
                gravity = android.view.Gravity.CENTER
                isClickable = true
                isFocusable = true
                // TextView.setTextSize 默认按 sp 解释；getDimension 返回 px，除以 scaledDensity 换成 sp
                textSize = resources.getDimension(R.dimen.chip_text) /
                        resources.displayMetrics.scaledDensity
                // 内容自适应 + 60dp 最小宽度 + 单行省略：四字标签不再被固定宽度折断，
                // 溢出交给横向滚动（方案 3.2 / 5.2）。
                val chipW = LinearLayout.LayoutParams.WRAP_CONTENT
                val padH = if (isTvUi()) dp(16) else dp(12)
                val gapEnd = if (isTvUi()) dp(10) else dp(8)
                layoutParams = LinearLayout.LayoutParams(
                    chipW,
                    resources.getDimensionPixelSize(R.dimen.chip_height)
                ).apply { setMargins(0, 0, gapEnd, 0) }
                setPadding(padH, 0, padH, 0)
                minWidth = resources.getDimensionPixelSize(R.dimen.chip_width)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setOnClickListener { applyFilter(g) }
            }
            // 文字色必须由 chip_text_color selector 驱动：选中白底配黑字、未选中次级灰字。
            // 本改版曾经删掉这一句，TextView 就退回主题默认白色 → 选中的白底上白字看不见。
            // 用 ColorStateList 而不是单一颜色，isSelected 切换时系统会自动换色。
            chip.setTextColor(ContextCompat.getColorStateList(this, R.color.chip_text_color))
            if (g == currentGroup) updateChipSelected(chip, true)
            groupContainer.addView(chip)
        }
        groupKeys = groups
    }

    /** 应用分组筛选 + 收藏页签 + 搜索词（三者叠加） */
    private fun applyFilter(group: String) {
        currentGroup = group
        var list = if (group == "ALL") channels else channels.filter { it.group == group }
        if (listTab == ListTab.FAVORITE) list = list.filter { favorites.isFavorite(it) }
        if (searchQuery.isNotBlank()) {
            val q = searchQuery.lowercase(Locale.getDefault())
            // 编号要跟界面显示一致：界面用的是「分组+收藏过滤后」列表的下标 +1，
            // 不能用 channels 全量下标，否则分组筛选后搜「1」命中的不是你看到的第 1 个。
            list = list.filterIndexed { index, ch ->
                ch.name.lowercase(Locale.getDefault()).contains(q) ||
                    (index + 1).toString() == q ||
                    (cachedProgram(ch).lowercase(Locale.getDefault()).contains(q))
            }
        }
        filteredChannels = list
        // 同步标签选中态
        for (i in 0 until groupContainer.childCount) {
            val child = groupContainer.getChildAt(i) as TextView
            val g = if (i == 0) "ALL" else child.text.toString()
            val isSelected = g == group
            updateChipSelected(child, isSelected)
            // 文字色由 chip_text_color selector 跟随 isSelected 自动切换，不再手动 setTextColor
        }
        adapter.submitList(filteredChannels, phoneLayout = !isTvUi(), playingName = currentChannel?.name)
        tvChannelCount.text = "${filteredChannels.size} ${getString(R.string.channel_count)}"
        tvHeaderCount.text = "${filteredChannels.size} ${getString(R.string.channel_count)}"
        tvEmpty.text = getString(
            if (listTab == ListTab.FAVORITE && searchQuery.isBlank())
                R.string.favorite_empty else R.string.search_empty
        )
        tvEmpty.visibility = if (filteredChannels.isEmpty()) View.VISIBLE else View.GONE
        // 左右滑动切分组后，把选中的分组标签滚到可见区域
        groupScroller.post { ensureGroupChipVisible() }

        // Hero 默认展示第一个频道
        focusedChannel = filteredChannels.firstOrNull()
        focusedChannel?.let { updateHero(it) }

        // 手机、TV 频道卡片都要显示「当前播放内容」：后台按频道名批量取 EPG 写入缓存，
        // 加载完一格刷新一格（卡片只从缓存读，滑动时零网络开销）
        // TV 之前传 -1 会一次并发 137 个频道，112114 接口直接限流/超时、全部加载不出来；
        // 现在两端都只预取首屏附近（TV 24 个、手机 40 个），其余频道等焦点落到它时由 loadHeroEpg 按需拉取。
        preloadCardEpg(count = if (isTvUi()) 24 else 40)
    }

    /**
     * 给频道卡片批量预加载「正在播放」节目名。
     *
     * 设计要点：
     *  - 手机、TV 都要显示当前节目；手机一次只预取一屏附近，避免上百个频道同时打接口；
     *  - 限制并发 3，避免上百个频道同时打接口把老盒子/接口拖垮；
     *  - 命中缓存的频道 getNowNext 会立即返回，只有真正缺数据的才发请求；
     *  - 每完成一个就按频道引用回查位置刷新对应卡片，不整体重排、不抢焦点；
     *  - 切分组/搜索/退出时取消旧任务，旧结果不会错刷到新列表。
     */
    private fun preloadCardEpg(fromIndex: Int = 0, count: Int = 40) {
        epgPreloadJob?.cancel()
        val all = filteredChannels.toList()
        if (all.isEmpty()) return
        val from = fromIndex.coerceIn(0, all.size - 1)
        val end = if (count < 0) all.size else (from + count).coerceAtMost(all.size)
        val snapshot = all.subList(from, end).toList()
        epgPreloadJob = lifecycleScope.launch {
            // 并发 3：既能把首屏节目名填满，又不会在弱网/老盒子上造成请求风暴
            val gate = kotlinx.coroutines.sync.Semaphore(3)
            withContext(Dispatchers.IO) {
                snapshot.map { ch ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            epgManager.getNowNext(ch.name, ch.tvgId)
                        }
                        // 缓存已写入，回主线程刷新这一格；按引用找位置，列表变动时跳过
                        withContext(Dispatchers.Main) {
                            val idx = filteredChannels.indexOfFirst { it === ch }
                            if (idx >= 0) adapter.notifyItemChanged(idx)
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun updateChipSelected(btn: TextView, selected: Boolean) {
        btn.isSelected = selected
    }

    /** 左右滑动频道列表时切换分组 */
    private fun switchGroupBy(delta: Int) {
        if (groupKeys.size < 2) return
        val current = groupKeys.indexOf(currentGroup).let { if (it < 0) 0 else it }
        val target = (current + delta).coerceIn(0, groupKeys.size - 1)
        if (target == current) return
        applyFilter(groupKeys[target])
        recyclerView.scrollToPosition(0)
        toast(if (groupKeys[target] == "ALL") getString(R.string.group_all) else groupKeys[target])
    }

    /** 让当前分组标签在横向标签栏中保持可见 */
    private fun ensureGroupChipVisible() {
        val idx = groupKeys.indexOf(currentGroup)
        if (idx < 0 || idx >= groupContainer.childCount) return
        val chip = groupContainer.getChildAt(idx)
        val target = chip.left - groupScroller.width / 2 + chip.width / 2
        groupScroller.smoothScrollTo(target.coerceAtLeast(0), 0)
    }

    /** 焦点频道变化时更新顶部推荐卡（TV 由方向键驱动，触屏由滚动/滑动驱动） */
    private fun updateHero(channel: Channel) {
        focusedChannel = channel
        tvHeroTitle.text = channel.name
        // 手机迷你条只显示当前节目（设计图），不再显示「分组 · N条线路」
        tvHeroSub.text = cachedProgram(channel)
        loadLogoInto(ivHeroLogo, channel)
        // TV 底部状态栏：节目名 + 线路数（频道名已移到左侧栏左下角）
        tvStatusFocus.text = channel.name
        tvStatusProgram.text = cachedProgram(channel)
        tvStatusLines.text = "${channel.sources.size} ${getString(R.string.source_count)}"
        // 左侧导航栏左下角同步显示当前焦点频道名
        updateNavPlaying(channel)

        // 先复位，防抖后异步加载节目单
        tvHeroEpg.text = getString(R.string.hero_playing)
        tvHeroEpgNext.visibility = View.GONE
        uiScheduler.postDelayed(TOKEN_HERO_EPG, 250L) { loadHeroEpg(channel) }
    }

    /** 焦点卡 EPG：序号校验，快速滑动时只保留最后一次的结果 */
    private fun loadHeroEpg(channel: Channel) {
        val seq = ++heroEpgSeq
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                epgManager.getNowNext(channel.name, channel.tvgId)
            }
            if (seq != heroEpgSeq || focusedChannel !== channel) return@launch

            val fmt = java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
                timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            }
            val now = result?.now
            // 只展示「当前播放」信息：不显示「接下来」，避免占两行、也符合设计图
            if (now == null) {
                tvHeroEpg.text = getString(R.string.hero_playing)
                tvHeroEpgNext.visibility = View.GONE
                return@launch
            }

            val label = "${now.title} · ${fmt.format(java.util.Date(now.start))}"
            // 手机迷你条：拉到 EPG 后回填当前节目（updateHero 时缓存可能还是空的，只显示了分组名）
            tvHeroSub.text = label
            // TV 底部状态栏的节目信息跟随 EPG 实时刷新
            tvStatusProgram.text = label
            tvHeroEpg.text = label
            tvHeroEpgNext.visibility = View.GONE

            // 焦点频道的 EPG 已经拉到并写进缓存，顺手回刷网格里这一格。
            // TV 不批量预加载全部频道（会把接口打挂），就靠焦点走到哪补到哪；
            // 按引用找位置，列表已变化时跳过，不抢焦点。
            val idx = filteredChannels.indexOfFirst { it === channel || it.normalizedName() == channel.normalizedName() }
            if (idx >= 0) adapter.notifyItemChanged(idx)
        }
    }

    /** 触屏：列表滚动后，焦点卡跟随第一个可见频道 */
    private fun updateHeroFromFirstVisible() {
        val lm = recyclerView.layoutManager as? GridLayoutManager ?: return
        val pos = lm.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION || pos >= filteredChannels.size) return
        val channel = filteredChannels[pos]
        if (channel !== focusedChannel) updateHero(channel)
    }

    /** 触屏：左右滑动焦点卡，切换到上/下一个频道并同步滚动列表 */
    private fun stepHero(delta: Int) {
        if (filteredChannels.isEmpty()) return
        val current = filteredChannels.indexOfFirst { it === focusedChannel }.let { if (it < 0) 0 else it }
        val target = (current + delta).coerceIn(0, filteredChannels.size - 1)
        if (target == current) return
        recyclerView.smoothScrollToPosition(target)
        updateHero(filteredChannels[target])
    }

    /** 直播源管理入口：可同时添加多份源，勾选启用、改名或删除 */
    private fun showSourceManager() {
        val dialog = SourceManagerDialog(
            this,
            lifecycleScope,
            repo,
            onAdd = { name, content, isUrl -> addPlaylistSource(name, content, isUrl) },
            onChanged = { rebuildChannelsFromSources() },
            onEpgChanged = {
                // 保存新接口后立即用新接口重取：清缓存 + 重新预加载列表 + 刷新焦点迷你条，
                // 否则用户停留在列表页时不会自动刷新，看起来像「填了没反应」
                epgManager.clearCache()
                preloadCardEpg(count = if (isTvUi()) 24 else 40)
                focusedChannel?.let { updateHero(it) }
            },
            // 手机/平板上用相机直接扫二维码；电视没有相机，对话框会自动隐藏该按钮
            onRequestScan = { onResult -> requestQrScan(onResult) }
        )
        dialog.setOnDismissListener { sourceDialog = null }
        sourceDialog = dialog
        dialog.show()
    }

    /**
     * 发起相机扫码添加直播源。
     *
     * 相机被系统禁用、设备无相机、或预览页启动失败时，给出明确提示而不是静默失败 ——
     * 用户点了按钮却什么都没发生，是最难排查的一种「没反应」。
     */
    private fun requestQrScan(onResult: (String) -> Unit) {
        pendingScanCallback = onResult
        try {
            val intent = Intent(this, QrScanActivity::class.java)
                .putExtra(QrScanActivity.EXTRA_PROMPT, getString(R.string.source_scan_hint))
            scanQrLauncher.launch(intent)
        } catch (t: Throwable) {
            pendingScanCallback = null
            toast(getString(R.string.source_scan_no_camera))
        }
    }

    /** 关于 / 版本信息 / 检查更新 / 开发者二维码 */
    private fun showAboutDialog() {
        AboutDialog(this, lifecycleScope) { info -> showUpdateDialog(info) }.show()
    }

    /**
     * 新增一份直播源：URL 先下载正文再落库（离线也能重建列表），
     * 文本源直接保存。添加完成后刷新管理弹窗与频道网格。
     */
    private fun addPlaylistSource(name: String, text: String, isUrl: Boolean) {
        toast(getString(R.string.loading))
        lifecycleScope.launch {
            val raw = if (isUrl) {
                val result = withContext(Dispatchers.IO) { PlaylistLoader.load(text, true) }
                result.getOrElse { e ->
                    toast("添加失败：${e.message}")
                    return@launch
                }
            } else {
                text
            }
            val parsed = M3uParser.parse(raw, if (isUrl) text else "")
            if (parsed.isEmpty()) {
                toast("未解析到频道，请检查直播源格式")
                return@launch
            }
            val source = repo.addPlaylistSource(name, if (isUrl) text else "", raw)
            currentGroup = "ALL"
            rebuildChannelsFromSources()
            sourceDialog?.refresh()
            toast("已添加「${source.name}」，当前共 ${channels.size} 个频道")
        }
    }

    /** 自动跳台限速与上限：整片频道都不可播时不能无限跳下去 */
    private var autoHopAtMs = 0L
    private var autoHopCount = 0
    private var autoHopInFlight = false

    /**
     * 频道只有一条线路、且这条线路播不出来时的兜底：自动切到下一个频道。
     *
     * 为什么需要：单线路频道没有备用源可换，换源逻辑只能判「所有线路均无法播放」，
     * 用户就会一直盯着一个放不了的台。这里改成直接跳下一个，和遥控上下键同一套流程。
     * 限速 3 秒、连续最多 5 个，避免整个列表都不可播时一路跳到底、毫无反馈。
     */
    override fun advanceToNextChannelOnFailure() {
        if (pagePlayer.visibility != View.VISIBLE) return
        val now = System.currentTimeMillis()
        if (now - autoHopAtMs < 3_000L) return
        if (autoHopCount >= 5) {
            toast("连续多个频道都无法播放，已停止自动换台")
            return
        }
        autoHopAtMs = now
        autoHopCount++
        autoHopInFlight = true
        toast("本频道没有可用线路，已自动切到下一个频道")
        switchLiveChannel(1)
        autoHopInFlight = false
    }

    /**
     * 直播页换台：相对「当前正在播放的频道」切到上/下一个。
     * 只做交互层的事（更新焦点卡、滚动列表），最终仍复用 openChannel，
     * 播放引擎（播放器实例、缓冲/锁台/看门狗）完全不变，因此不影响播放流畅度。
     * [delta] = -1 上一个，+1 下一个；到头/到尾不循环，给一次提示。
     */
    private fun switchLiveChannel(delta: Int) {
        if (filteredChannels.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastLiveSwitchMs < 350L) return  // 防抖：长按/连续滑动不至于瞬间跳过多个台
        val base = currentChannel ?: focusedChannel
        val cur = filteredChannels.indexOfFirst { it === base }
            .let { if (it < 0) 0 else it }
        val target = (cur + delta).coerceIn(0, filteredChannels.size - 1)
        if (target == cur) {
            toast(if (delta > 0) "已是最后一个频道" else "已是第一个频道")
            lastLiveSwitchMs = now
            return
        }
        lastLiveSwitchMs = now
        val ch = filteredChannels[target]
        updateHero(ch)                       // 同步焦点卡，退出播放后列表停在对应频道
        recyclerView.scrollToPosition(target)
        openChannel(ch)                      // 复用既有起播流程，不碰播放引擎
    }

    /**
     * 左侧导航栏左下角：当前焦点频道名（只显示名称，不带「正在播放/焦点」前缀）。
     *
     * 底部状态栏空间有限，频道名移到这里后字号可以更大；
     * 长频道名不截断：autoSize 23sp→15sp + 最多 2 行。
     */
    override fun updateNavPlaying(channel: Channel?) {
        val name = channel?.name?.trim().orEmpty()
        val show = isTvUi() && name.isNotEmpty()
        // 只要频道名，不要「正在播放」这类前缀
        tvNavPlayingLabel.visibility = View.GONE
        tvNavPlayingName.visibility = if (show) View.VISIBLE else View.GONE
        tvNavPlayingName.text = name
    }

    /** 打开频道开始播放（起播流程见 [PlaybackController.openChannel]） */
    override fun openChannel(channel: Channel) {
        // 用户手动换台时清零自动跳台计数；自动跳台自身引起的 openChannel 不清零，
        // 否则「连续跳台上限」永远触发不了，整个列表都不可播时会一直跳。
        if (!autoHopInFlight) autoHopCount = 0
        playback.openChannel(channel)
    }

    /** 手动换源：弹出当前频道全部线路由用户指定 */
    private fun switchSourceManually() {
        playback.switchSourceManually()
    }

    /** TV 播放页右键：顺序切到下一条线路 */
    private fun switchSourceNext() {
        playback.switchSourceNext()
    }

    /** 仅手机进入横屏；平板/TV 保持原方向 */
    private fun isPhone(): Boolean = !resources.getBoolean(R.bool.is_tablet)

    /** TV/盒子：由系统 uiMode 判定，焦点只跟随遥控器方向键 */
    private fun isTv(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
            Configuration.UI_MODE_TYPE_TELEVISION

    private fun loadLogoInto(image: ImageView, channel: Channel) {
        // 先放本地绘制台标：离线也立刻有图；有网络台标再覆盖
        val local = LogoHelper.localLogo(this, channel, 256)
        image.setImageBitmap(local)
        val url = LogoHelper.resolve(channel) ?: return
        image.load(url) {
            crossfade(true)
            listener(onError = { _, _ -> image.setImageBitmap(local) })
        }
    }

    /** 加载当前频道的节目单 */
    override fun loadEpg(channel: Channel) {
        epgPanel.visibility = View.GONE
        uiScheduler.cancel(TOKEN_HIDE_EPG)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                epgManager.getNowNext(channel.name, channel.tvgId)
            }
            if (currentChannel != channel || result == null) return@launch
            val now = result.now
            val next = result.next
            if (now == null && next == null) return@launch

            val fmt = java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
                timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            }
            if (now != null) {
                val pct = ((System.currentTimeMillis() - now.start).toFloat() / (now.end - now.start) * 100)
                    .coerceIn(0f, 100f).toInt()
                tvEpgTime.text = "正在播放 · ${fmt.format(java.util.Date(now.start))}–${fmt.format(java.util.Date(now.end))} · 已过 $pct%"
                tvEpgNow.text = now.title
            } else {
                tvEpgTime.text = "节目单"
                tvEpgNow.text = "当前无节目信息"
            }
            tvEpgNext.text = next?.let {
                "接下来 ${fmt.format(java.util.Date(it.start))} · ${it.title}"
            } ?: ""
            epgPanel.visibility = View.VISIBLE
            uiScheduler.postDelayed(TOKEN_HIDE_EPG, 8000L) { epgPanel.visibility = View.GONE }
        }
    }

    /** 自动去黑边的三种结果：不动 / 裁切铺满 / 拉伸铺满 */
    private enum class CropMode { NONE, CROP, STRETCH }

    /**
     * 按「设备屏幕形状 + 画面比例」决定怎么摆画面。**这是唯一的一处决策点**，
     * 主内核（Exo）和兜底内核（VLC）都走它，手机上再也不会出现「Exo 一套、软解另一套」。
     *
     * 核心判据是比例差 d = 屏幕比例 / 画面比例（d > 1 = 画面比屏幕窄，左右留黑）：
     *  - d ≤ 1.40：裁掉的那点边缘最多只有每边 14%，用「裁切铺满」换整屏最划算。
     *    典型：手机横屏看 16:9（d≈1.22，每边裁 9%，几乎看不出来）、电视看 4:3（d≈1.33）。
     *  - d > 1.40：裁起来就肉疼了（手机看 4:3 要裁掉 39% 高度），宁可居中留黑边，
     *    画质完整、不变形 —— 这就是「要么黑边、要么显示不全」的解：不裁，也不放大。
     *  - d < 0.98：画面比屏幕宽（宽银幕），黑边在上下，裁切会切掉左右内容，不动。
     */
    private fun decideCrop(d: Float): CropMode {
        if (!playSettings.autoCrop) return CropMode.NONE
        if (playSettings.zoomMode != "fit") return CropMode.NONE
        if (d <= 0.1f) return CropMode.NONE
        // 用户手动覆盖：1 一律裁切 / 2 一律原比例 / 3 一律拉伸
        when (playSettings.autoCropStrength) {
            1 -> return if (kotlin.math.abs(d - 1f) > 0.02f) CropMode.CROP else CropMode.NONE
            2 -> return CropMode.NONE
            3 -> return if (d > 1.02f) CropMode.STRETCH else CropMode.NONE
        }
        return when {
            d in 0.98f..1.02f -> CropMode.NONE     // 已经严丝合缝
            d > 1.02f && d <= 1.40f -> CropMode.CROP
            else -> CropMode.NONE
        }
    }

    /**
     * 应用画面比例与自定义缩放。
     * 自定义缩放不依赖 TextureView 的 scale 属性，而是直接放大/缩小视图实际尺寸并居中，
     * SurfaceView（老盒子默认）也能正确生效。
     */
    override fun applyVideoLayout() {
        // 自动去黑边只在「适应屏幕」时接管：用户手动选了裁切/拉伸/自定义缩放，就以用户为准，
        // 否则会出现「我明明选了裁切，它又给我改回去」的怪异行为。
        //
        // 还必须加一道几何闸：只有「画面比窗口窄」时铺满才有意义。
        // 竖屏看 16:9 画面时情况正相反（画面比窗口宽），铺满=把左右各切掉七成，
        // 而转屏瞬间 videoHost 可能还是旧方向、cropMode 还留着横屏的 STRETCH，
        // 于是竖屏第一帧就被套上横屏的结论 —— 这就是「转竖屏后画面变成一小条」的成因。
        val autoActive = cropMode != CropMode.NONE &&
            playSettings.zoomMode == "fit" && videoNarrowerThanHost()
        // 片源自带黑边：轨道比例与屏幕一致，Media3 的 ZOOM 不会裁任何东西，
        // 只能把视图整体放大，让外围黑边被父容器裁掉。
        val contentScalePct = if (!autoActive &&
            playSettings.zoomMode == "fit" && contentCropPct > 100
        ) contentCropPct else 0
        // 去黑边的实现方式是「铺满」：画面放大到刚好盖住整屏，多出来的部分裁掉。
        //
        // 1.58 的实现是「把播放视图撑到比屏幕还大」，在 SurfaceView（盒子默认渲染方式）
        // 上并不可靠：撑出屏幕的图层会被系统压回可见范围，画面没有跟着变大，外面的黑底
        // 却变大了 —— 用户看到的正是「放大了，左右黑边反而更多」。
        // 改用 Media3 自己的裁切模式，由 AspectRatioFrameLayout 算裁切、不动视图尺寸，
        // 结果确定、不闪不抖，SurfaceView / TextureView 都一样。
        val mode = when {
            !autoActive -> playSettings.zoomMode
            cropMode == CropMode.STRETCH -> "stretch"
            else -> "crop"
        }
        // 兜底内核（VLC）有自己的一套画面比例计算，同步应用同一份决策。
        //
        // 关键：VLC 的「自动去黑边」必须走 ScaleType，**绝不能改 SurfaceView 尺寸**。
        // 尺寸一变，libvlc 就认为窗口变了，要重建整条 vout 管线（2–5 秒），而黑边判断
        // 恰好发生在起播后几秒 —— 这就是「切到软解后播 5 秒左右突然卡住」的成因。
        playback.fallbackPlayer?.let { fb ->
            if (contentScalePct > 0) {
                // 内容黑边：与「自定义缩放」同一套实现，把视频层整体放大后居中
                fb.setAutoFill(false)
                fb.setStretchAspect(0f)
                fb.setFitAspect(0f)
                fb.applyLayout("scale", contentScalePct)
                return@let
            }
            val vlcCrop = autoActive && cropMode == CropMode.CROP
            val vlcStretch = autoActive && cropMode == CropMode.STRETCH
            fb.setAutoFill(vlcCrop)
            // 拉伸铺满：把「视频比例」交给兜底内核，让它用这个比例去建渲染缓冲，
            // 再由 SurfaceView 把缓冲拉到整屏 —— 完全绕开 setVideoScale
            // （1.61 实测那套在这台机器上一点效果都没有，VLC 视频输出压根不认缩放指令）。
            val videoAspect = if (lastVideoH > 0 && lastVideoW > 0) lastVideoW.toFloat() / lastVideoH else 0f
            fb.setStretchAspect(if (vlcStretch) videoAspect else 0f)
            // 竖屏 + 适应屏幕：直接把视频层做成视频矩形，从第一帧起就是最终几何。
            // 竖屏下窗口比例（约 0.46）和视频比例（1.78）差得最远，libvlc 的
            // 「先按窗口建 vout、再在里面缩放」会表现为「先往左右拉、再上下缩」；
            // 视图本身就等于视频矩形后，窗口比例与视频一致，那两下都不再发生。
            val portrait = if (videoHost.width > 0 && videoHost.height > 0) {
                videoHost.height > videoHost.width
            } else {
                // 宿主还没布局完时按系统方向判断，否则竖屏首个频道会漏掉这一档
                resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            }
            val vlcFit = portrait && playSettings.zoomMode == "fit" && !vlcCrop && !vlcStretch
            fb.setFitAspect(if (vlcFit) videoAspect else 0f)
            val vlcMode = when {
                vlcCrop -> "fit"          // 由 SURFACE_FILL 负责裁切
                vlcStretch -> "fit"       // 由缓冲比例负责铺满（best-fit 进缓冲即满）
                else -> playSettings.zoomMode
            }
            fb.applyLayout(vlcMode, if (autoActive) 100 else playSettings.zoomScalePct)
        }
        val pv = playback.playerViewRef ?: return
        pv.resizeMode = when (mode) {
            "stretch" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            "crop" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        pv.post {
            val lp = pv.layoutParams as? FrameLayout.LayoutParams
                ?: FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            // 只有用户自己选的「自定义缩放」和「片源内容黑边」还靠撑大视图实现：
            // Media3 没有按百分比的放大。比例不符的自动去黑边仍走 RESIZE_MODE_ZOOM。
            val scalePct = when {
                mode == "scale" -> playSettings.zoomScalePct.coerceIn(50, 200)
                contentScalePct > 0 -> contentScalePct
                else -> 0
            }
            if (scalePct > 0) {
                val hostW = if (videoHost.width > 0) videoHost.width
                else resources.displayMetrics.widthPixels
                val hostH = if (videoHost.height > 0) videoHost.height
                else resources.displayMetrics.heightPixels
                val scale = scalePct / 100f
                lp.width = (hostW * scale).toInt().coerceAtLeast(1)
                lp.height = (hostH * scale).toInt().coerceAtLeast(1)
            } else {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
            }
            lp.gravity = Gravity.CENTER
            pv.layoutParams = lp
        }
    }

    /**
     * 画面是否比宿主窗口更窄：只有这种情况才谈得上「左右留黑、要不要铺满」。
     * 竖屏看 16:9 时是反过来的（画面比窗口宽），自动去黑边必须完全退出，
     * 否则铺满会把左右各切掉七成，看起来就是「画面变成中间一小条」。
     */
    private fun videoNarrowerThanHost(): Boolean {
        if (lastVideoW <= 0 || lastVideoH <= 0) return false
        val hw = videoHost.width
        val hh = videoHost.height
        if (hw <= 0 || hh <= 0) return false
        val hostAspect = hw.toFloat() / hh
        val videoAspect = lastVideoW.toFloat() / lastVideoH
        return videoAspect < hostAspect - 0.02f
    }

    /**
     * 按轨道比例算一次该用哪种画幅，并立刻应用。
     *
     * 主内核和兜底内核都走这里：软解频道也拿得到比例（切 VLC 之前 Exo 已经起播过、
     * 轨道尺寸记在 lastVideoW/H 里，startVlcFallback 不会清它），
     * 所以手机上软解播放不再「一套一套规则」，不会再出现「Exo 铺满、软解留大黑边」。
     */
    override fun applyAspectCrop(silent: Boolean, force: Boolean) {
        if (!playSettings.autoCrop) return
        if (playSettings.zoomMode != "fit") return
        val hostW = videoHost.width
        val hostH = videoHost.height
        if (hostW <= 0 || hostH <= 0) return
        // 竖屏时黑边在上下、横屏在左右，两回事：只按横屏形态算，转屏后会重算
        if (hostW <= hostH) return
        if (lastVideoW <= 0 || lastVideoH <= 0) return

        val videoAspect = lastVideoW.toFloat() / lastVideoH
        val hostAspect = hostW.toFloat() / hostH
        val want = decideCrop(hostAspect / videoAspect)
        // force = 「换了内核，把决策重新灌一遍」：cropMode 是界面侧的状态，
        // 而新起的 VLC 实例 zoomMode 默认是 fit、autoFill 默认是 false。
        // 只比较「决策有没有变」就会漏掉这个交接，表现为 Exo 铺满、1.5 秒后切软解突然留大黑边。
        if (want == cropMode && !force) return
        cropMode = want
        if (want != CropMode.NONE) autoCropDone = true
        applyVideoLayout()
        if (want != CropMode.NONE && !silent) {
            toast(
                when (want) {
                    CropMode.STRETCH -> "画面比例 ${fmtAspect(videoAspect)}，已拉伸铺满"
                    else -> "画面比例 ${fmtAspect(videoAspect)}，已裁切铺满"
                }
            )
        }
    }

    private fun fmtAspect(a: Float): String =
        if (a < 1.4f) "4:3" else if (a < 1.6f) "3:2" else if (a < 1.9f) "16:9" else "宽银幕"

    /**
     * 自动去黑边：起播稳定后采样画面，检测到对称黑边就把画面整体放大到刚好盖住。
     *
     * 为什么不用「按频道记住比例」：一个频道通常有多条线路，比例却按频道存。
     * 换到一条本来就铺满的线路时，记忆值会把正常画面裁掉。
     * 这里每次起播/换源都重新判断一次，没有记忆，也就没有「换源后被误裁」的问题。
     *
     * 三条安全线：只在「适应屏幕」下接管、连续两次采样一致才动手、采样失败静默放弃。
     */
    override fun resetAutoCrop() {
        uiHandler.removeCallbacks(autoCropRunnable)
        autoCropScheduled = false
        autoCropDone = false
        autoCropTries = 0
        autoCropCandidatePct = 0
        autoCropStableHits = 0
        val hadCrop = cropMode != CropMode.NONE || contentCropPct > 0
        cropMode = CropMode.NONE
        contentCropPct = 0
        if (hadCrop) applyVideoLayout()
    }

    /**
     * 换内核专用：清掉「重测排期」，但**保留已经得出的画幅结论**。
     *
     * 以前这里调的是 [resetAutoCrop]，它会把 cropMode 清成 NONE，于是软解内核的
     * 第一帧只能按「完整画面」出画（4:3 频道上下留黑），等出画后再重新判一次、
     * 把画面放大铺满 —— 用户看到的就是「上下拉一下」。
     *
     * 黑边是内容属性，同一路流换渲染内核不会变，没有理由重算。这里保留结论：
     * - 已有结论（CROP / STRETCH）：直接沿用，首帧就是最终画幅，全程零跳动；
     * - 还没有结论（起播不到一秒就切了内核）：保持 autoCropDone=false，
     *   出画后仍会补测一次，与旧行为一致。
     */
    override fun resetAutoCropKeepResult() {
        uiHandler.removeCallbacks(autoCropRunnable)
        autoCropScheduled = false
        autoCropTries = 0
        autoCropCandidatePct = 0
        autoCropStableHits = 0
        // 有结论就当作已完成（不再重测，避免二次变化）；没结论才允许出画后补测
        autoCropDone = cropMode != CropMode.NONE || contentCropPct > 0
        // 刻意不动 cropMode，也不调 applyVideoLayout：画面此刻仍是旧结论，不闪
    }

    /** @param delayMs 起播后多久开始采样：VLC 兜底重建管线较慢，要给足时间 */
    override fun scheduleAutoCrop(delayMs: Long) {
        if (!playSettings.autoCrop) return
        // 用户手动选过裁切/拉伸/自定义缩放，就完全以用户为准
        if (playSettings.zoomMode != "fit") return
        if (autoCropScheduled || autoCropDone) return
        autoCropTries = 0
        autoCropCandidatePct = 0
        autoCropStableHits = 0
        autoCropScheduled = true
        uiHandler.postDelayed(autoCropRunnable, delayMs)
    }

    private fun detectBlackBars() {
        autoCropScheduled = false
        if (!playSettings.autoCrop || playSettings.zoomMode != "fit") return
        if (isFinishing || isDestroyed) return
        if (pagePlayer.visibility != View.VISIBLE) return
        if (videoHost.width <= 0 || videoHost.height <= 0) {
            retryAutoCrop()
            return
        }
        // 竖屏时黑边在上下、横屏在左右，两者完全不是一回事：等转成横屏形态再判断
        if (videoHost.width <= videoHost.height) {
            retryAutoCrop()
            return
        }
        // 比例本身不符（4:3 等）时，轨道尺寸已经能给出确定结论，而且采样是在「已经处理好
        // 的画幅」上做的（Exo 会把画面缩在 SurfaceView 里、VLC 已经裁过），画面上本来就没
        // 黑边，采出来必然判「无黑边」，反而会把正确的裁切撤掉 —— 这种直接收工。
        // 但比例严丝合缝时，片源仍可能把画面 pad 在黑框里，这类「内容黑边」只能靠采样发现，
        // 所以这里不能一律 return。
        if (lastVideoW > 0 && lastVideoH > 0) {
            val hostAspect = videoHost.width.toFloat() / videoHost.height
            val videoAspect = lastVideoW.toFloat() / lastVideoH
            if (decideCrop(hostAspect / videoAspect) != CropMode.NONE) {
                autoCropDone = true
                return
            }
        }
        val surface: View? = playback.fallbackPlayer?.videoSurface() ?: playback.playerViewRef?.videoSurfaceView
        if (surface == null) {
            retryAutoCrop()
            return
        }
        // TextureView 可以直接 getBitmap；SurfaceView 走 PixelCopy（API 24+）
        val isTexture = playback.fallbackPlayer == null && playSettings.renderMode == "texture"
        BlackBarDetector.capture(surface, isTexture) { bmp ->
            uiHandler.post { onBlackBarSample(bmp) }
        }
    }

    private fun retryAutoCrop() {
        if (autoCropTries >= MAX_AUTO_CROP_TRIES) {
            // 采样一直不成功（整屏黑、设备不支持拷贝）：本轮收工，等下次换台再试
            autoCropDone = true
            return
        }
        autoCropTries++
        if (!playSettings.autoCrop || playSettings.zoomMode != "fit") return
        if (autoCropScheduled) return
        autoCropScheduled = true
        uiHandler.postDelayed(autoCropRunnable, AUTO_CROP_RETRY_MS)
    }

    private fun onBlackBarSample(bmp: android.graphics.Bitmap?) {
        if (isFinishing || isDestroyed) return
        val insets = bmp?.let { BlackBarDetector.analyze(it) }
        if (insets == null) {
            // 画面全黑（还在缓冲）、暗场、或这台设备不支持采样：这一轮放弃，稍后再看
            retryAutoCrop()
            return
        }
        val needed = BlackBarDetector.requiredScalePct(insets)
        if (needed <= 102) {
            // 这条源本来就没黑边（换源后很常见）：把上一轮可能存在的处理撤掉
            autoCropDone = true
            val hadCrop = cropMode != CropMode.NONE || contentCropPct > 0
            cropMode = CropMode.NONE
            contentCropPct = 0
            if (hadCrop) applyVideoLayout()
            return
        }
        // 连续两次算出同一个值才应用：切源瞬间和暗场可能摸到一帧假黑边
        if (needed == autoCropCandidatePct) {
            autoCropStableHits++
        } else {
            autoCropCandidatePct = needed
            autoCropStableHits = 1
        }
        if (autoCropStableHits < 2) {
            retryAutoCrop()
            return
        }
        autoCropDone = true
        if (lastVideoW > 0 && lastVideoH > 0) {
            // 走到采样说明「比例决策」已经是 NONE：剩下的只可能是片源自带黑边。
            // 左右有黑边 = 画面被 pad 在黑框里，只能把视图整体放大，让外围黑边被父容器裁掉；
            // 只有上下黑边属于宽银幕的正常画幅，保持不动。
            if (BlackBarDetector.hasHorizontalBars(insets)) {
                val pct = needed.coerceIn(103, 135)
                if (contentCropPct == pct) return
                contentCropPct = pct
                cropMode = CropMode.NONE
                applyVideoLayout()
                toast("检测到片源黑边，已裁切铺满")
            }
            return
        }
        // 轨道尺寸未知时才用采样比例做决策（老路径）
        val want = decideCrop(needed / 100f)
        if (want == cropMode) return
        cropMode = want
        applyVideoLayout()
        if (want != CropMode.NONE) {
            toast(if (want == CropMode.STRETCH) "检测到黑边，已拉伸铺满" else "检测到黑边，已裁切铺满")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Activity 声明了 configChanges，旋转不会重建：此时必须重新计算缩放尺寸。
        // 兜底内核（VLC）要额外告诉它「surface 尺寸变了」——它得按新尺寸重建 vout，
        // 否则画面会按竖屏的窗口尺寸画在左上角（旧版本的横屏 bug）。
        if (pagePlayer.visibility == View.VISIBLE) {
            // 横竖屏切换后黑边的位置和比例完全不同，上一次的放大倍数作废，按新尺寸重新计算
            resetAutoCrop()
            applyVideoLayout()
            // 视频尺寸没变，比例结论仍然有效：这里直接用已知的 (lastVideoW, lastVideoH) 重算
            applyAspectCrop(false, false)
            playback.fallbackPlayer?.onHostResized()
            scheduleAutoCrop(2_200L)
            // configChanges 回调早于重新布局：此刻 videoHost 还是旧尺寸，上面这轮用的是旧方向。
            // 等布局落定再判一次，免得竖屏还挂着横屏的结论（反之亦然）。
            uiHandler.postDelayed({
                if (!isFinishing && !isDestroyed && pagePlayer.visibility == View.VISIBLE) {
                    applyAspectCrop(silent = true, force = true)
                }
            }, 600L)
        } else {
            // 列表页：屏宽变了就按新宽度重算 TV 列数（3–6 列），手机重算行高兜底
            uiHandler.post {
                if (!isFinishing && !isDestroyed) {
                    applyLayoutMode()
                    ensureThreeRowsVisible()
                }
            }
        }
    }

    /** 兜底内核没有 PlayerView 控制条：遥控确认键直接暂停/继续（实现见 PlaybackController） */
    private fun toggleFallbackPlayback() {
        playback.toggleFallbackPlayback()
    }

    /**
     * 焦点是不是落在播放页顶部栏的按钮上。
     *
     * 软解内核接管期间，确认键短按被借去当暂停；而 TV 上焦点默认落在「返回」按钮，
     * 用户按右键移到「换源」再按确认，就会被暂停逻辑吃掉，表现为「点一下只弹已暂停」。
     */
    override fun isFocusOnTopBarButton(): Boolean = currentFocus is Button

    /** TV/盒子播放时隐藏状态栏与导航栏，获得真正的全屏画面 */
    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
    }

    /** 回到列表时恢复系统栏；TV/盒子仍保持横屏 */
    private fun showSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
    }

    /** 横屏最大化切换（仅手机；TV/盒子进入播放即横屏全屏） */
    private fun toggleFullscreen() {
        if (!isPhone()) return
        isLandscapePlayback = !isLandscapePlayback
        requestedOrientation = if (isLandscapePlayback) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        btnFullscreen.text = getString(if (isLandscapePlayback) R.string.exit_fullscreen else R.string.fullscreen)
        // 转屏后条子会被重建的布局带出来，重新计时，避免刚转完就消失
        showOverlay()
    }

    /** 把播放器的英文报错翻译成用户看得懂的原因，并带上错误码便于截图定位 */
    override fun friendlyError(raw: String, code: Int): String {
        val m = raw.lowercase()
        val reason = when {
            // 2004 分片缺失已在 PlayerManager 内静默处理，不会传到界面
            m.contains("file not found") -> "线路分片缺失(404)，正在尝试其它线路…"
            m.contains("403") || m.contains("forbidden") -> "线路拒绝访问(403)，可能已失效"
            m.contains("404") || m.contains("not found") -> "线路地址不存在(404)"
            m.contains("ssl") || m.contains("certificate") || m.contains("cert") ->
                "HTTPS 证书校验失败，可在设置里开启「忽略证书校验」"
            m.contains("timeout") || m.contains("timed out") -> "连接超时，正在原线路重连…"
            m.contains("unable to connect") || m.contains("connect") -> "连不上服务器，正在原线路重连…"
            m.contains("unrecognized input") || m.contains("parser") -> "线路格式不支持（可能不是标准直播流）"
            m.contains("source error") -> "线路读取失败，正在原线路重连…"
            else -> "播放中断，正在原线路重连…"
        }
        return if (code > 0) "$reason · 错误码 $code" else reason
    }

    override fun setStatus(text: String, colorRes: Int) {
        tvStats.text = text
        dotStatus.background = ContextCompat.getDrawable(this, R.drawable.bg_dot_green)?.mutate()?.apply {
            setTint(ContextCompat.getColor(this@MainActivity, colorRes))
        }
        // 状态提示跟着顶部信息条一起走：出现时把按钮也一并唤出，几秒后整体淡出
        statsBar.visibility = View.VISIBLE
        showOverlay()
    }

    /**
     * 显示播放页顶部信息条，并在若干秒后自动淡出。
     *
     * 起播、切台、换源、出错提示、按键、触摸都会调用它，所以「最后一次操作之后
     * 几秒」条子就消失，不会一直压在画面上。@param autoHideMs 0 = 本次不自动隐藏。
     */
    private fun showOverlay(autoHideMs: Long = OVERLAY_AUTO_HIDE_MS) {
        if (pagePlayer.visibility != View.VISIBLE) return
        uiScheduler.cancel(TOKEN_OVERLAY_HIDE)
        overlayVisible = true
        btnRow.visibility = View.VISIBLE
        topPanel.animate().cancel()
        if (topPanel.visibility != View.VISIBLE) {
            topPanel.visibility = View.VISIBLE
            topPanel.alpha = 0f
        }
        if (topPanel.alpha < 1f) topPanel.animate().alpha(1f).setDuration(160L).start()
        if (autoHideMs > 0L) uiScheduler.postDelayed(TOKEN_OVERLAY_HIDE, autoHideMs) { hideOverlay() }
    }

    /** 顶部信息条淡出。只动界面，不碰播放、不碰画幅，所以不会有任何画面抖动。 */
    private fun hideOverlay() {
        if (pagePlayer.visibility != View.VISIBLE) return
        // 弹窗开着时不要收：用户可能正对着换源列表/设置/频道表操作
        if (sourceDialog?.isShowing == true || pickerDialog?.isShowing == true) {
            uiScheduler.postDelayed(TOKEN_OVERLAY_HIDE, 1_500L) { hideOverlay() }
            return
        }
        overlayVisible = false
        // 焦点若停在按钮上，收起来后必须交还，否则遥控器按「确定」会落空
        (currentFocus as? Button)?.clearFocus()
        // 状态条随信息条一起收：它是「播放中／缓冲中」这类运行信息，不该长期压在画面上。
        // 例外：开了「显示调试信息」就保留 —— 调试行本来就是为了持续观察，
        // 跟着一起收起等于开了也看不到，这正是「开了调试却看不到数字」的直接原因。
        statsBar.visibility = if (playSettings.showStats) View.VISIBLE else View.GONE
        topPanel.animate().cancel()
        topPanel.animate().alpha(0f).setDuration(200L).withEndAction {
            if (!overlayVisible) topPanel.visibility = View.INVISIBLE
        }.start()
    }

    /**
     * TV 播放页底部那一排字（频道/节目/线路）显示出来，并给 5 秒后自动收起计时。
     *
     * 只由「进入直播」和「用户按了键/摸了屏」调用，刻意不挂在 setStatus 上：
     * 播放中的缓冲、换线、信号恢复都会刷状态文案，如果跟着一起唤出，
     * 用户就会看到这排字一遍遍弹出来。
     */
    private fun showTvStatusBar() {
        uiScheduler.cancel(TOKEN_TV_STATUS_HIDE)
        if (!isTvUi() || pagePlayer.visibility != View.VISIBLE || pageMine.visibility == View.VISIBLE) {
            tvStatusBar.visibility = View.GONE
            return
        }
        tvStatusBar.visibility = View.VISIBLE
        applyTvStatusBarInset()
        uiScheduler.postDelayed(TOKEN_TV_STATUS_HIDE, TV_STATUS_HIDE_MS) { hideTvStatusBar() }
    }

    /** 收起底部那排字。用 INVISIBLE 保留占位，避免浮层位置变化引起画面重排。 */
    private fun hideTvStatusBar() {
        if (!isTvUi() || pagePlayer.visibility != View.VISIBLE) return
        tvStatusBar.visibility = View.INVISIBLE
    }

    override fun showPlayerPage() {
        pageList.visibility = View.GONE
        pageMine.visibility = View.GONE
        // 导航浮在根层，播放时必须让开整块画面（返回由播放页顶部「返回」按钮承担）
        phoneNav.visibility = View.GONE
        tvNav.visibility = View.GONE
        pagePlayer.visibility = View.VISIBLE
        // 播放期间屏幕常亮：手机看直播时不做任何操作也会被系统锁屏
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!isPhone()) {
            // TV / 直播盒子：播放始终是横屏，不跟随系统的竖屏方向
            isLandscapePlayback = true
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        hideSystemUi()
        // 底部按键提示切到「播放页」语义：← 返回 / → 换源 / 长按OK 选台
        updateKeyHints()
        // 每次进播放页都从「看得见」开始，几秒后再淡出
        showOverlay()
        // TV 底部那排字单独计 5 秒（不跟着顶部条的 4.5 秒走）
        showTvStatusBar()
    }

    private fun closePlayer() {
        uiScheduler.cancel(TOKEN_PICKER_LONG_PRESS)
        uiScheduler.cancel(TOKEN_OVERLAY_HIDE)
        uiScheduler.cancel(TOKEN_TV_STATUS_HIDE)
        // 退出时把顶部信息条复位成可见，下次进来不会看到一片空白
        topPanel.animate().cancel()
        topPanel.alpha = 1f
        topPanel.visibility = View.VISIBLE
        btnRow.visibility = View.VISIBLE
        overlayVisible = true
        // 退出播放就不再需要黑边采样，顺便把放大撤掉
        resetAutoCrop()
        pickerDialog?.dismiss()
        pickerDialog = null
        pbLoading.visibility = View.GONE
        // 退出路径必须绝对可靠：即便兜底内核/Exo 在释放时抛异常，
        // 也一定要把界面切回列表，绝不能出现「按钮点了没反应、只能强杀」。
        playback.releaseVlcFallback()
        playback.playerViewRef?.visibility = View.VISIBLE
        try {
            playback.playerManager?.player?.stop()
        } catch (t: Throwable) {
            // 忽略
        }
        // 退出播放后恢复正常息屏策略，避免列表页也一直亮着
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pagePlayer.visibility = View.GONE
        pageList.visibility = View.VISIBLE
        pageMine.visibility = View.GONE
        updateMiniPlayButton()
        applyLayoutMode()   // 恢复底部/侧边导航
        epgPanel.visibility = View.GONE
        uiScheduler.cancel(TOKEN_HIDE_EPG)
        // 手机退出播放恢复竖屏；TV/盒子保持横屏并恢复系统栏
        if (isPhone()) {
            isLandscapePlayback = false
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            btnFullscreen.text = getString(R.string.fullscreen)
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        showSystemUi()
        // 刷新在后台静默就地更新了频道数据，回到列表正常刷新显示即可，无需重建
        applyFilter(currentGroup)
        // 设计图：返回键回到「刚才看的那个频道」位置，而不是跳回列表第一个
        val back = channelBeforePlay
        if (back != null) {
            val idx = filteredChannels.indexOfFirst { it.normalizedName() == back.normalizedName() }
            if (idx >= 0) {
                updateHero(filteredChannels[idx])
                recyclerView.scrollToPosition(idx)
            }
            channelBeforePlay = null
        }
        // 手机从横屏播放回到竖屏列表，可视高度变了，重新兜一次三行
        ensureThreeRowsVisible()
    }

    /** 长按频道：手动修改台标链接 */
    /**
     * 频道操作菜单：TV 遥控器长按频道卡时弹出。
     *
     * 为什么收藏要走这里：遥控器焦点只能落在卡片主体（FrameLayout）上，
     * 卡片右侧的收藏星标虽然在布局里可见，但方向键永远移不到它上面，
     * 按 OK 只会直接开频道 —— 表现就是「TV 端无法收藏」。
     * 手机端星标可以直接点，不受影响。
     */
    private fun showChannelActions(channel: Channel) {
        val isFav = favorites.isFavorite(channel)
        val actions = arrayOf(
            getString(if (isFav) R.string.favorite_remove else R.string.favorite_add),
            "修改台标"
        )
        AlertDialog.Builder(this)
            .setTitle(channel.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> toggleFavorite(channel)
                    1 -> showLogoEditor(channel)
                }
            }
            .show()
    }

    private fun showLogoEditor(channel: Channel) {
        val input = EditText(this).apply {
            setText(channel.logoOverride)
            hint = "输入台标图片 URL（留空则恢复自动匹配）"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("设置「${channel.name}」台标")
            .setMessage("可粘贴任意台标图片链接。留空并确定则恢复默认自动匹配。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                channel.logoOverride = input.text.toString().trim()
                repo.saveChannels(channels)
                adapter.invalidateLogo(channel.normalizedName())
                applyFilter(currentGroup)
                toast("台标已更新")
            }
            .setNegativeButton("恢复默认") { _, _ ->
                channel.logoOverride = ""
                repo.saveChannels(channels)
                adapter.invalidateLogo(channel.normalizedName())
                applyFilter(currentGroup)
                toast("已恢复自动匹配")
            }
            .show()
    }

    /**
     * 播放参数设置弹窗：实现在 [SettingsDialogController]，Activity 只负责打开。
     */
    private fun showSettingsDialog() {
        SettingsDialogController(this, playSettings, uiLayoutPrefs, this).show()
    }

    // ===== SettingsDialogController.Host：设置弹窗与 Activity 的交互点 =====
    override val sourceRefreshRounds: Int get() = sourceRefreshCount
    override val sourceRefreshResultText: String get() = sourceRefreshLastResult
    override val sourceRefreshToken: Int get() = sourceRefreshSeq

    override fun isPlayerShowing(): Boolean = pagePlayer.visibility == View.VISIBLE

    override fun currentChannelOrNull(): Channel? = currentChannel

    // ===== PlaybackController.Host：播放控制器与 Activity 的交互点 =====
    override val isListVisible: Boolean
        get() = pageList.visibility == View.VISIBLE

    override fun markPlayingChannel(name: String) {
        adapter.setPlayingChannel(name)
    }

    override fun rememberLastChannel(name: String) {
        repo.setLastChannelName(name)
    }

    override fun runOnUi(block: () -> Unit) {
        runOnUiThread(block)
    }

    /** 比例 / 自动去黑边设置变化：先撤掉上一轮自动放大，再按新设置重排 */
    override fun applyVideoLayoutSettingsChange() {
        resetAutoCrop()
        applyVideoLayout()
        if (playSettings.autoCrop && playSettings.zoomMode == "fit") {
            applyAspectCrop(false, false)
            scheduleAutoCrop(800L)
        }
    }

    override fun setStatsVisible(visible: Boolean) {
        statsBar.visibility = if (visible) View.VISIBLE else View.GONE
        tvDebug.visibility = if (visible) View.VISIBLE else View.GONE
    }

    override fun setAudioCompatEnabled(enabled: Boolean) {
        playback.playerManager?.setAudioCompatEnabled(enabled)
    }

    override fun setAudioOutputEnabled(enabled: Boolean) {
        playback.playerManager?.setAudioOutputEnabled(enabled)
    }

    override fun recreateDelayed(delayMs: Long) {
        uiHandler.postDelayed({
            if (!isFinishing && !isDestroyed) recreate()
        }, delayMs)
    }

    /** 释放并重建播放引擎：解码器 / 渲染方式 / 缓冲与卡顿参数改动后必须走这条路 */
    override fun rebuildPlayer() {
        playback.releaseVlcFallback()
        playback.releaseEngine()
        videoHost.removeAllViews()
    }

    override fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 刷新调试行：卡顿统计与轨道信息分开更新，拼接后统一写入，互不覆盖 */
    override fun updateDebugLine() {
        if (!playSettings.showStats) return
        tvDebug.text = listOf(debugStatsText, debugTrackText)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        if (tvDebug.visibility != View.VISIBLE) tvDebug.visibility = View.VISIBLE
    }

    /**
     * 音轨 / 内嵌字幕选择。
     * 轨道列表来自 Media3 的 Tracks（HLS/TS 里的内嵌字幕同样会以 TEXT 轨出现），
     * 选中后通过 TrackSelectionOverride 立即生效，不需要重连。
     */
    private fun showPlaybackTrackDialog() {
        val pm = playback.playerManager
        if (pm == null) {
            toast("播放器尚未就绪")
            return
        }
        val audioTracks = pm.trackChoices(C.TRACK_TYPE_AUDIO)
        val subtitleTracks = pm.trackChoices(C.TRACK_TYPE_TEXT)
        if (audioTracks.isEmpty() && subtitleTracks.isEmpty()) {
            toast("当前节目没有可切换的音轨或字幕")
            return
        }
        val items = mutableListOf<String>()
        // 必须与 items 严格一一对应：多加一个占位会让点击整体错位一行
        val actions = mutableListOf<(() -> Unit)?>()
        if (audioTracks.isNotEmpty()) {
            items.add("— 音轨 —")
            actions.add(null)
            audioTracks.forEach { track ->
                items.add((if (track.selected) "✓ " else "    ") + track.label)
                actions.add {
                    pm.selectTrack(C.TRACK_TYPE_AUDIO, track)
                    toast("已切换音轨：${track.label}")
                }
            }
        }
        if (subtitleTracks.isNotEmpty()) {
            items.add("— 字幕 —")
            actions.add(null)
            val noneSelected = subtitleTracks.none { it.selected }
            items.add((if (noneSelected) "✓ " else "    ") + "关闭字幕")
            actions.add {
                pm.selectTrack(C.TRACK_TYPE_TEXT, null)
                toast("已关闭字幕")
            }
            subtitleTracks.forEach { track ->
                items.add((if (track.selected) "✓ " else "    ") + track.label)
                actions.add {
                    pm.selectTrack(C.TRACK_TYPE_TEXT, track)
                    toast("已切换字幕：${track.label}")
                }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("音轨与字幕")
            .setItems(items.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** TV 遥控器返回键：播放中先回列表，不直接退出应用 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (pagePlayer.visibility == View.VISIBLE) {
            closePlayer()
        } else if (pageMine.visibility == View.VISIBLE) {
            // 「我的」是页内页签，返回先回直播列表，不直接退出应用
            showListTab(ListTab.LIVE)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onResume() {
        super.onResume()
        // 借前台 Activity 给安装结果接收器，绕开 Android 10+ 的后台启动界面限制
        com.iptv.player.update.InstallResultReceiver.attach(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        com.iptv.player.update.InstallResultReceiver.detach(this)
        uiScheduler.cancel(TOKEN_OVERLAY_HIDE)
        uiScheduler.cancel(TOKEN_PICKER_LONG_PRESS)
        uiHandler.removeCallbacks(clockRunnable)
        uiScheduler.cancel(TOKEN_HERO_EPG)
        uiScheduler.clearAll()
        // 订阅源定时刷新是「自己给自己续期」的循环 Runnable（run 末尾又 postDelayed 一次），
        // 不清掉就会一直持有 Activity 并在退出后继续定时下载源：既是内存泄漏也是意外流量。
        sourceRefreshRunnable?.let { uiHandler.removeCallbacks(it) }
        sourceRefreshRunnable = null
        sourceRefreshSeq++ // 让进行中的旧刷新协程结果作废
        epgPreloadJob?.cancel()
        playback.releaseVlcFallback()
        playback.releaseEngine()
    }
}

/** 直播页长按确认键呼出频道表的判定时长；短于这个时长仍按普通点按处理 */
private const val PICKER_LONG_PRESS_MS = 600L
/** 自动去黑边：两轮采样之间的间隔（连续两次结果一致才应用） */
private const val AUTO_CROP_RETRY_MS = 1_300L
/** 自动去黑边：单轮最多采样几次（缓冲时间长、暗场时不要无限追着看） */
private const val MAX_AUTO_CROP_TRIES = 6
/** 播放页顶部信息条：最后一次操作后多久自动淡出（毫秒） */
private const val OVERLAY_AUTO_HIDE_MS = 4_500L
/** TV 播放页底部状态栏：进直播/按一下之后多久自动收起（毫秒） */
private const val TV_STATUS_HIDE_MS = 5_000L

/** UiScheduler 任务标识：同名任务只保留最后一次排期 */
private const val TOKEN_OVERLAY_HIDE = "overlayHide"
private const val TOKEN_TV_STATUS_HIDE = "tvStatusHide"
private const val TOKEN_HIDE_EPG = "hideEpg"
private const val TOKEN_HERO_EPG = "heroEpg"
private const val TOKEN_PICKER_LONG_PRESS = "pickerLongPress"

