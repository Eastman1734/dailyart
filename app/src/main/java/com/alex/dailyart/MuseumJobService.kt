package com.alex.dailyart

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Фоновая загрузка картины дня. Система сама ждёт появления сети и повторяет при неудаче
 * (экспоненциальный backoff от 15 минут), поэтому ручных ретраев не нужно.
 */
class MuseumJobService : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            val ok = try {
                MuseumRepo.ensureToday(applicationContext)
            } catch (e: Exception) {
                false
            }
            if (ok) ArtWidgetProvider.refreshAll(applicationContext)
            jobFinished(params, !ok)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        const val JOB_ID = 4201

        fun schedule(context: Context) {
            if (MuseumRepo.hasToday(context)) return
            val js = context.getSystemService(JobScheduler::class.java)
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, MuseumJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(15 * 60 * 1000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            js.schedule(info)
        }

        fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        }
    }
}
