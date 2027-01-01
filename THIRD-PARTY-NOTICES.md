# 第三方来源与致谢

本项目的上游协议实现与部分 UI 参数，参考了下列开源项目、官方文档与官方客户端的公开产物。
凡直接借鉴代码、常量或算法的地方，均在对应源码注释中标注来源；本文件汇总全部来源、作者、
许可证与具体借鉴内容，便于审计与履行许可证义务。

> 说明：本项目与下表任何项目及其背后的公司均无隶属关系。所有「逆向」「实测」类来源，
> 仅用于让第三方客户端能够使用自己账号的额度，不涉及绕过付费或分发专有资产。

## 一、开源项目

### 1. CLIProxyAPI

- 地址：https://github.com/router-for-me/CLIProxyAPI
- 作者：router-for-me 及贡献者
- 许可证：MIT
- 借鉴内容（Antigravity / Gemini 通道为主）：
  - Antigravity 请求体 envelope 结构与 `geminiToAntigravity` 的字段映射（`core/.../protocol/OpenAiGemini.kt`）
  - `parametersJsonSchema` 字段名、`thinkingConfig` 映射、工具响应 `id` 必带、安全过滤默认关闭
  - `paidTier` 积分请求体（`ideType=ANTIGRAVITY`）、订阅层级展示名映射
  - 客户端版本下限 2.23.0 与兜底版本、daily/prod 端点优先级、内部模型过滤清单
  - `invalid_grant` 按 401 语义降温（issue #4130）、临期 5 分钟才刷新的安全窗口
  - 空响应必须保持可检测为失败（`CustomProviderEmptyResponseTest` 锁住的行为）

### 2. magpie

- 地址：https://github.com/yetone/magpie
- 作者：yetone 及贡献者
- 许可证：MIT
- 借鉴内容（WorkBuddy / CodeBuddy 通道）：
  - 工具 schema 归一化规则（`core/.../provider/codebuddy/CodeBuddyToolSchema.kt`）
  - 「Claude Code / Codex CLI 特征文本」替换表——上游以 `Illegal API invocation from an unapproved channel`
    拒绝带这些特征文本的请求，替换表来自其用真实客户端逐词实测的结论
  - 错误分类与重试口径的对照

### 3. workbuddy2api-panel

- 地址：https://github.com/linguo2625469/workbuddy2api-panel
- 作者：linguo2625469
- 许可证：MIT
- 借鉴内容（WorkBuddy / CodeBuddy 通道）：
  - 企业账号（`enterpriseId` 非空）没有个人成长体系：签到、成长任务、任务列表直接短路不发请求
  - 工具结果后紧跟 user 消息时插入一条空 assistant（上游 400 11153）
  - 成长任务接口 `/v2/activity/growth/tasks` 的字段口径

### 4. workbuddy-api

- 地址：https://github.com/simplast/workbuddy-api
- 作者：simplast
- 许可证：MIT
- 借鉴内容：
  - `deriveConversationId`：`X-Conversation-ID` 由消息前缀确定性派生（同会话稳定、不同会话不同）。
    本项目把该算法抽到 `core/.../protocol/ConversationFingerprint.kt`，WorkBuddy 与 Loomy 共用
  - 官方 CLI 的会话 ID 头族（`X-Conversation-Request-ID` / `X-Conversation-Message-ID` 等）

### 5. multi2api

- 地址：https://github.com/Practice019/multi2api
- 作者：Practice019
- 许可证：MIT
- 借鉴内容：
  - Loomy 错误分类「先正文 marker、后状态码」的顺序（上游失效信号常是 HTTP 200 + 业务码）
  - 多账号池、熔断与重试策略的对照

### 6. loomy2api

- 地址：https://github.com/Patrick130306/loomy2api
- 作者：Patrick130306
- 许可证：MIT
- 借鉴内容：
  - Loomy 协议文档（`docs/PROTOCOL.md`，由其从官方桌面客户端 0.9.38 解包整理）：
    必带头（`traceparent` 缺失会挂到超时、`loomy-version` 仅做存在性校验）、
    `ChatId`/`MsgId`/`TurnId` 属于**可选计费归因头**而非缓存分桶键、session 14 天无刷新令牌、
    积分模型 `availableBalance = balance + dailyBalance`
  - 该文档纠正了本项目 2.11.0 关于「Loomy 会话 id 决定缓存桶」的错误假设（2.11.2 已回滚）

