package io.github.originosfcmguardian.core.gms

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit

/** Raw dump stays here; only status and an optional GMS-reported duration leave this boundary. */
object GcmServiceParser {
    const val COMPONENT = "com.google.android.gms/.gcm.GcmService"
    const val MAX_BYTES = 64 * 1024
    const val MAX_LINES = 2048
    const val MAX_LINE_BYTES = 8192
    private val header = Regex("[ \\t]*SERVICE com\\.google\\.android\\.gms/\\.gcm\\.GcmService [a-fA-F0-9]+ pid=[1-9][0-9]* user=0[ \\t]*")
    private val connected = Regex("[ \\t]+Is client connected: (true|false)[ \\t]*")
    // GMS reports DateUtils elapsed clocks: current session / previous session. The previous
    // value cannot invalidate the current one; only its bounded numeric/sentinel shape matters.
    // Unknown suffixes and non-ASCII/localized formats remain unknown, without changing state.
    private val connectionTime = Regex("[ \\t]+connectTime=([0-9]{1,16}:[0-9]{2}(?::[0-9]{2})?)/(?:[0-9]{1,16}(?::[0-9]{2}){0,2}|-|--:--(?::--)?)[ \\t]*")
    private val failure = Regex("(?i)(permission denial|permission denied|securityexception|remoteexception|error dumping|timed out|timeout while|exception while)")
    private val failureBanner = Regex("(?i)^[ \\t]*(?:\\*{3}[ \\t]*)?(?:(?:SERVICE[ \\t]+)?DUMP[ \\t]+TIMEOUT\\b|ERROR\\b|FAILURE[ \\t]+DUMPING\\b)")
    fun unknown(status: SourceCompleteness) = GcmServiceSource(GcmConnectionState.UNKNOWN, status)

    fun parse(bytes: ByteArray): GcmServiceSource {
        if (bytes.size > MAX_BYTES) return unknown(SourceCompleteness.TRUNCATED)
        if (bytes.isNotEmpty() && bytes.last() != 10.toByte()) return unknown(SourceCompleteness.TRUNCATED)
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { return unknown(SourceCompleteness.MALFORMED) }
        // Only the complete, exact dumpsys response is negative evidence. Extra lines,
        // failed child exit and stderr are rejected by the parser/reader boundaries.
        val absence = "No services match: $COMPONENT"
        if (text == "$absence\n" || text == "$absence\r\n" ||
            text == "$absence\nUse -h for help.\n" || text == "$absence\r\nUse -h for help.\r\n")
            return GcmServiceSource(GcmConnectionState.SERVICE_ABSENT, SourceCompleteness.COMPLETE)
        var headers = 0
        var fields = 0
        var state = GcmConnectionState.UNKNOWN
        var durationFields = 0
        var durationMillis: Long? = null
        var lines = 0
        for (line in text.lineSequence()) {
            if (++lines > MAX_LINES || exceedsLineByteLimit(line)) return unknown(SourceCompleteness.TRUNCATED)
            if (failure.containsMatchIn(line) || failureBanner.containsMatchIn(line)) return unknown(if (line.contains("permission", true)) SourceCompleteness.DENIED else SourceCompleteness.UNAVAILABLE)
            // Only the leading offset is needed to recognize fields. Avoid copying the
            // entire indented line (including private diagnostics) just to inspect it.
            var start = 0
            while (start < line.length && line[start].isWhitespace()) start++
            if (line.startsWith("SERVICE ", start)) {
                // trim().startsWith("SERVICE ") ignored a bare SERVICE marker
                // followed only by whitespace. Preserve that recognition boundary.
                var end = line.length
                while (end > start && line[end - 1].isWhitespace()) end--
                if (end - start >= "SERVICE ".length && (!header.matches(line) || ++headers != 1))
                    return unknown(SourceCompleteness.MALFORMED)
            }
            if (line.startsWith("Is client connected:", start)) {
                val match = connected.matchEntire(line)
                if (headers != 1 || match == null || ++fields != 1) return unknown(SourceCompleteness.MALFORMED)
                state = if (match.groupValues[1] == "true") GcmConnectionState.REPORTED_CONNECTED else GcmConnectionState.REPORTED_DISCONNECTED
            }
            if (line.startsWith("connectTime=", start)) {
                durationFields++
                val match = connectionTime.matchEntire(line)
                durationMillis = if (headers == 1 && match != null)
                    parseElapsedDuration(match.groupValues[1]) else null
            }
        }
        return if (headers == 1 && fields == 1) GcmServiceSource(state, SourceCompleteness.COMPLETE,
            connectedDurationMillis = durationMillis.takeIf { durationFields == 1 && state == GcmConnectionState.REPORTED_CONNECTED })
        else unknown(SourceCompleteness.MALFORMED)
    }

