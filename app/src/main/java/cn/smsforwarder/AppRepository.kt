package cn.smsforwarder

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class AppRepository private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var serviceEnabledCache: Boolean? = null
    private var channelConfigsCache: List<ChannelConfig>? = null
    private var statsCache: Stats? = null
    private var recentFailuresCache: List<FailureRecord>? = null
    private var recentForwardLogsCache: List<ForwardLogRecord>? = null
    private var recentFingerprintsCache: MutableList<String>? = null

    @Synchronized
    fun loadSnapshot(): AppSnapshot {
        return AppSnapshot(
            serviceEnabled = isServiceEnabled(),
            channelConfigs = getAllChannelConfigs(),
            stats = getStats(),
            recentFailures = getRecentFailures(),
            recentForwardLogs = getRecentForwardLogs(),
        )
    }

    @Synchronized
    fun invalidateCache() {
        serviceEnabledCache = null
        channelConfigsCache = null
        statsCache = null
        recentFailuresCache = null
        recentForwardLogsCache = null
        recentFingerprintsCache = null
    }

    @Synchronized
    fun isServiceEnabled(): Boolean {
        return serviceEnabledCache ?: prefs.getBoolean(KEY_SERVICE_ENABLED, true).also {
            serviceEnabledCache = it
        }
    }

    @Synchronized
    fun setServiceEnabled(enabled: Boolean) {
        if (isServiceEnabled() == enabled) {
            return
        }
        serviceEnabledCache = enabled
        prefs.edit().putBoolean(KEY_SERVICE_ENABLED, enabled).apply()
    }

    @Synchronized
    fun getAllChannelConfigs(): List<ChannelConfig> {
        channelConfigsCache?.let { return it }
        val stored = mutableMapOf<Pair<SimSlot, ChannelType>, ChannelConfig>()
        var migratedFromLegacy = false

        val rawV2 = prefs.getString(KEY_CHANNELS_V2_JSON, null)
        if (!rawV2.isNullOrBlank()) {
            runCatching {
                val root = JSONObject(rawV2)
                SimSlot.entries.forEach { slot ->
                    val array = root.optJSONArray(slot.key) ?: return@forEach
                    parseChannelArray(array, slot, stored)
                }
            }
        }

        if (stored.isEmpty()) {
            // 旧版本只有一套渠道配置：迁移时同时复制到卡1和卡2，保持升级前的转发行为。
            val rawLegacy = prefs.getString(KEY_CHANNELS_JSON, null)
            if (!rawLegacy.isNullOrBlank()) {
                runCatching {
                    val legacyStored = mutableMapOf<Pair<SimSlot, ChannelType>, ChannelConfig>()
                    parseChannelArray(JSONArray(rawLegacy), SimSlot.SIM1, legacyStored)
                    SimSlot.entries.forEach { slot ->
                        legacyStored.forEach { (key, config) ->
                            stored[slot to key.second] = config.copy(simSlot = slot)
                        }
                    }
                    migratedFromLegacy = legacyStored.isNotEmpty()
                }
            }
        }

        val configs = SimSlot.entries.flatMap { slot ->
            ChannelType.entries.map { type ->
                stored[slot to type]
                    ?: ChannelConfigs.defaultConfig(type).copy(simSlot = slot)
            }
        }.map { it.normalized() }

        if (migratedFromLegacy) {
            prefs.edit().putString(KEY_CHANNELS_V2_JSON, serializeChannels(configs)).apply()
        }
        return configs.also {
            channelConfigsCache = it
        }
    }

    @Synchronized
    fun getChannelConfigs(slot: SimSlot): List<ChannelConfig> {
        return getAllChannelConfigs().filter { it.simSlot == slot }
    }

    private fun parseChannelArray(
        array: JSONArray,
        defaultSlot: SimSlot,
        target: MutableMap<Pair<SimSlot, ChannelType>, ChannelConfig>,
    ) {
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val type = ChannelType.fromKey(item.optString(JSON_KEY_TYPE)) ?: continue
            val slot = SimSlot.fromKey(item.optString(JSON_KEY_SIM_SLOT)) ?: defaultSlot
            target[slot to type] = ChannelConfig(
                type = type,
                simSlot = slot,
                enabled = item.optBoolean(JSON_KEY_ENABLED, false),
                webhookUrl = item.optString(JSON_KEY_WEBHOOK_URL),
                secret = item.optString(JSON_KEY_SECRET),
                note = item.optString(JSON_KEY_NOTE),
                forwardTemplate = item.optString(JSON_KEY_FORWARD_TEMPLATE),
                smtpHost = item.optString(JSON_KEY_SMTP_HOST),
                smtpPort = item.optString(JSON_KEY_SMTP_PORT),
                smtpUsername = item.optString(JSON_KEY_SMTP_USERNAME),
                smtpPassword = item.optString(JSON_KEY_SMTP_PASSWORD),
                senderEmail = item.optString(JSON_KEY_SENDER_EMAIL),
                senderDisplayName = item.optString(JSON_KEY_SENDER_DISPLAY_NAME),
                recipientEmail = item.optString(JSON_KEY_RECIPIENT_EMAIL),
                useTls = item.optBoolean(JSON_KEY_USE_TLS, ChannelConfigs.DEFAULT_EMAIL_USE_TLS),
            )
        }
    }

    @Synchronized
    fun saveForwardTemplate(slot: SimSlot, template: String) {
        val value = template.trim()
        persistChannels(getAllChannelConfigs().map { config ->
            if (config.simSlot == slot) config.copy(forwardTemplate = value) else config
        })
    }

    @Synchronized
    fun saveChannelConfig(config: ChannelConfig) {
        val configs = getAllChannelConfigs()
        val current = configs.first { it.simSlot == config.simSlot && it.type == config.type }
        // 渠道的保存、测试和开关操作都保留已保存的模板。
        val normalized = config.copy(forwardTemplate = current.forwardTemplate).normalized()
        if (current == normalized) return
        persistChannels(configs.map { if (it == current) normalized else it })
    }

    @Synchronized
    fun getEnabledChannels(slot: SimSlot): List<ChannelConfig> {
        return getChannelConfigs(slot).filter { it.enabled && it.isReadyForDispatch() }
    }

    @Synchronized
    fun getEnabledChannelsForPayload(slot: SimSlot?): List<ChannelConfig> {
        if (slot != null) {
            return getEnabledChannels(slot)
        }
        // 未接来电等拿不到卡槽信息的事件：发往所有卡上已启用的渠道，完全相同的渠道配置只发一次。
        return SimSlot.entries
            .flatMap { getEnabledChannels(it) }
            .distinctBy { it.copy(simSlot = SimSlot.SIM1) }
    }

    @Synchronized
    fun hasAnyEnabledChannel(): Boolean {
        return SimSlot.entries.any { getEnabledChannels(it).isNotEmpty() }
    }

    @Synchronized
    fun getStats(): Stats {
        statsCache?.let { return it }
        val raw = prefs.getString(KEY_STATS_JSON, null) ?: return Stats().also { statsCache = it }
        return runCatching {
            val json = JSONObject(raw)
            val channelSuccessCounts = buildMap {
                val channelSuccessJson = json.optJSONObject(JSON_KEY_CHANNEL_SUCCESS_COUNTS)
                if (channelSuccessJson != null) {
                    channelSuccessJson.keys().forEach { key ->
                        val ref = ChannelRef.fromKey(key) ?: return@forEach
                        val count = channelSuccessJson.optInt(key, 0)
                        if (count > 0) {
                            put(ref, count)
                        }
                    }
                }
            }
            Stats(
                receivedCount = json.optInt(JSON_KEY_RECEIVED_COUNT, 0),
                channelSuccessCounts = channelSuccessCounts,
                failureCount = json.optInt(JSON_KEY_FAILURE_COUNT, 0),
                lastReceivedAt = json.optLong(JSON_KEY_LAST_RECEIVED_AT, 0L),
                lastDispatchAt = json.optLong(JSON_KEY_LAST_DISPATCH_AT, 0L),
            )
        }.getOrDefault(Stats()).also {
            statsCache = it
        }
    }

    @Synchronized
    fun recordIncomingPayload(payload: ForwardPayload, targets: List<ChannelRef>): String {
        val id = ForwardLogRecord.newId()
        val currentStats = getStats()
        val updatedStats = currentStats.copy(
            receivedCount = currentStats.receivedCount + 1,
            lastReceivedAt = payload.receivedAt,
        )
        val updatedLogs = getRecentForwardLogs().toMutableList().apply {
            add(
                0,
                ForwardLogRecord(
                    id = id,
                    deliveries = targets.map { Delivery(it) },
                    timestamp = payload.receivedAt,
                    type = payload.type,
                    sender = payload.sender,
                    body = payload.body,
                    simSlot = payload.simSlot,
                ),
            )
        }.take(MAX_FORWARD_LOG_RECORDS)
        persistStatsAndForwardLogs(updatedStats, updatedLogs)
        return id
    }

    @Synchronized
    fun recordDelivery(id: String, result: Delivery) {
        val logs = getRecentForwardLogs()
        val entry = logs.firstOrNull { it.id == id }
        // Clearing history while sending must not restore removed messages.
        if (entry != null && entry.deliveries.none { it.channel == result.channel && it.completedAt == 0L }) return
        val current = getStats()
        val stats = current.copy(
            lastDispatchAt = result.completedAt,
            failureCount = current.failureCount + if (result.error.isEmpty()) 0 else 1,
            channelSuccessCounts = current.channelSuccessCounts.toMutableMap().apply {
                if (result.error.isEmpty()) this[result.channel] = (this[result.channel] ?: 0) + 1
            },
        )
        persistStatsAndForwardLogs(stats, logs.map { log ->
            if (log.id != id) log else log.copy(deliveries = log.deliveries.map {
                if (it.channel == result.channel) result else it
            })
        })
    }

    @Synchronized
    fun clearHistory() {
        recentForwardLogsCache = emptyList()
        recentFailuresCache = emptyList()
        prefs.edit().remove(KEY_FORWARD_LOGS_JSON).remove(KEY_FAILURES_JSON).apply()
    }

    @Synchronized
    fun getRecentFailures(): List<FailureRecord> {
        recentFailuresCache?.let { return it }
        val raw = prefs.getString(KEY_FAILURES_JSON, null) ?: return emptyList<FailureRecord>().also {
            recentFailuresCache = it
        }
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val type = ChannelType.fromKey(item.optString(JSON_KEY_TYPE)) ?: continue
                    val slot = SimSlot.fromKey(item.optString(JSON_KEY_SIM_SLOT)) ?: SimSlot.SIM1
                    add(
                        FailureRecord(
                            timestamp = item.optLong(JSON_KEY_TIMESTAMP, 0L),
                            channelRef = ChannelRef(simSlot = slot, type = type),
                            summary = item.optString(JSON_KEY_SUMMARY),
                            reason = item.optString(JSON_KEY_REASON),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList()).also {
            recentFailuresCache = it
        }
    }

    @Synchronized
    fun getRecentForwardLogs(): List<ForwardLogRecord> {
        recentForwardLogsCache?.let { return it }
        val raw = prefs.getString(KEY_FORWARD_LOGS_JSON, null) ?: return emptyList<ForwardLogRecord>().also {
            recentForwardLogsCache = it
        }
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    add(
                        ForwardLogRecord(
                            timestamp = item.optLong(JSON_KEY_TIMESTAMP, 0L),
                            id = item.optString("id"),
                            deliveries = buildList results@{
                                val results = item.optJSONArray("deliveries") ?: return@results
                                for (i in 0 until results.length()) {
                                    val row = results.optJSONObject(i) ?: continue
                                    val ref = ChannelRef.fromKey(row.optString("channel")) ?: continue
                                    add(Delivery(ref, row.optLong("completedAt"), row.optString("error")))
                                }
                            },
                            type = ForwardRecordType.fromKey(item.optString(JSON_KEY_RECORD_TYPE))
                                ?: ForwardRecordType.SMS,
                            sender = item.optString(JSON_KEY_SENDER),
                            body = item.optString(JSON_KEY_BODY),
                            simSlot = SimSlot.fromKey(item.optString(JSON_KEY_SIM_SLOT)),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList()).also {
            recentForwardLogsCache = it
        }
    }

    @Synchronized
    fun markForwardSeen(fingerprint: String): Boolean {
        val items = readFingerprints()
        if (items.contains(fingerprint)) {
            return false
        }

        items.add(0, fingerprint)
        while (items.size > MAX_FORWARD_FINGERPRINTS) {
            items.removeLast()
        }
        prefs.edit().putString(KEY_RECENT_FORWARD_JSON, JSONArray(items).toString()).apply()
        return true
    }

    private fun readFingerprints(): MutableList<String> {
        recentFingerprintsCache?.let { return it }
        val shouldMigrateLegacyKey = !prefs.contains(KEY_RECENT_FORWARD_JSON) && prefs.contains(KEY_RECENT_SMS_JSON)
        val raw = prefs.getString(KEY_RECENT_FORWARD_JSON, null)
            ?: prefs.getString(KEY_RECENT_SMS_JSON, null)
            ?: return mutableListOf<String>().also { recentFingerprintsCache = it }
        val fingerprints = runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    array.optString(index)
                        .trim()
                        .takeIf { it.isNotBlank() }
                        ?.let(::add)
                }
            }.toMutableList()
        }.getOrDefault(mutableListOf()).also {
            while (it.size > MAX_FORWARD_FINGERPRINTS) {
                it.removeLast()
            }
        }
        if (shouldMigrateLegacyKey) {
            prefs.edit()
                .putString(KEY_RECENT_FORWARD_JSON, JSONArray(fingerprints).toString())
                .remove(KEY_RECENT_SMS_JSON)
                .apply()
        }
        return fingerprints.also {
            recentFingerprintsCache = it
        }
    }

    private fun persistChannels(configs: List<ChannelConfig>) {
        channelConfigsCache = configs
        prefs.edit().putString(KEY_CHANNELS_V2_JSON, serializeChannels(configs)).apply()
    }

    private fun persistStatsAndForwardLogs(stats: Stats, logs: List<ForwardLogRecord>) {
        statsCache = stats
        recentForwardLogsCache = logs
        prefs.edit()
            .putString(KEY_STATS_JSON, serializeStats(stats))
            .putString(KEY_FORWARD_LOGS_JSON, serializeForwardLogs(logs))
            .apply()
    }

    private fun serializeChannels(configs: List<ChannelConfig>): String {
        val root = JSONObject()
        SimSlot.entries.forEach { slot ->
            val array = JSONArray()
            configs.filter { it.simSlot == slot }.forEach { config ->
                array.put(
                    JSONObject()
                        .put(JSON_KEY_TYPE, config.type.key)
                        .put(JSON_KEY_SIM_SLOT, config.simSlot.key)
                        .put(JSON_KEY_ENABLED, config.enabled)
                        .put(JSON_KEY_WEBHOOK_URL, config.webhookUrl)
                        .put(JSON_KEY_SECRET, config.secret)
                        .put(JSON_KEY_NOTE, config.note)
                        .put(JSON_KEY_FORWARD_TEMPLATE, config.forwardTemplate)
                        .put(JSON_KEY_SMTP_HOST, config.smtpHost)
                        .put(JSON_KEY_SMTP_PORT, config.smtpPort)
                        .put(JSON_KEY_SMTP_USERNAME, config.smtpUsername)
                        .put(JSON_KEY_SMTP_PASSWORD, config.smtpPassword)
                        .put(JSON_KEY_SENDER_EMAIL, config.senderEmail)
                        .put(JSON_KEY_SENDER_DISPLAY_NAME, config.senderDisplayName)
                        .put(JSON_KEY_RECIPIENT_EMAIL, config.recipientEmail)
                        .put(JSON_KEY_USE_TLS, config.useTls),
                )
            }
            root.put(slot.key, array)
        }
        return root.toString()
    }

    private fun serializeStats(stats: Stats): String {
        val channelSuccessCounts = JSONObject().apply {
            stats.channelSuccessCounts.forEach { (ref, count) ->
                if (count > 0) {
                    put(ref.key, count)
                }
            }
        }
        return JSONObject()
            .put(JSON_KEY_RECEIVED_COUNT, stats.receivedCount)
            .put(JSON_KEY_CHANNEL_SUCCESS_COUNTS, channelSuccessCounts)
            .put(JSON_KEY_FAILURE_COUNT, stats.failureCount)
            .put(JSON_KEY_LAST_RECEIVED_AT, stats.lastReceivedAt)
            .put(JSON_KEY_LAST_DISPATCH_AT, stats.lastDispatchAt)
            .toString()
    }

    private fun serializeForwardLogs(logs: List<ForwardLogRecord>): String {
        val array = JSONArray()
        logs.forEach { record ->
            array.put(
                JSONObject()
                    .put(JSON_KEY_TIMESTAMP, record.timestamp)
                    .put("id", record.id)
                    .put("deliveries", JSONArray().apply {
                        record.deliveries.forEach {
                            put(JSONObject().put("channel", it.channel.key)
                                .put("completedAt", it.completedAt).put("error", it.error))
                        }
                    })
                    .put(JSON_KEY_RECORD_TYPE, record.type.key)
                    .put(JSON_KEY_SENDER, record.sender)
                    .put(JSON_KEY_BODY, record.body)
                    .put(JSON_KEY_SIM_SLOT, record.simSlot?.key.orEmpty()),
            )
        }
        return array.toString()
    }

    companion object {
        @Volatile
        private var instance: AppRepository? = null

        fun getInstance(context: Context): AppRepository {
            return instance ?: synchronized(this) {
                instance ?: AppRepository(context).also { instance = it }
            }
        }

        private const val PREFS_NAME = "sms_forwarder_store"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_CHANNELS_JSON = "channels_json"
        private const val KEY_CHANNELS_V2_JSON = "channels_v2_json"
        private const val KEY_STATS_JSON = "stats_json"
        private const val KEY_FAILURES_JSON = "failures_json"
        private const val KEY_FORWARD_LOGS_JSON = "forward_logs_json"
        private const val KEY_RECENT_FORWARD_JSON = "recent_forward_json"
        private const val KEY_RECENT_SMS_JSON = "recent_sms_json"

        private const val JSON_KEY_TYPE = "type"
        private const val JSON_KEY_SIM_SLOT = "simSlot"
        private const val JSON_KEY_RECORD_TYPE = "recordType"
        private const val JSON_KEY_ENABLED = "enabled"
        private const val JSON_KEY_WEBHOOK_URL = "webhookUrl"
        private const val JSON_KEY_SECRET = "secret"
        private const val JSON_KEY_NOTE = "note"
        private const val JSON_KEY_FORWARD_TEMPLATE = "forwardTemplate"
        private const val JSON_KEY_SMTP_HOST = "smtpHost"
        private const val JSON_KEY_SMTP_PORT = "smtpPort"
        private const val JSON_KEY_SMTP_USERNAME = "smtpUsername"
        private const val JSON_KEY_SMTP_PASSWORD = "smtpPassword"
        private const val JSON_KEY_SENDER_EMAIL = "senderEmail"
        private const val JSON_KEY_SENDER_DISPLAY_NAME = "senderDisplayName"
        private const val JSON_KEY_RECIPIENT_EMAIL = "recipientEmail"
        private const val JSON_KEY_USE_TLS = "useTls"
        private const val JSON_KEY_RECEIVED_COUNT = "receivedCount"
        private const val JSON_KEY_CHANNEL_SUCCESS_COUNTS = "channelSuccessCounts"
        private const val JSON_KEY_FAILURE_COUNT = "failureCount"
        private const val JSON_KEY_LAST_RECEIVED_AT = "lastReceivedAt"
        private const val JSON_KEY_LAST_DISPATCH_AT = "lastDispatchAt"
        private const val JSON_KEY_TIMESTAMP = "timestamp"
        private const val JSON_KEY_SUMMARY = "summary"
        private const val JSON_KEY_REASON = "reason"
        private const val JSON_KEY_SENDER = "sender"
        private const val JSON_KEY_BODY = "body"

        const val MAX_FORWARD_LOG_RECORDS = 100
        // 记住更多已处理的指纹，避免开机重放的历史消息因为指纹被挤掉而重新转发。
        private const val MAX_FORWARD_FINGERPRINTS = 200
    }
}
