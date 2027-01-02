package io.synapse.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.service.quicksettings.TileService
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.app.data.ApkInstaller
import io.synapse.app.data.KeepAlive
import io.synapse.app.data.KeepAliveStatus
import io.synapse.app.gatewayEngine
import io.synapse.app.ui.theme.ProviderIconStyle
import io.synapse.app.ui.theme.ThemeMode
import io.synapse.app.ui.theme.defaultAppColors
import io.synapse.app.ui.theme.formatHex
import io.synapse.app.ui.theme.parseHexColor
import io.synapse.app.service.GatewayService
import io.synapse.app.service.GatewayTileService
import io.synapse.app.service.LoginWaitService
import io.synapse.core.gateway.BatchActionResult
import io.synapse.core.gateway.completePasswordLogin
import io.synapse.core.gateway.BatchProgress
import io.synapse.core.gateway.BatchStage
import io.synapse.core.gateway.BatchTarget
import io.synapse.core.gateway.CreditRefreshResult
import io.synapse.core.gateway.CustomProviderConfig
import io.synapse.core.gateway.GatewayEngine
import io.synapse.core.failover.withCandidateToggled
import io.synapse.core.gateway.GatewaySettings
import io.synapse.core.gateway.LoginOutcome
import io.synapse.core.gateway.fetchHumanCheck
import io.synapse.core.gateway.importAccountJson
import io.synapse.core.gateway.notifyHumanCheckPassed
import io.synapse.core.gateway.requiresHumanCheck
import io.synapse.core.gateway.sendSmsCode
import io.synapse.core.gateway.setAccountCustomName
import io.synapse.core.gateway.AutoCheckinSettings
import io.synapse.core.gateway.migrateAccounts
import io.synapse.core.gateway.parseAccountTransfer
import io.synapse.core.gateway.exportAccounts
import io.synapse.core.gateway.importAccounts
import io.synapse.core.gateway.performAction
import io.synapse.core.gateway.performActionAll
import io.synapse.core.gateway.supportsAction
import io.synapse.core.gateway.taskList
import io.synapse.core.gateway.pointsBills
import io.synapse.core.gateway.beginBrowserLogin
import io.synapse.core.gateway.completeSmsLogin
import io.synapse.core.gateway.startDeviceAuth
import io.synapse.core.gateway.pollDeviceAuth
import io.synapse.core.gateway.completeOAuth
import io.synapse.core.gateway.addAccount
import io.synapse.core.gateway.probeModelLatency
import io.synapse.core.gateway.validateCustomLabel
import io.synapse.core.gateway.ModelCatalogChanges
import io.synapse.core.gateway.ModelsCatalog
import io.synapse.core.gateway.ProviderInfo
import io.synapse.core.gateway.ProviderModelsChunk
import io.synapse.core.gateway.ProviderSettings
import io.synapse.core.gateway.ProxySettings
import io.synapse.core.pool.AccountStatus
import io.synapse.core.pool.PoolSummary
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.ACTION_COMPLETE_TASKS
import io.synapse.core.provider.ACTION_TASKS
import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.HumanCheckChallenge
import io.synapse.core.provider.ProviderActionResult
import io.synapse.core.provider.ProviderCapability
import io.synapse.core.provider.QuotaPack
import io.synapse.core.provider.custom.CustomProvider
import io.synapse.core.provider.RoutedModel
import io.synapse.core.provider.trae.TraeProvider
import io.synapse.core.store.KeyValueStore
import io.synapse.core.store.ModelCatalogStore
import io.synapse.core.store.PersistedTestResult
import io.synapse.core.update.ApkDownloader
import io.synapse.core.update.MirrorSpeedTest
import io.synapse.core.update.UpdateRepository
import io.synapse.core.update.UpdateSources
import io.synapse.core.usage.CallRecord
import io.synapse.core.usage.LogLine
import io.synapse.core.usage.StorageReport
import io.synapse.core.usage.UsageStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 自定义供应商的一个账号 + 它的明文 Key。
 *
 * [apiKey] 是本机凭证，只给界面「统一查看/复制」用，不进日志、不落调用记录。
 */
data class CustomAccountKeyRow(
    val uid: String,
    val displayName: String,
    val apiKey: String,
    val enabled: Boolean,
)

/** 验证码重发间隔（秒）：上游有频率限制，连点只会被拒。 */
private const val SMS_RESEND_INTERVAL_MS = 60_000L

/** 「一键测速」的并发上限：每次探测都是一次真实上游请求，并发过高会自己把自己限流。 */
private const val MODEL_TEST_PARALLELISM = 4

/** 模型页隐藏屏蔽项的持久化偏好键。 */
private const val KEY_HIDE_BLOCKED_MODELS = "settings/models.hideBlocked"

/**
 * 模型目录「过期后台刷新」的 TTL：距上次成功聚合超过 30 分钟后，
 * 回到前台 / 进入模型页才静默重拉（Magpie 同款策略——平时不打上游，过期了才补一次）。
 */
private const val MODEL_CATALOG_TTL_MS = 30 * 60_000L

/** 拉取失败后的重试退避：至少等 5 分钟再后台重试，避免每次回前台都打上游。 */
private const val MODEL_CATALOG_RETRY_MS = 5 * 60_000L

/** 金色渐变落盘去抖：取色拖动每帧都调 setGoldColors，攒一小段再写加密存储。 */
private const val GOLD_PERSIST_DEBOUNCE_MS = 300L

/** 项目仓库地址（GitHub）。 */
// 项目地址指向本仓库
private const val PROJECT_URL = "https://github.com/Alien-Et/synapse-gateway"
// 上游原作者仓库：只做署名与溯源，检查更新不看它（版本线已经分叉）
private const val UPSTREAM_URL = "https://github.com/xibai6668/Android-AI-gateway"

/** 外观偏好：动态取色、明暗模式、页面底色与金色渐变两端。 */
class AppearanceStore(private val store: KeyValueStore) {
    fun dynamicColor(): Boolean = store.read(KEY_DYNAMIC) == "1"

    /**
     * 落盘（同步写加密存储，必须在 IO 线程调用）：界面先更新内存状态，
     * 这里只负责持久化。拖动取色每帧都会调，落盘时机由调用方去抖。
     */
    fun setDynamicColor(enabled: Boolean) {
        store.write(KEY_DYNAMIC, if (enabled) "1" else "0")
    }

    fun themeMode(): ThemeMode = when (store.read(KEY_MODE)) {
        "light" -> ThemeMode.Light
        "dark" -> ThemeMode.Dark
        else -> ThemeMode.System
    }

    fun setThemeMode(mode: ThemeMode) {
        store.write(
            KEY_MODE,
            when (mode) {
                ThemeMode.Light -> "light"
                ThemeMode.Dark -> "dark"
                ThemeMode.System -> "system"
            },
        )
    }

    /** 页面底色覆盖；null 或空串表示无覆盖（用默认底色）。 */
    fun backgroundHex(): String? = store.read(KEY_BG)?.takeIf { it.isNotBlank() }

    fun setBackgroundHex(hex: String?) {
        if (hex.isNullOrBlank()) store.delete(KEY_BG) else store.write(KEY_BG, hex)
    }

    fun goldStartHex(): String = store.read(KEY_GOLD_START) ?: DEFAULT_GOLD_START

    fun setGoldStartHex(hex: String) {
        store.write(KEY_GOLD_START, hex)
    }

    fun goldEndHex(): String = store.read(KEY_GOLD_END) ?: DEFAULT_GOLD_END

    fun setGoldEndHex(hex: String) {
        store.write(KEY_GOLD_END, hex)
    }

    /** 供应商列表图标底框样式；默认白色圆角底框。 */
    fun providerIconStyle(): ProviderIconStyle =
        ProviderIconStyle.fromKey(store.read(KEY_ICON_STYLE))

    fun setProviderIconStyle(style: ProviderIconStyle) {
        store.write(KEY_ICON_STYLE, style.key)
    }

    /** 清空全部自定义外观，恢复默认。 */
    fun reset() {
        store.delete(KEY_MODE)
        store.delete(KEY_BG)
        store.delete(KEY_GOLD_START)
        store.delete(KEY_GOLD_END)
        store.delete(KEY_ICON_STYLE)
    }

    companion object {
        const val DEFAULT_GOLD_START = "#D4A843"
        const val DEFAULT_GOLD_END = "#B88A20"

        private const val KEY_DYNAMIC = "settings/appearance.dynamicColor"
        private const val KEY_MODE = "settings/appearance.themeMode"
        private const val KEY_BG = "settings/appearance.backgroundHex"
        private const val KEY_GOLD_START = "settings/appearance.goldStartHex"
        private const val KEY_GOLD_END = "settings/appearance.goldEndHex"
        private const val KEY_ICON_STYLE = "settings/appearance.providerIconStyle"
    }
}

/** 更新检查偏好与上次检查日期。 */
class UpdateStore(private val store: KeyValueStore) {
    /** 是否自动检查更新，默认开启。 */
    fun autoCheck(): Boolean = store.read(KEY_AUTO) != "0"

    fun setAutoCheck(enabled: Boolean) {
        store.write(KEY_AUTO, if (enabled) "1" else "0")
    }

    /** 上次自动检查的日期（epoch day），从未检查过返回 Long.MIN_VALUE。 */
    fun lastCheckEpochDay(): Long = store.read(KEY_LAST)?.toLongOrNull() ?: Long.MIN_VALUE

    fun setLastCheckEpochDay(day: Long) {
        store.write(KEY_LAST, day.toString())
    }

    private companion object {
        const val KEY_AUTO = "settings/update.autoCheck"
        const val KEY_LAST = "settings/update.lastCheckEpochDay"
    }
}

/** 检查更新发现的新版本信息。 */
data class UpdateInfo(
    val version: String,
    /** 发布页地址（浏览器打开用）。 */
    val url: String,
    val notes: String,
    /** APK 直链；为空时只能去发布页手动下载。 */
    val apkUrl: String? = null,
    val apkSize: Long = 0L,
)

/** 应用内更新的下载阶段（界面据此切换「测速中 / 下载中 / 可安装 / 失败」）。 */
sealed interface UpdateDownload {
    /** 正在并发测速所有线路。 */
    data object Probing : UpdateDownload
    data class Downloading(
        val downloaded: Long,
        val total: Long,
        val bytesPerSecond: Long,
        val source: String,
        val threads: Int,
    ) : UpdateDownload
    /** 下载完成且已校验可安装。 */
    data class Ready(val path: String, val source: String) : UpdateDownload
    data class Failed(val reason: String) : UpdateDownload
}

sealed interface ModelTestStatus {
    data object Testing : ModelTestStatus
    data class Success(val latencyMs: Long, val testedAtMs: Long = 0L) : ModelTestStatus
    data class Failed(val reason: String, val testedAtMs: Long = 0L) : ModelTestStatus
}

/**
 * 单个供应商模型目录的流式加载状态（键为 providerId，见 [AppUiState.modelLoadStates]）。
 * 模型页可用它画骨架屏/逐组点亮的动画，而不必等全部供应商拉完。
 */
sealed interface ModelLoadState {
    /** 已发起、尚未就绪。 */
    data object Loading : ModelLoadState
    /** 就绪，[count] 为该供应商贡献的模型条数（区域型供应商按区域拆分后合计）。 */
    data class Done(val count: Int) : ModelLoadState
    /** 拉取失败，[reason] 为异常消息或供应商自报的目录错误。 */
    data class Failed(val reason: String) : ModelLoadState
}

/**
 * 批量动作进行中的进度。
 *
 * 字段是为「过程可见」服务的：用户点了签到之后要能看到**正在对谁做、做到第几个、
 * 以及刚做完的那个结果是什么**，否则界面只有一个转圈图标，看起来像程序没反应。
 *
 * - [stage] 区分「执行动作」与「补刷额度」两段（第二段不区分的话进度会停在 N/N 不动）；
 * - [title] 这次批量叫什么（「批量签到」/「批量任务」），浮层标题直接用它；
 * - [current] 正在处理的账号，[recent] 最近完成的账号结果（最多留几条，最新的在前）。
 */
@Immutable
data class BatchProgressUi(
    val done: Int,
    val total: Int,
    val current: String,
    val title: String = "处理中",
    val stage: BatchStage = BatchStage.ACTION,
    /** true 表示 [current] 是「正在处理」，false 表示「刚完成」。 */
    val started: Boolean = false,
    val recent: List<BatchItem> = emptyList(),
)

/** 批量结果里的单个失败账号条目。 */
@Immutable
data class BatchItem(val account: String, val message: String, val ok: Boolean = false)

/**
 * 一次批量动作的结构化结果：UI 据此展示「成功 N 个 / 失败 M 个」+ 逐条原因，
 * 而不是把整批失败拼成一条读不完的字符串。
 */
@Immutable
data class BatchOutcome(
    val title: String,
    val succeeded: Int,
    val failed: Int,
    val items: List<BatchItem>,
)

/**
 * 界面状态的唯一快照。
 *
 * 标 [Immutable]：字段虽含 List/Map，但都是每次整体替换、不再就地修改，
 * 让 Compose 能把接收它的页面当作稳定参数，字段未变时跳过重组。
 */
