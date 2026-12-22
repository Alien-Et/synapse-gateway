package io.synapse.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.ACTION_COMPLETE_TASKS
import io.synapse.core.provider.ACTION_TASKS
import io.synapse.core.provider.ProviderCapability

/**
 * 任务中心展示兜底：旧缓存可能仍保存原始 ISO 重置时间。
 * 在展示层再格式化一次，兼容刷新前的旧数据，不要求用户先点刷新额度。
 */
private fun formatCopilotTaskDetail(detail: String): String {
    val isoRegex = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})""")
    return isoRegex.replace(detail) { match ->
        val raw = match.value
        runCatching {
            val instant = java.time.Instant.parse(raw)
            val local = instant.atZone(java.time.ZoneId.systemDefault())
            val hh = local.hour.toString().padStart(2, '0')
            val mm = local.minute.toString().padStart(2, '0')
            val now = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault())
            if (local.year == now.year) {
                "${local.monthValue}月${local.dayOfMonth}日 $hh:$mm"
            } else {
                "${local.year}年${local.monthValue}月${local.dayOfMonth}日 $hh:$mm"
            }
        }.getOrDefault(raw)
    }
}

/** 把「供应商 → 账号数」概览拼成一句话；无目标时直接说明为什么不能点。 */
private fun List<Pair<String, Int>>.describeTargets(emptyText: String): String =
    if (isEmpty()) {
        emptyText
    } else {
        joinToString("、") { (name, count) -> "$name $count 个账号" }
    }

/** 折叠时仍然展示的账号数：超过这个数才值得折叠，否则收起来反而多点一次。 */
private const val COLLAPSE_THRESHOLD = 3

/**
 * 任务中心：批量签到与额度维护。
 *
 * 只对声明了签到能力的供应商（Trae / WorkBuddy）执行签到；
 * 额度刷新对所有供应商生效（自定义供应商没有额度接口，会返回「不支持」）。
 *
 * 账号按供应商分卡片：账号多的供应商默认收起，避免一屏被某个供应商占满、其它账号翻不到。
 */
@Composable
fun TaskCenterScreen(
    state: AppUiState,
    viewModel: AppViewModel,
    onOpenProviders: () -> Unit = {},
    onBack: () -> Unit,
) {
    PageScaffold(
        title = "任务中心",
        subtitle = "签到与额度",
        leading = { BackButton(onBack) },
    ) {


        // 批量目标概览：只在真有可执行账号时才把按钮点亮，并列出「这次会动到谁」。
        // 从前只有签到/刷新额度两个按钮，任务中心的「批量任务」能力根本没接到界面上。
        val checkinTargets = viewModel.batchTargetSummary(ACTION_CHECKIN, ProviderCapability.CHECKIN)
        val taskTargets = viewModel.batchTargetSummary(ACTION_TASKS, ProviderCapability.TASKS)
        val autoTargets =
            viewModel.batchTargetSummary(ACTION_COMPLETE_TASKS, ProviderCapability.TASK_AUTO_COMPLETE)

        SectionCard(enterIndex = 0) {
            SectionLabel("批量操作")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
            shape = MaterialTheme.shapes.medium,

                    onClick = { viewModel.checkinAll() },
                    enabled = checkinTargets.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("一键签到")
                }
                OutlinedButton(
            shape = MaterialTheme.shapes.medium,

                    onClick = { viewModel.runAllTasks() },
                    enabled = taskTargets.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("只接单领奖")
                }
            }
            // 两个任务按钮的差别只在「要不要替用户推进任务进度」：
            // 上一个只接单 + 领奖；这个会按官方客户端行为把进度一起推进后再领奖。
            // 刻意不合并成一个：推进进度的风控等级明显更高（要模拟真实对话埋点），
            // 留一个「我只想领奖、别替我动」的低风险选项是有意为之。
            // 只有声明了 TASK_AUTO_COMPLETE 的供应商会进这条流程（目前是 WorkBuddy 成长中心）。
            OutlinedButton(
            shape = MaterialTheme.shapes.medium,

                onClick = { viewModel.runAllTaskAutoComplete() },
                enabled = autoTargets.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("自动推进并领奖")
            }
            Button(
            shape = MaterialTheme.shapes.medium,
            onClick = { viewModel.refreshAllCredits() }, modifier = Modifier.fillMaxWidth()) {
                Text("刷新全部额度")
            }

            // 把「哪些供应商会被执行」写清楚：没接口的供应商不会进流程，
            // 用户也不会因为按钮点了没反应而困惑
            Text(
                text = "签到：" + checkinTargets.describeTargets("没有支持签到的账号"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "只接单领奖：" + taskTargets.describeTargets("没有支持批量任务的账号") +
                    "（新手任务、成长中心）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "自动推进并领奖：" + autoTargets.describeTargets("没有支持自动完成的账号") +
                    "（会按官方客户端行为推进任务进度后再领奖）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "额度刷新作用于全部账号。区域型供应商的国外账号、企业账号本就没有签到/成长中心，已自动跳过。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (state.providers.none { state.accountsOf(it.id).isNotEmpty() }) {
            SectionCard(enterIndex = 1) {
                EmptyHint(
                    title = "还没有账号",
                    message = "先去「供应商」页添加账号，再回来签到。",
                    actionLabel = "去供应商页",
                    onAction = onOpenProviders,
                )
            }
            return@PageScaffold
        }

        // 折叠状态按供应商记住（键 = providerId）；默认全收起，先让人看到有几个供应商各多少账号
        var expandedIds by rememberSaveable { mutableStateOf(emptySet<String>()) }

        for (info in state.providers) {
            val accounts = state.accountsOf(info.id)
            if (accounts.isEmpty()) continue
            val collapsible = accounts.size > COLLAPSE_THRESHOLD
            val isExpanded = !collapsible || info.id in expandedIds
            val shown = if (isExpanded) accounts else accounts.take(COLLAPSE_THRESHOLD)

            SectionCard(enterIndex = 2) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .then(
                            if (collapsible) Modifier.clickable {
                                expandedIds = if (isExpanded) expandedIds - info.id else expandedIds + info.id
                            } else {
                                Modifier
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        SectionLabel(info.displayName)
                        Text(
                            text = "${accounts.size} 个账号",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Text(
                            text = "可用 ${accounts.count { it.usable }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    if (collapsible) {
                        Text(
                            text = if (isExpanded) "收起" else "展开",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            imageVector = if (isExpanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                            contentDescription = if (isExpanded) "收起" else "展开",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 2.dp).size(18.dp),
                        )
                    }
                }

                for (account in shown) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = account.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = buildString {
                                append("额度 ")
                                append(if (account.creditsKnown) account.credits.toString() else "—")
                                append(" · ")
                                append(accountStatusText(account))
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (account.detail.isNotEmpty()) {
                            val taskDetail = if (account.providerId == "copilot") {
                                formatCopilotTaskDetail(account.detail)
                            } else {
                                account.detail
                            }
                            Text(
                                text = taskDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (collapsible && !isExpanded) {
                    Text(
                        text = "还有 ${accounts.size - shown.size} 个账号未显示，点上方「展开」",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
