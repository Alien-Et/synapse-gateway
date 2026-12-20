# 文档索引

本目录按**源码结构**分类编号，最后一篇是总结。改代码时同步更新对应篇；协议/错误处理类的跨模块结论，以
[04](04.供应商协议层.md)、[08](08.上游陷阱清单.md)、[09](09.错误处理与提示.md) 为准。

| 篇 | 内容 | 对应源码 |
|---|---|---|
| [01](01.整体架构.md) | 整体架构与分层职责 | 全局 |
| [02](02.模块与文件地图.md) | 每个文件是干什么的 | `core/`、`app/` |
| [03](03.路由与选号.md) | 标签路由、选号规则、区域约束 | `gateway/GatewayEngine.kt`、`pool/AccountPool.kt` |
| [04](04.供应商协议层.md) | Provider 接口、协议表、地址拼接、端点识别 | `provider/`、`gateway/ProviderProtocols.kt` |
| [05](05.容错机制.md) | 冷却、禁用、熔断、并发、请求体上限、跨供应商（手写候选 / 按模型名自动匹配） | `failover/` |
| [06](06.账号池与状态.md) | 账号状态、自定义名、导入导出 | `pool/` |
| [07](07.端点与透传.md) | 端点目录、透传规则、模型测试分流 | `provider/ApiEndpoints.kt`、`gateway/GatewayHttpServer.kt` |
| [08](08.上游陷阱清单.md) | 各家的实测坑 | `provider/*/` |
| [09](09.错误处理与提示.md) | 错误分类、错误码、提示机制 | `gateway/GatewayErrorMapping.kt`、`usage/` |
| [10](10.额度与用量统计.md) | 额度包、流水、积分与 token 分开统计 | `usage/` |
| [11](11.UI结构.md) | 页面清单、公共组件、弹窗统一 | `app/ui/` |
| [12](12.构建与发布.md) | 本地构建、标签发版、ARM64 构建 | 构建配置、`.github/` |
| [13](13.排查方法.md) | 怎么拿原始响应、常见故障怎么查 | — |
| [14](14.总结.md) | 总结与改动守则 | — |
| [15](15.模型目录与刷新.md) | 目录来源、流式加载、持久化 last-known-good 缓存、TTL 自动刷新、测速结果持久化、屏蔽名单 | `gateway/GatewayEngine.kt`、`store/ModelCatalogStore.kt`、`gateway/ModelBlocklist.kt`、`ui/ModelsScreen.kt` |
| [16](16.自动签到.md) | 两条触发路径、时区与抖动、登录后检查、提醒方式 | `gateway/AutoCheckin*.kt`、`ui/AutoCheckinScreen.kt` |
| [17](17.设备证明链与TEE.md) | TEE / Key Attestation 复刻：密钥参数、CSR、上报协议、请求头逐字段对齐、硬边界 | `provider/doubao/TeeKeyStore.kt`、`Pkcs10.kt`、`DoubaoDeviceAttestation.kt` |
| [18](18.登录接口对齐与实测矩阵.md) | 登录请求逐字段基线、设备侧 9 组实测矩阵、`error_code=7` 的定案与未解项；秒悟登录链路沿革与「官方 SSO 全页 WebView」重构、多账号 device_id 顶号实测；设备流授权码两种形态（GitHub 不预填 / MiniMax 预填）与界面处理；ZCode CLI OAuth 一次性 Bearer 与不改写授权页的原因；Qoder 的 COSY 签名 / 自定义 base64 / 排队码优先级 / 额度三池判据 | `provider/doubao/DoubaoAuthClient.kt`、`DoubaoSession.kt`、`provider/meoo/`、`ui/providers/meoo/`、`provider/copilot/`、`provider/minimax/`、`provider/zcode/`、`provider/doubaowork/` |

## 其它文档

- [../README.md](../README.md) —— 面向使用者的说明
- [../THIRD-PARTY-NOTICES.md](../THIRD-PARTY-NOTICES.md)

> 从前这里还有一份 `ARCHITECTURE.md`，与本文档体系大量重复（整体架构、模块地图、
> 协议陷阱、改动守则全都有两份）。已把它的**独有内容**并入本目录
> （供应商速查表 → 04、存储键布局 → 06、Antigravity 七条凭证策略 → 08、
> 反射打日志与字段确认收尾 → 13、改动守则 → 14、模型目录与刷新 → 15），
> 然后删除了那份文件 —— **以 docs 为准，不再维护第二份架构说明**。

## 约定

1. 编号从 `01` 开始，末篇固定是总结
2. 文件名格式：`NN.中文标题.md`
3. **代码改动后同步更新对应篇**，不要留过时描述
4. 新增模块时补一篇，并把编号往后挪