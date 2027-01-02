package io.synapse.app.ui.providers

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.google.gson.JsonObject
import io.synapse.core.gateway.ProviderSettings
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.HumanCheckChallenge
import io.synapse.core.provider.ProviderTaskListView
import io.synapse.core.provider.PointsBillListView
import io.synapse.core.provider.QuotaPack

/**
 * 供应商 UI 组件对外可用的动作。
 *
 * 组件不直接依赖 ViewModel：只通过这些回调发起操作，
 * 因此新增/替换一个供应商的实现不会牵动页面骨架与其它供应商。
 */
class ProviderUiActions(
    /**
     * 拉起浏览器登录（Trae 回调型 / Antigravity OAuth / 小浣熊）。
     *
     * region 由组件按滑块传入：供应商设置是异步写入的，登录流程不能把正确性押在它上面
     * （区域型供应商会按它选登录端点）。无区域概念时传空串。
     */
    val onWebLogin: (providerId: String, region: String) -> Unit = { _, _ -> },
    /** 设备授权登录（WorkBuddy）：拉起 WebView 并开始轮询；region 由组件按滑块传入。 */
    val onDeviceLogin: (providerId: String, region: String) -> Unit = { _, _ -> },
    /** 读供应商私有设置项（同步，取引擎内存值）。 */
    val providerOptionOf: (providerId: String, key: String, fallback: String) -> String =
        { _, _, fallback -> fallback },
    /** 写供应商私有设置项（如 WorkBuddy 的 region 滑块）。 */
    val onUpdateProviderOption: (providerId: String, key: String, value: String) -> Unit = { _, _, _ -> },
    /**
     * 短信登录：code 为空表示「先发验证码」；[onResult] 回传错误信息（空串表示成功）。
     *
     * [ccode] 是国家码（不带 `+`）；上游按它路由短信通道，非大陆号码必须填对。
     */
    val onSmsLogin:
        (providerId: String, phone: String, code: String, ccode: String, onResult: (String) -> Unit) -> Unit =
        { _, _, _, _, _ -> },
    /** 手机号密码登录（商汤小浣熊）；[onResult] 回传错误信息（空串表示成功）。 */
    val onPasswordLogin: (providerId: String, phone: String, password: String, onResult: (String) -> Unit) -> Unit =
        { _, _, _, _ -> },
        /**
     * 拉一张人机校验图（移动云盘的滑动拼图）；不支持该能力的供应商回 null。
     *
     * 用同步回调而不是挂起函数，是为了让界面能像「点一下换一张」那样随手调用：
     * ViewModel 内部会把网络请求放到 IO 线程，结果只通过 [onResult] 回传。
     */
    val onFetchHumanCheck:
        (providerId: String, phone: String, onResult: (HumanCheckChallenge?) -> Unit) -> Unit =
        { _, _, onResult -> onResult(null) },

    /**
     * 通知供应商「人机校验已通过」。
     *
     * WebView 模式下必须调：校验页自己会把短信码发出去，供应商得记下这件事，
     * 后续发码就会跳过实际请求（上游有次数配额，多发一次少一次）。
     */
    val onHumanCheckPassed: (providerId: String) -> Unit = { _ -> },

    /** 该供应商的短信登录是否必须先过人机校验。 */
    val requiresHumanCheck: (providerId: String) -> Boolean = { false },
    /** 粘贴凭证 JSON 导入。 */
    val onImport: (providerId: String, raw: String) -> Unit = { _, _ -> },
    /** 刷新额度；uid 为空表示刷新该供应商全部账号。 */
    val onRefreshCredits: (providerId: String, uid: String?) -> Unit = { _, _ -> },
    /**
     * 打开「需要用户动手」的验证页面（Custom Tabs，在应用内滑出）。
     *
     * 典型场景：Google 返回 403 VALIDATION_REQUIRED 并附 `validation_url`。
     * 用户验证完关掉页面回到 App，会自动触发一次额度刷新——全程不用复制链接、不用切 App。
     */
    val onOpenVerification: (providerId: String, uid: String, url: String) -> Unit = { _, _, _ -> },
    /** 执行供应商专属动作（签到、兑换码等）。 */
    val onAction: (providerId: String, uid: String, action: String, payload: JsonObject) -> Unit = { _, _, _, _ -> },
    /** 调整账号使用优先级（↑/↓）：排在前面的先用，同级仍按余额。 */
    val onMoveAccountPriority: (providerId: String, uid: String, up: Boolean) -> Unit = { _, _, _ -> },
    val onToggleAccount: (providerId: String, uid: String, enabled: Boolean) -> Unit = { _, _, _ -> },
    val onRemoveAccount: (providerId: String, uid: String) -> Unit = { _, _ -> },
    /** 账号凭证级修改（如 Trae 的设备指纹）：直接替换 secret。 */
    val onUpdateSecret: (providerId: String, uid: String, secret: String, notice: String) -> Unit =
        { _, _, _, _ -> },
    /** 读账号的当前设备指纹（仅 Trae 用；其它供应商返回空串）。 */
    val deviceIdOf: (providerId: String, uid: String) -> String = { _, _ -> "" },
    /** 读账号所属区域（如 WorkBuddy 的 cn/global；无区域概念返回空串）。 */
    val regionOf: (providerId: String, uid: String) -> String = { _, _ -> "" },
    /** 读已拉取的额度包明细（键 `providerId/uid`；需要拉取时调 [onLoadCreditPacks]）。 */
    val creditPacksOf: (providerId: String, uid: String) -> List<QuotaPack> = { _, _ -> emptyList() },
    /** 异步拉取账号的额度包明细（打上游，结果回到 [creditPacksOf]）。 */
    val onLoadCreditPacks: (providerId: String, uid: String) -> Unit = { _, _ -> },
    /** 读已拉取的成长任务明细（键 `providerId/uid`；需要拉取时调 [onLoadTaskList]）。 */
    val taskListOf: (providerId: String, uid: String) -> ProviderTaskListView? = { _, _ -> null },
    /** 异步拉取账号的成长任务明细（打上游，结果回到 [taskListOf]）。 */
    val onLoadTaskList: (providerId: String, uid: String) -> Unit = { _, _ -> },
    /** 读已拉取的积分流水明细（键 `providerId/uid`；需要拉取时调 [onLoadPointsBills]）。 */
    val pointsBillsOf: (providerId: String, uid: String) -> PointsBillListView? = { _, _ -> null },
    /** 异步拉取账号的积分流水明细（打上游，结果回到 [pointsBillsOf]）。 */
    val onLoadPointsBills: (providerId: String, uid: String) -> Unit = { _, _ -> },
    /** 重新生成一套设备指纹（仅 Trae 用）。 */
    val onRegenerateDeviceId: (providerId: String, uid: String) -> Unit = { _, _ -> },
    /** 手动填入设备指纹（仅 Trae 用）。 */
    val onSetDeviceId: (providerId: String, uid: String, value: String) -> Unit = { _, _, _ -> },
    /** 添加自定义供应商账号（名称可选，默认同供应商名）；连同模型列表一并保存。 */
    val onAddCustomAccount: (providerId: String, nickname: String, apiKey: String, models: List<String>) -> Unit =
        { _, _, _, _ -> },
    /** 改账号显示名称（自定义供应商用）。 */
    val onRenameAccount: (providerId: String, uid: String, nickname: String) -> Unit = { _, _, _ -> },
    /** 读账号的 API Key（仅自定义供应商）。 */
    val accountApiKeyOf: (providerId: String, uid: String) -> String = { _, _ -> "" },
    val onNotice: (String) -> Unit = {},
)