### 7. wild-work

- 地址：https://github.com/rockswang/wild-work
- 作者：rockswang
- 许可证：**仓库未声明许可证**（截至 2026-10-18 根目录无 LICENSE / COPYING / NOTICE）
- 借鉴内容：**仅参考协议行为与错误码结论，未复制任何代码**
  - Trae 签到/积分接口对设备指纹头的要求（缺任一项上游以 9074「当前参与用户太多」拒绝）
  - Trae 国际版错误码与区域端点行为

### 8. open-claude-ui

- 地址：https://github.com/Caho1/open-claude-ui
- 作者：Caho1
- 许可证：MIT
- 借鉴内容（UI / 动效，本项目为 Compose 实现，只移植参数与算法，未复制代码）：
  - 四套物理弹簧预设（`app/.../ui/Motion.kt` 的 `Springs`）：
    Bouncy k=600/c=30/m=1（ζ≈0.612）、Snappy k=320/c=28（ζ≈0.783）、
    Gentle k=380/c=18（ζ≈0.462）、HeavySnap k=1200/c=80/m=0.1（过阻尼）
  - 7 档非线性 Alpha 滚动渐隐遮罩（`Modifier.scrollFade`）：
    15/30/45/60/75/87% 采样点对应 alpha 0.051/0.149/0.302/0.502/0.702/0.851，触顶触底 2px 归零
  - 状态动效时序：陶土呼吸灯（scale 0.86→1，3s）
  - 思考/详情折叠曲线 `cubic-bezier(.19,1,.22,1)` 200ms（`LogsScreen.DetailBlock`）
  - Token 环形仪表做法：`strokeDasharray = 2πr`、`strokeDashoffset = circumference × (1 − ratio)`
    （`MeScreen.CacheHitGauge`）

  按 MIT 要求，随附其许可全文：

  ```
  MIT License

  Copyright (c) Caho1

  Permission is hereby granted, free of charge, to any person obtaining a copy
  of this software and associated documentation files (the "Software"), to deal
  in the Software without restriction, including without limitation the rights
  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
  copies of the Software, and to permit persons to whom the Software is
  furnished to do so, subject to the following conditions:

  The above copyright notice and this permission notice shall be included in all
  copies or substantial portions of the Software.

  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
  SOFTWARE.
  ```

### 9. magpie-community/plugins

- 地址：https://github.com/magpie-community/plugins
- 作者：magpie-community 及贡献者
- 许可证：MIT
- 借鉴内容（Qoder 通道）：
  - `packages/qoder` 的 COSY 签名算法：AES-128-CBC（key 兼作 IV）加密用户信息、
    RSA-1024 公钥以 PKCS1 包裹 AES key、`md5(payload + "\n" + key + "\n" + ts + "\n" + body + "\n" + path)` 签名，
    以及 `Authorization` 的三段式形状（Bearer + COSY + 点号 + payload + 点号 + sig）（`core/.../provider/qoder/QoderCrypto.kt`）
  - 请求体/响应体的自定义 base64 变体（64 字符表 + `$` 补齐 + 首尾各 1/3 对调）
  - 聊天头与通用 COSY 头的差异集合（省略 `Cosy-MachineToken` / `Cosy-MachineType` / `Cosy-ClientIp`，
    补 `Cosy-MachineHostname`）
  - 失败分类的**判定顺序**（排队 `10605` 优先于登录过期）、`max_tokens` 越界按报错里的范围回收、
    额度三池（套餐 / 附加 / 团队共享）「同时见底」判据
  - 模型目录的两个场景（`app` / `chat`）合并顺序、`enable` 的 JS 真值语义
  - 奖励活动（campaigns）领取流程与「只认上游明确 `CLAIMED`」的口径
  - 正文里文本形式工具调用（`<tool_call>` / `<invoke>` / `<function=>`）的识别与 fail-closed 口径

  本项目为 Kotlin 重写，按本项目既有的分层（`QoderCrypto` / `QoderApi` / `QoderProtocol` /
  `QoderStream` / `QoderFailure` / `QoderCatalog` / `QoderUsage` / `QoderCheckin`）重新组织，
  未照搬其工程结构；上游协议的常量（client id、COSY 版本、RSA 公钥、字母表）属客户端内置公开值。

