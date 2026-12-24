package com.example.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

object GeoAssetsAutoUpdater {
    const val PREFS_NAME = "trustroute_prefs"
    const val PREF_AUTO_UPDATE_GEO = "auto_update_geo_assets"
    const val PREF_LAST_GEO_AUTO_ATTEMPT = "last_geo_auto_update_attempt_ms"
    const val GEO_UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L
    const val GEO_RETRY_COOLDOWN_MS = 60L * 60L * 1000L

    private val isRunning = AtomicBoolean(false)
    private val _updatedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val updatedEvents: SharedFlow<Unit> = _updatedEvents.asSharedFlow()

    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_AUTO_UPDATE_GEO, false)
    }

    /**
     * Checks whether any loaded HTTP/HTTPS Geo database is older than 24 hours and downloads it.
     * Locally imported (`local://`) files are never overwritten.
     * Returns true if at least one asset was updated.
     */
    suspend fun updateDueAssets(
        context: Context,
        ignoreCooldown: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_AUTO_UPDATE_GEO, false)) return@withContext false
        if (!isRunning.compareAndSet(false, true)) return@withContext false

        try {
            val now = System.currentTimeMillis()
            val lastAttempt = prefs.getLong(PREF_LAST_GEO_AUTO_ATTEMPT, 0L)
            if (!ignoreCooldown && lastAttempt > 0L && now - lastAttempt < GEO_RETRY_COOLDOWN_MS) {
                return@withContext false
            }

            val metaDao = AppDatabase.getInstance(appContext).geoAssetMetaDao()
            val metas = metaDao.getAll().associateBy { it.assetType }
            val dueTargets = buildList {
                for (type in listOf(GeoAssetType.GEOSITE, GeoAssetType.GEOIP)) {
                    val meta = metas[type.key] ?: continue
                    if (!isHttpUrl(meta.sourceUrl)) continue
                    if (isDue(meta.updatedAtMs, now)) {
                        add(Triple(type, meta.sourceUrl, meta.sourceLabel))
                    }
                }
            }
            if (dueTargets.isEmpty()) return@withContext false

            prefs.edit().putLong(PREF_LAST_GEO_AUTO_ATTEMPT, now).apply()

            val repo = GeoAssetRepository(appContext, metaDao)
            var updatedAny = false
            for ((type, url, label) in dueTargets) {
                val res = repo.downloadAsset(type, url, label) { _, _, _ -> }
                if (res.isSuccess) {
                    updatedAny = true
                }
            }

            if (updatedAny) {
                _updatedEvents.tryEmit(Unit)
            }
            updatedAny
        } finally {
            isRunning.set(false)
        }
    }

    internal fun isDue(updatedAtMs: Long, nowMs: Long): Boolean {
        return nowMs - updatedAtMs >= GEO_UPDATE_INTERVAL_MS
    }

    internal fun isHttpUrl(url: String): Boolean {
        return url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)
    }
}

object GeoAssetsUpdateScheduler {
    const val JOB_ID = 4201

    fun syncSchedule(context: Context, enabled: Boolean) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return
        if (!enabled) {
            scheduler.cancel(JOB_ID)
            return
        }
        val alreadyScheduled = scheduler.getPendingJob(JOB_ID) != null
        if (alreadyScheduled) return

        val component = ComponentName(context.packageName, GeoAssetsUpdateJobService::class.java.name)
        val jobInfo = JobInfo.Builder(JOB_ID, component)
            .setPeriodic(GeoAssetsAutoUpdater.GEO_UPDATE_INTERVAL_MS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build()
        runCatching { scheduler.schedule(jobInfo) }
    }
}

class GeoAssetsUpdateJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isStopped = AtomicBoolean(false)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        if (!GeoAssetsAutoUpdater.isEnabled(applicationContext)) {
            GeoAssetsUpdateScheduler.syncSchedule(applicationContext, false)
            return false
        }
        isStopped.set(false)
        activeJob?.cancel()
        activeJob = serviceScope.launch {
            var shouldReschedule = false
            try {
                GeoAssetsAutoUpdater.updateDueAssets(applicationContext, ignoreCooldown = true)
            } catch (e: CancellationException) {
                shouldReschedule = true
                throw e
            } catch (_: Exception) {
                shouldReschedule = false
            } finally {
                if (!isStopped.get()) {
                    jobFinished(params, shouldReschedule)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        isStopped.set(true)
        activeJob?.cancel()
        activeJob = null
        return true
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