/**
 * 一个供应商的界面组件。
 *
 * 每个供应商实现自己的图标、登录入口、账号附加信息与专属设置，
 * 由 [ProviderUiRegistry] 登记；页面骨架（列表/详情）不感知具体差异。
 */
interface ProviderUi {
    /** 与 `Provider.id` 一致（如 `trae`、`custom:<key>`）。 */
    val id: String

    /** 账号列表由 LoginEntry 自管时，页面骨架不再渲染通用「账号」卡。 */
    val managesOwnAccounts: Boolean get() = false

    /** 列表卡片上的说明文案。 */
    fun description(): String

    /**
     * 列表页的供应商图标资源（`R.drawable.ic_provider_*`）。
     *
     * null 表示没有专属图标（如自定义供应商），列表页回退到 [Icon] 画的 Material 图标。
     */
    val iconRes: Int? get() = null

    /**
     * 图标是否为单色图形（如 OpenAI 结形 / Cline 机器人）。
     *
     * 渐变 / 无底框的深色主题下需要把单色图标染成前景色（反白），
     * 白色圆角底框下保持原色即可。
     */
    val iconMonochrome: Boolean get() = false

    @Composable
    fun Icon(modifier: Modifier)

    /** 登录/添加账号入口。 */
    @Composable
    fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions)

    /** 账号详情里的专属信息区（额度明细、设备指纹、签到等）。默认不渲染。 */
    @Composable
    fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) = Unit

    /** 该供应商的专属设置区。默认不渲染。 */
    @Composable
    fun SettingsSection(settings: ProviderSettings, onUpdate: (ProviderSettings) -> Unit) = Unit
}
