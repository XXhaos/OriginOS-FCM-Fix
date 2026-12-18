package io.github.originosfcmguardian.fcmrecovery

import io.github.originosfcmguardian.core.gms.*
import kotlinx.coroutines.CancellationException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Adapters only: this is the production read/consume/dispatch/readback path, not a test copy. */
internal interface FcmRecoveryCycleAccess {
    val store: FcmRecoveryStore
    fun wallMillis(): Long
    fun elapsedMillis(): Long
    fun current(): Boolean
    fun authorized(): Boolean
    fun admitted(sample: GmsConnectionObservation.Sample): Boolean
    fun usableNetwork(): Boolean
    fun disconnectedNetwork(): Boolean = usableNetwork()
    fun networkCategory(): FcmNetwork = if (usableNetwork()) FcmNetwork.UNKNOWN else FcmNetwork.UNAVAILABLE
    fun observationRecord(sample: GmsConnectionObservation.Sample?, authorized: Boolean, unknown: GmsUnknown?,
        network: FcmNetwork, block: FcmReconnectResult?) =
        record(FcmRecoveryEventAction.OBSERVATION, sample, authorized, unknown = unknown)
    suspend fun read(): GmsConnectionObservation
    suspend fun request(operation: FcmRecoveryOperation, binding: String, retry: Boolean,
        authorizeDispatch: () -> Boolean): FcmRecoveryResult
    fun retainLive(value: AtomicBoolean)
    fun observed(observation: GmsConnectionObservation, authorized: Boolean)
    fun record(action: FcmRecoveryEventAction, sample: GmsConnectionObservation.Sample? = null,
        authorized: Boolean = false, result: FcmRecoveryResult? = null, unknown: GmsUnknown? = null)
    fun operationRecord(action: FcmRecoveryEventAction, operation: FcmRecoveryOperation,
        sample: GmsConnectionObservation.Sample, authorized: Boolean, result: FcmRecoveryResult? = null) =
        record(action, sample, authorized, result)
    fun requestStarted(event: FcmRecoveryEvent, correlation: String)
    fun requestCompleted(event: FcmRecoveryEvent, correlation: String)
    fun bindingChanged(sample: GmsConnectionObservation.Sample, saved: FcmRecoverySnapshot)
    fun finished(saved: FcmRecoverySnapshot, result: FcmRecoveryResult, connected: Boolean)
}

internal class FcmRecoveryCycle(private val access: FcmRecoveryCycleAccess) {
    suspend fun run() { checkConnection() }