- 借鉴内容（WorkBuddy 通道，`packages/workbuddy` 0.2.103，2026-12-29）：
  - 客户端版本与 `User-Agent` 形状 `WorkBuddy/<app> <appName>/<app> CLI/<cli>`
    （不以 `WorkBuddy/<版本>` 开头会回 10085）
  - 请求头整套身份字段（`X-IDE-Type` / `X-IDE-Name` / `X-IDE-Version`、
    `X-Agent-Intent` / `X-Agent-Purpose` / `X-Agent-Type` / `X-Agent-Runtime`、
    `X-Private-Data`、`X-Stainless-*`）
  - 模型目录 `/v3/config`（两个区统一）、登录 `platform` 参数（`workbuddy` / `workbuddy-ai`）、
    授权页 `version` / `loginSessionId`、`/v2/plugin/login/account` 取 uid / 企业 id

- 借鉴内容（CodeArts 通道，`packages/codearts` 0.3.53，2027-01-01）：
  - 站点模型：国内 `cn-north-4` 与国际 `ap-southeast-1` 两套 API 主机，国际站无 opengw
    （免费额度 / benefit 全 404，一切 opengw 请求都不发）
  - STS 换 token 的 PKCE + DPoP（ES256）流程：DPoP 证明头、refresh_token 一次一用、
    verifier 与 DPoP 私钥必须随凭证长期保存并在续期原样复用
  - `SDK-HMAC-SHA256` 规范请求的拼装口径（路径补 `/`、排序 query/头、空行、签名头清单、body 哈希）；
    snap-access 按**未签名头**路由（`Agent-Type` / `X-Language`），参与签名反而算错
  - 对话身份头族（`x-ot-client-type` / `x-ot-client-version` / `x-ot-function` /
    `x-ot-session-id` / `user-msg-id` / `x-ot-trace-id` / `x-snap-traceid` /
    `created-time` / `model-id` / `model-name` 等）**参与签名**的顺序
  - 请求体整备口径：强制 `stream:true`、`max_tokens` 钳 65536、thinking 注入、
    GLM 系 `tool_stream`、工具名 >64 字符改写（前 55 + `_` + 8 位 sha256）与响应还原、
    国内 stop 序列删空、免费模型 `maas_type: benefit` 签名头
  - 错误口径：200 流内嵌错误帧（`embeddedErrorStatus`）、`TM.00001041` 会话上限退避重试、
    401/`APIG.0(301|307|602)` 刷新重发一次、403 只认 `APIG.0613|DEV.0000000[123]` 为登录失效、
    WAF `TM.00000001` 按 503 保登录、内容审核 `InferHub.ModelArts.81011` 不换号不重发、
    429 + `queue-status: queued` 按 `trace-id` 轮询并发闸门
  - 模型目录三级合并（opengw gateway/config 免费模型 → `/v1/model/builtin` →
    agent-center `gpts.models` 倍率）与「免费模型只在领过 benefit 后才列」的口径
  - 额度 `statistics/plugin` 的指标桶、每日签到 `ops/delivery → claim → confirm` 三段、
    benefit claim 失败一小时重试、IAM 读手机号（不在签名主机名单内）
  - OfficeAce（AgentArts）部分：CLAW 权限检查读 MaaS Basic 凭证、MaaS `Basic base64(appKey:appSecret)`
    鉴权对话、`V11-HMAC-SHA256` 派生密钥签名（`HMAC(HMAC(ak,sk), scope‖0x01)` 前 32 字节）、
    订阅 `skus[].quotas[]`（`officeace_points`）+ `bonus_skus[]`、签到 403 `OfficeAce.11020604`
    「未订购套餐」的引导口径、MaaS 401 且订阅证明积分用尽 → 429（额度问题不杀会话）、
    计费倍率表作目录白名单（读不到不启用白名单）

  按 MIT 要求，随附其许可全文：

  ```
  MIT License

  Copyright (c) magpie-community

  Permission is hereby granted, free of charge, to any person obtaining a copy
  of this software and associated documentation files (the "Software"), to deal
  in the Software without restriction, including without limitation the rights
  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
  copies of the Software, and to permit persons to whom the Software is
  furnished to do so, subject to the following conditions:

  The above copyright notice and this permission notice shall be included in all
  copies or substantial portions of the Software.

  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
  SOFTWARE.
  ```

