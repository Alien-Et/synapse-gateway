package io.synapse.core.provider

/** 统一的上游错误分类，决定重试策略、换号/切换供应商与硬禁用。 */
enum class ErrorKind {
    /** 额度/积分耗尽：换号或切换供应商。 */
    QUOTA,

    /** 限流（429 等）：可退避重试，不累计错误次数。 */
    SOFT_RATE,

    /** 凭证失效：硬禁用，必须重新登录。 */
    SESSION_DEAD,

    /** 路由不存在：换号或切换供应商。 */
    NOT_FOUND,

    /** 客户端问题（模型名/参数不对）：不该连累账号。 */
    CLIENT,

    /** 上游 5xx。 */
    SERVER,

    /** 网络层失败（连不上、超时）。 */
    NETWORK,

    /**
     * 该 (供应商, 模型) 级别暂时不可用（如 CodeBuddy 429/`6004`「该模型已超限」、
     * Trae `1005` 套餐权益拒绝、Cline 403 `ENTITLEMENT_ERROR`「这个号没这个模型的权限」）。
     *
     * 上游的限制**是按账号计的**（同一个模型换另一个号往往立刻能用），所以处置是
     * 「先换号，全试完才冷却」：同家还有没试过的号就继续换（不冷却、不告警）；
     * 同家都撞了同一道墙，才对该模型做一段冷却并提示用户。
     *
     * 全程**不计账号健康、不计熔断、不硬禁用账号** —— 这不是凭证失效
     * （那种归 [SESSION_DEAD]），让用户重新登录解决不了权限问题。
     */
    MODEL_LIMIT,
}

/** 一次上游错误的分类结果；[message] 必须是能直接给用户看的人话。 */
data class UpstreamError(
    val kind: ErrorKind,
    val message: String,
    val code: Long = 0,
    /**
     * 上游在错误里给出了明确恢复时刻时的冷却毫秒数（如腾讯「usage exceeds frequency
     * limit … your usage will reset at 2026-10-31 19:26:07 UTC+8」）；0 表示没给出，
     * 调用方退回配置里的默认模型级冷却时长。
     */
    val cooldownMs: Long = 0,
)
