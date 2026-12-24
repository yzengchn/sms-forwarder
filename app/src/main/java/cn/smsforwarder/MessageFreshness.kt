package cn.smsforwarder

import android.os.SystemClock

/**
 * 判断一条消息（短信 / 未接来电通知）是否还值得转发。
 *
 * 手机开机、重新插卡或系统补发时，部分 ROM 会把历史短信通过
 * `SMS_RECEIVED` 广播重新投递一遍；通知监听在开机后也可能重新收到
 * 旧的未接来电通知。这些消息的 PDU 时间戳都是很久以前的，如果照单全收
 * 就会在开机瞬间把历史消息批量转发出去。
 *
 * 这里用两条规则拦截：
 * 1. 消息时间戳距当前超过 [DEFAULT_MAX_AGE_MILLIS] → 视为过期消息；
 * 2. 消息时间戳早于本次开机时间（留 [BOOT_SKEW_GRACE_MILLIS] 容差）→ 视为开机重放的历史消息。
 */
object MessageFreshness {
    /** 超过 5 分钟的消息视为过期，不再转发（开机补发的历史短信远超这个窗口）。 */
    const val DEFAULT_MAX_AGE_MILLIS = 5 * 60 * 1000L

    /** 允许消息时间戳比开机时间早一点点的容差，避免网络时间与设备时间存在小幅偏差时误杀。 */
    const val BOOT_SKEW_GRACE_MILLIS = 60 * 1000L

    /**
     * @param messageTimestamp 消息自带的时间戳（毫秒）
     * @param now 当前时间，便于测试注入
     * @param bootTimeWallClock 本次开机的墙钟时间，便于测试注入
     * @param maxAgeMillis 最大可接受的消息年龄
     */
    fun isFresh(
        messageTimestamp: Long,
        now: Long = System.currentTimeMillis(),
        bootTimeWallClock: Long = currentBootWallTime(),
        maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS,
    ): Boolean {
        if (messageTimestamp <= 0L) return false
        if (now - messageTimestamp > maxAgeMillis) return false
        if (messageTimestamp < bootTimeWallClock - BOOT_SKEW_GRACE_MILLIS) return false
        return true
    }

    /** 本次开机的墙钟时间（当前时间减去已开机时长）。 */
    fun currentBootWallTime(now: Long = System.currentTimeMillis()): Long {
        return now - SystemClock.elapsedRealtime()
    }
}
