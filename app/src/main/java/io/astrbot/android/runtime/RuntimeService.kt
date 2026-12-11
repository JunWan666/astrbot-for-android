package io.astrbot.android.runtime

import io.astrbot.android.localizedSummary
import io.astrbot.android.AppText
import io.astrbot.android.R

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.IBinder
import android.os.PowerManager
import io.astrbot.android.MainActivity
import io.astrbot.android.core.ServiceId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class RuntimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var controller: RuntimeController
    private data class Operation(val action: String, val service: ServiceId?) {
        fun affectsStoppedService(target: ServiceId): Boolean = when (action) {
            "start", "restart", "stop" -> (service ?: ServiceId.ASTRBOT) == target
            "initialize", "reconcile", "backup", "backup-apk", "restore", "export-backup", "share-backup", "apply-backup",
            "apply-update", "rollback", "apply-runtime", "rollback-runtime", "repair-runtime", "repair-environment",
            "update-online", "update-from-dashboard", "desktop-install" -> true
            else -> false
        }
    }
    private val operations = ConcurrentHashMap<Job, Operation>()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        lifecycleEvent("created")
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, AppText.get(R.string.ui_local_services), NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION_ID, notification(AppText.get(R.string.ui_preparing_runtime_tasks)))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "astrbot:runtime")
            .apply { setReferenceCounted(false) }
        scope.launch {
            while (isActive) {
                wakeLock?.acquire(10 * 60 * 1000L)
                delay(9 * 60 * 1000L)
            }
        }
        controller = RuntimeController(this, scope)
        scope.launch {
            val requests = DashboardUpdates(this@RuntimeService)
            runCatching { requests.interruptPrevious() }
            val readiness = RuntimeStore.state.map { state ->
                state.busy to state.platformObservationNonce.takeIf { state.services.getValue(ServiceId.ASTRBOT).desiredRunning }
            }.distinctUntilChanged()
            requests.changes().combine(readiness) { _, state -> state }.collect { (busy, nonce) ->
                if (busy) return@collect
                val task = runCatching { requests.claim(nonce) }.getOrNull() ?: return@collect
                try {
                    command(this@RuntimeService, "update-from-dashboard", updateId = task.id)
                } catch (_: Exception) {
                    runCatching { requests.interrupted(task) }
                }
            }
        }
        BackgroundRecovery.runtimeCreated()
        scope.launch {
            RuntimeStore.state.combine(NetworkConnectivity.observe(applicationContext)) { state, network -> state to network }
                .combine(SshStore.state) { (state, network), ssh -> Triple(state, network, ssh) }
                .combine(CpolarStore.state) { current, _ -> current }
                .combine(TerminalStore.state) { current, _ -> current }
                .combine(UserTaskStore.state) { current, _ -> current }
                .combine(DesktopStore.state) { current, _ -> current }
                .combine(HarnessStore.state) { current, _ -> current }
                .combine(AppText.languageChanged) { current, _ -> current }
                .collectLatest { (state, network, ssh) ->
                val detail = if (state.busy) state.phase else state.services.values
                    .filter { it.id == ServiceId.ASTRBOT || it.desiredRunning }
                    .joinToString(" · ") { "${it.id.label} ${it.localizedSummary()}" }
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification("${network.title} · $detail" +
                    (if (ssh.running) AppText.get(R.string.ui_ssh_running) else "") +
                    (if (CpolarStore.state.value.running) " · cpolar" else "") +
                    (if (HarnessStore.state.value.active) " · DeepSeek Harness" else "") +
                    (if (TerminalStore.state.value.running) " · ${AppText.get(R.string.terminal_running_count, TerminalStore.state.value.runningCount)}" else "") +
                    (if (UserTaskStore.state.value.active) " · ${AppText.get(R.string.tasks_notification, UserTaskStore.state.value.runningCount)}" else "") +
                    (if (DesktopStore.state.value.running) " · ${AppText.get(R.string.desktop_name)}" else "") +
                    (state.storageSpace.warning?.let { " · ${state.storageSpace.pressure.title}" } ?: "")))
            }
        }
        scope.launch {
            TerminalStore.state.map { it.running }.distinctUntilChanged().drop(1).collect { running ->
                if (!running && operations.isEmpty() && !RuntimeStore.state.value.busy && idle()) stopSelf()
            }
        }
        scope.launch {
            UserTaskStore.state.map { it.active }.distinctUntilChanged().drop(1).collect { active ->
                if (!active && operations.isEmpty() && !RuntimeStore.state.value.busy && idle()) stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.getStringExtra("operation") ?: "reconcile"
        val id = intent?.getStringExtra("serviceId")?.let { raw -> ServiceId.entries.firstOrNull { it.name == raw } }
        // A notification or shortcut saved by an older APK must never control another service.
        if (intent?.getStringExtra("serviceId") != null && id == null) {
            if (operations.isEmpty() && idle()) stopSelf(startId)
            return START_NOT_STICKY
        }
        val requestId = RuntimeStore.beginRequest(intent?.getStringExtra("requestId") ?: UUID.randomUUID().toString())
        if (action == "stop") {
            // Persist a user's stop before cancelling queued work or recovering maintenance.
            val edit = getSharedPreferences("manager", Context.MODE_PRIVATE).edit()
            listOf(id ?: ServiceId.ASTRBOT).forEach { edit.putBoolean("desired_${it.name}", false) }
            if (!edit.commit()) {
                RuntimeStore.state.update { it.copy(error = AppText.get(R.string.ui_unable_to_save_stop_preferences)) }
                RuntimeStore.endRequest(requestId)
                if (operations.isEmpty() && idle()) stopSelf(startId)
                return START_STICKY
            }
        }
        val previous = if (action == "stop") operations.entries.filter {
            it.value.affectsStoppedService(id ?: ServiceId.ASTRBOT)
        }.map { it.key } else emptyList()
        previous.forEach { it.cancel() }
        val operation = scope.launch(start = CoroutineStart.LAZY) {
            // Stop cancels lifecycle/maintenance work affecting this service, then waits for
            // its recovery. Independent component downloads and installations stay queued.
            previous.joinAll()
            controller.execute(action, id, intent?.getStringExtra("backupId"), intent?.getStringExtra("sourceUri"), intent?.getStringExtra("updateId"),
                intent?.getIntExtra("backupLimitCount", 0) ?: 0, intent?.getIntExtra("backupLimitMiB", 0) ?: 0,
                intent?.getIntExtra("sshPort", 8022) ?: 8022, intent?.getBooleanExtra("sshLan", false) ?: false, intent?.getStringExtra("sshPassword"),
                intent?.takeIf { it.hasExtra("terminalSessionId") }?.getLongExtra("terminalSessionId", -1),
                intent?.getBooleanExtra("desktopLan", false) ?: false, intent?.getIntExtra("desktopLanPort", 6082) ?: 6082,
                intent?.getIntExtra("backupSelectionMask", 1) ?: 1, intent?.getStringExtra("logCategory"),
                intent?.getStringExtra("taskId"), intent?.getStringExtra("taskName"), intent?.getStringExtra("taskDirectory"), intent?.getStringExtra("taskCommand"))
            intent?.removeExtra("sshPassword")
            intent?.removeExtra("taskCommand")
            RuntimeStore.state.update { it.copy(completedOperation = requestId) }
            if (idle() && RuntimeStore.state.value.pendingRequests.size <= 1) stopSelf(startId)
        }
        operations[operation] = Operation(action, id)
        operation.invokeOnCompletion {
            operations.remove(operation)
            if (action == "update-from-dashboard") runCatching {
                val requests = DashboardUpdates(this)
                requests.running(intent?.getStringExtra("updateId"))?.let(requests::interrupted)
            }
            intent?.removeExtra("sshPassword")
            intent?.removeExtra("taskCommand")
            RuntimeStore.endRequest(requestId)
        }
        operation.start()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun idle() = RuntimeStore.state.value.services.values.none { it.desiredRunning } &&
        !SshStore.state.value.running && !CpolarStore.state.value.running && !TerminalStore.state.value.running &&
        !DesktopStore.state.value.running && !HarnessStore.state.value.active && !UserTaskStore.state.value.active

    override fun onDestroy() {
        lifecycleEvent("destroyed")
        val closingOperations = operations.keys.toList()
        closingOperations.forEach { it.cancel() }
        scope.launch {
            try { closingOperations.joinAll(); controller.close() }
            finally {
                wakeLock?.let { if (it.isHeld) it.release() }
                scope.cancel()
            }
        }
        super.onDestroy()
    }

    private fun lifecycleEvent(event: String) {
        runCatching { RuntimeStore.log(this, LogCategory.MANAGER).append(
            "${java.time.Instant.now()} runtime-service $event appPid=${android.os.Process.myPid()}") }
    }

    private fun notification(detail: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, RuntimeService::class.java).putExtra("operation", "stop").putExtra("serviceId", ServiceId.ASTRBOT.name),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopSsh = PendingIntent.getService(this, 2, Intent(this, RuntimeService::class.java).putExtra("operation", "ssh-stop"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopCpolar = PendingIntent.getService(this, 3, Intent(this, RuntimeService::class.java).putExtra("operation", "cpolar-stop"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopTerminal = PendingIntent.getService(this, 4, Intent(this, RuntimeService::class.java).putExtra("operation", "terminal-stop-all"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopDesktop = PendingIntent.getService(this, 5, Intent(this, RuntimeService::class.java).putExtra("operation", "desktop-stop"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopTasks = PendingIntent.getService(this, 6, Intent(this, RuntimeService::class.java).putExtra("operation", "task-stop-all"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setColor(Color.rgb(56, 103, 255))
            .setContentTitle(AppText.get(R.string.ui_astrbot_manager)).setContentText(detail).setContentIntent(open)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setOngoing(true)
            .apply {
                if (RuntimeStore.state.value.services.getValue(ServiceId.ASTRBOT).desiredRunning)
                    addAction(Notification.Action.Builder(null, AppText.get(R.string.platform_stop_astrbot), stop).build())
                if (DesktopStore.state.value.running) addAction(Notification.Action.Builder(null, AppText.get(R.string.desktop_stop), stopDesktop).build())
                if (TerminalStore.state.value.running) addAction(Notification.Action.Builder(null, AppText.get(R.string.terminal_end_all), stopTerminal).build())
                if (UserTaskStore.state.value.active) addAction(Notification.Action.Builder(null, AppText.get(R.string.tasks_stop_all), stopTasks).build())
                if (SshStore.state.value.running) addAction(Notification.Action.Builder(null, AppText.get(R.string.ui_stop_ssh), stopSsh).build())
                if (CpolarStore.state.value.running) addAction(Notification.Action.Builder(null, AppText.get(R.string.cpolar_stop), stopCpolar).build())
            }.build()
    }

    companion object {
        private const val CHANNEL = "local-runtime"
        private const val NOTIFICATION_ID = 2001
        fun command(context: Context, operation: String, id: ServiceId? = null, backupId: String? = null, sourceUri: String? = null, updateId: String? = null,
                    backupLimitCount: Int = 0, backupLimitMiB: Int = 0, sshPort: Int = 8022, sshLan: Boolean = false, sshPassword: String? = null,
                    terminalSessionId: Long? = null, desktopLan: Boolean = false, desktopLanPort: Int = 6082, backupSelectionMask: Int = 1, logCategory: String? = null,
                    taskId: String? = null, taskName: String? = null, taskDirectory: String? = null, taskCommand: String? = null): String {
            val requestId = RuntimeStore.beginRequest()
            try { context.startForegroundService(Intent(context, RuntimeService::class.java)
                .putExtra("operation", operation).putExtra("serviceId", id?.name).putExtra("backupId", backupId).putExtra("sourceUri", sourceUri).putExtra("updateId", updateId).putExtra("requestId", requestId)
                .putExtra("backupLimitCount", backupLimitCount).putExtra("backupLimitMiB", backupLimitMiB)
                .putExtra("sshPort", sshPort).putExtra("sshLan", sshLan).putExtra("sshPassword", sshPassword)
                .putExtra("backupSelectionMask", backupSelectionMask).putExtra("logCategory", logCategory)
                .putExtra("desktopLan", desktopLan).putExtra("desktopLanPort", desktopLanPort)
                .putExtra("taskId", taskId).putExtra("taskName", taskName).putExtra("taskDirectory", taskDirectory).putExtra("taskCommand", taskCommand)
                .apply { if (terminalSessionId != null) putExtra("terminalSessionId", terminalSessionId) }) }
            catch (failure: Exception) { RuntimeStore.endRequest(requestId); throw failure }
            return requestId
        }
    }
}