    /** The strict decoder above guarantees paired surrogates. Count their original
     * UTF-8 bytes without allocating a second byte array for every diagnostics line.
     * Keep this check in line order so a later long line cannot hide an earlier denial. */
    private fun exceedsLineByteLimit(line: String): Boolean {
        // Every valid UTF-16 code unit contributes between one and three UTF-8
        // bytes (a surrogate pair contributes four together). Most lines need no scan.
        if (line.length <= MAX_LINE_BYTES / 3) return false
        if (line.length > MAX_LINE_BYTES) return true
        var bytes = 0
        var index = 0
        while (index < line.length) {
            val char = line[index++]
            bytes += when {
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                char.isHighSurrogate() -> { index++; 4 }
                else -> 3
            }
            if (bytes > MAX_LINE_BYTES) return true
        }
        return false
    }

    private fun parseElapsedDuration(text: String): Long? = runCatching {
        val parts = text.split(':')
        require(parts.size in 2..3)
        val seconds = parts.last().toLong(); require(seconds in 0..59)
        val minutes = parts[parts.size - 2].toLong()
        // Two fields are total minutes and seconds. Three fields are hours, minutes, seconds.
        if (parts.size == 3) require(parts[1].length == 2 && minutes in 0..59)
        else require(minutes >= 0)
        val hours = if (parts.size == 3) parts[0].toLong().also { require(it >= 0) } else 0L
        Math.multiplyExact(Math.addExact(Math.addExact(Math.multiplyExact(hours, 3600),
            Math.multiplyExact(minutes, 60)), seconds), 1000)
    }.getOrNull()
}

/** Poll pipe availability on the existing probe worker: no blocking reader or extra worker accumulates.
 * A child process can be destroyed; an unrelated stuck system Binder call cannot. */
object GcmServiceProcessReader {
    const val BUDGET_MILLIS = 3_000L
    /** A malformed, successfully exited dump may be transient. Read one independent replacement
     * on the same worker and deadline. Never combine partial output or retry a privileged write. */
    fun readFresh(interrupted: () -> Boolean, launch: () -> Process): GcmServiceSource {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BUDGET_MILLIS)
        fun cancelled() = Thread.currentThread().isInterrupted || interrupted()
        fun attempt(): GcmServiceSource {
            if (cancelled()) return GcmServiceParser.unknown(SourceCompleteness.CANCELLED)
            if (System.nanoTime() >= deadline) return GcmServiceParser.unknown(SourceCompleteness.TIMED_OUT)
            val process = launch()
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceIn(1, BUDGET_MILLIS)
            return read(process, { cancelled() || System.nanoTime() >= deadline }, remaining)
        }
        val first = attempt()
        return if (first.completeness == SourceCompleteness.MALFORMED && !cancelled() &&
            deadline - System.nanoTime() >= TimeUnit.MILLISECONDS.toNanos(100)) attempt() else first
    }

    fun read(process: Process, interrupted: () -> Boolean, budgetMillis: Long = BUDGET_MILLIS): GcmServiceSource {
        require(budgetMillis in 1..BUDGET_MILLIS)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        val stdout = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        var total = 0
        var stderr = false
        fun drain(input: InputStream, output: Boolean): SourceCompleteness? {
            while (true) {
                if (Thread.currentThread().isInterrupted || interrupted()) return SourceCompleteness.CANCELLED
                if (System.nanoTime() >= deadline) return SourceCompleteness.TIMED_OUT
                val available = input.available()
                if (available <= 0) return null
                val count = input.read(chunk, 0, minOf(chunk.size, available, GcmServiceParser.MAX_BYTES - total + 1))
                if (count <= 0) return null
                total += count
                if (total > GcmServiceParser.MAX_BYTES) return SourceCompleteness.TRUNCATED
                if (output) stdout.write(chunk, 0, count) else stderr = true
            }
        }
        return try {
            while (true) {
                if (Thread.currentThread().isInterrupted || interrupted()) return GcmServiceParser.unknown(SourceCompleteness.CANCELLED)
                if (System.nanoTime() >= deadline) return GcmServiceParser.unknown(SourceCompleteness.TIMED_OUT)
                drain(process.inputStream, true)?.let { return GcmServiceParser.unknown(it) }
                drain(process.errorStream, false)?.let { return GcmServiceParser.unknown(it) }
                if (!process.isAlive) {
                    // Termination makes the last pipe bytes available. Drain both before accepting.
                    drain(process.inputStream, true)?.let { return GcmServiceParser.unknown(it) }
                    drain(process.errorStream, false)?.let { return GcmServiceParser.unknown(it) }
                    return if (process.exitValue() != 0 || stderr) GcmServiceParser.unknown(SourceCompleteness.UNAVAILABLE)
                    else GcmServiceParser.parse(stdout.toByteArray())
                }
                process.waitFor(20, TimeUnit.MILLISECONDS)
            }
            @Suppress("UNREACHABLE_CODE") GcmServiceParser.unknown(SourceCompleteness.UNAVAILABLE)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            GcmServiceParser.unknown(SourceCompleteness.CANCELLED)
        } catch (_: SecurityException) { GcmServiceParser.unknown(SourceCompleteness.DENIED) }
        catch (_: Exception) { GcmServiceParser.unknown(SourceCompleteness.UNAVAILABLE) }
        finally {
            // Destroy first: closing a live pipe can otherwise wait on an in-flight read.
            runCatching { process.destroy() }
            runCatching { if (process.isAlive) process.destroyForcibly() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
            stdout.reset()
        }
    }
}