### 10. All-in

- 地址：https://github.com/xunianooo/All-in
- 作者：xunianooo（Gaeul）
- 许可证：MIT
- 借鉴内容（供应商细节与模型命名规则，本项目为 Kotlin 重写，未复制其 Java 工程结构）：
  - WorkBuddy/CodeBuddy 频率限制「重置时刻」冷却：从中文/英文限流文案里解析
    `YYYY-MM-DD HH:mm:ss UTC±X`、按偏移换算 epoch、限定未来且不超过 24h+5min
    （`core/.../provider/codebuddy/CodeBuddyProvider.kt` 的 `MODEL_RESET_AT_REGEX`）
  - Copilot `reasoning_opaque` 跨轮绑定规则：模型作用域归一化（小写、去 `provider/` 前缀、
    `gemini-4` / `gemini-4-*` 共享）、按「账号 + 模型 + tool_call id」存 seal、
    只回填缺 `reasoning_opaque` 且所有 tool_call id 指向同一 seal 的 assistant 消息、
    SSE `FilterInputStream` 旁路嗅探与有界约束（`core/.../provider/copilot/CopilotOpaqueStore.kt`）
  - Qoder 对外模型名规则：`/v1/models` 用目录官方 `display_name` 作为公开 id，
    重名或撞上原始 key 时追加 ` (key)` 消歧、仍冲突退回 key、旧 key 兼容
    （`core/.../provider/qoder/QoderModelIdentity.kt`；本项目另加了展示名含 `/` 退回 key
    与大小写不敏感回退）
  - 会话粘性的历史衔接规则：只在 assistant 消息处查索引、索引键为「完整历史 + 那一轮
    assistant 回复」、独立会话相同首句不合并、两条对话历史完全一致时标记歧义、4096 条
    历史索引 / 512 条消息 / 1 MiB / 30 天 TTL（`core/.../gateway/SessionAffinity.kt`；
    本项目做了简化：无并发租约与 pending/reserve，按 (供应商, 区域) 分别绑定，
    链式 SHA-256 代替全量重算，另支持显式会话头 / 请求体会话字段）
  - 上下文 / 输出上限超限的自动收紧规则：`maximum context length is N tokens...`
    等文案解析剩余输出空间、`max_tokens` 上限语境识别（参数名 80 字符邻域 / 下界排除 /
    相邻句兜底）、`thinking.budget_tokens` 同步收紧与目标 ≤ 1024 放弃重试
    （`core/.../gateway/ContextLimitRetry.kt`；口径同时对齐 magpie `maxoutput.go`；
    本项目简化：不做跨请求上限记忆）
  - 账号路由策略：三种模式（`rotate` 轮流 / `usage` 按剩余百分比 / `pace` 按到期压力
    「剩余比例 ÷ 距到期小时」）、快照 120 秒新鲜期 / 同账号 60 秒最小尝试间隔 / 有界刷新、
    0.5 个百分点同桶打散、覆盖不全时统一回退（`core/.../gateway/AccountRoutingPolicy.kt`；
    本项目简化：无近期 Token 调度与在途租约，并列按优先级 / 余额打散，不做短窗口速率上限，
    额度包只按现有 `QuotaPack` 字段计算）
  - Qoder「额度耗尽 + 目录把模型标成关闭」的 429 判定规则：请求时实时重读目录、
    `statedOffKeys` 只认 boolean false / 数字 0、用量信封三个池同时见底才确认，回 429 文案
    （`core/.../provider/qoder/QoderCatalog.kt` 的 `QoderRefusal` 与
    `QoderProvider.disabledModelQuotaRefusal`）
  - WorkBuddy/CodeBuddy 流式安全过滤拒绝文案抑制规则：前缀压住（hold）、出现工具调用或正文
    偏离即放开、`content_filter` 时摘掉 `delta.content` 并保留 finish/usage、无 finish 结束时
    原样吐出、缓冲上限 2048 事件 / 8 MiB、移除空 `tool_calls` 数组
    （`core/.../provider/codebuddy/CodeBuddyFilterRefusalStream.kt`）
  - 供应商图标素材：豆包工作（`doubao-work.png`，其 THIRD_PARTY_NOTICES 标注来自官网
    https://www.doubao.com/work）、Loomy（`loomy.png`）、秒悟（`meoo.png`）、ZCode（`zcode.png`）、
    小浣熊（`raccoon.svg`），取自其 `app/src/main/assets/provider-icons/`，转成 192px PNG
    放 `app/src/main/res/drawable-xxxhdpi/ic_provider_*.png`

  按 MIT 要求，随附其许可全文：

  ```
  MIT License

  Copyright (c) 2025 Gaeul
  Portions Copyright (c) Magpie contributors (https://github.com/yetone/magpie)

  Permission is hereby granted, free of charge, to any person obtaining a copy
  of this software and associated documentation files (the "Software"), to deal
  in the Software without restriction, including without limitation the rights
  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
  copies of the Software, and to permit persons to whom the Software is
  furnished to do so, subject to the following conditions:

  The above copyright notice and this permission notice shall be included in all
  copies or substantial portions of the Software.

  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
  SOFTWARE.
  ```

