package com.alex.dailyart

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Фоновое пополнение галереи — только по неоплачиваемой сети (Wi-Fi).
 * Система сама ждёт Wi-Fi и повторяет при неудаче (экспоненциальный backoff от 15 минут).
 */
class MuseumJobService : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            val ok = try {
                MuseumRepo.ensureToday(applicationContext) {
                    ArtWidgetProvider.refreshAll(applicationContext)
                }
            } catch (e: Exception) {
                false
            }
            // виджет обновляем всегда: даже частично собранная галерея лучше старой
            ArtWidgetProvider.refreshAll(applicationContext)
            jobFinished(params, !ok)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        const val JOB_ID = 4201

        fun schedule(context: Context) {
            if (MuseumRepo.hasToday(context)) return
            val js = context.getSystemService(JobScheduler::class.java)!!
            val pending = js.getPendingJob(JOB_ID)
            if (pending != null && pending.networkType == JobInfo.NETWORK_TYPE_UNMETERED) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, MuseumJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setBackoffCriteria(15 * 60 * 1000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            js.schedule(info)
        }

        fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java)!!.cancel(JOB_ID)
        }
    }
}