    suspend fun checkConnection(): FcmReconnectResult {
        val observation = access.read()
        if (!access.current()) return FcmReconnectResult.UNAVAILABLE
        val sample = observation as? GmsConnectionObservation.Sample
        val allowed = access.authorized()
        val admitted = sample != null && allowed && access.admitted(sample)
        optional { access.observed(observation, admitted) }
        val network = access.networkCategory()
        fun record(block: FcmReconnectResult? = null) {
            access.observationRecord(sample, allowed, (observation as? GmsConnectionObservation.Unknown)?.reason,
                network, block)
        }
        fun skip(reason: FcmReconnectResult): FcmReconnectResult {
            record(reason.takeUnless { it == FcmReconnectResult.CONNECTED })
            return reason
        }
        if (network == FcmNetwork.UNAVAILABLE) return skip(FcmReconnectResult.NETWORK_UNAVAILABLE)
        if (sample == null) return skip(FcmReconnectResult.OBSERVATION_UNCLEAR)
        if (!admitted) return skip(FcmReconnectResult.PROTECTION_OFF)
        var saved = access.store.read()
        val binding = FcmRecoveryPolicy.binding(sample)
        if (!saved.configured || saved.binding != binding) {
            access.bindingChanged(sample, saved)
            return skip(FcmReconnectResult.PROTECTION_OFF)
        }
        val now = access.elapsedMillis()
        saved = access.store.rearm(sample, now, access.usableNetwork(), saved.mcsConsumed && access.disconnectedNetwork())
        val operation: FcmRecoveryOperation
        val reservation: FcmReconnectWindow?
        when {
            FcmRecoveryPolicy.reportedConnected(sample, now) -> return skip(FcmReconnectResult.CONNECTED)
            FcmRecoveryPolicy.absent(sample, now) -> {
                operation = FcmRecoveryOperation.SERVICE_ABSENT_SEND
                if (saved.consumed) return skip(FcmReconnectResult.LIMIT_REACHED)
                record()
                if (!access.authorized() || access.store.consume(sample, operation) == null)
                    return FcmReconnectResult.UNAVAILABLE
                reservation = null
            }
            FcmRecoveryPolicy.reportedDisconnected(sample, now) -> {
                if (sample.observation == SocketObservation.OBSERVED) return skip(FcmReconnectResult.SOCKET_PRESENT)
                if (!access.disconnectedNetwork()) return skip(FcmReconnectResult.NETWORK_UNAVAILABLE)
                operation = FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS
                val plan = FcmReconnectPolicy.plan(saved, sample, now, network)
                plan.blocked?.let { return skip(it) }
                record()
                if (!access.authorized() || !access.disconnectedNetwork()) return FcmReconnectResult.UNAVAILABLE
                reservation = access.store.reserveReconnect(sample, access.elapsedMillis(), network,
                    requireNotNull(plan.trigger)) ?: return FcmReconnectResult.UNAVAILABLE
            }
            else -> return skip(FcmReconnectResult.OBSERVATION_UNCLEAR)
        }
        access.operationRecord(FcmRecoveryEventAction.ATTEMPT_CONSUMED, operation, sample, true)
        val live = AtomicBoolean(true)
        val used = AtomicBoolean(false)
        access.retainLive(live)
        val correlation = UUID.randomUUID().toString() // Diagnostic-only, never an authority token.
        val began = evidence(FcmRecoveryEventAction.ATTEMPT_CONSUMED, sample, operation = operation)
        optional { access.requestStarted(began, correlation) }
        fun receipt(result: FcmRecoveryResult) {
            if (reservation != null) access.store.completeReconnect(reservation, result)
            optional { access.requestCompleted(evidence(FcmRecoveryEventAction.REQUEST_RESULT, sample, result, operation), correlation) }
        }
        val result = try {
            access.request(operation, binding, retry = reservation != null && reservation.attempts.size > 1) {
                runCatching {
                    live.get() && access.authorized() && access.admitted(sample) &&
                        (reservation == null || access.disconnectedNetwork()) && access.store.read().let {
                        it.configured && it.consumed(operation) && it.binding == binding &&
                            (reservation == null || it.reconnect == reservation && reservation.matches(it))
                    } && live.get() && access.current() && used.compareAndSet(false, true)
                }.getOrDefault(false)
            }.also { require(it.operation == operation) }
        } catch (error: Exception) {
            val reason = if (error is CancellationException) FcmRecoveryReason.CANCELLED else FcmRecoveryReason.BRIDGE_UNAVAILABLE
            // A torn completion still leaves the durable reservation with no receipt, blocking replay.
            optional { receipt(FcmRecoveryResult(1, FcmRecoveryStatus.UNKNOWN, reason, operation)) }
            throw error
        } finally { live.set(false) }
        receipt(result)
        access.operationRecord(FcmRecoveryEventAction.REQUEST_RESULT, operation, sample, access.authorized(), result)
        if (!access.current() || !access.authorized()) return FcmReconnectResult.UNAVAILABLE
        val afterObservation = access.read()
        val after = afterObservation as? GmsConnectionObservation.Sample
        val accepted = after != null && access.current() && access.authorized() &&
            runCatching { access.admitted(after) }.getOrDefault(false) && FcmRecoveryPolicy.binding(after) == binding
        if (access.current()) optional { access.observed(afterObservation, accepted) }
        access.record(FcmRecoveryEventAction.READBACK, after, accepted,
            unknown = (afterObservation as? GmsConnectionObservation.Unknown)?.reason)
        if (accepted && access.current() && access.authorized()) access.store.rearm(after,
            access.elapsedMillis(), access.usableNetwork(), access.store.read().mcsConsumed && access.disconnectedNetwork())
        val connected = accepted && access.current() && access.authorized() &&
            FcmRecoveryPolicy.reportedConnected(after, access.elapsedMillis())
        access.finished(access.store.read(), result, connected)
        return when {
            connected -> FcmReconnectResult.CONNECTED
            result.status == FcmRecoveryStatus.REQUESTED -> FcmReconnectResult.REQUESTED
            result.status == FcmRecoveryStatus.NOT_SENT -> FcmReconnectResult.NOT_SENT
            else -> FcmReconnectResult.UNKNOWN_RESULT
        }
    }

    private fun evidence(action: FcmRecoveryEventAction, sample: GmsConnectionObservation.Sample, result: FcmRecoveryResult? = null,
        operation: FcmRecoveryOperation = FcmRecoveryOperation.SERVICE_ABSENT_SEND) =
        FcmRecoveryEvent(access.wallMillis(), access.elapsedMillis(), action, sample.gcmService.state,
            sample.gcmService.completeness, sample.observation, true, result?.status, result?.reason, operation = operation)

    private inline fun optional(action: () -> Unit) { runCatching(action) }
}