@Immutable
data class AppUiState(
    val running: Boolean = false,
    val port: Int = GatewaySettings.DEFAULT_PORT,
    val localUrl: String = "",
    val lanUrls: List<String> = emptyList(),
    val pool: PoolSummary = PoolSummary(0, 0, 0, 0, 0, 0),
    val today: UsageStats = UsageStats(),
    /** 积分 ↔ token 的实测换算关系：首页把不同量纲的余额统一到 token 刻度。 */
    val creditReport: io.synapse.core.usage.CreditReport = io.synapse.core.usage.CreditReport(),
    /** 最近 30 天的每日聚合（下标 0 最早、末尾今天）。 */
    val daily: List<UsageStats> = emptyList(),
    /** 全部记录汇总（今日 + 历史）。 */
    val total: UsageStats = UsageStats(),
    val providers: List<ProviderInfo> = emptyList(),
    val accounts: List<AccountStatus> = emptyList(),
    val customProviders: List<CustomProviderConfig> = emptyList(),
    /**
     * 正在从上游拉模型的自定义供应商 id。
     *
     * 保存后跳进详情页时，模型要几百毫秒才回来；有这个标记，界面可以显示
     * 「正在获取…」而不是干巴巴一句「还没有模型」，用户才知道等一会儿就好。
     */
    val customFetchingModels: Set<String> = emptySet(),
    val models: List<RoutedModel> = emptyList(),
    val modelsError: String = "",
    /** 模型目录是否正在流式加载（各供应商就绪即增量写入 [models]）。 */
    val modelsLoading: Boolean = false,
    /**
     * 上一轮刷新的目录变更摘要（本轮无变更时为空）。
     *
     * 刷新模型时上游会增删模型（下架、新上架、限免活动结束…），但界面只看到列表变了，
     * 不知道**变了什么**。这里把「新增 / 移除」按供应商聚合，模型页据此提示一次。
     * 只在**真的拉到该供应商目录**时才算——拉取失败不能把「暂时取不到」当成「已下架」。
     */
    val modelCatalogChanges: ModelCatalogChanges = ModelCatalogChanges(),
    /** 进行中这轮加载里每个供应商的状态，键为 providerId；加载结束后保留终态供回看。 */
    val modelLoadStates: Map<String, ModelLoadState> = emptyMap(),
    /** 模型测速状态，键为 `model.fullId`。 */
    val modelTestLatencies: Map<String, ModelTestStatus> = emptyMap(),
    /** 模型页「隐藏被屏蔽模型」的本地持久化偏好。 */
    val hideBlockedModels: Boolean = false,
    val calls: List<CallRecord> = emptyList(),
    /** 存储中的记录条数（含未载入内存的）。 */
    val storedCalls: Int = 0,
    /** 已拉取的额度包明细，键为 `providerId/uid`。 */
    val creditPacks: Map<String, List<QuotaPack>> = emptyMap(),
    /** 已拉取的成长任务明细，键为 `providerId/uid`。 */
    val taskLists: Map<String, io.synapse.core.provider.ProviderTaskListView> = emptyMap(),
    /** 已拉取的积分流水明细，键为 `providerId/uid`。 */
    val pointsBills: Map<String, io.synapse.core.provider.PointsBillListView> = emptyMap(),
    val logs: List<LogLine> = emptyList(),
    val settings: GatewaySettings = GatewaySettings(),
    /** 代理设置。 */
    val proxy: ProxySettings = ProxySettings(),
    val dynamicColor: Boolean = false,
    /** 明暗模式。 */
    val themeMode: ThemeMode = ThemeMode.System,
    /** 页面底色覆盖；null 表示用默认底色。 */
    val backgroundOverride: Color? = null,
    /** 金色渐变起始色。 */
    val goldStart: Color = defaultAppColors.goldStart,
    /** 金色渐变结束色（也是金色文字色）。 */
    val goldEnd: Color = defaultAppColors.goldEnd,
    /** 供应商列表图标的底框样式（外观主题页可切换）。 */
    val providerIconStyle: ProviderIconStyle = ProviderIconStyle.White,
    val keepAlive: KeepAliveStatus? = null,
    /** 存储占用明细（含各类记录与设置）。 */
    val storage: StorageReport? = null,
    /** 安全防护与风控设置。 */
    val security: io.synapse.core.security.SecuritySettings = io.synapse.core.security.SecuritySettings(),
    /** 可选的悬浮窗保活是否开启（需「显示在其他应用上层」权限）。 */
    val overlayKeepAlive: Boolean = false,
    /** 实时状态通知（仅网关有请求在途时显示）是否开启，默认开。 */
    val liveNotification: Boolean = true,
    /** 模型屏蔽名单（本机黑名单）：屏蔽的模型不对外暴露、也不参与路由。 */
    val modelBlocklist: io.synapse.core.gateway.ModelBlocklist = io.synapse.core.gateway.ModelBlocklist(),
    /** 故障转移与并发配置。 */
    val failover: io.synapse.core.failover.ModelFailoverSettings = io.synapse.core.failover.ModelFailoverSettings(),
    /** 自动签到偏好（两个触发开关默认都关）。 */
    val autoCheckin: AutoCheckinSettings = AutoCheckinSettings(),
    /** 出网取证记录列表。 */
    val evidences: List<io.synapse.core.security.OutboundEvidence> = emptyList(),
    val busy: String = "",
    val notice: String = "",
    /** 批量动作进行中的进度；非空时 UI 显示「已完成 X/N（当前：某账号）」。 */
    val batchProgress: BatchProgressUi? = null,
    /** 批量动作结束后要展示的结构化结果；非空时弹结果面板，逐条列出失败原因。 */
    val batchOutcome: BatchOutcome? = null,
    /** 是否正在检查更新。 */
    val updateChecking: Boolean = false,
    /** 检查到的新版本；非空时界面弹更新窗。 */
    val updateInfo: UpdateInfo? = null,
    /** 应用内更新下载进度；null 表示没有进行中的下载。 */
    val updateDownload: UpdateDownload? = null,
    /** 是否自动检查更新（启动时每天最多一次）。 */
    val autoCheckUpdate: Boolean = true,
    /** 当前网关在途请求列表（轻量快照）。 */
    val activeRequests: List<io.synapse.core.gateway.ActiveRequest> = emptyList(),
) {
    /** 某个供应商的账号。 */
    fun accountsOf(providerId: String): List<AccountStatus> = accounts.filter { it.providerId == providerId }

    fun providerOf(providerId: String): ProviderInfo? = providers.firstOrNull { it.id == providerId }
}

private class Snapshot(
    val running: Boolean,
    val port: Int,
    val localUrl: String,
    val lanUrls: List<String>,
    val pool: PoolSummary,
    val today: UsageStats,
    /** 积分 ↔ token 实测换算关系（首页「已知额度」用）。 */
    val creditReport: io.synapse.core.usage.CreditReport,
    val daily: List<UsageStats>,
    val total: UsageStats,
    val providers: List<ProviderInfo>,
    val accounts: List<AccountStatus>,
    val customProviders: List<CustomProviderConfig>,
    val calls: List<CallRecord>,
    val logs: List<LogLine>,
    val settings: GatewaySettings,
    val proxy: ProxySettings,
    val keepAlive: KeepAliveStatus,
    val security: io.synapse.core.security.SecuritySettings,
    val evidences: List<io.synapse.core.security.OutboundEvidence>,
    val modelBlocklist: io.synapse.core.gateway.ModelBlocklist,
    val failover: io.synapse.core.failover.ModelFailoverSettings,
    val autoCheckin: AutoCheckinSettings,
    val overlayKeepAlive: Boolean,
    val liveNotification: Boolean,
)

