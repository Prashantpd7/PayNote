package dev.quickupi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import java.util.concurrent.Executors

internal val expenseWorker = Executors.newSingleThreadExecutor()
internal fun friendly(e: Throwable) = if (e is java.io.IOException) "Could not reach Notion. Your payment is saved. Retry when online." else e.message ?: "Could not update Notion."

internal fun updateExpenses(context: Context, ids: List<Long>, api: NotionSync = NotionSync(context)): String {
    check(api.connected) { "Connect your expense table first." }
    val schema = api.refresh()
    var count = 0
    val waiting = mutableListOf<String>()
    Payments(context).use { db ->
        for (id in ids.distinct()) {
            try {
                if (api.update(db,id,schema)) count++
            } catch (e: Exception) {
                waiting.add(friendly(e))
            }
            if (ids.size > 1) Thread.sleep(350)
        }
    }
    return if (waiting.isEmpty()) "$count updated" else "$count updated, ${waiting.size} waiting — ${waiting.distinct().joinToString("\n")}"
}

internal fun expenseNotification(context: Context, id: Long, result: String? = null) {
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.createNotificationChannel(NotificationChannel("expenses","Payment updates",NotificationManager.IMPORTANCE_DEFAULT))
    val notification = Notification.Builder(context,"expenses").setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle(if (result == null) "Payment successful" else "Notion update")
        .setContentText(result ?: "Update on Notion?").setAutoCancel(true)
    if (result == null) {
        val intent = Intent(context,ExpenseReceiver::class.java).setAction("dev.quickupi.UPDATE.$id").putExtra("id",id)
        notification.addAction(Notification.Action.Builder(null,"Update on Notion",PendingIntent.getBroadcast(context,0,intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
    }
    manager.notify("quickupi-$id",1,notification.build())
}

class ExpenseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra("id",-1)
        if (id <= 0) return
        val extras = PersistableBundle().apply { putLong("id",id) }
        val job = JobInfo.Builder(id.hashCode(),ComponentName(context,ExpenseJob::class.java))
            .setExtras(extras).setOverrideDeadline(0).build()
        (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).schedule(job)
    }
}
class ExpenseJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        expenseWorker.execute {
            val id = params.extras.getLong("id")
            val result = runCatching { updateExpenses(this,listOf(id)) }.getOrElse(::friendly)
            runCatching { expenseNotification(this,id,result) }
            jobFinished(params,false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = true
}
