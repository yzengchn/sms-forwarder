package cn.smsforwarder

import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import cn.smsforwarder.databinding.ItemForwardLogBinding
import cn.smsforwarder.databinding.HistoryDetailBinding
import cn.smsforwarder.databinding.ItemDeliveryBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import cn.smsforwarder.databinding.PageHistoryBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class HistoryController(
    private val activity: MainActivity,
    private val ui: PageHistoryBinding,
    private val repository: AppRepository,
    saved: Bundle?,
) {
    private val tabs = listOf(ui.all, ui.sms, ui.calls, ui.errors)
    private val slots = listOf("全部卡", "SIM 1", "SIM 2", "未知卡")
    private val states = listOf(null) + DeliveryState.entries.reversed()
    private var tab = saved?.getInt("history.tab") ?: 0
    private var slot = saved?.getInt("history.slot") ?: 0
    private var status = saved?.getInt("history.status") ?: 0
    private var limit = saved?.getInt("history.limit") ?: PAGE_SIZE
    private var snapshot: AppSnapshot? = null
    private var detail: HistoryDetailBinding? = null
    private var detailId: String? = null
    private val whitespace = Regex("\\s+")
    private val clock = DateTimeFormatter.ofPattern("HH:mm")

    init {
        ui.query.setText(saved?.getString("history.query").orEmpty())
        ui.query.doAfterTextChanged { changed() }
        ui.query.setOnEditorActionListener { _, action, event ->
            val submit = action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (submit) hideKeyboard()
            submit
        }
        ui.clearQuery.setOnClickListener { ui.query.text.clear() }
        tabs.forEachIndexed { index, view ->
            view.setOnClickListener {
                hideKeyboard()
                tab = index
                if (index == 3) status = 0
                changed()
            }
        }
        ui.slot.setOnClickListener {
            choose("来源 SIM 卡", slots, slot) { slot = it }
        }
        ui.status.setOnClickListener {
            choose("投递状态", states.map { it?.label ?: "所有状态" }, status) {
                status = it
                if (tab == 3) tab = 0
            }
        }
        ui.resetFilters.setOnClickListener {
            slot = 0
            status = 0
            tab = 0
            ui.query.text.clear()
            changed()
        }
        ui.summary.setOnClickListener { snapshot?.stats?.let(::showStats) }
        ui.buttonMore.setOnClickListener {
            limit += PAGE_SIZE
            refresh()
        }
        ui.buttonLegacy.setOnClickListener {
            val text = snapshot?.recentFailures.orEmpty().joinToString("\n\n") {
                activity.getString(R.string.failure_record_template, TimeFormatter.format(it.timestamp),
                    it.channelRef.displayName(), it.summary, it.reason)
            }
            message("旧版失败记录", text)
        }
        ui.manageLogs.setOnClickListener {
            MaterialAlertDialogBuilder(activity)
                .setTitle("清空全部转发记录？")
                .setMessage("将删除所有卡的本地明细和旧版失败记录，包括筛选范围外的记录。累计统计和转发配置会保留。此操作无法撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空记录") { _, _ ->
                    repository.clearHistory()
                    render(repository.loadSnapshot())
                    ui.resetFilters.performClick()
                }.show()
        }
        ui.retention.text = "本机仅保留最近 ${AppRepository.MAX_FORWARD_LOG_RECORDS} 条接收记录"
    }

    fun save(out: Bundle) {
        out.putInt("history.tab", tab)
        out.putInt("history.slot", slot)
        out.putInt("history.status", status)
        out.putInt("history.limit", limit)
        out.putString("history.query", ui.query.text.toString())
    }

    private fun hideKeyboard() {
        ui.query.clearFocus()
        activity.getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(ui.root.windowToken, 0)
    }

    private fun choose(title: String, options: List<String>, selected: Int, apply: (Int) -> Unit) {
        hideKeyboard()
        MaterialAlertDialogBuilder(activity).setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), selected) { dialog, index ->
                apply(index)
                dialog.dismiss()
                changed()
            }.show()
    }

    private fun changed() {
        limit = PAGE_SIZE
        refresh()
    }

    fun render(data: AppSnapshot) {
        val previous = snapshot
        snapshot = data
        ui.received.text = data.stats.receivedCount.toString()
        ui.successful.text = data.stats.totalSuccessCount().toString()
        ui.failed.text = data.stats.failureCount.toString()
        ui.buttonLegacy.isVisible = data.recentFailures.isNotEmpty()
        ui.manageLogs.isVisible = ui.buttonLegacy.isVisible || data.recentForwardLogs.isNotEmpty()
        if (previous?.recentForwardLogs != data.recentForwardLogs) {
            refresh()
            data.recentForwardLogs.firstOrNull { it.id == detailId }?.let {
                detail?.let { sheet -> bindResults(sheet, it) }
            }
        }
    }

    private fun matches(log: ForwardLogRecord, query: String): Boolean {
        if (slot != 0 && slot != (log.simSlot?.index?.plus(1) ?: 3)) return false
        if (status != 0 && log.state != states[status]) return false
        when (tab) {
            1 -> if (log.type != ForwardRecordType.SMS) return false
            2 -> if (log.type != ForwardRecordType.MISSED_CALL) return false
            3 -> if (log.deliveries.none { it.error.isNotEmpty() }) return false
        }
        return query.isEmpty() || log.sender.contains(query, true) || log.body.contains(query, true) ||
            log.deliveries.any { it.channel.displayName().contains(query, true) || it.error.contains(query, true) }
    }

    private fun refresh() {
        val logs = snapshot?.recentForwardLogs ?: return
        val query = ui.query.text.toString().trim()
        ui.clearQuery.isVisible = ui.query.text.isNotEmpty()
        tabs.forEachIndexed { i, text ->
            text.isSelected = tab == i
            text.setBackgroundResource(if (i == tab) R.drawable.bg_nav_tab_selected else 0)
            text.setTextColor(color(if (i == tab) R.color.brand_primary else R.color.text_secondary))
        }
        ui.slot.text = slots[slot] + " ▾"
        ui.status.text = (if (tab == 3) "含失败" else states[status]?.label ?: "所有状态") + " ▾"
        val matches = logs.filter { matches(it, query) }.sortedByDescending { it.timestamp }
        ui.count.text = "共 ${matches.size} 条"
        ui.empty.isVisible = matches.isEmpty()
        ui.buttonMore.isVisible = matches.size > limit
        ui.resetFilters.isVisible = logs.isNotEmpty()
        ui.emptyTitle.text = if (logs.isEmpty()) "暂无转发记录" else "没有匹配的记录"
        ui.emptyHint.text = if (logs.isEmpty()) "收到短信或未接来电后，可在这里查看各渠道的投递结果。" else "试试其他关键词或筛选条件"
        ui.items.removeAllViews()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        var previous: LocalDate? = null
        matches.take(limit).forEach { log ->
            val date = Instant.ofEpochMilli(log.timestamp).atZone(zone)
            val day = date.toLocalDate()
            if (day != previous) {
                previous = day
                ui.items.addView(TextView(activity).apply {
                    text = when (day) {
                        today -> "今天"
                        today.minusDays(1) -> "昨天"
                        else -> day.toString()
                    }
                    textSize = 13f
                    setTextColor(color(R.color.text_secondary))
                    val gap = (resources.displayMetrics.density * 8).toInt()
                    setPadding(gap, gap, 0, gap)
                })
            }
            addItem(log, clock.format(date))
        }
    }

    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    private fun addItem(log: ForwardLogRecord, timestamp: String) {
        val row = ItemForwardLogBinding.inflate(activity.layoutInflater, ui.items, false)
        val call = log.type == ForwardRecordType.MISSED_CALL
        row.kind.setImageResource(if (call) R.drawable.ic_call else R.drawable.ic_sms)
        row.kind.contentDescription = log.type.displayName
        row.sender.text = log.sender
        row.time.text = timestamp
        row.body.text = if (call) "未接来电" else log.body.replace(whitespace, " ").ifBlank { "空短信" }
        val destinations = log.deliveries.map { it.channel.type.displayName.removeSuffix("渠道") }.distinct()
        row.destination.text = (log.simSlot?.displayName ?: "未知卡") +
            if (destinations.isEmpty()) "" else "  ·  " + destinations.joinToString("、")
        row.result.text = log.state.label
        val (background, foreground) = when (log.state) {
            DeliveryState.PARTIAL, DeliveryState.FAILED -> R.drawable.danger_soft to R.color.danger_red
            DeliveryState.SUCCESS -> R.drawable.bg_chip_green to R.color.success_green
            else -> R.drawable.preview to R.color.text_secondary
        }
        row.result.setBackgroundResource(background)
        row.result.setTextColor(color(foreground))
        row.root.setOnClickListener {
            hideKeyboard()
            showDetail(log)
        }
        ui.items.addView(row.root)
    }

    private fun showDetail(log: ForwardLogRecord) {
        val sheet = HistoryDetailBinding.inflate(activity.layoutInflater)
        detailId = log.id.takeIf { it.isNotEmpty() }
        detail = sheet
        sheet.kind.setImageResource(if (log.type == ForwardRecordType.SMS) R.drawable.ic_sms else R.drawable.ic_call)
        sheet.sender.text = log.sender
        sheet.meta.text = listOf(log.type.displayName, log.simSlot?.displayName ?: "未知卡",
            TimeFormatter.format(log.timestamp)).joinToString("  ·  ")
        sheet.body.isVisible = log.type == ForwardRecordType.SMS
        sheet.body.text = log.body.ifBlank { "空短信" }
        bindResults(sheet, log)
        BottomSheetDialog(activity).apply {
            setContentView(sheet.root)
            sheet.close.setOnClickListener { dismiss() }
            setOnDismissListener { detailId = null; detail = null }
            show()
            findViewById<android.view.View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        }
    }

    private fun bindResults(sheet: HistoryDetailBinding, log: ForwardLogRecord) {
        val container = sheet.deliveries
        container.removeAllViews()
        if (log.deliveries.isEmpty()) {
            container.addView(TextView(activity).apply {
                text = if (log.state == DeliveryState.UNKNOWN) "旧版记录未保存逐渠道结果。"
                    else "未转发。接收时没有可用渠道，请检查对应卡的配置。"
                setTextColor(color(R.color.text_secondary))
            })
        }
        log.deliveries.forEach { delivery ->
            val item = ItemDeliveryBinding.inflate(activity.layoutInflater, container, false)
            val failed = delivery.error.isNotEmpty()
            val done = delivery.completedAt > 0
            item.channel.text = delivery.channel.displayName()
            item.result.text = when {
                failed -> "失败"
                done -> "成功"
                log.state == DeliveryState.PENDING -> "等待结果"
                else -> "无结果"
            }
            item.result.setTextColor(color(when {
                failed -> R.color.danger_red
                done -> R.color.success_green
                else -> R.color.text_secondary
            }))
            item.time.isVisible = done
            item.time.text = TimeFormatter.formatOrDash(delivery.completedAt)
            item.error.isVisible = failed
            item.error.text = delivery.error
            container.addView(item.root)
        }
    }

    private fun showStats(stats: Stats) {
        message("累计统计", buildString {
            appendLine("接收按短信或未接来电计数。每个渠道各计一次最终投递结果，重试不重复计数。筛选和清空记录不影响累计值。")
            appendLine("\n最近接收  ${TimeFormatter.formatOrDash(stats.lastReceivedAt)}")
            appendLine("最近投递  ${TimeFormatter.formatOrDash(stats.lastDispatchAt)}")
            append("\n各渠道成功次数")
            if (stats.channelSuccessCounts.isEmpty()) append("\n暂无成功投递")
            stats.channelSuccessCounts.entries.sortedBy { it.key.key }.forEach {
                append("\n${it.key.displayName()}    ${it.value}")
            }
        })
    }

    private fun message(title: String, text: String): AlertDialog =
        MaterialAlertDialogBuilder(activity).setTitle(title).setMessage(text)
            .setPositiveButton("关闭", null).show().apply {
                findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
            }

    private companion object {
        const val PAGE_SIZE = 20
    }
}
