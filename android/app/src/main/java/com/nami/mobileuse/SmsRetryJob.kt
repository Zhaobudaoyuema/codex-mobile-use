package com.nami.mobileuse

import android.app.job.JobParameters
import android.app.job.JobService

class SmsRetryJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        SmsBridge.retry(applicationContext) { pending -> jobFinished(params, pending) }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean = true
}