### 11. lobe-icons

- 地址：https://github.com/lobehub/lobe-icons
- 作者：LobeHub 及贡献者
- 许可证：MIT
- 使用内容：供应商图标（`packages/static-svg/icons/*.svg` 转成 192px PNG，放
  `app/src/main/res/drawable-xxxhdpi/ic_provider_*.png`）：
  - `antigravity-color.svg` → `ic_provider_antigravity.png`
  - `openai.svg` → `ic_provider_chatgpt.png`
  - `cline.svg` → `ic_provider_cline.png`
  - `codebuddy-color.svg` → `ic_provider_codebuddy.png`
  - `copilot-color.svg` → `ic_provider_copilot.png`
  - `doubao-color.svg` → `ic_provider_doubao.png`
  - `minimax-color.svg` → `ic_provider_minimax.png`
  - `qoder-color.svg` → `ic_provider_qoder.png`
  - `trae-color.svg` → `ic_provider_trae.png`

  按 MIT 要求，随附其许可全文：

  ```
  MIT License

  Copyright (c) 2023 LobeHub

  Permission is hereby granted, free of charge, to any person obtaining a copy
  of this software and associated documentation files (the "Software"), to deal
  in the Software without restriction, including without limitation the rights
  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
  copies of the Software, and to permit persons to whom the Software is
  furnished to do so, subject to the following conditions:

  The above copyright notice and this permission notice shall be included in all
  copies or substantial portions of the Software.

  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
  SOFTWARE.
  ```

## 二、官方文档与官方客户端（非代码借鉴）

| 来源 | 用途 | 位置 |
|---|---|---|
| docs.trae.cn《内置模型限时折扣》 | Trae 模型积分倍率（基准/折扣） | `core/.../provider/trae/ModelRate.kt` |
| forum.trae.cn 帖子（173840 / 175814 / 178015 / 178262） | 社区实测倍率与模型上新公告 | 同上（每条倍率 note 均标注帖子号） |
| 商汤小浣熊桌面客户端（`.deb` 解包） | 积分余额/流水/桌面端登录奖励的端点与响应结构 | `core/.../provider/raccoon/RaccoonProvider.kt` |
| 讯飞 Loomy 桌面客户端 0.9.38（Electron 包） | 请求头、签名算法、模型目录结构 | `core/.../provider/loomy/` |
| 中国移动云盘官方客户端（图标资源） | 灵犀（mcloud）的供应商图标（`ic_provider_mcloud.png`） | `app/src/main/res/drawable-xxxhdpi/` |

官方文档与官方客户端产物只用于确认字段语义，不随本项目分发任何专有二进制资产
（字体、音频、客户端安装包等均不包含在本仓库中）。图标仅作为对应供应商的标识用于列表展示，
版权归各品牌所有。
