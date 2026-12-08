package wifi.sharemy.host

import wifi.sharemy.gateway.ConnectionLog
import wifi.sharemy.gateway.ConnectionRecord
import java.io.File
import java.io.FileWriter
import java.time.Duration
import java.time.Instant

/**
 * Keeps a record of who connected where and when, so the host can show who was using their
 * connection if something is ever questioned. Metadata only, never content. Entries older than
 * 90 days are deleted.
 */
class ConnectionLogFile(dir: File) : ConnectionLog, AutoCloseable {
    private val file = File(dir, "connections.csv")
    private val writer: FileWriter

    init {
        prune()
        writer = FileWriter(file, true)
    }

    @Synchronized
    override fun record(entry: ConnectionRecord) {
        val fields = listOf(
            entry.startedAt.toString(), entry.endedAt?.toString().orEmpty(), entry.username,
            entry.host.replace(",", ""), entry.port.toString(), entry.bytesUp.toString(), entry.bytesDown.toString(),
            entry.denied?.name.orEmpty(),
        )
        runCatching {
            writer.write(fields.joinToString(",") + "\n")
            writer.flush()
        }
    }

    private fun prune() {
        if (!file.exists()) return
        val cutoff = Instant.now().minus(Duration.ofDays(90))
        val kept = file.readLines().filter { line ->
            runCatching { Instant.parse(line.substringBefore(',')).isAfter(cutoff) }.getOrDefault(false)
        }
        file.writeText(kept.joinToString("") { "$it\n" })
    }

    @Synchronized
    override fun close() {
        runCatching { writer.close() }
    }
}
