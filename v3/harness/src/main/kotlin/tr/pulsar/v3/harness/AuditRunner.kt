package tr.pulsar.v3.harness

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Kaynak denetimini sınırlı worker havuzuyla koşturur. */
internal object AuditRunner {

    fun run(
        datasetPath: Path,
        indexPath: Path?,
        scope: String,
        workers: Int,
        timeoutMs: Long,
        userAgent: String,
    ): AuditReport {
        val startedAt = Instant.now().toString()
        val dataset = AuditInputs.loadDataset(datasetPath)
        val index = indexPath?.let { AuditInputs.loadIndex(it) } ?: emptyList()
        val targets = AuditInputs.buildTargets(dataset, index, scope)
        val client = AuditHttp.client(workers, timeoutMs)
        val pool = Executors.newFixedThreadPool(workers) { runnable ->
            Thread(runnable, "harness-audit").apply { isDaemon = true }
        }
        val results = try {
            val futures = targets.map { target ->
                pool.submit(Callable { AuditHttp.probe(client, target, timeoutMs, userAgent) })
            }
            futures.mapIndexed { i, future ->
                try {
                    future.get(timeoutMs * 2 + 10_000, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    future.cancel(true)
                    AuditHttp.failure(
                        targets[i],
                        AuditStatus.TIMEOUT,
                        "TIMEOUT",
                        "FutureTimeout",
                        e.message?.take(300) ?: "audit zaman aşımı",
                        0,
                    )
                }
            }
        } finally {
            pool.shutdownNow()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        return AuditReport(
            startedAt = startedAt,
            finishedAt = Instant.now().toString(),
            datasetPath = datasetPath.toString(),
            indexPath = indexPath?.toString(),
            scope = scope,
            workers = workers,
            timeoutMs = timeoutMs,
            userAgent = userAgent,
            results = results.sortedBy { it.key.lowercase() },
        )
    }
}
