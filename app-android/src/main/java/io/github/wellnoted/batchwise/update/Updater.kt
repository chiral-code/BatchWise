package io.github.wellnoted.batchwise.update

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.wellnoted.batchwise.MainActivity
import io.github.wellnoted.batchwise.R
import io.github.wellnoted.batchwise.container
import io.github.wellnoted.batchwise.data.AppRelease
import io.github.wellnoted.batchwise.data.Updates
import io.github.wellnoted.batchwise.kitchen.KitchenTimers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/** What the updater is doing right now, for the Updates screen. */
sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus
    data object UpToDate : UpdateStatus
    data object Downloading : UpdateStatus
    data object Installing : UpdateStatus
    data class Failed(val message: String) : UpdateStatus
}

/**
 * Installs what [Updates] finds, through Android's package installer. Android
 * only takes an APK signed with the same key as the app that's installed.
 *
 * On Android 12 and later, an app that installed itself may update itself
 * without asking. The first update, and every one on an older phone, needs a
 * tap on Android's own prompt.
 */
object Updater {
    val status = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)

    /** Whether the app's main screen is showing, kept by [MainActivity]. */
    @Volatile
    var onScreen = false

    fun installedVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    private fun installedCode(context: Context): Long =
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))

    /** Whether the next install can happen without a prompt. */
    fun canInstallQuietly(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName == context.packageName &&
                context.packageManager.canRequestPackageInstalls()
        }.getOrDefault(false)
    }

    /** Whether installing now, which closes the app, would interrupt something: it's on screen, working, or timing. */
    fun busy(context: Context): Boolean {
        val process = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(process)
        return onScreen || process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE ||
            KitchenTimers.board(context).value.timers.isNotEmpty()
    }

    /** Looks for a newer version, for the "Check now" button. */
    fun checkNow(context: Context) {
        status.value = UpdateStatus.Checking
        status.value = runCatching { Updates.check(context.container.store, installedVersion(context)) }
            .fold({ if (it == null) UpdateStatus.UpToDate else UpdateStatus.Idle }, { UpdateStatus.Failed("Couldn't check: ${it.message ?: "no connection"}") })
    }

    /** Downloads [release] and hands it to Android. Failures are reported in [status]. */
    fun install(context: Context, release: AppRelease) {
        runCatching {
            status.value = UpdateStatus.Downloading
            val apk = fetch(context, release)
            status.value = UpdateStatus.Installing
            commit(context, apk)
        }.onFailure { status.value = UpdateStatus.Failed(it.message ?: "The update couldn't be installed.") }
    }

    private fun fetch(context: Context, release: AppRelease): File {
        val apk = Updates.download(release, File(context.cacheDir, "updates"))
        val info = context.packageManager.getPackageArchiveInfo(apk.path, 0)
        check(info != null && info.packageName == context.packageName && PackageInfoCompat.getLongVersionCode(info) > installedCode(context)) {
            "The download isn't a newer BatchWise, so it wasn't installed."
        }
        return apk
    }

    private fun commit(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        // Sessions left over from a prompt nobody answered.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(apk.length())
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("BatchWise.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                // Android fills the result into this intent, so it has to be mutable. It names our own receiver only.
                val result = PendingIntent.getBroadcast(
                    context, id, Intent(context, UpdateReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
                )
                session.commit(result.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    /**
     * The daily pass: check, then install quietly when Android allows it and
     * nobody is using the app. Otherwise say once that a version is ready.
     * Returns true when it's only waiting for the app to be free.
     */
    fun automaticPass(context: Context): Boolean {
        val store = context.container.store
        if (!Updates.automatic(store)) return false
        val release = Updates.check(store, installedVersion(context)) ?: return false
        if (!canInstallQuietly(context)) {
            announce(context, release)
            return false
        }
        // The APK is large: on mobile data, leave it to the person.
        if (context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered) {
            announce(context, release)
            return false
        }
        val apk = fetch(context, release)
        if (busy(context)) return true
        commit(context, apk)
        return false
    }

    /** A phone notification that [release] is ready, once for each version. Tapping it opens the notifications panel. */
    fun announce(context: Context, release: AppRelease) {
        val store = context.container.store
        if (store.meta(META_TOLD) == release.version || !NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).setAction(MainActivity.OPEN_INBOX)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        nm.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_thaw)
                .setContentTitle("BatchWise ${release.version} is ready")
                .setContentText("Tap to update. Your data is kept.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
        store.setMeta(META_TOLD, release.version)
    }

    private const val CHANNEL = "updates"
    private const val NOTIFICATION_ID = 5
    private const val META_TOLD = "update_told"
}

/** Runs [Updater.automaticPass] once a day, and again later when the app was in use. */
class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // A failed check or download waits for tomorrow's pass.
        val waiting = runCatching { Updater.automaticPass(applicationContext) }.getOrDefault(false)
        when {
            !waiting -> Result.success()
            LATER in tags -> Result.retry()
            else -> {
                later(applicationContext)
                Result.success()
            }
        }
    }

    companion object {
        private const val DAILY = "update-check"
        private const val LATER = "update-later"
        private val NETWORK = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.DAYS).setConstraints(NETWORK).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** The daily pass often runs as the app is opened, so the install is tried again once it's been left. */
        private fun later(context: Context) {
            val request = OneTimeWorkRequestBuilder<UpdateWorker>().addTag(LATER).setConstraints(NETWORK)
                .setInitialDelay(15, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(LATER, ExistingWorkPolicy.KEEP, request)
        }
    }
}

/** What Android's package installer says about an update: it wants a tap, or it failed. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.status.value = UpdateStatus.Idle
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                // Android lets only an app on screen open its prompt. Otherwise, say there's an update and wait for a tap.
                if (confirm != null && Updater.onScreen) {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    val pending = goAsync()
                    Thread {
                        runCatching { Updates.available(context.container.store)?.let { Updater.announce(context, it) } }
                        pending.finish()
                    }.start()
                }
            }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Updater.status.value = UpdateStatus.Idle
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> Updater.status.value = UpdateStatus.Failed(
                "Android wouldn't install it over this copy, which may be signed with another key. Back up first, then install the APK from the releases page.",
            )
            else -> Updater.status.value = UpdateStatus.Failed(
                "Android couldn't install the update" + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.let { ": $it" } ?: "."),
            )
        }
    }
}
