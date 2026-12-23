package io.github.originosfcmguardian.fcmrecovery

import io.github.originosfcmguardian.core.gms.*
import java.io.DataInputStream
import java.io.DataOutputStream

/** Shell network category only. No addresses, network handles, SIM or access point identifiers. */
enum class FcmNetwork { UNKNOWN, UNAVAILABLE, CELLULAR, WIFI, OTHER, VPN, VPN_CELLULAR, VPN_WIFI }

internal fun fcmNetworkCategory(vpn: Boolean, cellular: Boolean, wifi: Boolean) = when {
    cellular && !wifi -> if (vpn) FcmNetwork.VPN_CELLULAR else FcmNetwork.CELLULAR
    wifi && !cellular -> if (vpn) FcmNetwork.VPN_WIFI else FcmNetwork.WIFI
    vpn -> FcmNetwork.VPN
    else -> FcmNetwork.OTHER
}

enum class FcmReconnectTrigger { AUTOMATIC, NETWORK_CHANGED }
enum class FcmReconnectResult {
    CONNECTED, REQUESTED, NOT_SENT, UNKNOWN_RESULT, COOLDOWN, LIMIT_REACHED, UNAVAILABLE,
    NETWORK_UNAVAILABLE, OBSERVATION_UNCLEAR, SOCKET_PRESENT, PROTECTION_OFF
}

data class FcmReconnectAttempt(
    val atMillis: Long, val elapsedMillis: Long, val trigger: FcmReconnectTrigger, val network: FcmNetwork,
    val status: FcmRecoveryStatus? = null, val reason: FcmRecoveryReason? = null,
) {
    init {
        require(atMillis > 0 && elapsedMillis >= 0 && network != FcmNetwork.UNAVAILABLE)
        require((status == null) == (reason == null))
        require((status == FcmRecoveryStatus.REQUESTED) == (reason == FcmRecoveryReason.COMMAND_ACCEPTED))
    }

    // A missing receipt (including death between reserve and dispatch) is never a retry grant.
    internal fun canFollow() = status == FcmRecoveryStatus.REQUESTED ||
        status == FcmRecoveryStatus.NOT_SENT && reason in setOf(FcmRecoveryReason.BUSY,
            FcmRecoveryReason.NOT_DISCONNECTED, FcmRecoveryReason.BRIDGE_UNAVAILABLE,
            FcmRecoveryReason.TIMED_OUT, FcmRecoveryReason.TARGET_UNQUALIFIED)
}

/** Kept independently of the transition ring. Only a matching, open record can be extended. */
internal data class FcmReconnectWindow(
    val binding: String, val boot: String, val attempts: List<FcmReconnectAttempt>,
    val connectedAtMillis: Long? = null,
) {
    init {
        require(binding.matches(Regex("[a-f0-9]{64}")) && boot.matches(Regex("[a-f0-9-]{36}")))
        require(attempts.size in 1..5 && attempts.first().trigger != FcmReconnectTrigger.NETWORK_CHANGED)
        require(attempts.count { it.trigger == FcmReconnectTrigger.NETWORK_CHANGED } <= 1)
        require(attempts.drop(1).count { it.trigger == FcmReconnectTrigger.AUTOMATIC } <= 3)
        require(attempts.zipWithNext().all { (a, b) -> a.canFollow() && b.elapsedMillis > a.elapsedMillis })
        require(connectedAtMillis == null || connectedAtMillis > 0)
    }
    fun matches(saved: FcmRecoverySnapshot) = connectedAtMillis == null && saved.mcsConsumed &&
        binding == saved.binding && boot == saved.mcsConsumedBoot &&
        attempts.first().atMillis == saved.mcsConsumedAt && attempts.first().elapsedMillis == saved.mcsConsumedElapsed

    /** The first reservation anchors the independent marker. Preserve it, the one network
     * change and the most recent automatic attempts, including a possibly missing receipt.
     * The on-disk v4 bounds stay unchanged even through an extended outage. */
    fun append(attempt: FcmReconnectAttempt): FcmReconnectWindow {
        check(connectedAtMillis == null && attempts.last().canFollow())
        val next = attempts.toMutableList()
        if (attempt.trigger == FcmReconnectTrigger.AUTOMATIC &&
            attempts.drop(1).count { it.trigger == FcmReconnectTrigger.AUTOMATIC } == 3) {
            val oldest = (1 until next.size).first { next[it].trigger == FcmReconnectTrigger.AUTOMATIC }
            next.removeAt(oldest)
        }
        return copy(attempts = next + attempt)
    }
}

internal data class FcmReconnectPlan(val trigger: FcmReconnectTrigger? = null, val blocked: FcmReconnectResult? = null) {
    init { require((trigger == null) != (blocked == null)) }
}

internal object FcmReconnectPolicy {
    private val delays = longArrayOf(120_000, 300_000, 900_000)
    private const val MIN_INTERVAL = 60_000L
    private const val MAINTENANCE_INTERVAL = 30 * 60_000L

