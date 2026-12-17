package dev.quickupi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal val expenseWorker = Executors.newSingleThreadExecutor()
private val activeSyncIds = ConcurrentHashMap.newKeySet<Long>()
private const val AUTO_SYNC_JOB_ID = 4102

internal fun friendly(e: Throwable) =
    if (e is java.io.IOException) "Could not reach Notion. Your payment is saved. Retry when online."
    else e.message ?: "Could not update Notion."

internal fun isRetryableSyncError(e: Throwable): Boolean = e !is MissingExpenseFieldException

internal fun cardSyncMessage(e: Throwable): String = when {
    e is MissingExpenseFieldException -> "${e.fieldName} is not filled."
    e is java.io.IOException || (e is ApiFailure && e.code == 0) -> "Not updated — no internet. Will retry."
    e is ApiFailure && e.code == 429 -> "Waiting to update — Notion is busy. Will retry."
    e is ApiFailure && e.code >= 500 -> "Not updated — Notion unavailable. Will retry."
    e is ApiFailure && e.code in setOf(401, 403, 404) -> "Not updated — check Notion connection."
    else -> e.message ?: "Waiting to update — will retry."
}

internal fun scheduleSyncRetry(context: Context) {
    val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
    val job = JobInfo.Builder(AUTO_SYNC_JOB_ID, ComponentName(context, ExpenseJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setBackoffCriteria(10_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        .build()
    scheduler.schedule(job)
}

internal fun cancelSyncRetry(context: Context) {
    val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
    scheduler.cancel(AUTO_SYNC_JOB_ID)
}

internal fun deletePayment(
    db: Payments,
    api: NotionSync,
    id: Long,
    fromNotion: Boolean,
    fromApp: Boolean
) {
    require(fromNotion || fromApp) { "Choose at least one place to delete this payment from." }
    check(activeSyncIds.add(id)) { "This payment is syncing to Notion. Wait and try again." }
    try {
        if (fromNotion) {
            check(api.connected) { "Connect to Notion before deleting this payment there." }
            api.trash(db, id)
        }
        if (fromApp) db.delete(id)
    } finally {
        activeSyncIds.remove(id)
    }
}

internal fun updateExpenses(
    context: Context,
    ids: List<Long>,
    api: NotionSync = NotionSync(context),
    scheduleRetry: (Context) -> Unit = ::scheduleSyncRetry
): String {
    check(api.connected) { "Connect your expense table first." }
    val distinctIds = ids.distinct()
    if (distinctIds.isEmpty()) return "0 updated"
    val schema = try {
        api.refresh()
    } catch (e: Exception) {
        val message = cardSyncMessage(e)
        val retryable = isRetryableSyncError(e)
        Payments(context).use { db ->
            for (id in distinctIds) {
                val p = db.get(id) ?: continue
                if (!p.notionRemoved && p.canSync) {
                    db.markSyncIssue(id, message, retryable)
                }
            }
            if (db.waitingIds().isNotEmpty()) scheduleRetry(context)
        }
        throw e
    }
    var count = 0
    val waiting = mutableListOf<String>()
    Payments(context).use { db ->
        for (id in distinctIds) {
            if (!activeSyncIds.add(id)) continue
            try {
                if (api.update(db, id, schema)) count++
            } catch (e: Exception) {
                val message = cardSyncMessage(e)
                val retryable = isRetryableSyncError(e)
                db.markSyncIssue(id, message, retryable)
                waiting.add(message)
            } finally {
                activeSyncIds.remove(id)
            }
            if (distinctIds.size > 1) Thread.sleep(350)
        }
        if (db.waitingIds().isNotEmpty()) scheduleRetry(context) else cancelSyncRetry(context)
    }
    DetectionStore(context).all().filter { it.payment?.notionSynced == true }.forEach { DetectionNotifications.cancel(context,it.id) }
    return if (waiting.isEmpty()) "$count updated" else "$count updated, ${waiting.size} waiting — ${waiting.distinct().joinToString("\n")}"
}

internal fun expenseNotification(context: Context, id: Long, result: String) {
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.createNotificationChannel(NotificationChannel("expenses", "Payment updates", NotificationManager.IMPORTANCE_DEFAULT))
    val notification = Notification.Builder(context, "expenses")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("Notion update")
        .setContentText(result)
        .setAutoCancel(true)
        .build()
    manager.notify("quickupi-$id", 1, notification)
}

class ExpenseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        scheduleSyncRetry(context)
    }
}

class ExpenseJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        expenseWorker.execute {
            var needsReschedule = false
            try {
                val api = NotionSync(this)
                if (api.connected) {
                    val waiting = Payments(this).use { it.waitingIds() }
                    if (waiting.isNotEmpty()) {
                        runCatching { updateExpenses(this, waiting, api) }
                    }
                    needsReschedule = Payments(this).use { it.waitingIds().isNotEmpty() }
                }
            } finally {
                jobFinished(params, needsReschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
