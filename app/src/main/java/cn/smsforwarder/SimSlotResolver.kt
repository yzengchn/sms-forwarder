package cn.smsforwarder

import android.content.Intent
import android.os.Build
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import android.util.Log

/**
 * 识别一条短信来自哪张卡。
 *
 * 优先读取短信广播里的 slot 类 extra（多数双卡机型都会带，0 = 卡1，1 = 卡2），
 * 读不到时再用短信的 subscriptionId 向 SubscriptionManager 反查槽位
 * （这一步在部分系统上需要 READ_PHONE_STATE 权限）。
 * 都拿不到时返回 null，由调用方按“未知卡”兜底。
 */
object SimSlotResolver {
    private const val TAG = "SimSlotResolver"

    private val SLOT_EXTRA_KEYS = listOf("slot", "phone", "simSlot")

    fun resolve(intent: Intent, subscriptionId: Int): SimSlot? {
        SLOT_EXTRA_KEYS.forEach { key ->
            if (intent.hasExtra(key)) {
                SimSlot.fromIndex(intent.getIntExtra(key, -1))?.let { return it }
            }
        }

        val subId = listOf(subscriptionId, intent.getIntExtra(EXTRA_SUBSCRIPTION, -1))
            .firstOrNull { it >= 0 }
            ?: return null
        return resolveBySubscriptionId(subId)
    }

    /**
     * SmsMessage#getSubscriptionId 不是公开 SDK 方法，不同 ROM 上可能缺失，因此用反射读取。
     */
    fun subscriptionIdOf(message: SmsMessage): Int {
        return runCatching {
            val method = SmsMessage::class.java.getMethod("getSubscriptionId")
            (method.invoke(message) as? Int) ?: -1
        }.getOrDefault(-1)
    }

    private fun resolveBySubscriptionId(subscriptionId: Int): SimSlot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return null
        }
        return runCatching {
            SimSlot.fromIndex(SubscriptionManager.getSlotIndex(subscriptionId))
        }.onFailure { error ->
            Log.d(TAG, "Resolve slot by subscriptionId=$subscriptionId failed: ${error.message}")
        }.getOrNull()
    }

    private const val EXTRA_SUBSCRIPTION = "subscription"
}
