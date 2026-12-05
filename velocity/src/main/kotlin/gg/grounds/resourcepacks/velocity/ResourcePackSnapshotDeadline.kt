package gg.grounds.resourcepacks.velocity

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface ResourcePackSnapshotDeadline : AutoCloseable {
    fun schedule(action: () -> Unit): AutoCloseable
}

internal class ScheduledResourcePackSnapshotDeadline(private val delaySeconds: Long = 15) :
    ResourcePackSnapshotDeadline {
    private val scheduler =
        ScheduledResourcePackAdmissionDeadline("resource-pack-snapshot-deadline")

    override fun schedule(action: () -> Unit): AutoCloseable =
        scheduler.schedule(delaySeconds, action)

    override fun close() = scheduler.close()
}

internal interface ResourcePackAdmissionDeadline : AutoCloseable {
    fun schedule(delaySeconds: Long, action: () -> Unit): AutoCloseable
}

internal class ScheduledResourcePackAdmissionDeadline(
    threadName: String = "resource-pack-download-deadline"
) : ResourcePackAdmissionDeadline {
    private val executor =
        ScheduledThreadPoolExecutor(1) { runnable ->
                Thread(runnable, threadName).apply { isDaemon = true }
            }
            .apply { removeOnCancelPolicy = true }

    override fun schedule(delaySeconds: Long, action: () -> Unit): AutoCloseable {
        val task = executor.schedule(action, delaySeconds, TimeUnit.SECONDS)
        return AutoCloseable { task.cancel(false) }
    }

    override fun close() {
        executor.shutdownNow()
    }
}
