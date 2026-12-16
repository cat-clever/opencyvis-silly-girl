package ai.sillygirl.backend

import android.app.ActivityManager
import android.app.TaskStackListener
import android.os.SystemClock
import android.util.Log
import android.view.Display
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Watches ActivityTaskManager task events while a Virtual Display (VD) is active
 * and automatically hands an app back to the host screen (Display 0) when the user
 * opens that same app on the host screen.
 *
 * Why this is needed on Android:
 * When an app already has a running task on a Virtual Display (with its own display
 * group / focus), tapping its icon on the host launcher (or opening it from recents /
 * notifications) often reuses or restarts the existing task *on the VD* instead of
 * showing it on Display 0 — leaving the user stuck on the host home screen. In other
 * cases a second task is brought to front on Display 0 while the real session stays
 * trapped on the VD.
 *
 * This controller runs in the privileged context (shell UID in [PrivilegedService]
 * for standard APK mode, or system UID in-process for system mode) so that
 * `ActivityTaskManager.registerTaskStackListener` succeeds reliably.
 */
class VdHostHandbackController(
    private val findTaskOnVd: (vdDisplayId: Int, packageName: String) -> Int? =
        { vdId, pkg -> DisplayOps.findTaskByPackageOnDisplay(vdId, pkg) },
    private val moveTaskToDefaultDisplay: (taskId: Int) -> Boolean =
        { taskId -> DisplayOps.moveTaskToDisplay(taskId, Display.DEFAULT_DISPLAY) },
    private val registerListener: (Any) -> Boolean =
        { listener -> DisplayOps.registerTaskStackListener(listener) },
    private val unregisterListener: (Any) -> Unit =
        { listener -> DisplayOps.unregisterTaskStackListener(listener) },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val runAsync: ((() -> Unit) -> Unit)? = null
) {
    companion object {
        private const val TAG = "VdHostHandback"
        const val VD_LAUNCH_SUPPRESS_MS = 3500L
        const val VD_MOVE_SUPPRESS_MS = 2500L
        const val VD_INPUT_SUPPRESS_MS = 1800L
        const val HANDBACK_COOLDOWN_MS = 1500L

        private val IGNORED_PACKAGES = setOf(
            "com.android.systemui",
            "android"
        )
    }

    private val lock = Any()
    private var activeVdDisplayId: Int = -1
    private var listener: TaskStackListener? = null
    private var executor: ExecutorService? = null

    private var lastVdLaunchPackage: String? = null
    private var lastVdLaunchUntilMs: Long = 0L
    private var lastVdMoveTaskId: Int = -1
    private var lastVdMoveUntilMs: Long = 0L
    private var lastVdInputUntilMs: Long = 0L
    private val recentHandbacks = mutableMapOf<Int, Long>()

    fun start(vdDisplayId: Int) {
        if (vdDisplayId <= Display.DEFAULT_DISPLAY) return
        stop()
        val taskListener = object : TaskStackListener() {
            override fun onActivityRestartAttempt(
                task: ActivityManager.RunningTaskInfo,
                homeTaskVisible: Boolean,
                clearedTask: Boolean,
                wasVisible: Boolean
            ) {
                val taskId = DisplayOps.readIntField(task, "taskId") ?: return
                val displayId = DisplayOps.readIntField(task, "displayId") ?: -1
                val pkg = DisplayOps.extractTaskPackage(task)
                val isHome = DisplayOps.isHomeTask(task)
                handleActivityRestartAttempt(taskId, displayId, pkg, isHome, homeTaskVisible)
            }

            override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo) {
                val taskId = DisplayOps.readIntField(taskInfo, "taskId") ?: return
                val displayId = DisplayOps.readIntField(taskInfo, "displayId") ?: -1
                val pkg = DisplayOps.extractTaskPackage(taskInfo)
                val isHome = DisplayOps.isHomeTask(taskInfo)
                handleTaskMovedToFront(taskId, displayId, pkg, isHome)
            }
        }

        synchronized(lock) {
            activeVdDisplayId = vdDisplayId
            if (runAsync == null) {
                executor = Executors.newSingleThreadExecutor { r ->
                    Thread(r, "VdHostHandback").apply { isDaemon = true }
                }
            }
        }

        if (registerListener(taskListener)) {
            synchronized(lock) { listener = taskListener }
            Log.i(TAG, "Started host-handback watcher for VD displayId=$vdDisplayId")
        } else {
            Log.w(TAG, "Failed to register TaskStackListener for VD displayId=$vdDisplayId")
        }
    }

    fun stop() {
        val prevListener: TaskStackListener?
        val prevExecutor: ExecutorService?
        synchronized(lock) {
            prevListener = listener
            listener = null
            prevExecutor = executor
            executor = null
            activeVdDisplayId = -1
            lastVdLaunchPackage = null
            lastVdLaunchUntilMs = 0L
            lastVdMoveTaskId = -1
            lastVdMoveUntilMs = 0L
            lastVdInputUntilMs = 0L
            recentHandbacks.clear()
        }
        if (prevListener != null) {
            unregisterListener(prevListener)
            Log.i(TAG, "Stopped host-handback watcher")
        }
        prevExecutor?.shutdownNow()
    }

    /** Record that Silly Girl itself is launching an app (or home) on the VD. */
    fun noteVdLaunch(packageName: String?, durationMs: Long = VD_LAUNCH_SUPPRESS_MS) {
        val until = clock() + durationMs
        synchronized(lock) {
            lastVdLaunchPackage = packageName
            if (until > lastVdLaunchUntilMs) {
                lastVdLaunchUntilMs = until
            }
        }
    }

    /** Record that Silly Girl itself is moving [taskId] onto the VD. */
    fun noteVdTaskMove(taskId: Int, durationMs: Long = VD_MOVE_SUPPRESS_MS) {
        if (taskId <= 0) return
        val until = clock() + durationMs
        synchronized(lock) {
            lastVdMoveTaskId = taskId
            if (until > lastVdMoveUntilMs) {
                lastVdMoveUntilMs = until
            }
        }
    }

    /** Record that Silly Girl (agent, takeover, or web remote) injected input onto the VD. */
    fun noteVdInput(durationMs: Long = VD_INPUT_SUPPRESS_MS) {
        val until = clock() + durationMs
        synchronized(lock) {
            if (until > lastVdInputUntilMs) {
                lastVdInputUntilMs = until
            }
        }
    }

    internal fun handleActivityRestartAttempt(
        taskId: Int,
        displayId: Int,
        packageName: String?,
        isHome: Boolean,
        homeTaskVisible: Boolean
    ): Boolean {
        if (taskId <= 0) return false
        val now = clock()
        val shouldHandback = synchronized(lock) {
            val vdId = activeVdDisplayId
            if (vdId <= Display.DEFAULT_DISPLAY || displayId != vdId) return false
            if (isIgnoredPackage(packageName, isHome)) return false
            if (isSuppressedForLaunchLocked(now, packageName)) return false
            if (isSuppressedForMoveLocked(now, taskId)) return false
            if (!homeTaskVisible && now < lastVdInputUntilMs) return false
            if (!acquireCooldownLocked(taskId, now)) return false
            true
        }
        if (!shouldHandback) return false

        dispatchHandback(taskId, packageName, "activity_restart_attempt(homeVisible=$homeTaskVisible)")
        return true
    }

    internal fun handleTaskMovedToFront(
        taskId: Int,
        displayId: Int,
        packageName: String?,
        isHome: Boolean
    ): Boolean {
        if (taskId <= 0) return false
        val now = clock()

        val vdId: Int
        val mode: Int // 1 = host screen opened pkg, 2 = vd task brought to front externally
        synchronized(lock) {
            vdId = activeVdDisplayId
            if (vdId <= Display.DEFAULT_DISPLAY) return false
            if (isIgnoredPackage(packageName, isHome)) return false

            mode = when (displayId) {
                Display.DEFAULT_DISPLAY -> {
                    if (isSuppressedForLaunchLocked(now, packageName)) return false
                    1
                }
                vdId -> {
                    if (now < lastVdLaunchUntilMs) return false
                    if (isSuppressedForMoveLocked(now, taskId)) return false
                    if (now < lastVdInputUntilMs) return false
                    if (!acquireCooldownLocked(taskId, now)) return false
                    2
                }
                else -> return false
            }
        }

        if (mode == 2) {
            dispatchHandback(taskId, packageName, "vd_task_moved_to_front")
            return true
        }

        // mode == 1: A task came to front on Display 0. If the same package also has
        // an open task on the VD, hand that VD task back to Display 0.
        val pkg = packageName ?: return false
        val vdTaskId = findTaskOnVd(vdId, pkg) ?: return false
        if (vdTaskId <= 0 || vdTaskId == taskId) return false

        val acquired = synchronized(lock) {
            if (activeVdDisplayId != vdId) return false
            if (isSuppressedForLaunchLocked(clock(), pkg)) return false
            acquireCooldownLocked(vdTaskId, clock())
        }
        if (!acquired) return false

        dispatchHandback(vdTaskId, pkg, "host_opened_same_package")
        return true
    }

    private fun dispatchHandback(taskId: Int, packageName: String?, reason: String) {
        val work = {
            Log.i(TAG, "Handing task $taskId ($packageName) back from VD to Display 0 ($reason)")
            moveTaskToDefaultDisplay(taskId)
            Unit
        }
        val customRunner = runAsync
        if (customRunner != null) {
            customRunner(work)
            return
        }
        val exec = synchronized(lock) { executor }
        if (exec != null && !exec.isShutdown) {
            exec.execute(work)
        } else {
            work()
        }
    }

    private fun isIgnoredPackage(packageName: String?, isHome: Boolean): Boolean {
        if (isHome) return true
        if (packageName.isNullOrBlank()) return true
        if (packageName.startsWith("ai.sillygirl")) return true
        if (packageName in IGNORED_PACKAGES) return true
        return false
    }

    private fun isSuppressedForLaunchLocked(now: Long, packageName: String?): Boolean {
        if (now >= lastVdLaunchUntilMs) return false
        val target = lastVdLaunchPackage
        return target == null || target == packageName
    }

    private fun isSuppressedForMoveLocked(now: Long, taskId: Int): Boolean {
        return now < lastVdMoveUntilMs && lastVdMoveTaskId == taskId
    }

    private fun acquireCooldownLocked(taskId: Int, now: Long): Boolean {
        val last = recentHandbacks[taskId] ?: 0L
        if (now - last < HANDBACK_COOLDOWN_MS) return false
        recentHandbacks[taskId] = now
        return true
    }
}
