package cn.smsforwarder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            return
        }

        val repository = AppRepository.getInstance(context)
        if (!repository.isServiceEnabled()) {
            return
        }

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isEmpty()) {
            return
        }

        val receivedAt = messages.maxOfOrNull { it.timestampMillis } ?: 0L
        // 开机 / 重新插卡时系统可能重放历史短信，这些短信的时间戳早已过期，直接忽略，不转发也不记入统计。
        if (!MessageFreshness.isFresh(receivedAt)) {
            Log.d(
                TAG,
                "Ignore stale SMS from ${messages.firstOrNull()?.originatingAddress.orEmpty()}, timestamp=$receivedAt",
            )
            return
        }

        val subscriptionId = messages.firstNotNullOfOrNull { message ->
            SimSlotResolver.subscriptionIdOf(message).takeIf { it >= 0 }
        } ?: -1
        val simSlot = SimSlotResolver.resolve(intent, subscriptionId)
        Log.d(TAG, "SMS resolved to simSlot=${simSlot?.key ?: "unknown"} (subscriptionId=$subscriptionId)")

        val payload = ForwardPayload(
            type = ForwardRecordType.SMS,
            sender = messages.firstOrNull()?.originatingAddress.orEmpty().ifBlank { "Unknown" },
            body = messages.joinToString(separator = "") { it.messageBody.orEmpty() },
            receivedAt = receivedAt,
            simSlot = simSlot,
        ).normalized()

        if (!repository.markForwardSeen(payload.dedupeFingerprint(source = "sms"))) {
            return
        }

        ForwarderService.enqueuePayload(context.applicationContext, payload)
    }

    companion object {
        private const val TAG = "SmsReceiver"
    }
}