class AppViewModel(
    private val app: Application,
    private val engine: GatewayEngine = app.gatewayEngine,
) : ViewModel() {

    private val appearance = AppearanceStore(engine.store())
    private val updateStore = UpdateStore(engine.store())

    /** 模型目录 / 测速结果的持久化层（last-known-good 副本 + 跨重启测速结果）。 */
    private val catalogStore = ModelCatalogStore(engine.store())

    private val _state = MutableStateFlow(
        AppUiState(
            dynamicColor = appearance.dynamicColor(),
            autoCheckUpdate = updateStore.autoCheck(),
            themeMode = appearance.themeMode(),
            // 存储里的非法 HEX 一律回落到默认值，不让坏数据把界面卡死
            backgroundOverride = appearance.backgroundHex()?.let { parseHexColor(it) },
            goldStart = parseHexColor(appearance.goldStartHex()) ?: defaultAppColors.goldStart,
            goldEnd = parseHexColor(appearance.goldEndHex()) ?: defaultAppColors.goldEnd,
            providerIconStyle = appearance.providerIconStyle(),
            hideBlockedModels = engine.store().read(KEY_HIDE_BLOCKED_MODELS) == "1",
        ),
    )
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    /** 短信验证码的 msgid，按供应商暂存（发送与登录是两次调用）。 */
    private val smsMsgIds = HashMap<String, String>()

    /** 下次可重新发送验证码的时间，按供应商记（界面倒计时会随页面重置，不能只靠界面拦）。 */
    private val smsResendAt = HashMap<String, Long>()

    /** 金色渐变去抖落盘的挂起任务；每次取色取消上一轮，松手后才真正写盘。 */
    private var persistAppearanceJob: Job? = null

    /** 应用内更新的下载任务；取消时置 [cancelRequested] 让分段线程尽快收手。 */
    private var updateJob: Job? = null

    @Volatile
    private var cancelRequested = false

    /** 账号集合签名：判断账号变化是否真的影响模型目录，避免刷新凭证也重复拉取。 */
    private var lastAccountSignature: String = ""

    /** 流式加载代次：连发多次刷新时，只有最新一轮的增量与终态能写入 state。 */
    @Volatile
    private var modelsGeneration = 0

    /** 上次成功刷新目录的时刻；从加密存储恢复，作为 30 分钟 TTL 基准。 */
    @Volatile
    private var modelsFetchedAt = 0L

    /** 最近一次刷新尝试时刻；失败时按 5 分钟退避，跨重启保留。 */
    @Volatile
    private var modelsRefreshAttemptAt = 0L

    /** 串行化加密存储的全量测速结果写入，避免并发完成时旧快照覆盖新快照。 */
    private val testResultPersistenceLock = Any()

    /**
     * 请求日志的实时监听器（声明位置必须在 init 之前：init 里要注册它）。
     *
     * 取代之前的 5 秒轮询：排障时「日志晚 5 秒才出现」很折磨人。
     * 合并标志 + 120ms 小窗口：日志写入可能很密集（一次请求十几条），
     * 每条都发一次主线程更新会把 UI 拖卡。
     */
    private var pendingLogRefresh = false

    /** 请求日志 / 调用记录共用同一个合并刷新：120ms 内的多次写入只刷一次 UI。 */
    private val logChangedListener: () -> Unit = {
        if (!pendingLogRefresh) {
            pendingLogRefresh = true
            viewModelScope.launch {
                kotlinx.coroutines.delay(120)
                pendingLogRefresh = false
                refreshRecords()
            }
        }
    }

    private var lastActiveSignature = ""
    private val activeRequestsListener: (List<io.synapse.core.gateway.ActiveRequest>) -> Unit = { list ->
        val sig = list.joinToString(";") { "${it.id}:${it.providerId}:${it.phase}" }
        if (sig != lastActiveSignature) {
            lastActiveSignature = sig
            viewModelScope.launch(Dispatchers.Main.immediate) {
                _state.value = _state.value.copy(activeRequests = list)
            }
        }
    }

    init {
        engine.activeRequests.addListener(activeRequestsListener)
        // 日志实时刷新：请求日志与调用记录**两边都要订阅**。
        // 以前只挂了 requestLog，调用记录写入时界面收不到通知，
        // 表现为「新请求跑完了卡片不出现」。
        engine.requestLog.addListener(logChangedListener)
        engine.callLogStore.addListener(logChangedListener)
        val initialActive = engine.activeRequests.snapshot()
        lastActiveSignature = initialActive.joinToString(";") { "${it.id}:${it.providerId}:${it.phase}" }
        _state.value = _state.value.copy(activeRequests = initialActive)
        // 登录在浏览器里完成、由网关的回调监听落池，这里接住通知刷新界面。
        // 只有账号集合真的变了才重拉模型：刷新凭证（refreshAccount 回存）也会触发本回调，
        // 那类更新不影响模型列表，重复拉取只是白白多打一轮上游。
        engine.onAccountsChanged = {
            viewModelScope.launch {
                val signature = withContext(Dispatchers.IO) { accountSignature(engine.accounts()) }
                if (signature != lastAccountSignature) {
                    lastAccountSignature = signature
                    refreshModels(silent = true)
                }
                refresh()
            }
        }
        // 历史遗留的账号标识自愈（如小浣熊早期把 JWT 的 iss 当 uid，导致多账号在池里共用一个 key）：
        // 后台跑一次，真搬了 key 再刷界面；没搬动就不打扰
        viewModelScope.launch {
            val moved = withContext(Dispatchers.IO) { engine.migrateAccounts() }
            if (moved > 0) refresh()
        }
        // 调用记录与统计改在引擎后台预载（冷启动不阻塞主线程），就绪后补一次刷新
        engine.setStartupDataReadyListener { refresh() }
        // 冷启动恢复（借鉴 Magpie 的 last-known-good）：
        // ① 先展示上一次成功目录的持久化副本（整组带「缓存」徽标，不是冒充实时数据）；
        // ② 跨重启恢复测速结果（成功延迟 / 失败原因），分组统计（可用/待测）不因重启清零。
        // 两者都在 IO 线程读加密存储；时间戳用于 TTL 与失败重试退避判断。
        viewModelScope.launch(Dispatchers.IO) {
            val cached = runCatching { catalogStore.loadAll().values.flatten() }
                .getOrDefault(emptyList())
            val persistedTests = runCatching { catalogStore.loadTestResults() }.getOrDefault(emptyMap())
            val tests = persistedTests.mapValues { (_, v) ->
                if (v.success) ModelTestStatus.Success(v.latencyMs, v.testedAt)
                else ModelTestStatus.Failed(v.reason.ifEmpty { "连接失败" }, v.testedAt)
            }
            val fetchedAt = catalogStore.lastFetchedAt()
            val attemptAt = catalogStore.lastAttemptAt()
            withContext(Dispatchers.Main) {
                modelsFetchedAt = maxOf(modelsFetchedAt, fetchedAt)
                // 若恢复缓存与前台触发刷新并发，旧的持久化尝试时刻不能覆盖本进程新尝试。
                modelsRefreshAttemptAt = maxOf(modelsRefreshAttemptAt, attemptAt)
                if (cached.isNotEmpty() || tests.isNotEmpty()) {
                    _state.value = _state.value.copy(models = cached, modelTestLatencies = tests)
                }
            }
        }
        refresh()
        // 自动检查更新：默认开启，每天最多一次，失败静默
        maybeAutoCheckUpdate()
    }

    private fun accountSignature(accounts: List<AccountStatus>): String =
        accounts.joinToString("|") { "${it.providerId}/${it.uid}/${it.disabled}/${it.enabled}" }

    override fun onCleared() {
        engine.activeRequests.removeListener(activeRequestsListener)
        engine.requestLog.removeListener(logChangedListener)
        engine.callLogStore.removeListener(logChangedListener)
        engine.onAccountsChanged = null
        engine.setStartupDataReadyListener(null)
    }

    // ------------------------------------------------------------------ 读取

    fun refresh() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                Snapshot(
                    running = engine.isRunning(),
                    port = engine.settings().port,
                    localUrl = engine.localUrl(),
                    lanUrls = engine.lanUrls(),
                    pool = engine.pool.summary(),
                    today = engine.callLogStore.todayStats(System.currentTimeMillis()),
                    creditReport = engine.status().creditReport,
                    daily = engine.callLogStore.dailyStats(System.currentTimeMillis()),
                    total = engine.callLogStore.totalStats(),
                    providers = engine.providers(),
                    accounts = engine.accounts(),
                    customProviders = engine.settingsRepository.loadCustomProviders(),
                    calls = engine.callLogStore.list(),
                    logs = engine.requestLog.lines(),
                    settings = engine.settings(),
                    proxy = engine.proxySettings(),
                    keepAlive = KeepAlive.status(app),
                    security = engine.securitySettings(),
                    evidences = engine.sanitizer.evidenceList(),
                    modelBlocklist = engine.modelBlocklist(),
                    failover = engine.failoverSettings(),
                    autoCheckin = engine.autoCheckinSettings(),
                    overlayKeepAlive = io.synapse.app.data.KeepAlivePrefs.overlayEnabled(engine.store()),
                    liveNotification = io.synapse.app.data.KeepAlivePrefs.liveNotificationEnabled(engine.store()),
                )
            }
            val current = _state.value
            // C1/C2：calls/logs 是大列表（100 条带正文 + 300 条日志）。
            // 23 处 refresh() 若日志没变化就不该替换引用，否则下游
            // remember(state.calls) / LogsScreen 的 filter 会白白重算一遍。
            // 判据与 refreshRecords() 一致：size + 首条 id/seq。
            val callsChanged = snapshot.calls.size != current.calls.size ||
                snapshot.calls.firstOrNull()?.id != current.calls.firstOrNull()?.id
            val logsChanged = snapshot.logs.size != current.logs.size ||
                snapshot.logs.firstOrNull()?.seq != current.logs.firstOrNull()?.seq
            _state.value = current.copy(
                running = snapshot.running,
                port = snapshot.port,
                localUrl = snapshot.localUrl,
                lanUrls = snapshot.lanUrls,
                pool = snapshot.pool,
                today = snapshot.today,
                creditReport = snapshot.creditReport,
                daily = snapshot.daily,
                total = snapshot.total,
                providers = snapshot.providers,
                accounts = snapshot.accounts,
                customProviders = snapshot.customProviders,
                calls = if (callsChanged) snapshot.calls else current.calls,
                logs = if (logsChanged) snapshot.logs else current.logs,
                settings = snapshot.settings,
                proxy = snapshot.proxy,
                keepAlive = snapshot.keepAlive,
                security = snapshot.security,
                evidences = snapshot.evidences,
                modelBlocklist = snapshot.modelBlocklist,
                failover = snapshot.failover,
                // ⚠️ 少一行就是「界面永远看不到这次改动」：copy() 有默认值，漏字段编译不报错，
                // 表现是「开关点了没反应、时间改不了」（引擎其实已经写进去了）。
                // 新增 AppUiState 字段时必须同时改四处：AppUiState、Snapshot、Snapshot(调用)、这里。
                autoCheckin = snapshot.autoCheckin,
                overlayKeepAlive = snapshot.overlayKeepAlive,
                liveNotification = snapshot.liveNotification,
            )
        }
    }

    /**
     * 只刷新记录（调用记录 + 请求日志）。
     *
     * 供「记录」页的定时轮询用：那里每 5 秒刷一次，没必要顺带枚举局域网、
     * 复制账号池状态与设置（这些都是低频变化的数据）。
     */
    fun refreshRecords() {
        viewModelScope.launch {
            val (calls, logs) = withContext(Dispatchers.IO) {
                engine.callLogStore.list() to engine.requestLog.lines()
            }
            val current = _state.value
            // 记录页每 5 秒轮询一次：内容没变就不赋值。CallRecord 带大段请求/响应原文，
            // 整体 equals 在主线程上是 O(总字符数) 的开销。
            if (calls.size == current.calls.size && logs.size == current.logs.size &&
                calls.firstOrNull()?.id == current.calls.firstOrNull()?.id &&
                // 用 seq（单调自增）而不是时间戳：同一毫秒内的多条新日志时间戳相同，会漏刷一轮
                logs.firstOrNull()?.seq == current.logs.firstOrNull()?.seq
            ) {
                return@launch
            }
            _state.value = current.copy(calls = calls, logs = logs)
        }
    }

    /**
     * 单独刷新存储占用（用量统计页展示用）。
     *
     * 刻意不放在 [refresh] 里：它要扫全部加密存储键并遍历缓存目录，代价高，
     * 而记录页每 5 秒就会调一次 refresh。
     */
    fun refreshStorage() {
        viewModelScope.launch {
            val (report, count) = withContext(Dispatchers.IO) {
                engine.storageReport() to engine.callLogStore.storedCount()
            }
            _state.value = _state.value.copy(storage = report, storedCalls = count)
        }
    }

    fun refreshModels(silent: Boolean = false, forceRefresh: Boolean = false) {
        val gen = ++modelsGeneration
        val attemptAt = System.currentTimeMillis()
        modelsRefreshAttemptAt = attemptAt
        viewModelScope.launch {
            // 已有目录可展示时降级为静默：旧数据立即可见，新数据分批到货逐组替换，不弹全屏 busy
            val quiet = silent || _state.value.models.isNotEmpty()
            if (!quiet) _state.value = _state.value.copy(busy = "正在拉取模型目录")
            val participants = withContext(Dispatchers.IO) {
                catalogStore.setLastAttemptAt(attemptAt)
                engine.providers().filter { it.enabled }.map { it.id }
            }
            if (gen != modelsGeneration) return@launch
            _state.value = _state.value.copy(
                modelsLoading = true,
                modelsError = "",
                modelLoadStates = participants.associateWith { ModelLoadState.Loading as ModelLoadState },
            )
            val (catalog, error) = withContext(Dispatchers.IO) {
                runCatching {
                    engine.modelsStreaming(forceRefresh = forceRefresh) { chunk ->
                        viewModelScope.launch {
                            if (gen == modelsGeneration) applyModelsChunk(chunk)
                        }
                    }
                }.fold(
                    { it to "" },
                    { error ->
                        val reason = error.message ?: "拉取失败"
                        ModelsCatalog(emptyList(), participants.associateWith { reason }) to reason
                    },
                )
            }
            if (gen != modelsGeneration) return@launch
            modelsRefreshAttemptAt = attemptAt
            modelsFetchedAt = withContext(Dispatchers.IO) { catalogStore.lastFetchedAt() }
            // 变更对比要在**覆盖 models 之前**做：上一轮目录就是此刻 state 里的 models。
            // 只有「本轮真的拉到有效目录」的供应商参与比较（拉取失败 ≠ 已下架）。
            val previous = _state.value.models
            val failedProviders = catalog.failures.keys
            val refreshed = participants.toSet() - failedProviders
            // Engine 的失败供应商通常已用持久化副本回退；这里再对超时/意外异常兜底，
            // 优先保留当前界面旧列表，其次读取磁盘 LKG，绝不因整体异常覆盖成空列表。
            val retained = withContext(Dispatchers.IO) {
                failedProviders.flatMap { providerId ->
                    val returned = catalog.models.filter { it.providerId == providerId }
                    if (returned.isNotEmpty()) returned
                    else previous.filter { it.providerId == providerId }
                        .ifEmpty { catalogStore.loadCatalog(providerId).orEmpty() }
                }
            }
            val finalModels = catalog.models.filterNot { it.providerId in failedProviders } + retained
            val changes = ModelCatalogChanges.of(
                previous = previous,
                current = finalModels,
                refreshedProviders = refreshed,
                firstLoad = previous.isEmpty(),
            )
            // 成功供应商替换为本轮结果，失败供应商保留 last-known-good 目录副本。
            val providerError = catalog.failures.entries.joinToString("；") { "${it.key}：${it.value}" }
            _state.value = _state.value.copy(
                models = finalModels,
                modelsLoading = false,
                modelsError = listOf(error, providerError).filter { it.isNotEmpty() }.joinToString("；"),
                busy = if (quiet) _state.value.busy else "",
                modelCatalogChanges = changes,
            )
            // 变更摘要同时进运行日志：模型页的提示是一闪而过的，日志能回看「哪天少了什么」
            changes.summary().takeIf { it.isNotEmpty() }?.let { engine.noteForUser(it) }
            // 本轮真正拉到目录的供应商：已下架模型的旧测速结果一并清掉（内存 + 落盘），
            // 让「可用/待测」统计跟着真实目录走。拉取失败（含缓存兜底）的供应商不动——
            // 它的列表不代表真实下架，删了结果反而丢信息。
            if (refreshed.isNotEmpty()) {
                val ownerOf = previous.associate { it.fullId to it.providerId }
                val liveByProvider = finalModels.groupBy({ it.providerId }, { it.fullId })
                val stale = _state.value.modelTestLatencies.keys.filter { fullId ->
                    val owner = ownerOf[fullId] ?: return@filter false
                    owner in refreshed && fullId !in (liveByProvider[owner] ?: emptySet())
                }
                if (stale.isNotEmpty()) {
                    _state.update { it.copy(modelTestLatencies = it.modelTestLatencies - stale.toSet()) }
                    persistTestResults()
                }
            }
        }
    }

    /**
     * 进入模型页 / 回到前台时检查：本次进程内还没拉过才拉；已有目录但超过
     * [MODEL_CATALOG_TTL_MS]（30 分钟）时静默后台刷新。
     *
     * 过期刷新不阻塞用户浏览：旧列表（含冷启动恢复的缓存副本）先可见，
     * 新数据逐组到货替换；某家拉取失败时引擎层会用「本机上次成功副本」兜底，
     * 列表不会突然清空。
     */
    fun ensureModelsLoaded() {
        val now = System.currentTimeMillis()
        val stale = modelsFetchedAt == 0L || now - modelsFetchedAt > MODEL_CATALOG_TTL_MS
        val retryReady = modelsRefreshAttemptAt == 0L || now - modelsRefreshAttemptAt >= MODEL_CATALOG_RETRY_MS
        if (stale && retryReady) refreshModels(silent = _state.value.models.isNotEmpty())
    }

    /** 流式增量：把一个供应商就绪的目录合并进 state（已在主线程串行执行，替换该供应商旧条目）。 */
    private fun applyModelsChunk(chunk: ProviderModelsChunk) {
        val current = _state.value
        val states = current.modelLoadStates.toMutableMap()
        val failure = chunk.error
        states[chunk.providerId] =
            if (failure != null) ModelLoadState.Failed(failure) else ModelLoadState.Done(chunk.models.size)
        _state.value = current.copy(
            models = current.models.filter { it.providerId != chunk.providerId } + chunk.models,
            modelLoadStates = states,
        )
    }

    /** 对指定模型执行一次轻量连通性与延迟探测。 */
    fun testModel(routedModel: RoutedModel) {
        val fullId = routedModel.fullId
        val current = _state.value.modelTestLatencies.toMutableMap()
        current[fullId] = ModelTestStatus.Testing
        _state.value = _state.value.copy(modelTestLatencies = current)

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                engine.probeModelLatency(routedModel.providerId, routedModel.model.id, routedModel.region)
            }
            val testedAt = System.currentTimeMillis()
            val status = if (result.latencyMs > 0) {
                ModelTestStatus.Success(result.latencyMs, testedAt)
            } else {
                ModelTestStatus.Failed(result.error.ifEmpty { "连接失败" }, testedAt)
            }
            _state.update { it.copy(modelTestLatencies = it.modelTestLatencies + (fullId to status)) }
            // 终态落盘：重启后仍能看到这条模型的最近一次测速结果
            persistTestResults()
        }
    }

    /**
     * 一键测速：把当前列表里的模型并发测一遍。
     *
     * 并发度限制在 [MODEL_TEST_PARALLELISM]：每次探测都是一次真实上游请求，
     * 全量并发会在几十个模型时瞬间顶爆同一账号的限速阈值 —— 上游看到的是
     * 高频请求，反过来把整批测成 429，测出来的「失败」全是自己造的。
     */
    fun testAllModels() {
        val targets = _state.value.models
        if (targets.isEmpty()) {
            _state.value = _state.value.copy(notice = "还没有模型可测，先刷新模型列表")
            return
        }
        viewModelScope.launch {
            val marking = _state.value.modelTestLatencies.toMutableMap()
            targets.forEach { marking[it.fullId] = ModelTestStatus.Testing }
            _state.value = _state.value.copy(modelTestLatencies = marking)

            val gate = Semaphore(MODEL_TEST_PARALLELISM)
            val jobs = targets.map { model ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val result = engine.probeModelLatency(model.providerId, model.model.id, model.region)
                        val testedAt = System.currentTimeMillis()
                        val status = if (result.latencyMs > 0) {
                            ModelTestStatus.Success(result.latencyMs, testedAt)
                        } else {
                            ModelTestStatus.Failed(result.error.ifEmpty { "连接失败" }, testedAt)
                        }
                        // 逐个回写：界面能看到结果一条条亮起来，而不是最后一次性刷新。
                        // 必须走 update 的 CAS 合并，不能「读 map → 改 → 整体写回」：
                        // 4 个并发协程会复制同一份 map 再各自覆盖，先完成的条目被退回「测试中」。
                        _state.update { it.copy(modelTestLatencies = it.modelTestLatencies + (model.fullId to status)) }
                    }
                }
            }
            jobs.awaitAll()
            // 一键测速整轮结束后统一落盘：逐条写会让几十个并发结果触发几十次同步加密 commit
            persistTestResults()
            val failed = _state.value.modelTestLatencies.values.count { it is ModelTestStatus.Failed }
            _state.value = _state.value.copy(
                notice = "测速完成：${targets.size} 个模型，其中 $failed 个失败",
            )
        }
    }

    /**
     * 把当前内存里的测速结果落盘（加密存储）。
     *
     * 只存 Success / Failed 两种终态，「测试中」不入盘——重启后它没有任何意义。
     * 全量覆盖写：单条结果几十字节，几百个模型也就十几 KB，比逐条键值写简单且原子。
     * 每次「测速状态发生终态变化」后调用（单条测完 / 一键测速整轮结束 / 屏蔽清理）。
     */
    private fun persistTestResults() {
        viewModelScope.launch(Dispatchers.IO) {
            synchronized(testResultPersistenceLock) {
                runCatching {
                    val persisted = _state.value.modelTestLatencies.mapNotNull { (fullId, status) ->
                    when (status) {
                        is ModelTestStatus.Success -> fullId to PersistedTestResult(
                            success = true,
                            latencyMs = status.latencyMs,
                            testedAt = status.testedAtMs,
                        )
                        is ModelTestStatus.Failed -> fullId to PersistedTestResult(
                            success = false,
                            reason = status.reason,
                            testedAt = status.testedAtMs,
                        )
                        else -> null
                    }
                }.toMap()
                    catalogStore.saveTestResults(persisted)
                }
            }
        }
    }

    /** 一键屏蔽所有「测速失败」的模型（幂等；已经在屏蔽名单里的不会重复计数）。 */
    fun blockFailedModels() {
        val failed = _state.value.modelTestLatencies
            .filterValues { it is ModelTestStatus.Failed }
            .keys
            .toList()
        if (failed.isEmpty()) {
            _state.value = _state.value.copy(notice = "没有测速失败的模型；先点「一键测速」")
            return
        }
        viewModelScope.launch {
            val added = withContext(Dispatchers.IO) { engine.blockModels(failed) }
            // 屏蔽成功就把这些条目的测试结果清掉：一键屏蔽按钮只在「真有失败结果」时出现，
            // 留着旧的失败状态会让按钮一直亮着，点一下只回一句「已经在名单里了」。
            _state.update {
                it.copy(
                    modelBlocklist = engine.modelBlocklist(),
                    modelTestLatencies = it.modelTestLatencies - failed.toSet(),
                    notice = if (added == 0) "这些模型已经在屏蔽名单里了" else "已屏蔽 $added 个不可用模型",
                )
            }
            // 屏蔽后这些失败结果已无保留价值，落盘时同步移除
            persistTestResults()
        }
    }

    /** 更新并持久化模型页「隐藏被屏蔽模型」偏好。 */
    fun setHideBlockedModels(hidden: Boolean) {
        _state.update { it.copy(hideBlockedModels = hidden) }
        // 这是轻量的用户偏好，使用现有加密 KeyValueStore；IO 线程同步落盘，
        // 确保切换后即使立即退出/重启，状态也能恢复。
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                engine.store().write(KEY_HIDE_BLOCKED_MODELS, if (hidden) "1" else "0")
            }
        }
    }

    /** 屏蔽 / 取消屏蔽单个模型。 */
    fun toggleModelBlocked(fullId: String) {
        viewModelScope.launch {
            val nowBlocked = withContext(Dispatchers.IO) {
                if (engine.isModelBlocked(fullId)) {
                    engine.unblockModel(fullId)
                    false
                } else {
                    engine.blockModels(listOf(fullId))
                    true
                }
            }
            _state.value = _state.value.copy(
                modelBlocklist = engine.modelBlocklist(),
                notice = if (nowBlocked) "已屏蔽「$fullId」" else "已取消屏蔽「$fullId」",
            )
        }
    }

    // ------------------------------------------------------------------ 提示

    fun consumeNotice() {
        _state.value = _state.value.copy(notice = "")
    }

    /** 直接弹一条提示（供 UI 组件上报本地错误）。 */
    fun notice(message: String) {
        _state.value = _state.value.copy(notice = message)
    }

    // ------------------------------------------------------------------ 服务

    fun startGateway() {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在启动服务")
            // 先拉前台服务再启动引擎：startForegroundService 立即弹出通知，
            // engine.start() 幂等（server != null 直接返回），Service 里会再调一次兑底
            ContextCompat.startForegroundService(app, Intent(app, GatewayService::class.java))
            val error = withContext(Dispatchers.IO) {
                runCatching { engine.start() }.exceptionOrNull()?.let { it.message ?: "启动失败" }
            }
            _state.value = _state.value.copy(busy = "")
            if (error != null) {
                // 引擎没起来就撤掉前台通知，避免「通知说运行中、端口没人听」
                app.stopService(Intent(app, GatewayService::class.java))
                _state.value = _state.value.copy(notice = "启动失败：$error")
            }
            refresh()
            requestTileUpdate()
        }
    }

    fun stopGateway() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.stop() }
            app.stopService(Intent(app, GatewayService::class.java))
            _state.value = _state.value.copy(notice = "服务已停止")
            refresh()
            requestTileUpdate()
        }
    }

    /** App 内启停后让控制中心磁贴同步状态。 */
    private fun requestTileUpdate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            TileService.requestListeningState(
                app,
                ComponentName(app, GatewayTileService::class.java),
            )
        }
    }

    // ------------------------------------------------------------------ 设置

    fun updateSettings(updated: GatewaySettings) {
        viewModelScope.launch {
            // 端口/局域网开关变更会让核心层重启服务，新端口被占用时会抛异常。
            // 这里必须接住：既不能让协程炸掉整个 App，也要把原因告诉用户。
            val error = withContext(Dispatchers.IO) {
                runCatching { engine.updateSettings(updated) }.exceptionOrNull()
            }
            refresh()
            if (error != null) {
                notice(error.message ?: "设置保存失败")
            }
        }
    }

    fun updateSecuritySettings(updated: io.synapse.core.security.SecuritySettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateSecuritySettings(updated) }
            refresh()
        }
    }

    fun updateFailoverSettings(updated: io.synapse.core.failover.ModelFailoverSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateFailoverSettings(updated) }
            refresh()
        }
    }

    /**
     * 整块替换自动签到偏好。
     *
     * ⚠️ 界面**不要**用这个：它要求调用方自己基于最新值构造。界面里 `state.autoCheckin`
     * 是上一次 refresh 的快照，连续快速切换两个开关时，第二次会拿着旧快照把第一次的改动
     * 覆盖掉（真机上实测过：先开「启动时」再开「定时」，前者被回滚成关）。
     * 界面请用下面的单字段方法。
     */
    fun updateAutoCheckinSettings(updated: AutoCheckinSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateAutoCheckinSettings(updated) }
            refresh()
        }
    }

    fun setAutoCheckinOnLaunch(enabled: Boolean) =
        mutateAutoCheckin { it.copy(onLaunchEnabled = enabled) }

    fun setAutoCheckinScheduled(enabled: Boolean) =
        mutateAutoCheckin { it.copy(scheduledEnabled = enabled) }

    /** 修改定时时刻与抖动窗口（一起改，避免两次写入各改一半）。 */
    fun setAutoCheckinSchedule(hour: Int, minute: Int, jitterMinutes: Int) =
        mutateAutoCheckin {
            it.copy(
                scheduledMinuteOfDay = hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59),
                jitterMinutes = jitterMinutes.coerceIn(0, AutoCheckinSettings.MAX_JITTER_MINUTES),
            )
        }

    fun setAutoCheckinAutoTasks(enabled: Boolean) =
        mutateAutoCheckin { it.copy(autoCompleteTasksOnLogin = enabled) }

    /**
     * 合并式更新：**在写入那一刻**从引擎读当前值再做变换。
     *
     * 这样无论界面 state 是否已经刷新，都不会用旧快照覆盖别人的改动 ——
     * 单字段开关之间的竞态从根上消失。
     */
    private fun mutateAutoCheckin(transform: (AutoCheckinSettings) -> AutoCheckinSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                engine.updateAutoCheckinSettings(transform(engine.autoCheckinSettings()))
            }
            refresh()
        }
    }

    /**
     * 勾选/取消一个跨供应商候选，**立即落盘**。
     *
     * 为什么读改写放在这里、而不是让界面算好新列表再传进来：
     * 界面持有的 `state` 是上一次快照，用户连点两下时第二次点用的是同一份旧列表，
     * 会把第一次的勾选覆盖掉（丢了更新）。这里每次都从 engine 读当前值再改，
     * 写的是权威状态，连点也不会丢。
     *
     * 勾选顺序即优先级（「按顺序」策略用），所以新勾的追加到末尾。
     */
    fun toggleCrossProviderCandidate(
        candidate: io.synapse.core.failover.CrossProviderCandidate,
        checked: Boolean,
    ) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val current = engine.failoverSettings()
                // 顺序 / 去重 / 幂等由 core 的 withCandidateToggled 保证，见它的注释与测试
                val cross = current.crossProvider.withCandidateToggled(candidate, checked)
                engine.updateFailoverSettings(current.copy(crossProvider = cross))
            }
            refresh()
        }
    }

    /** 切换跨供应商候选的挑选策略，立即落盘。同样走 engine 权威值，避免覆盖。 */
    fun setCrossProviderStrategy(strategy: io.synapse.core.failover.CrossProviderStrategy) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val current = engine.failoverSettings()
                engine.updateFailoverSettings(
                    current.copy(
                        crossProvider = current.crossProvider.copy(strategy = strategy),
                    ),
                )
            }
            refresh()
        }
    }

    /**
     * 开关「悬浮窗保活」：落盘后立即生效。
     *
     * 悬浮窗只在**网关服务运行时**显示（它服务于保活，网关没跑时没有意义）；
     * 未启动时只记开关，下次启动网关时由前台服务拉起。
     */
    fun setOverlayKeepAlive(enabled: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { io.synapse.app.data.KeepAlivePrefs.setOverlayEnabled(engine.store(), enabled) }
            engine.noteForUser("保活：悬浮窗 → ${if (enabled) "开" else "关"}")
            if (enabled) {
                if (!engine.isRunning()) {
                    notice("已开启，悬浮窗将在网关服务启动后显示")
                } else {
                    val label = "网关 ${engine.settings().port}"
                    val shown = io.synapse.app.service.FloatingKeepAlive.show(app, label)
                    notice(
                        if (shown) "悬浮窗保活已开启"
                        else "已开启，但缺少「显示在其他应用上层」权限，请在上方授权",
                    )
                }
            } else {
                io.synapse.app.service.FloatingKeepAlive.hide(app)
                notice("悬浮窗保活已关闭")
            }
            refresh()
        }
    }

    /**
     * 授权返回后重新应用悬浮窗：仅在网关服务运行时补显示（开关开着且未在显示）。
     */
    fun reapplyOverlayIfEnabled() {
        if (!engine.isRunning()) return
        if (!io.synapse.app.data.KeepAlivePrefs.overlayEnabled(engine.store())) return
        if (io.synapse.app.service.FloatingKeepAlive.isShowing()) return
        io.synapse.app.service.FloatingKeepAlive.show(app, "网关 ${engine.settings().port}")
    }

    /**
     * 开关「实时状态通知」（Android 16 Live Updates）。
     *
     * 发布本身由前台服务按在途请求驱动，这里只负责落盘 + 把新开关值同步给通知器：
     * 关闭时立即撤销正在显示的那条，不必等服务重启。
     */
    fun setLiveNotification(enabled: Boolean) {
        _state.value = _state.value.copy(liveNotification = enabled)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                io.synapse.app.data.KeepAlivePrefs.setLiveNotificationEnabled(engine.store(), enabled)
                engine.noteForUser("保活：实时状态通知 → ${if (enabled) "开" else "关"}")
            }
            io.synapse.app.service.LiveStatusNotifier.setEnabled(app, enabled)
            notice(if (enabled) "实时状态通知已开启" else "实时状态通知已关闭")
        }
    }

    /** 重新加载反审核脱敏处理链。 */
    fun reloadSanitizerPipeline() = action {
        val count = engine.reloadSanitizerPipeline()
        "处理链已重载，生效规则数：$count"
    }

    /** 清空出网取证流水。 */
    fun clearEvidences() {
        engine.sanitizer.clearEvidence()
        _state.value = _state.value.copy(evidences = emptyList())
    }

    fun setDynamicColor(enabled: Boolean) {
        _state.value = _state.value.copy(dynamicColor = enabled)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { appearance.setDynamicColor(enabled) }
            // 纯 UI 层的动作不过引擎，但用户排障时要能看到「我刚才改了什么」，
            // 所以统一往运行日志补一行（见 docs/11「请求日志要覆盖到什么」）。
            engine.noteForUser("外观：动态取色 → ${if (enabled) "开" else "关"}")
        }
    }

    /** 切换明暗模式（立即生效并落盘）。 */
    fun setThemeMode(mode: ThemeMode) {
        _state.value = _state.value.copy(themeMode = mode)
        val label = when (mode) {
            ThemeMode.Light -> "浅色"
            ThemeMode.Dark -> "深色"
            ThemeMode.System -> "跟随系统"
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { appearance.setThemeMode(mode) }
            engine.noteForUser("外观：明暗模式 → $label")
        }
    }

    /** 设置页面底色；[hex] 为 null 表示清除覆盖（恢复默认底色）。 */
    fun setBackgroundOverride(hex: String?) {
        if (hex == null) {
            _state.value = _state.value.copy(backgroundOverride = null)
            viewModelScope.launch {
                withContext(Dispatchers.IO) { appearance.setBackgroundHex(null) }
                engine.noteForUser("外观：页面底色 → 恢复默认")
            }
            return
        }
        val parsed = parseHexColor(hex)
        if (parsed == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(backgroundOverride = parsed)
        val code = formatHex(parsed)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { appearance.setBackgroundHex(code) }
            engine.noteForUser("外观：页面底色 → $code")
        }
    }

    /**
     * 设置金色渐变两端；任一非法则整组忽略并提示。
     *
     * 界面状态立即更新（取色拖动时每帧都会调用），落盘走 300ms 去抖：
     * 加密存储的写入是同步阻塞的，逐帧落盘会让拖动明显掉帧。
     */
    fun setGoldColors(startHex: String, endHex: String) {
        val start = parseHexColor(startHex)
        val end = parseHexColor(endHex)
        if (start == null || end == null) {
            notice("颜色代码需要是 #RRGGBB 格式")
            return
        }
        _state.value = _state.value.copy(goldStart = start, goldEnd = end)
        val startCode = formatHex(start)
        val endCode = formatHex(end)
        persistAppearanceJob?.cancel()
        persistAppearanceJob = viewModelScope.launch {
            delay(GOLD_PERSIST_DEBOUNCE_MS)
            withContext(Dispatchers.IO) {
                appearance.setGoldStartHex(startCode)
                appearance.setGoldEndHex(endCode)
            }
            // 记在去抖之后：取色是拖动逐帧触发的，按帧写日志会把运行日志刷爆
            engine.noteForUser("外观：金色渐变 → $startCode → $endCode")
        }
    }

    /** 切换供应商列表图标底框样式（立即生效并落盘）。 */
    fun setProviderIconStyle(style: ProviderIconStyle) {
        _state.value = _state.value.copy(providerIconStyle = style)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { appearance.setProviderIconStyle(style) }
            engine.noteForUser("外观：供应商图标底框 → ${style.label}")
        }
    }

    /** 恢复默认外观（明暗模式、页面底色、金色渐变、图标底框）。 */
    fun resetAppearance() {
        persistAppearanceJob?.cancel()
        _state.value = _state.value.copy(
            themeMode = ThemeMode.System,
            backgroundOverride = null,
            goldStart = defaultAppColors.goldStart,
            goldEnd = defaultAppColors.goldEnd,
            providerIconStyle = ProviderIconStyle.White,
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { appearance.reset() }
            engine.noteForUser("外观：恢复默认（明暗模式 / 页面底色 / 金色渐变 / 图标底框）")
            _state.value = _state.value.copy(notice = "外观主题已恢复默认")
        }
    }

    fun providerSettings(providerId: String): ProviderSettings = engine.providerSettings(providerId)

    fun updateProviderSettings(providerId: String, settings: ProviderSettings) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateProviderSettings(providerId, settings) }
            refresh()
        }
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 设备授权的区域感知版本（WorkBuddy）：先把区域同步写进供应商设置，
     * 引擎开登录页时才能读到正确的端点（cn=copilot.tencent.com / global=workbuddy.ai）。
     */
    fun beginDeviceLogin(providerId: String, region: String) {
        val settings = providerSettings(providerId)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                engine.updateProviderSettings(providerId, settings.copy(options = settings.options + ("region" to region)))
            }
        }
        beginBrowserLogin(providerId, region)
    }

    fun providerOption(providerId: String, key: String, fallback: String = ""): String =
        providerSettings(providerId).option(key, fallback)

    fun updateProviderOption(providerId: String, key: String, value: String) {
        val settings = providerSettings(providerId)
        updateProviderSettings(providerId, settings.copy(options = settings.options + (key to value)))
    }

    /**
     * 打开系统浏览器完成登录（Trae / Antigravity / WorkBuddy）。
     *
     * 网关会在本地临时监听回调端口（Trae 51120、Antigravity 51121），
     * 浏览器完成登录后由网关接住回调并落池；WorkBuddy 没有本地回调，
     * 返回轮询用的 state，由 [pollDeviceLogin] 换取 token。
     */
    fun beginBrowserLogin(providerId: String, region: String = "") {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在准备登录")
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.beginBrowserLogin(providerId, region) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = { ticket ->
                    // 设备流要**手动输码**时（GitHub 不认 ?user_code= 预填）才提示：
                    // 把码放进剪贴板与通知栏，用户切到浏览器后不用回来找，下拉通知栏即可。
                    // 授权页地址里已经带了码（MiniMax 的 verification_uri_complete）就不提示，
                    // 否则用户会以为还要在页面上再输一遍。
                    val userCode = ticket.userCode.trim()
                        .takeIf { code -> code.isNotEmpty() && !ticket.loginUrl.contains(code) }
                        .orEmpty()
                    if (userCode.isNotEmpty()) {
                        copyToClipboard(userCode)
                    }
                    // 先拉起前台服务再打开浏览器：回调端口在本进程里，进程若被判 idle 冻结，
                    // 授权结果就只能挂在 listen backlog 里没人应答（浏览器一直转圈）。
                    LoginWaitService.start(
                        app,
                        if (userCode.isNotEmpty()) "授权码 $userCode（已复制），请在浏览器页面输入" else null,
                    )
                    if (!openBrowser(ticket.loginUrl)) {
                        LoginWaitService.stop(app)
                        _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开登录页")
                        return@fold
                    }
                    if (ticket.pollState.isNotEmpty()) {
                        if (userCode.isNotEmpty()) {
                            _state.value = _state.value.copy(
                                notice = "授权码 $userCode 已复制，请在打开的页面输入（通知栏也能看到）",
                            )
                        }
                        // 用票据自带的区域轮询：授权页创建在哪个区域，就只能在该区域查这个 state
                        pollDeviceLogin(providerId, ticket.pollState, ticket.region)
                    } else {
                        _state.value = _state.value.copy(notice = "已在浏览器打开登录页，完成后会自动添加账号")
                    }
                },
                onFailure = {
                    LoginWaitService.stop(app)
                    _state.value = _state.value.copy(notice = it.message ?: "打开登录页失败")
                },
            )
        }
    }

    /** 把文本写入系统剪贴板（设备授权码用）；失败不影响登录流程。 */
    private fun copyToClipboard(text: String) {
        runCatching {
            val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            manager.setPrimaryClip(ClipData.newPlainText("device_code", text))
        }
    }

    private fun openBrowser(url: String): Boolean = runCatching {
        app.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess

    /**
     * 在应用内打开外部网页（Custom Tabs）。
     *
     * 优先走 Custom Tabs：它渲染的是**真正的系统浏览器**，页面在应用内滑动呈现、右上角可回到 App，
     * 体验上就是「不用切出去」，同时不违反 Google OAuth 对 embedded user-agent 的禁令
     * （WebView 打开 accounts.google.com 会被 `disallowed_useragent` 拒绝）。
     *
     * 设备上没有支持 Custom Tabs 的浏览器时，退回普通 ACTION_VIEW，保证功能不丢。
     *
     * @return true 表示已成功拉起（任一方式）
     */
    fun openInAppBrowser(url: String, uriString: String = url): Boolean = runCatching {
        if (!url.startsWith("https://")) return@runCatching false
        val uri = Uri.parse(uriString)
        val customTabs = CustomTabsIntent.Builder()
            .setShowTitle(true)
            // 验证/登录类页面不需要分享按钮，去掉更清爽
            .setUrlBarHidingEnabled(true)
            .build()
            .apply {
                // 保留 App 自己的工具栏颜色，视觉上仍是「在应用里」
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        // 没有支持 Custom Tabs 的浏览器时 startActivity 会抛 ActivityNotFoundException，
        // 与外层 runCatching 一起构成「先试 Custom Tabs、失败再退回普通浏览器」的降级链。
        try {
            customTabs.launchUrl(app, uri)
            true
        } catch (_: Exception) {
            openBrowser(url)
        }
    }.getOrDefault(false)

    /**
     * 设备授权（WorkBuddy）：浏览器里登录完成后轮询换取 token，最长 5 分钟。
     */
    fun pollDeviceLogin(providerId: String, state: String, region: String = "") {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "等待授权完成")
            val deadline = System.currentTimeMillis() + 5 * 60 * 1000
            var message = "授权超时，请重试"
            while (System.currentTimeMillis() < deadline) {
                val poll = withContext(Dispatchers.IO) { engine.pollDeviceAuth(providerId, state, region) }
                when (poll) {
                    is DeviceAuthPoll.Pending -> delay(3_000)
                    is DeviceAuthPoll.Success -> {
                        LoginWaitService.stop(app)
                        _state.value = _state.value.copy(busy = "", notice = "登录成功：${engine.pool.displayNameOf(poll.account.providerId, poll.account.uid)}")
                        refresh()
                        return@launch
                    }
                    is DeviceAuthPoll.Failed -> {
                        message = poll.error
                        break
                    }
                }
            }
            LoginWaitService.stop(app)
            _state.value = _state.value.copy(busy = "", notice = message)
            refresh()
        }
    }

    /** 用当前填写的地址与 Key 拉取模型列表（新建供应商时还没保存也能用）。 */
    fun fetchCustomModels(
        baseUrl: String,
        apiKey: String,
        protocol: String = "openai",
        onResult: (List<String>, String) -> Unit,
    ) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在拉取模型")
            val result = withContext(Dispatchers.IO) {
                runCatching { CustomProvider.fetchModels(baseUrl, apiKey, protocol) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = { models ->
                    if (models.isEmpty()) {
                        onResult(emptyList(), "没有拉到模型，检查接口地址与 API Key")
                    } else {
                        onResult(models, "")
                    }
                },
                onFailure = { onResult(emptyList(), it.message ?: "拉取失败") },
            )
        }
    }

    /**
     * 拉一张人机校验图（移动云盘滑动拼图）。
     *
     * 结果通过 [onResult] 回传：null 表示失败或不支持（界面按「没有滑块」处理，
     * 不阻断后续发码——有些情况下上游会跳过校验）。
     */
    fun fetchHumanCheck(
        providerId: String,
        phone: String,
        onResult: (HumanCheckChallenge?) -> Unit = {},
    ) {
        viewModelScope.launch {
            val challenge = withContext(Dispatchers.IO) {
                runCatching { engine.fetchHumanCheck(providerId, phone) }.getOrNull()
            }
            onResult(challenge)
        }
    }

    /** 该供应商是否必须先过人机校验（发送验证码前）。 */
    fun requiresHumanCheck(providerId: String): Boolean =
        runCatching { engine.requiresHumanCheck(providerId) }.getOrDefault(false)

    /**
     * 通知供应商「人机校验已通过」。
     *
     * WebView 模式的校验页自己会把短信码发出去，所以这里必须打个标记，
     * 让随后的 [sendSmsCode] 跳过实际请求——上游对同一号码有次数配额
     * （实测响应里的 `remainGetTimes`），重复发码会白耗一次甚至直接被风控挡掉。
     */
    fun notifyHumanCheckPassed(providerId: String) {
        // 校验页已经发过码了，本地那套「60 秒重发」计时不该拦着用户，先清掉
        smsResendAt.remove(providerId)
        runCatching { engine.notifyHumanCheckPassed(providerId) }
    }

    /** 发短信验证码（msgid 内部暂存）；[onResult] 回传错误信息（空串表示成功）。 */
    fun sendSmsCode(
        providerId: String,
        phone: String,
        ccode: String = "86",
        onResult: (String) -> Unit = {},
    ) {
        val remain = smsResendRemaining(providerId)
        if (remain > 0) {
            val message = "请 $remain 秒后再获取验证码"
            notice(message)
            onResult(message)
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在发送验证码")
            val result = withContext(Dispatchers.IO) {
                runCatching { engine.sendSmsCode(providerId, phone, ccode.ifBlank { "86" }) }
            }
            _state.value = _state.value.copy(busy = "")
            result.fold(
                onSuccess = {
                    smsMsgIds[providerId] = it
                    smsResendAt[providerId] = System.currentTimeMillis() + SMS_RESEND_INTERVAL_MS
                    _state.value = _state.value.copy(notice = "验证码已发送")
                    onResult("")
                },
                onFailure = {
                    val message = it.message ?: "发送验证码失败"
                    _state.value = _state.value.copy(notice = message)
                    onResult(message)
                },
            )
        }
    }

    /** 距离下次可发送验证码还有多少秒（0 表示可以发）。 */
    fun smsResendRemaining(providerId: String): Int {
        val at = smsResendAt[providerId] ?: return 0
        val remain = (at - System.currentTimeMillis()) / 1000
        return remain.coerceAtLeast(0).toInt()
    }

    fun smsLogin(
        providerId: String,
        phone: String,
        code: String,
        ccode: String = "86",
        onResult: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在登录")
            val msgid = smsMsgIds[providerId].orEmpty()
            val outcome = withContext(Dispatchers.IO) {
                engine.completeSmsLogin(providerId, phone, code, msgid, ccode.ifBlank { "86" })
            }
            _state.value = _state.value.copy(busy = "", notice = noticeOf(providerId, outcome))
            onResult(if (outcome.ok) "" else outcome.error)
            refresh()
        }
    }

    /** 手机号密码登录（商汤小浣熊）。 */
    fun passwordLogin(providerId: String, phone: String, password: String, onResult: (String) -> Unit = {}) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在登录")
            val outcome = withContext(Dispatchers.IO) {
                engine.completePasswordLogin(providerId, phone, password)
            }
            _state.value = _state.value.copy(busy = "", notice = noticeOf(providerId, outcome))
            onResult(if (outcome.ok) "" else outcome.error)
            refresh()
        }
    }

    /** 粘贴凭证导入（Trae 的凭证 JSON、自定义供应商的 API Key）。 */
    fun importCredentials(providerId: String, raw: String) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在导入")
            val outcome = withContext(Dispatchers.IO) { engine.importAccountJson(providerId, raw) }
            _state.value = _state.value.copy(busy = "", notice = noticeOf(providerId, outcome))
            refresh()
        }
    }

    /** 添加自定义供应商账号：每个 key 一个账号，名称可选（默认用供应商名）；同时保存供应商的模型列表。 */
    fun addCustomAccount(providerId: String, nickname: String, apiKey: String, models: List<String>) = action {
        val key = apiKey.trim()
        if (key.isEmpty()) throw IllegalStateException("API Key 不能为空")
        val provider = engine.registry.get(providerId) as? CustomProvider
            ?: throw IllegalStateException("供应商不存在")
        val uid = CustomProvider.uidOf(key)
        if (engine.account(providerId, uid) != null) throw IllegalStateException("这个 API Key 已经添加过了")
        engine.addAccount(providerId, uid, nickname.trim().ifEmpty { provider.displayName }, CustomProvider.secretOf(key))
        saveCustomModels(providerId, models)
        "账号已添加"
    }

    /** 把模型列表写入供应商配置（供「添加账号」时一并保存）。 */
    private fun saveCustomModels(providerId: String, models: List<String>) {
        val repository = engine.settingsRepository
        if (repository.loadCustomProviders().none { it.providerId == providerId }) return
        repository.saveCustomProviders(
            repository.loadCustomProviders().map { if (it.providerId == providerId) it.copy(models = models) else it },
        )
        engine.reloadCustomProviders()
    }

    /** 修改账号显示名称。 */
    fun renameAccount(providerId: String, uid: String, nickname: String) = action {
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        val name = nickname.trim()
        // 空串 = 恢复跟随上游昵称。只写账号状态里的自定义名，**不动凭证**：
        // 昵称属于上游资料，改凭证会让「刷新凭证」把它又盖回去。
        engine.setAccountCustomName(providerId, uid, name)
        "名称已更新"
    }

    /** 读账号的 API Key（仅自定义供应商的凭证里有）。 */
    fun accountApiKey(providerId: String, uid: String): String {
        val account = engine.account(providerId, uid) ?: return ""
        return runCatching {
            com.google.gson.JsonParser.parseString(account.secret).asJsonObject.get("apiKey")?.asString.orEmpty()
        }.getOrDefault("")
    }

    /** 读自定义供应商已保存的模型列表。 */
    fun customModels(providerId: String): List<String> {
        val provider = engine.registry.get(providerId) as? CustomProvider ?: return emptyList()
        return provider.savedModels()
    }

    /** 读自定义供应商的接口地址。 */
    fun customBaseUrl(providerId: String): String {
        val provider = engine.registry.get(providerId) as? CustomProvider ?: return ""
        return provider.baseUrl
    }

    /** 自定义供应商的账号行：(uid, 是否启用)。供编辑页展示。 */
    fun customAccountRows(providerId: String): List<Pair<String, Boolean>> =
        engine.accounts(providerId).map { it.uid to it.usable }

    /**
     * 自定义供应商的账号清单：显示名 + uid + 明文 Key + 启用状态。
     *
     * Key 从账号 secret 里读回来（`{"apiKey":"sk-..."}`），用于「统一查看」——
     * 用户配了多个 Key 后，界面只显示 uid 摘要，想核对/复制某一个必须能看到明文。
     * 这是本地私有目录里的凭证，只有本人操作界面时才会读，不做任何网络上传。
     */
    fun customAccountsWithKeys(providerId: String): List<CustomAccountKeyRow> =
        engine.accounts(providerId).map { status ->
            CustomAccountKeyRow(
                uid = status.uid,
                displayName = status.displayName,
                apiKey = accountApiKey(providerId, status.uid),
                enabled = status.usable,
            )
        }

    /** 取自定义供应商的完整配置（详情页直接当编辑页用）。 */
    fun customConfig(providerId: String): CustomProviderConfig? {
        val key = providerId.removePrefix("custom:")
        return engine.settingsRepository.loadCustomProviders()
            .firstOrNull { it.key.equals(key, ignoreCase = true) }
    }

    /**
     * 自定义供应商详情页的「保存」：一次做完三件事。
     *
     * 1. 写入基本信息（名称 / 地址）；
     * 2. 若填了新 API Key，先落成账号；
     * 3. **自动从上游拉模型**并写回配置（模型不再需要人工点按钮或手填）。
     *
     * 模型拉取失败不回滚前面两步：信息已经存好了，只是模型为空，
     * 用户看到提示后可以再点一次保存重试。
     */
    fun saveCustomProviderAndSync(
        config: CustomProviderConfig,
        newApiKey: String?,
        onDone: (ok: Boolean, message: String) -> Unit,
    ) {
        viewModelScope.launch {
            // 顺序很重要：**先落盘，再拉模型**。
            //
            // 之前落盘是 fire-and-forget（saveCustomProvider 内部起协程），紧接着就去读
            // 配置拉模型；新建供应商时协程还没写完，读到的是「配置不存在」，模型永远拉不
            // 回来，必须手动点一次刷新才行。现在等它写完再往下走。
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    // 保存前先验一次能不能连上：真正该拦的情况只有「地址写错 / Key 不对 /
                    // 缺请求头」——这些必须当场告诉用户，否则保存完还是用不了，
                    // 而用户会以为是保存没生效。拉模型失败**不在此列**（见下）。
                    if (config.baseUrl.isNotBlank()) {
                        val probeKey = newApiKey?.trim()?.takeIf { it.isNotEmpty() }
                            ?: config.apiKeys.firstOrNull()
                            ?: engine.accounts(config.providerId).firstOrNull()
                                ?.let { engine.account(config.providerId, it.uid)?.secret }
                                ?.let { CustomProvider.parseKeyOf(it) }
                            ?: ""
                        if (probeKey.isNotEmpty()) {
                            checkCustomProviderReachable(config.baseUrl, probeKey, config.headers)
                                ?.let { throw IllegalStateException(it) }
                        }
                    }
                    saveCustomProviderNow(config)
                    // 详情页是「单独填一个新 Key」的交互，它不在 config.apiKeys 里，
                    // 而 syncCustomAccounts 只认 config.apiKeys，这里补一手。
                    newApiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { key ->
                        addCustomAccountNow(config.providerId, config.name, key)
                    }
                }.exceptionOrNull()?.message
            }
            if (error != null) {
                _state.value = _state.value.copy(notice = error)
                onDone(false, error)
                return@launch
            }
            refresh()
            // 到这里配置已经落盘，保存这件事本身**成功了**——立刻告诉界面。
            // 拉模型是「顺带补全信息」，不是保存的前置条件：/v1/models 不可用但
            // /v1/chat/completions 正常的中转站很常见（有的站就是没实现 models），
            // 下游照样能用模型。所以这里**绝不能用拉模型的结果去否定保存**，
            // 更不能用弹窗打断——之前就是拿它的失败弹了一句「获取模型失败…检查
            // 接口地址与 API Key」，用户明明能用，却被提示配置错了。
            onDone(true, "已保存")
            // 静默补模型：成功就写回配置，失败就什么都不做（界面显示「无」，不打扰）
            refreshCustomModelsSilently(config.providerId, newApiKey)
        }
    }

    /**
     * 后台静默拉模型。
     *
     * 与 [refreshCustomModels] 的区别：**从不弹提示**。
     * 用途是保存后的自动补全——用户没主动要求这件事，失败了也没必要告诉他；
     * 拉到了模型列表会自然出现在详情页里，拉不到就保持「无」。
     *
     * 真正的「能不能用」由保存时的连通性校验和模型页的测试负责，
     * 这里只负责让列表尽量有内容。
     */
    private fun refreshCustomModelsSilently(providerId: String, apiKey: String?) {
        viewModelScope.launch {
            setCustomFetching(providerId, true)
            val result = withContext(Dispatchers.IO) {
                runCatching { doFetchModels(providerId, apiKey) }
            }
            setCustomFetching(providerId, false)
            // 成功且非空才写回；失败/为空一律当作「没有模型」，不落盘、不提示。
            // 不落盘的意义：上游只是这次抽风时，别把已有的模型列表清空。
            val models = result.getOrNull().orEmpty()
            if (models.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val latest = customConfig(providerId) ?: return@runCatching
                        saveCustomProviderNow(latest.copy(models = models))
                    }
                }
                refresh()
            }
        }
    }

    /**
     * 保存前校验这家自定义供应商到底通不通。
     *
     * 判据是「能拿到模型列表」或「/v1/models 明确不是鉴权类错误」：
     * 有些站根本没实现 models 接口（404/405），但对话正常，这时不能判成失败。
     * 只有 401/403 才是真的 Key 或请求头有问题——那才是值得弹窗告诉用户的事。
     *
     * @return null 表示通过；非 null 是给用户看的原因。
     */
    private fun checkCustomProviderReachable(baseUrl: String, apiKey: String, headers: List<io.synapse.core.gateway.HttpHeader>): String? {
        if (baseUrl.isBlank()) return "接口地址不能为空"
        if (apiKey.isBlank()) return "至少填一个 API Key"
        val probe = runCatching {
            io.synapse.core.provider.custom.CustomProvider(
                io.synapse.core.gateway.CustomProviderConfig(
                    key = "probe",
                    name = "probe",
                    baseUrl = baseUrl,
                    apiKeys = listOf(apiKey),
                    headers = headers,
                ),
            ).probeModels(apiKey)
        }.getOrElse { e -> return e.message ?: "连接失败" }
        return probe.reason
    }

    /** 把单个 API Key 落成账号（已存在则跳过）。同步执行，调用方决定线程。 */
    private fun addCustomAccountNow(providerId: String, nickname: String, apiKey: String) {
        val key = apiKey.trim()
        if (key.isEmpty()) return
        val uid = CustomProvider.uidOf(key)
        if (engine.account(providerId, uid) != null) return
        engine.addAccount(providerId, uid, nickname.trim().ifEmpty { providerId }, CustomProvider.secretOf(key))
    }

    /**
     * 从上游拉取模型目录并**直接落盘**（详情页「获取模型」用）。
     *
     * 自定义供应商的模型一律由 `/v1/models` 自动获取，不手工输入：
     * 手打一个字符就可能在调用时报错，而且排查时很难看出是名字拼错。
     *
     * [apiKey] 留空时用账号池里第一个可用账号的 Key（编辑页出于安全不回显旧 Key）。
     */
    fun refreshCustomModels(providerId: String, apiKey: String?, onResult: (List<String>, String) -> Unit) {
        // 打上「获取中」标记，界面才能显示进度而不是一句「还没有模型」
        setCustomFetching(providerId, true)
        fetchCustomModelsInternal(providerId, apiKey) { models, error ->
            setCustomFetching(providerId, false)
            onResult(models, error)
        }
    }

    private fun setCustomFetching(providerId: String, fetching: Boolean) {
        _state.value = _state.value.copy(
            customFetchingModels = if (fetching) {
                _state.value.customFetchingModels + providerId
            } else {
                _state.value.customFetchingModels - providerId
            },
        )
    }

    /**
     * 同步版取样模型（在 IO 线程调用）。取不到时抛异常。
     *
     * 给 [refreshCustomModelsSilently] 用：那边只要结果，不要提示文案，
     * 用异常表达失败比塞一个空列表 + 错误串更干净。
     */
    private fun doFetchModels(providerId: String, apiKey: String?): List<String> {
        val config = customConfig(providerId) ?: throw IllegalStateException("供应商配置不存在")
        val effectiveKey = effectiveKeyFor(providerId, apiKey)
        if (effectiveKey.isEmpty()) throw IllegalStateException("还没有可用的 API Key")
        val models = CustomProvider.fetchModels(config.baseUrl, effectiveKey, config.protocol)
        if (models.isEmpty()) throw IllegalStateException("上游没有返回模型")
        return models
    }

    /** 取一个可用来打上游的 Key：优先传入的，其次账号池里第一个。 */
    private fun effectiveKeyFor(providerId: String, apiKey: String?): String =
        apiKey?.takeIf { it.isNotBlank() }
            ?: CustomProvider.parseKeyOf(
                engine.accounts(providerId).firstOrNull()
                    ?.let { engine.account(providerId, it.uid)?.secret }
                    .orEmpty(),
            ).orEmpty()

    private fun fetchCustomModelsInternal(providerId: String, apiKey: String?, onResult: (List<String>, String) -> Unit) {
        val config = customConfig(providerId)
        if (config == null) {
            onResult(emptyList(), "供应商配置不存在")
            return
        }
        // 账号池里存的是 {"apiKey":"sk-..."} 的 JSON，直接当 Key 发出去必失败
        val effectiveKey = effectiveKeyFor(providerId, apiKey)
        if (effectiveKey.isEmpty()) {
            onResult(emptyList(), "先添加一个 API Key，再获取模型")
            return
        }
        fetchCustomModels(config.baseUrl, effectiveKey, config.protocol) { models, error ->
            if (error.isNotEmpty() || models.isEmpty()) {
                onResult(models, error.ifEmpty { "没有拉到模型" })
            } else {
                // 拉到就写回配置：模型列表以上游为准，不需要人工维护
                val latest = customConfig(providerId) ?: config
                saveCustomProvider(latest.copy(models = models))
                onResult(models, "")
            }
        }
    }

    private fun noticeOf(providerId: String, outcome: LoginOutcome): String =
        if (outcome.ok) "登录成功：${engine.pool.displayNameOf(providerId, outcome.uid)}" else "失败：${outcome.error}"

    // ------------------------------------------------------------------ 账号

    fun setAccountEnabled(providerId: String, uid: String, enabled: Boolean) = action {
        when (val result = engine.setAccountEnabled(providerId, uid, enabled)) {
            io.synapse.core.gateway.AccountToggleResult.Enabled -> "已启用该账号"
            io.synapse.core.gateway.AccountToggleResult.Disabled -> "已停用该账号"
            is io.synapse.core.gateway.AccountToggleResult.StillInvalid ->
                "凭证仍然失效（${result.reason}），请重新登录"
            is io.synapse.core.gateway.AccountToggleResult.Unverified ->
                "${result.reason}；账号仍是停用状态"
            io.synapse.core.gateway.AccountToggleResult.NotFound -> "账号不存在"
        }
    }

    fun removeAccount(providerId: String, uid: String) = action {
        if (!engine.removeAccount(providerId, uid)) throw IllegalStateException("账号不存在")
        "账号已删除"
    }

    /** 调整账号使用优先级（↑/↓）：排在前面的先用，同级仍按余额。 */
    fun moveAccountPriority(providerId: String, uid: String, up: Boolean) = action {
        if (!engine.moveAccountPriority(providerId, uid, up)) throw IllegalStateException("已到列表尽头")
        ""
    }

    /** 导出账号为 JSON 文本；[selection] 为 `providerId/uid` 集合，空集表示全部。 */
    fun exportAccountsJson(selection: Set<String>): String = engine.exportAccounts(selection)

    /**
     * 导出为二进制 .agw。
     *
     * [password] 为空 → 明文正文（用户主动选择不加密）；非空 → AES-256-GCM 加密。
     * 旧的「复制到剪贴板」入口已删除：剪贴板是最容易泄漏 token 的地方。
     */
    fun exportAccountsBytes(selection: Set<String>, password: String?): ByteArray =
        io.synapse.core.pool.AccountTransferCodec.encode(engine.exportAccounts(selection), password)

    /** 解密 .agw 得到 JSON；口令错/文件损坏会抛异常。 */
    fun decodeAccountsFile(bytes: ByteArray, password: String?): String =
        io.synapse.core.pool.AccountTransferCodec.decode(bytes, password)

    /** 文件是否加密（界面用来决定要不要先问口令）。 */
    fun isAccountsFileEncrypted(bytes: ByteArray): Boolean =
        io.synapse.core.pool.AccountTransferCodec.isEncrypted(bytes)

    /** 解析导出内容（只读），供导入前预览；格式不对抛错，消息可直接展示。 */
    fun parseAccountTransfer(json: String) = engine.parseAccountTransfer(json)

    /** 导入勾选的账号；返回逐条结果。 */
    fun importAccountsJson(json: String, selection: Set<String>, overwrite: Boolean) =
        engine.importAccounts(json, overwrite, selection)

    /**
     * 刷新额度；uid 为空表示刷新该供应商的全部账号。
     *
     * 单账号与「某个供应商全部账号」都可能从供应商详情页这类没有批量结果面板的页面触发，
     * 所以走提示（notice）而不是结果面板；全局的「刷新全部额度」才走 [runBatch]（首页/任务中心有面板）。
     */
    fun refreshCredits(providerId: String, uid: String?) {
        if (uid != null) {
            action {
                val result = engine.refreshCredits(providerId, uid)
                if (result.error.isNotEmpty()) throw IllegalStateException(result.error)
                "额度已刷新"
            }
            return
        }
        // 有界并发（默认并发度）替掉串行；结果汇总成一句话，避免整批失败拼成一条读不完的串。
        action {
            val results = engine.refreshAllCredits(providerId)
            if (results.isEmpty()) throw IllegalStateException("该供应商还没有账号")
            summarizeCredits(results, "（${results.size} 个账号）")
        }
    }

    /**
     * 测试自定义供应商的余额查询配置（**不落盘**）。
     *
     * 用临时构造的 CustomProvider 直接打一次上游：配置填错（路径、字段名、倍数）是
     * 最常见的情况，如果非要先保存才能试，用户就得在「保存 → 看额度 → 回来改 → 再保存」
     * 里来回折腾。这里用表单里的当前值现场试，试通了再保存。
     *
     * 用第一个可用账号的 Key 发请求（余额是账号级的，换号数值可能不同）。
     */
    fun probeCustomBalance(
        config: CustomProviderConfig,
        onResult: (ok: Boolean, message: String) -> Unit,
    ) {
        viewModelScope.launch {
            val account = engine.accounts(config.providerId)
                .firstOrNull { it.usable }
                ?.let { engine.account(config.providerId, it.uid) }
            val (ok, message) = withContext(Dispatchers.IO) {
                if (account == null) {
                    false to "先保存一个 API Key 再测试余额"
                } else {
                    // config 里的地址可能还没保存/不合法，构造与调用都可能抛异常，
                    // 这里统一兜住转成一条失败提示，不让它冒到协程外
                    runCatching {
                        io.synapse.core.provider.custom.CustomProvider(config).creditInfo(account)
                    }.fold(
                        onSuccess = { info ->
                            when {
                                info == null -> false to "余额查询未启用"
                                info.known -> true to info.detail
                                else -> false to "查询失败：${info.detail}"
                            }
                        },
                        onFailure = { e -> false to (e.message ?: "余额查询失败") },
                    )
                }
            }
            onResult(ok, message)
        }
    }

    /** 刷新全部供应商的额度（首页 / 任务中心入口）：有进度与结构化结果面板。 */
    fun refreshAllCredits() = runBatch("刷新额度") { onProgress ->
        if (engine.accounts().isEmpty()) throw IllegalStateException("还没有账号，先去「供应商」页添加")
        engine.refreshAllCredits(onProgress = onProgress).map { it.toBatchResult() }
    }

    /** 额度刷新结果 → 批量结果条目（error 为空即成功）。 */
    private fun CreditRefreshResult.toBatchResult(): BatchActionResult =
        BatchActionResult(providerId, uid, nickname, error.isEmpty(), error)

    /** 无结果面板的场景：把额度刷新结果压成一句提示（失败最多列 3 个，其余折叠）。 */
    private fun summarizeCredits(results: List<CreditRefreshResult>, suffix: String): String {
        val failed = results.filter { it.error.isNotEmpty() }
        if (failed.isEmpty()) return "额度已刷新$suffix"
        val head = failed.take(3).joinToString("；") { "${engine.pool.displayNameOf(it.providerId, it.uid)}：${it.error}" }
        val rest = if (failed.size > 3) "…等 ${failed.size} 个" else ""
        return "额度刷新完成：成功 ${results.size - failed.size} 个，失败 ${failed.size} 个（$head$rest）"
    }

    /**
     * 对所有支持签到的账号批量签到。
     *
     * 目标由供应商自己判定（[Provider.supportsAction]）：WorkBuddy 国际版、Trae 国际版
     * 本就没有签到制度，选目标时就排掉，不会跑完再报一堆「没有签到」的错。
     * 并发与失败隔离由 [GatewayEngine.performActionAll] 负责；这里只负责选目标与汇总结果。
     */
    fun checkinAll() = runBatch("批量签到") { onProgress ->
        val targets = batchTargets(ACTION_CHECKIN, ProviderCapability.CHECKIN)
        if (targets.isEmpty()) throw IllegalStateException("还没有支持签到的账号")
        engine.performActionAll(targets, ACTION_CHECKIN, onProgress = onProgress)
    }

    /**
     * 对所有支持任务的账号批量执行任务（目前是 Loomy 的新手任务）。
     *
     * Trae / WorkBuddy 的「任务」实际就是每日签到，已由 [checkinAll] 覆盖。
     * 全部成功时把各账号的上游原话拼进提示（如 Loomy 的领取结果），失败时走结果面板逐条展示。
     */
    fun runAllTasks() = runBatch(
        busyText = "批量任务",
        successNotice = { results ->
            results.filter { it.message.isNotEmpty() }
                .joinToString("；") { "${engine.pool.displayNameOf(it.providerId, it.uid)}：${it.message}" }
                .ifEmpty { "任务完成（${results.size} 个账号）" }
        },
    ) { onProgress ->
        val targets = batchTargets(ACTION_TASKS, ProviderCapability.TASKS)
        if (targets.isEmpty()) throw IllegalStateException("还没有支持任务的账号")
        engine.performActionAll(targets, ACTION_TASKS, onProgress = onProgress)
    }

    /**
     * 批量「自动完成」任务（不只接单领奖，还按官方客户端行为把任务本身做完）。
     *
     * 与 [runAllTasks] 的分工：后者只做「接单 + 领已达标奖励」，任务进度要靠用户在官方客户端
     * 自己做；这里连进度一起推进（WorkBuddy 成长中心上报埋点事件、对话类任务真发一次对话）。
     *
     * 单个账号的推进是多轮写请求，上游对密集写有风控，所以这里用批量路径的有界并发，
     * 并在每个账号内部按 [CodeBuddyProvider] 的节奏停顿。
     */
    fun runAllTaskAutoComplete() = runBatch(
        busyText = "自动完成任务",
        successNotice = { results ->
            results.filter { it.message.isNotEmpty() }
                .joinToString("；") { "${engine.pool.displayNameOf(it.providerId, it.uid)}：${it.message}" }
                .ifEmpty { "任务已处理（${results.size} 个账号）" }
        },
    ) { onProgress ->
        val targets = batchTargets(ACTION_COMPLETE_TASKS, ProviderCapability.TASK_AUTO_COMPLETE)
        if (targets.isEmpty()) throw IllegalStateException("还没有支持自动完成任务的账号")
        engine.performActionAll(targets, ACTION_COMPLETE_TASKS, onProgress = onProgress)
    }

    /**
     * 选批量目标：供应商声明支持该能力，且**这个账号**适用该动作。
     *
     * 账号级判定交给供应商（区域型供应商的国际版、企业账号本就没有签到/成长中心），
     * 于是这类账号压根不进入流程，而不是跑完再逐条报错。
     */
    private fun batchTargets(action: String, capability: ProviderCapability): List<BatchTarget> =
        engine.providers()
            .filter { capability in it.capabilities }
            .flatMap { info -> engine.accounts(info.id) }
            .filter { account -> engine.supportsAction(account.providerId, account.uid, action) }
            .map { BatchTarget(it.providerId, it.uid) }

    /**
     * 批量动作的可执行目标概览：有哪些供应商、各几个账号会被实际执行。
     *
     * 界面用它决定按钮是否可点、并列出「这次会动到谁」——避免用户点下去才看到
     * 「还没有支持任务的账号」这种无意义报错。
     */
    fun batchTargetSummary(action: String, capability: ProviderCapability): List<Pair<String, Int>> =
        engine.providers()
            .filter { capability in it.capabilities }
            .map { info ->
                val count = engine.accounts(info.id)
                    .count { engine.supportsAction(it.providerId, it.uid, action) }
                info.displayName to count
            }
            .filter { it.second > 0 }

    /**
     * 跑一批批量动作：后台 IO 执行、过程中把进度写回状态、结束后给结构化结果并刷新界面。
     *
     * [block] 在 IO 线程执行，[onProgress] 由引擎在后台线程回调（不保证顺序），
     * 这里只负责把它翻译成 [BatchProgressUi]；窗口内的 Composable 直接读这个字段画进度。
     * [successNotice] 只在全部成功时决定提示文案（默认「成功 N 个」）。
     */
    private fun runBatch(
        busyText: String,
        successNotice: ((List<BatchActionResult>) -> String)? = null,
        block: (onProgress: (BatchProgress) -> Unit) -> List<BatchActionResult>,
    ) {
        viewModelScope.launch {
            // 先置空上一次的结果面板，避免新一轮的进度被旧面板挡住
            _state.value = _state.value.copy(
                batchProgress = BatchProgressUi(0, 0, "", title = busyText),
                batchOutcome = null,
            )
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val results = block { progress -> onBatchProgress(progress) }
                    val failed = results.filter { !it.ok }
                    // 成功项也进面板，但有条件：只收**有实质文案**的。
                    //
                    // 从前只列失败项，理由是「成功文案千篇一律」。但签到/任务的成功文案
                    // 恰恰是有价值的差异信息：「签到成功」/「今日已签到」/「+5 积分」——
                    // 用户在结果面板里就是想知道某个账号到底是「今天又签了一次」还是
                    // 「早就签过了」。全滤掉会让这两者失去区别（界面只剩一句「成功 3 个」）。
                    //
                    // 仍然丢掉真正的空文案（如 Loomy 的无需操作类成功），避免刷屏。
                    val succeededItems = results.filter { it.ok && it.message.isNotEmpty() }
                    BatchOutcome(
                        title = busyText,
                        succeeded = results.count { it.ok },
                        failed = failed.size,
                        // 失败排前面：那是用户最需要看的内容；成功项跟在后面补充细节。
                        items = failed.map { BatchItem(engine.pool.displayNameOf(it.providerId, it.uid), it.message, ok = false) } +
                            succeededItems.map { BatchItem(engine.pool.displayNameOf(it.providerId, it.uid), it.message, ok = true) },
                    ) to results
                }
            }
            _state.value = _state.value.copy(batchProgress = null)
            outcome.fold(
                { (result, results) ->
                    // 有失败 → 一定弹窗（那是用户最需要看的）。
                    // 全部成功 → 只要有明细文案也弹：签到场景下「今日已签到」和
                    // 「签到成功」是两条不同的事实，只给一句「成功 3 个」等于把它们抹平了。
                    // 什么都没得说（成功且无文案）时才只给底部轻提示，不打扰。
                    if (result.failed > 0 || result.items.isNotEmpty()) {
                        _state.value = _state.value.copy(
                            batchOutcome = result,
                            notice = if (result.failed > 0) {
                                "${busyText}完成：成功 ${result.succeeded} 个，失败 ${result.failed} 个"
                            } else {
                                "${busyText}完成：成功 ${result.succeeded} 个"
                            },
                        )
                    } else {
                        val text = successNotice?.invoke(results)
                            ?: "${busyText}完成：成功 ${result.succeeded} 个"
                        _state.value = _state.value.copy(notice = text)
                    }
                },
                { error -> _state.value = _state.value.copy(notice = error.message ?: "操作失败") },
            )
            refresh()
        }
    }

    private fun onBatchProgress(progress: BatchProgress) {
        // 多个账号在后台线程并发回调：CAS 循环逐个重试，避免并发写把已完成数覆盖回去。
        while (true) {
            val prev = _state.value
            val previous = prev.batchProgress
            val name = engine.pool.displayNameOf(progress.providerId, progress.uid)
            val next = if (previous == null) {
                BatchProgressUi(
                    progress.done, progress.total, name, stage = progress.stage, started = progress.started,
                )
            } else {
                // 补刷额度阶段的 total 是「成功账号数」，与动作阶段的 total 不同；
                // 进度条与文案都按当前阶段自己的 total 走，避免百分比突然回跳。
                //
                // recent 只在「完成」事件里追加（开始事件没有结果可写），最多留 3 条最新的。
                val recent = if (progress.started) {
                    previous.recent
                } else {
                    // 这里拿不到动作的业务文案（引擎的进度事件只有账号标识），
                    // 所以只记账号名，让用户看到「确实一个个在过」；详细结果在结束后的面板里。
                    (listOf(BatchItem(name, "", ok = true)) + previous.recent)
                        .distinctBy { it.account }
                        .take(3)
                }
                previous.copy(
                    done = progress.done,
                    total = progress.total,
                    current = name,
                    stage = progress.stage,
                    started = progress.started,
                    recent = recent,
                )
            }
            if (_state.compareAndSet(prev, prev.copy(batchProgress = next))) return
        }
    }

    /** 关闭批量结果面板。 */
    fun dismissBatchOutcome() {
        _state.value = _state.value.copy(batchOutcome = null)
    }

    fun performAction(providerId: String, uid: String, action: String, payload: JsonObject = JsonObject()) = action {
        val result: ProviderActionResult = engine.performAction(providerId, uid, action, payload)
        if (!result.ok) throw IllegalStateException(result.message)
        // 任务做完要马上重拉这一家、这一个账号的清单，界面才能把已完成的收起来。
        // 键是 providerId/uid，不会碰到别的供应商。
        if (action.contains("task", ignoreCase = true)) loadTaskList(providerId, uid)
        result.message.ifEmpty { "操作完成" }
    }

    fun updateAccountSecret(providerId: String, uid: String, secret: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { engine.updateAccountSecret(providerId, uid, secret) }
            refresh()
        }
    }

    // ------------------------------------------------------------------ 设备指纹（Trae 专属）

    private fun traeProvider(): TraeProvider =
        engine.registry.get(TraeProvider.ID) as? TraeProvider
            ?: throw IllegalStateException("Trae 供应商不可用")

    fun deviceIdOf(providerId: String, uid: String): String {
        if (providerId != TraeProvider.ID) return ""
        val provider = engine.registry.get(providerId) as? TraeProvider ?: return ""
        val account = engine.account(providerId, uid) ?: return ""
        return provider.deviceIdOf(account)
    }

    /**
     * 账号所属区域（无区域概念的供应商返回空串）；判定统一走 provider 的
     * [io.synapse.core.provider.RegionAwareSupport.regionOf]——各家的凭证结构与区域字段口径
     * 都不同（Trae 的 secret 是嵌套结构且存区域 id，WorkBuddy 是扁平结构且存主机名），
     * UI 再解析一遍 secret 必然走样。
     */
    fun accountRegion(providerId: String, uid: String): String {
        val provider = engine.registry.get(providerId) as? io.synapse.core.provider.RegionAwareSupport
            ?: return ""
        val account = engine.account(providerId, uid) ?: return ""
        return provider.regionOf(account).orEmpty()
    }

    fun regenerateDeviceId(providerId: String, uid: String) = action {
        val provider = traeProvider()
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        engine.updateAccountSecret(providerId, uid, provider.regenerateDeviceIds(account))
        "已重新生成设备指纹，重新签到试试"
    }

    fun setDeviceId(providerId: String, uid: String, value: String) = action {
        val provider = traeProvider()
        val error = provider.validateDeviceId(value)
        if (error.isNotEmpty()) throw IllegalStateException(error)
        val account = engine.account(providerId, uid) ?: throw IllegalStateException("账号不存在")
        engine.updateAccountSecret(providerId, uid, provider.withDeviceId(account, value))
        "设备指纹已更新，重新签到试试"
    }

    // ------------------------------------------------------------------ 自定义供应商

    /**
     * 校验自定义供应商的模型标签是否可用；null 表示通过。
     *
     * 交给核心层判断：只有它知道内置标签表（腾讯国内 / 字节国外 / 谷歌…）与
     * 其它自定义供应商的名字。界面只管把结果展示给用户。
     */
    fun validateCustomLabel(label: String, exceptKey: String?): String? =
        engine.validateCustomLabel(label, exceptKey)

    fun saveCustomProvider(config: CustomProviderConfig) = action {
        // 保存前再校一次：界面校验只管当前输入框，这里防的是并发编辑 / 外部写入绕过去
        saveCustomProviderNow(config)
        "供应商已保存"
    }

    /**
     * 落盘一个自定义供应商（同步执行，调用方决定线程）。
     *
     * 抽出来是给 [saveCustomProviderAndSync] 用的：它必须**等写完了再去读**
     * （拉模型要读这份刚写的配置），走 [action] 那种 fire-and-forget 会读到旧值。
     */
    private fun saveCustomProviderNow(config: CustomProviderConfig) {
        // 界面校验只管当前输入框，这里防的是并发编辑 / 外部写入绕过去
        engine.validateCustomLabel(config.key, config.key)?.let { reason ->
            throw IllegalStateException(reason)
        }
        val list = engine.settingsRepository.loadCustomProviders().toMutableList()
        val index = list.indexOfFirst { it.key == config.key }
        if (index >= 0) list[index] = config else list.add(config)
        engine.settingsRepository.saveCustomProviders(list)
        engine.reloadCustomProviders()
        engine.syncCustomAccounts(config)
        // ★ 立刻把最新的配置列表推回 state：reloadCustomProviders 只换了
        // registry 里的实例，界面持有的 state.customProviders 仍是旧快照。
        // 不同步就会出现「界面显示旧协议/旧余额配置，引擎已按新的跑」。
        _state.value = _state.value.copy(
            customProviders = engine.settingsRepository.loadCustomProviders(),
            providers = engine.providers(),
        )
    }

    fun removeCustomProvider(key: String) = action {
        val providerId = "custom:$key"
        // 先清掉账号池里的 key，再删配置
        for (account in engine.accounts(providerId)) {
            engine.removeAccount(providerId, account.uid)
        }
        val list = engine.settingsRepository.loadCustomProviders().filterNot { it.key == key }
        engine.settingsRepository.saveCustomProviders(list)
        engine.reloadCustomProviders()
        _state.value = _state.value.copy(
            customProviders = engine.settingsRepository.loadCustomProviders(),
            providers = engine.providers(),
        )
        "供应商已删除"
    }

    // ------------------------------------------------------------------ 代理

    fun updateProxySettings(settings: ProxySettings) {
        _state.value = _state.value.copy(proxy = settings)
        viewModelScope.launch { withContext(Dispatchers.IO) { engine.updateProxySettings(settings) } }
    }

    // ------------------------------------------------------------------ 额度包

    /** 拉取某账号的额度包明细（会打上游）。 */
    fun loadCreditPacks(providerId: String, uid: String) {
        viewModelScope.launch {
            val packs = withContext(Dispatchers.IO) { engine.creditPacks(providerId, uid) }
            _state.value = _state.value.copy(
                creditPacks = _state.value.creditPacks + ("$providerId/$uid" to packs),
            )
        }
    }

    /** 拉取某账号的成长任务明细（会打上游）；支持任务中心的供应商才返回结果。 */
    fun loadTaskList(providerId: String, uid: String) {
        viewModelScope.launch {
            val view = withContext(Dispatchers.IO) { engine.taskList(providerId, uid) }
            if (view == null) return@launch
            _state.value = _state.value.copy(
                taskLists = _state.value.taskLists + ("$providerId/$uid" to view),
            )
        }
    }

    /** 拉取某账号的积分流水明细（会打上游）；支持账本的供应商才返回结果。 */
    fun loadPointsBills(providerId: String, uid: String) {
        viewModelScope.launch {
            val view = withContext(Dispatchers.IO) { engine.pointsBills(providerId, uid) }
            if (view == null) return@launch
            _state.value = _state.value.copy(
                pointsBills = _state.value.pointsBills + ("$providerId/$uid" to view),
            )
        }
    }

    // ------------------------------------------------------------------ 数据管理

    /** 更新保留天数（越界由 core 夹回 1~3650）。 */
    fun setLogRetentionDays(days: Int) = action {
        val clamped = GatewaySettings.clampRetentionDays(days)
        engine.updateSettings(engine.settings().copy(logRetentionDays = clamped))
        if (clamped != days) "保留天数需在 1~3650 之间，已按 $clamped 天保存" else "保留天数已设为 $clamped 天"
    }

    // ------------------------------------------------------------------ 记录

    fun deleteCall(id: String) = action(alsoRefreshStorage = true) {
        engine.callLogStore.delete(id)
        "记录已删除"
    }

    fun clearCalls() = action(alsoRefreshStorage = true) {
        engine.callLogStore.clear()
        "调用记录已清空"
    }

    fun clearLogs() = action(alsoRefreshStorage = true) {
        engine.requestLog.clear()
        "请求日志已清空"
    }

    /** 回读调用记录某字段的完整原文（溢出文件缺失时返回 null，调用方回落用摘要）。 */
    fun engineFullText(id: String, field: io.synapse.core.usage.CallTextField): String? =
        engine.callLogStore.fullText(id, field)

    // ------------------------------------------------------------------ 关于与更新

    /** 手动检查更新：无论有无新版本都给出提示。 */
    fun checkUpdate() = performUpdateCheck(manual = true)

    /**
     * 自动检查更新：默认开启，每天最多一次（当天检查过即跳过），失败静默。
     * 启动进入主页时调用。
     */
    fun maybeAutoCheckUpdate() {
        if (!_state.value.autoCheckUpdate) return
        if (updateStore.lastCheckEpochDay() == currentEpochDay()) return
        performUpdateCheck(manual = false)
    }

    fun setAutoCheckUpdate(enabled: Boolean) {
        _state.value = _state.value.copy(autoCheckUpdate = enabled)
        viewModelScope.launch { withContext(Dispatchers.IO) { updateStore.setAutoCheck(enabled) } }
    }

    fun openProjectRepo() {        if (!openBrowser(PROJECT_URL)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开项目地址")
        }
    }

    /** 打开上游原作者仓库（仅用于署名与溯源）。 */
    fun openUpstreamRepo() {
        if (!openBrowser(UPSTREAM_URL)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开原作者仓库")
        }
    }

    fun openReleasePage(url: String) {
        if (!openBrowser(url)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开下载页")
        }
    }

    /**
     * 打开「需要用户动手」的验证页面，回来后自动刷新额度。
     *
     * 走 Custom Tabs：页面在应用内滑出（真正的系统浏览器进程，符合 Google OAuth 政策），
     * 用户验证完点左上角返回就回到 App。这里用 `onStart` 记下离开的时刻，
     * 用户回来时再触发一次额度刷新——不用他手动点「刷新额度」，也不用复制链接。
     */
    fun openVerificationPage(providerId: String, uid: String, url: String) {
        if (!url.startsWith("https://")) {
            _state.value = _state.value.copy(notice = "验证链接无效，请先点「刷新额度」重新获取")
            return
        }
        if (!openInAppBrowser(url)) {
            _state.value = _state.value.copy(notice = "没有可用的浏览器，无法打开验证页面")
            return
        }
        // 记下「正在等用户验证的账号」：回到前台时据此自动刷新。
        pendingVerification = providerId to uid
        _state.value = _state.value.copy(notice = "已完成验证？返回应用会自动刷新额度")
    }

    /** 等待用户从验证页返回的账号（providerId to uid）；null 表示没有待验证的账号。 */
    @Volatile
    private var pendingVerification: Pair<String, String>? = null

    /**
     * 应用回到前台时调用：如果有刚验证完的账号，自动刷新一次额度。
     *
     * 只在「用户确实离开过」时触发（打开浏览器会让 App 进入 stop），
     * 单纯切前台不会误刷。
     */
    fun onAppForeground() {
        // 当天第一次打开 App：跑一次自动签到。
        // 开关关着时引擎直接返回 false；「今天已经跑过」也由引擎统一判断，
        // 所以这里可以放心每次 onResume 都调（实际执行在 IO 线程，不卡主线程）。
        viewModelScope.launch {
            val ran = withContext(Dispatchers.IO) { engine.maybeRunAutoCheckinOnLaunch() }
            if (ran) refresh()
        }
        // 模型目录过期检查（Magpie 同款）：距上次成功聚合超过 30 分钟时静默后台刷新。
        // 冷启动时 modelsFetchedAt 由持久化层恢复，因此「隔天再打开」也会在这里触发刷新，
        // 而刷新失败时引擎用本机副本兜底——列表永远先可见、不清空。
        ensureModelsLoaded()
        val pending = pendingVerification ?: return
        pendingVerification = null
        refreshCredits(pending.first, pending.second)
    }

    /** 应用内更新：先并发测速所有线路（GitHub 直连 + 国内镜像），再让最快的线路
     * 多线程下载 APK；某条失败就依次换下一条。
     */
    fun downloadUpdate(info: UpdateInfo) {
        val apkUrl = info.apkUrl ?: run {
            _state.value = _state.value.copy(
                updateDownload = UpdateDownload.Failed("该版本没有提供 APK，请前往发布页手动下载"),
            )
            return
        }
        if (_state.value.updateDownload is UpdateDownload.Probing ||
            _state.value.updateDownload is UpdateDownload.Downloading
        ) {
            return
        }
        cancelRequested = false
        _state.value = _state.value.copy(updateDownload = UpdateDownload.Probing)
        val target = File(File(app.cacheDir, "updates").apply { mkdirs() }, "update-${info.version}.apk")
        updateJob = viewModelScope.launch {
            // 线路按实测带宽降序；全部探测失败时退回内置顺序逐一尝试
            val candidates = withContext(Dispatchers.IO) {
                MirrorSpeedTest().measure(apkUrl, UpdateSources.DOWNLOAD)
            }.map { it.source }.ifEmpty { UpdateSources.DOWNLOAD }
            if (cancelRequested) return@launch
            downloadWithCandidates(info, apkUrl, target, candidates)
        }
    }

    /** 依次尝试候选线路：某条失败就换下一条，全部失败才报错。 */
    private suspend fun downloadWithCandidates(
        info: UpdateInfo,
        apkUrl: String,
        target: File,
        candidates: List<io.synapse.core.update.MirrorSource>,
    ) {
        var lastError = "没有可用的下载线路"
        for (source in candidates) {
            if (cancelRequested) return
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    target.delete()
                    ApkDownloader().download(
                        url = apkUrl,
                        source = source,
                        targetPath = target.path,
                        isCancelled = { cancelRequested },
                        onProgress = { done, total, speed, threads ->
                            val totalBytes = if (total > 0) total else info.apkSize
                            _state.value = _state.value.copy(
                                updateDownload = UpdateDownload.Downloading(
                                    downloaded = done,
                                    total = totalBytes,
                                    bytesPerSecond = speed,
                                    source = source.label,
                                    threads = threads,
                                ),
                            )
                        },
                    )
                }
            }
            result.fold(
                onSuccess = {
                    val archiveVersion = ApkInstaller.archiveVersion(app, target)
                    if (archiveVersion == null) {
                        lastError = "下载包无法识别（${source.label}）"
                        target.delete()
                        return@fold
                    }
                    _state.value = _state.value.copy(
                        updateDownload = UpdateDownload.Ready(target.path, source.label),
                    )
                    return
                },
                onFailure = { e ->
                    if (cancelRequested) return
                    lastError = "${source.label}：${e.message ?: "下载失败"}"
                    target.delete()
                },
            )
        }
        if (!cancelRequested) {
            _state.value = _state.value.copy(updateDownload = UpdateDownload.Failed(lastError))
        }
    }

    fun cancelUpdateDownload() {
        cancelRequested = true
        updateJob?.cancel()
        updateJob = null
        _state.value = _state.value.copy(updateDownload = null)
    }

    /** 本包自身是否具备安装 APK 的能力（清单里声明了 REQUEST_INSTALL_PACKAGES）。 */
    fun canInstallUpdate(): Boolean = ApkInstaller.canRequestInstall(app)

    /** 安装已下载的 APK：无「安装未知应用」权限时先引导去授权，授权页打不开要说清楚。 */
    fun installUpdate() {
        val ready = _state.value.updateDownload as? UpdateDownload.Ready ?: return
        val file = File(ready.path)
        if (!file.exists()) {
            _state.value = _state.value.copy(updateDownload = UpdateDownload.Failed("安装包已不存在，请重新下载"))
            return
        }
        if (!ApkInstaller.canInstall(app)) {
            // 打不开授权页通常意味着包内没声明 REQUEST_INSTALL_PACKAGES（2.13.1 及更早即如此），
            // 这时只能让用户去仓库手动下载，不能只弹一句「请授权」让人反复点。
            val opened = ApkInstaller.openInstallPermission(app)
            _state.value = _state.value.copy(
                notice = if (opened) {
                    "请在设置里允许本应用安装未知来源应用，返回后再点安装"
                } else {
                    "本版本应用内更新无法安装，请到项目仓库下载更新"
                },
            )
            return
        }
        if (!ApkInstaller.install(app, file)) {
            _state.value = _state.value.copy(notice = "没有可用的安装器，请到项目仓库下载更新")
        }
    }

    /**
     * 检查更新的统一实现。
     *
     * [manual] 为 true（用户点「检查更新」）时无论结果都给提示；false（自动检查）只在
     * 发现新版本时弹窗，其余情况静默，避免打扰。
     */
    private fun performUpdateCheck(manual: Boolean) {
        if (_state.value.updateChecking) return
        _state.value = _state.value.copy(updateChecking = true)
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { runCatching { fetchLatestRelease() } }
            // 自动检查无论成败都记一次「今天已检查」，保证每天最多一次
            if (!manual) updateStore.setLastCheckEpochDay(currentEpochDay())
            outcome.fold(
                onSuccess = { info ->
                    if (io.synapse.core.update.isNewerVersion(info.version, installedVersionName())) {
                        _state.value = _state.value.copy(updateInfo = info)
                    } else if (manual) {
                        _state.value = _state.value.copy(notice = "已是最新版本（${installedVersionName()}）")
                    }
                },
                onFailure = { e ->
                    if (manual) {
                        _state.value = _state.value.copy(notice = "检查更新失败：${e.message ?: "网络异常"}")
                    }
                },
            )
            _state.value = _state.value.copy(updateChecking = false)
        }
    }

    /** 直连 GitHub 取最新 Release（多线路竞争，不在主线程阻塞）。 */
    private fun fetchLatestRelease(): UpdateInfo {
        val release = UpdateRepository.fetchLatest()
        return UpdateInfo(
            version = release.version,
            url = release.pageUrl,
            notes = release.notes,
            apkUrl = release.apkUrl,
            apkSize = release.apkSize,
        )
    }

    /** 当前安装的版本名。 */
    private fun installedVersionName(): String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private fun currentEpochDay(): Long = java.time.LocalDate.now().toEpochDay()

    // ------------------------------------------------------------------ 内部

    /**
     * 执行一个操作并在完成后刷新界面。
     *
     * [alsoRefreshStorage] 只在操作会改变存储占用时开启：占用统计要扫全量存储键并逐个解密，
     * 挂在每次点击上都太贵。
     */
    private fun action(alsoRefreshStorage: Boolean = false, block: () -> String) {
        viewModelScope.launch {
            val notice = withContext(Dispatchers.IO) {
                try {
                    block()
                } catch (e: Exception) {
                    e.message ?: "操作失败"
                }
            }
            _state.value = _state.value.copy(notice = notice)
            refresh()
            if (alsoRefreshStorage) refreshStorage()
        }
    }
}