    private fun routeChanged(previous: FcmNetwork, current: FcmNetwork) =
        previous != FcmNetwork.UNKNOWN && current != FcmNetwork.UNKNOWN && previous != current

    fun plan(saved: FcmRecoverySnapshot, sample: GmsConnectionObservation.Sample, now: Long,
        network: FcmNetwork): FcmReconnectPlan {
        fun stop(reason: FcmReconnectResult) = FcmReconnectPlan(blocked = reason)
        if (!saved.configured || saved.binding != FcmRecoveryPolicy.binding(sample))
            return stop(FcmReconnectResult.PROTECTION_OFF)
        if (network == FcmNetwork.UNAVAILABLE) return stop(FcmReconnectResult.NETWORK_UNAVAILABLE)
        if (!FcmRecoveryPolicy.mcsRequestEligible(sample, now)) return stop(FcmReconnectResult.OBSERVATION_UNCLEAR)
        val observed = sample.gcmService.elapsedRealtimeMillis ?: return stop(FcmReconnectResult.OBSERVATION_UNCLEAR)
        if (!saved.mcsConsumed) {
            // A brief positive readback can close an outage before the very next poll.
            // Keep a rate limit across that boundary, including after host restart.
            val previous = saved.reconnect?.takeIf { it.connectedAtMillis != null &&
                it.binding == saved.binding && it.boot == sample.bootId }?.attempts?.last()
            if (previous != null) {
                val minimum = if (routeChanged(previous.network, network)) MIN_INTERVAL else delays.first()
                if (observed - previous.elapsedMillis < minimum) return stop(FcmReconnectResult.COOLDOWN)
            }
            return FcmReconnectPlan(FcmReconnectTrigger.AUTOMATIC)
        }
        // Preserve the original single opportunity when the UID socket tables are unreadable.
        // Additional requests require complete, fresh, joint evidence on both IP families.
        if (!FcmRecoveryPolicy.disconnected(sample, now)) return stop(FcmReconnectResult.OBSERVATION_UNCLEAR)
        val window = saved.reconnect?.takeIf { it.matches(saved) && it.boot == sample.bootId }
            ?: return stop(FcmReconnectResult.UNKNOWN_RESULT)
        val last = window.attempts.last()
        if (last.status == null || last.status == FcmRecoveryStatus.UNKNOWN) return stop(FcmReconnectResult.UNKNOWN_RESULT)
        if (!last.canFollow()) return stop(FcmReconnectResult.NOT_SENT)
        val automaticRetries = window.attempts.drop(1).count { it.trigger == FcmReconnectTrigger.AUTOMATIC }
        val gap = observed - last.elapsedMillis
        if (gap < MIN_INTERVAL) return stop(FcmReconnectResult.COOLDOWN)
        val changed = routeChanged(last.network, network) &&
            window.attempts.none { it.trigger == FcmReconnectTrigger.NETWORK_CHANGED }
        if (changed) return FcmReconnectPlan(FcmReconnectTrigger.NETWORK_CHANGED)
        // Keep watching on the existing poll. Long outages get at most one automatic
        // request per half hour, never a new burst or a catch-up loop after sleep.
        val delay = delays.getOrElse(automaticRetries) { MAINTENANCE_INTERVAL }
        if (gap < delay) return stop(FcmReconnectResult.COOLDOWN)
        return FcmReconnectPlan(FcmReconnectTrigger.AUTOMATIC)
    }
}

internal fun DataOutputStream.writeReconnect(window: FcmReconnectWindow?) {
    writeBoolean(window != null)
    if (window == null) return
    writeUTF(window.binding)
    writeUTF(window.boot)
    writeLong(window.connectedAtMillis ?: -1)
    writeInt(window.attempts.size)
    window.attempts.forEach {
        writeLong(it.atMillis)
        writeLong(it.elapsedMillis)
        writeUTF(it.trigger.name)
        writeUTF(it.network.name)
        writeUTF(it.status?.name.orEmpty())
        writeUTF(it.reason?.name.orEmpty())
    }
}

internal fun DataInputStream.readReconnect(): FcmReconnectWindow? {
    if (!readBoolean()) return null
    val binding = readUTF()
    val boot = readUTF()
    val connected = readLong().also { require(it == -1L || it > 0) }
    val attempts = List(readInt().also { require(it in 1..5) }) {
        FcmReconnectAttempt(readLong(), readLong(), FcmReconnectTrigger.valueOf(readUTF()),
            FcmNetwork.valueOf(readUTF()), readUTF().ifEmpty { null }?.let(FcmRecoveryStatus::valueOf),
            readUTF().ifEmpty { null }?.let(FcmRecoveryReason::valueOf))
    }
    return FcmReconnectWindow(binding, boot, attempts, connected.takeIf { it > 0 })
}
