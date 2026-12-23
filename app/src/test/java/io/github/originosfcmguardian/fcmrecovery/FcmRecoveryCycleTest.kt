package io.github.originosfcmguardian.fcmrecovery

import io.github.originosfcmguardian.core.gms.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class FcmRecoveryCycleTest {
    private class AuthorityStorage : FcmRecoveryStorage {
        var value = FcmRecoverySnapshot()
        var marker = false
        var mcsMarker: FcmRecoverySnapshot? = null
        var failConsume = false
        override fun read() = value.copy(consumed = value.consumed || marker,
            mcsConsumed = value.mcsConsumed || mcsMarker != null,
            mcsConsumedAt = mcsMarker?.mcsConsumedAt ?: value.mcsConsumedAt,
            mcsConsumedElapsed = mcsMarker?.mcsConsumedElapsed ?: value.mcsConsumedElapsed,
            mcsConsumedBoot = mcsMarker?.mcsConsumedBoot ?: value.mcsConsumedBoot)
        override fun write(value: FcmRecoverySnapshot) { this.value = value }
        override fun markConsumed(value: FcmRecoverySnapshot) {
            if (failConsume) throw IOException("mandatory consume failed")
            marker = true
        }
        override fun clearConsumed() { marker = false }
        override fun markMcsConsumed(value: FcmRecoverySnapshot) {
            if (failConsume) throw IOException("mandatory consume failed")
            mcsMarker = value
        }
        override fun clearMcsConsumed() { mcsMarker = null }
        override fun halt() { value = value.copy(configured = false) }
        override fun releaseHalt() = Unit
    }
    private class EvidenceStorage : FcmRecoveryEpisodeStorage {
        var value = FcmRecoveryEpisodeSnapshot(FcmEpisodeAvailability.AVAILABLE)
        var fail = false
        override fun read() = value
        override fun write(value: FcmRecoveryEpisodeSnapshot) {
            if (fail) throw IOException("optional journal failed")
            this.value = value
        }
    }
    private class Access : FcmRecoveryCycleAccess {
        val authority = AuthorityStorage()
        val evidence = EvidenceStorage()
        override val store = FcmRecoveryStore(authority)
        val journal = FcmRecoveryEpisodeJournal(evidence, 101, 0, { wallMillis() }, { elapsedMillis() }).also { it.initialize() }
        var elapsed = 10000L
        var allowed = true
        var currentGeneration = true
        var admitted = true
        var network = true
        var mcsNetwork = true
        var route = FcmNetwork.CELLULAR
        override fun networkCategory() = if (network) route else FcmNetwork.UNAVAILABLE
        var firstState = GcmConnectionState.SERVICE_ABSENT
        var afterState = GcmConnectionState.REPORTED_CONNECTED
        var unknownFirst = false
        var unknownAfter = false
        var socketsUnavailable = false
        var noMatchingSocket = false
        var optionalThrows = false
        var bindingChanged = false
        var sends = 0
        var reads = 0
        var finishedConnected: Boolean? = null
        var live: AtomicBoolean? = null
        var duringRequest: (() -> Unit)? = null
        var result = FcmRecoveryResult(1, FcmRecoveryStatus.REQUESTED, FcmRecoveryReason.COMMAND_ACCEPTED)
        val retries = mutableListOf<Boolean>()
        val operations = mutableListOf<FcmRecoveryOperation>()
        val records = mutableListOf<FcmRecoveryEventAction>()
        val observationEligibility = mutableListOf<Boolean>()

        init { store.confirm(FcmRecoveryPolicy.binding(sample(firstState))) }
        override fun wallMillis() = 1000000 + elapsed
        override fun elapsedMillis() = elapsed
        override fun current() = currentGeneration
        override fun authorized() = allowed && currentGeneration && network
        override fun admitted(sample: GmsConnectionObservation.Sample) = admitted
        override fun usableNetwork() = network
        override fun disconnectedNetwork() = network && mcsNetwork
        fun sample(state: GcmConnectionState) = GmsConnectionObservation.Sample(1, 10208, 263737035,
            1000, 2000, FcmRecoveryPolicy.SIGNER, "01234567-89ab-cdef-0123-456789abcdef",
            wallMillis(), elapsed, SocketSource(if (socketsUnavailable) SourceCompleteness.UNAVAILABLE else SourceCompleteness.COMPLETE, false),
            SocketSource(if (socketsUnavailable) SourceCompleteness.UNAVAILABLE else SourceCompleteness.COMPLETE,
                !socketsUnavailable && !noMatchingSocket && state == GcmConnectionState.REPORTED_CONNECTED), true, emptyList(),
            GcmServiceSource(state, SourceCompleteness.COMPLETE, wallMillis(), elapsed, 0))
        override suspend fun read(): GmsConnectionObservation {
            elapsed += 20; reads++
            if ((reads == 1 && unknownFirst) || (reads > 1 && unknownAfter)) return GmsConnectionObservation.Unknown(1, GmsUnknown.TIMED_OUT)
            return sample(if (reads == 1) firstState else afterState)
        }
        override suspend fun request(operation: FcmRecoveryOperation, binding: String, retry: Boolean,
            authorizeDispatch: () -> Boolean): FcmRecoveryResult {
            retries += retry
            elapsed += 10
            assertEquals(FcmRecoveryPolicy.binding(sample(firstState)), binding)
            assertTrue(authorizeDispatch()); assertFalse("Only one dispatch admission", authorizeDispatch())
            sends++
            operations += operation
            assertTrue("Consume marker precedes dispatch", authority.read().consumed(operation))
            if (!optionalThrows && !evidence.fail) assertTrue("Diagnostic correlation begins before the RPC", journal.snapshot().episodes.last().requestPending)
            duringRequest?.invoke()
            elapsed += 10
            return result.copy(operation = operation)
        }
        override fun retainLive(value: AtomicBoolean) { live = value }
        override fun observed(observation: GmsConnectionObservation, authorized: Boolean) {
            observationEligibility += authorized
            if (optionalThrows) throw IOException("optional observer failed")
            val sample = observation as? GmsConnectionObservation.Sample
            journal.observe(FcmRecoveryEvent(sample?.observedAtMillis ?: wallMillis(), sample?.elapsedRealtimeMillis ?: elapsed,
                FcmRecoveryEventAction.OBSERVATION, sample?.gcmService?.state ?: GcmConnectionState.UNKNOWN,
                sample?.gcmService?.completeness ?: SourceCompleteness.UNAVAILABLE,
                sample?.observation ?: SocketObservation.UNKNOWN, authorized),
                sample != null && FcmRecoveryPolicy.qualified(sample, elapsed),
                sample != null && FcmRecoveryPolicy.connected(sample, elapsed))
        }
        override fun record(action: FcmRecoveryEventAction, sample: GmsConnectionObservation.Sample?,
            authorized: Boolean, result: FcmRecoveryResult?, unknown: GmsUnknown?) { records += action }
        override fun requestStarted(event: FcmRecoveryEvent, correlation: String) {
            if (optionalThrows) throw IOException("optional begin failed")
            journal.requestStarted(event, correlation)
        }
        override fun requestCompleted(event: FcmRecoveryEvent, correlation: String) {
            if (optionalThrows) throw IOException("optional completion failed")
            journal.requestCompleted(event, correlation)
        }
        override fun bindingChanged(sample: GmsConnectionObservation.Sample, saved: FcmRecoverySnapshot) { bindingChanged = true }
        override fun finished(saved: FcmRecoverySnapshot, result: FcmRecoveryResult, connected: Boolean) { finishedConnected = connected }
        fun endHost() {
            allowed = false; currentGeneration = false
            live?.set(false)
            journal.coverageGap(wallMillis(), elapsed)
        }
    }

    private fun offline() = Access().also {
        it.firstState = GcmConnectionState.REPORTED_DISCONNECTED
        it.afterState = it.firstState
    }

    @Test fun prolongedCellularOutageMaintainsAStableBoundedWindowUntilConnected() = runBlocking {
        val a = offline()
        suspend fun poll() = FcmRecoveryCycle(a).checkConnection()
        assertEquals(FcmReconnectResult.REQUESTED, poll())
        val first = a.authority.mcsMarker
        for (interval in listOf(120_000L, 300_000L, 900_000L)) {
            val saved = a.store.read()
            a.authority.value = FcmRecoveryStoreCodec.decode(FcmRecoveryStoreCodec.encode(saved))
            assertEquals(saved, a.store.read())
            val due = saved.reconnect!!.attempts.last().elapsedMillis + interval
            a.elapsed = due - 21
            assertEquals(FcmReconnectResult.COOLDOWN, poll())
            a.elapsed = due - 20
            assertEquals(FcmReconnectResult.REQUESTED, poll())
            assertEquals(first, a.authority.mcsMarker)
        }
        assertEquals(4, a.sends)
        assertEquals(listOf(false, true, true, true), a.retries)
        assertEquals(4, a.journal.snapshot().episodes.count { it.requestStatus == FcmRecoveryStatus.REQUESTED })
        assertTrue(a.operations.all { it == FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS })
        repeat(12) {
            val previous = a.store.read().reconnect!!
            a.elapsed = previous.attempts.last().elapsedMillis + 1_800_000 - 21
            assertEquals(FcmReconnectResult.COOLDOWN, poll())
            a.elapsed++
            assertEquals(FcmReconnectResult.REQUESTED, poll())
            assertTrue(a.retries.last())
            assertEquals(first, a.authority.mcsMarker)
            val after = a.store.read()
            assertEquals(4, after.reconnect!!.attempts.size)
            assertEquals(previous.attempts.first(), after.reconnect.attempts.first())
            assertEquals(previous.attempts.last(), after.reconnect.attempts[2])
            a.authority.value = FcmRecoveryStoreCodec.decode(FcmRecoveryStoreCodec.encode(after))
            assertEquals(after, a.store.read())
            assertEquals(FcmReconnectResult.COOLDOWN, poll())
        }
        assertEquals(16, a.sends)
        a.elapsed += 5 * 60 * 60_000L
        a.afterState = GcmConnectionState.REPORTED_CONNECTED
        assertEquals(FcmReconnectResult.CONNECTED, poll())
        assertFalse(a.store.read().mcsConsumed)
        assertNotNull(a.store.read().reconnect!!.connectedAtMillis)
        a.afterState = GcmConnectionState.REPORTED_DISCONNECTED
        assertEquals(FcmReconnectResult.REQUESTED, poll())
        assertEquals(1, a.store.read().reconnect!!.attempts.size)
        assertFalse(a.retries.last())
    }

    @Test fun automaticRescueAfterFiveHoursSurvivesRingEvictionAndDoesNotClaimDelivery() = runBlocking {
        val a = offline()
        FcmRecoveryCycle(a).run()
        repeat(70) { a.store.append(FcmRecoveryEvent(a.wallMillis(), a.elapsed, FcmRecoveryEventAction.OBSERVATION)) }
        a.elapsed += 5 * 60 * 60_000L
        a.reads = 0
        a.afterState = GcmConnectionState.REPORTED_CONNECTED
        assertEquals(FcmReconnectResult.CONNECTED, FcmRecoveryCycle(a).checkConnection())
        val window = a.store.read().reconnect!!
        assertEquals(listOf(FcmReconnectTrigger.AUTOMATIC, FcmReconnectTrigger.AUTOMATIC), window.attempts.map { it.trigger })
        assertTrue(window.attempts.all { it.status == FcmRecoveryStatus.REQUESTED && it.network == FcmNetwork.CELLULAR })
        assertNotNull(window.connectedAtMillis)
        assertNull(a.authority.mcsMarker)
        assertEquals(2, a.sends)
        assertEquals(FcmReconnectResult.CONNECTED, FcmRecoveryCycle(a).checkConnection())
        assertEquals(2, a.sends)
    }

    @Test fun mixedAndVpnTransportsNeverInventAnUnderlyingRoute() {
        assertEquals(FcmNetwork.CELLULAR, fcmNetworkCategory(false, true, false))
        assertEquals(FcmNetwork.WIFI, fcmNetworkCategory(false, false, true))
        assertEquals(FcmNetwork.VPN_CELLULAR, fcmNetworkCategory(true, true, false))
        assertEquals(FcmNetwork.VPN_WIFI, fcmNetworkCategory(true, false, true))
        assertEquals(FcmNetwork.VPN, fcmNetworkCategory(true, true, true))
        assertEquals(FcmNetwork.VPN, fcmNetworkCategory(true, false, false))
        assertEquals(FcmNetwork.OTHER, fcmNetworkCategory(false, true, true))
        assertEquals(FcmNetwork.OTHER, fcmNetworkCategory(false, false, false))
    }

    @Test fun switchAfterFastRetriesIsRetainedAcrossMaintenanceAndDoesNotGrantAnotherBurst() = runBlocking {
        val a = offline()
        suspend fun poll() = FcmRecoveryCycle(a).checkConnection()
        poll()
        repeat(3) { a.elapsed += 1_000_000; assertEquals(FcmReconnectResult.REQUESTED, poll()) }
        a.elapsed += 90_000
        assertEquals(FcmReconnectResult.COOLDOWN, poll())
        a.network = false
        assertEquals(FcmReconnectResult.NETWORK_UNAVAILABLE, poll())
        a.network = true
        a.route = FcmNetwork.WIFI
        assertEquals(FcmReconnectResult.REQUESTED, poll())
        a.route = FcmNetwork.CELLULAR
        a.elapsed += 18_000_000
        assertEquals(FcmReconnectResult.REQUESTED, poll())
        assertEquals(FcmReconnectResult.COOLDOWN, poll())
        a.route = FcmNetwork.WIFI
        a.elapsed += 61_000
        assertEquals(FcmReconnectResult.COOLDOWN, poll())
        val attempts = a.store.read().reconnect!!.attempts
        assertEquals(1, attempts.count { it.trigger == FcmReconnectTrigger.NETWORK_CHANGED })
        assertEquals(5, attempts.size)
        assertEquals(6, a.sends)
    }

    @Test fun consumedMarkerCannotBeClearedByAConnectedSamplePredatingTheLastRetry() = runBlocking {
        val a = offline()
        FcmRecoveryCycle(a).run()
        a.elapsed += 90_000
        val old = a.sample(GcmConnectionState.REPORTED_CONNECTED)
        a.elapsed += 30_000
        FcmRecoveryCycle(a).run()
        assertEquals(2, a.sends)
        assertTrue(a.store.rearm(old, old.elapsedRealtimeMillis + 20_000, true).mcsConsumed)
        assertNull(a.store.read().reconnect?.connectedAtMillis)
    }

    @Test fun networkChangeHasOneSeparateOpportunityWithoutResettingTheBudget() = runBlocking {
        val a = offline()
        suspend fun poll() = FcmRecoveryCycle(a).checkConnection()
        poll()
        a.route = FcmNetwork.WIFI
        assertEquals(FcmReconnectResult.COOLDOWN, poll())
        a.elapsed += 60_000
        assertEquals(FcmReconnectResult.REQUESTED, poll())
        assertEquals(FcmReconnectTrigger.NETWORK_CHANGED, a.store.read().reconnect!!.attempts.last().trigger)
        a.route = FcmNetwork.CELLULAR
        a.elapsed += 60_000
        assertEquals(FcmReconnectResult.COOLDOWN, poll())
        repeat(3) { a.elapsed += 900_000; assertEquals(FcmReconnectResult.REQUESTED, poll()) }
        a.elapsed += 900_000
        assertEquals(FcmReconnectResult.COOLDOWN, poll())
        assertEquals(5, a.sends)
        assertEquals(5, a.store.read().reconnect!!.attempts.size)
        assertEquals(listOf(false, true, true, true, true), a.retries)
        assertEquals(a.store.read(), FcmRecoveryStoreCodec.decode(FcmRecoveryStoreCodec.encode(a.store.read())))
    }

    @Test fun briefConnectedReadbackCannotResetCooldownAcrossRestartsOrUnknownSocketTables() = runBlocking {
        for (differentNetwork in listOf(false, true)) {
            val a = offline().also { it.noMatchingSocket = true }
            a.afterState = GcmConnectionState.REPORTED_CONNECTED
            assertEquals(FcmReconnectResult.CONNECTED, FcmRecoveryCycle(a).checkConnection())
            val saved = a.store.read()
            assertFalse(saved.mcsConsumed)
            val last = saved.reconnect!!.attempts.single()
            a.authority.value = FcmRecoveryStoreCodec.decode(FcmRecoveryStoreCodec.encode(saved))
            a.afterState = GcmConnectionState.REPORTED_DISCONNECTED
            if (differentNetwork) a.route = FcmNetwork.WIFI
            a.elapsed += 32_000
            assertEquals(FcmReconnectResult.COOLDOWN, FcmRecoveryCycle(a).checkConnection())
            val delay = if (differentNetwork) 60_000L else 120_000L
            a.elapsed = last.elapsedMillis + delay - 21
            assertEquals(FcmReconnectResult.COOLDOWN, FcmRecoveryCycle(a).checkConnection())
            a.elapsed++
            assertEquals(FcmReconnectResult.REQUESTED, FcmRecoveryCycle(a).checkConnection())
            assertEquals(2, a.sends)
        }
    }

    @Test fun maintenanceNeedsFreshJointEvidenceAndNeverRollsPastAnUncertainReceipt() = runBlocking {
        for (reason in listOf(FcmRecoveryReason.TIMED_OUT, FcmRecoveryReason.AUTHORITY_LOST)) {
            val a = offline()
            suspend fun poll() = FcmRecoveryCycle(a).checkConnection()
            repeat(4) { assertEquals(FcmReconnectResult.REQUESTED, poll()); a.elapsed += 1_800_000 }
            a.socketsUnavailable = true
            assertEquals(FcmReconnectResult.OBSERVATION_UNCLEAR, poll())
            a.socketsUnavailable = false
            a.network = false
            assertEquals(FcmReconnectResult.NETWORK_UNAVAILABLE, poll())
            a.network = true
            a.allowed = false
            assertEquals(FcmReconnectResult.PROTECTION_OFF, poll())
            a.allowed = true
            a.result = FcmRecoveryResult(1, if (reason == FcmRecoveryReason.TIMED_OUT)
                FcmRecoveryStatus.UNKNOWN else FcmRecoveryStatus.NOT_SENT, reason)
            val expected = if (reason == FcmRecoveryReason.TIMED_OUT) FcmReconnectResult.UNKNOWN_RESULT
                else FcmReconnectResult.NOT_SENT
            assertEquals(expected, poll())
            a.authority.value = FcmRecoveryStoreCodec.decode(FcmRecoveryStoreCodec.encode(a.store.read()))
            a.elapsed += 86_400_000L
            a.route = FcmNetwork.WIFI
            assertEquals(expected, poll())
            assertEquals(5, a.sends)
        }
    }

    @Test fun pendingCancelledUnknownAndLegacyMarkersNeverAuthorizeRetry() = runBlocking {
        for (mode in 0..4) {
            val a = offline()
            val sample = a.sample(a.firstState)
            when (mode) {
                0 -> a.store.consume(sample, FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS)
                1 -> a.store.reserveReconnect(sample, a.elapsed, a.route, FcmReconnectTrigger.AUTOMATIC)
                2 -> {
                    a.result = FcmRecoveryResult(1, FcmRecoveryStatus.UNKNOWN, FcmRecoveryReason.TIMED_OUT)
                    FcmRecoveryCycle(a).run()
                }
                3 -> {
                    a.duringRequest = { throw CancellationException("lost bridge") }
                    assertThrows(CancellationException::class.java) { runBlocking { FcmRecoveryCycle(a).run() } }
                    a.duringRequest = null
                }
                else -> {
                    FcmRecoveryCycle(a).run()
                    a.authority.mcsMarker = a.authority.mcsMarker!!.copy(mcsConsumedAt = 50L)
                }
            }
            val sends = a.sends
            a.elapsed += 18_000_000L
            a.route = FcmNetwork.WIFI
            a.store.disable()
            a.store.confirm(FcmRecoveryPolicy.binding(sample))
            assertEquals("mode=$mode", FcmReconnectResult.UNKNOWN_RESULT, FcmRecoveryCycle(a).checkConnection())
            assertEquals(sends, a.sends)
        }
    }

    @Test fun automaticChecksNeverSendForUnknownNetworkOrOfflineProtection() = runBlocking {
        val a = offline()
        suspend fun check() = FcmRecoveryCycle(a).checkConnection()
        a.network = false
        assertEquals(FcmReconnectResult.NETWORK_UNAVAILABLE, check())
        a.network = true
        a.mcsNetwork = false
        assertEquals(FcmReconnectResult.NETWORK_UNAVAILABLE, check())
        a.mcsNetwork = true
        a.allowed = false
        assertEquals(FcmReconnectResult.PROTECTION_OFF, check())
        a.allowed = true
        a.unknownAfter = true
        assertEquals(FcmReconnectResult.OBSERVATION_UNCLEAR, check())
        assertEquals(0, a.sends)
        assertFalse(a.store.read().mcsConsumed)
        assertFalse(a.store.read().consumed)
    }

    @Test fun transientPrelaunchFailureCanRecoverButLostAuthorityCannotRetry() = runBlocking {
        for (reason in listOf(FcmRecoveryReason.NOT_DISCONNECTED, FcmRecoveryReason.BUSY,
            FcmRecoveryReason.IDENTITY_CHANGED, FcmRecoveryReason.AUTHORITY_LOST)) {
            val a = offline()
            a.result = FcmRecoveryResult(1, FcmRecoveryStatus.NOT_SENT, reason)
            FcmRecoveryCycle(a).run()
            a.elapsed += 125_000
            a.result = FcmRecoveryResult(1, FcmRecoveryStatus.REQUESTED, FcmRecoveryReason.COMMAND_ACCEPTED)
            FcmRecoveryCycle(a).run()
            assertEquals(if (reason in setOf(FcmRecoveryReason.BUSY, FcmRecoveryReason.NOT_DISCONNECTED)) 2 else 1, a.sends)
        }
    }

    @Test fun absentProductionCycleConsumesDispatchesOnceAndObservesConnection() = runBlocking {
        val access = Access(); FcmRecoveryCycle(access).run()
        assertEquals(listOf(false), access.retries)
        assertEquals(1, access.sends); assertEquals(2, access.reads)
        assertEquals(listOf(FcmRecoveryEventAction.OBSERVATION, FcmRecoveryEventAction.ATTEMPT_CONSUMED,
            FcmRecoveryEventAction.REQUEST_RESULT, FcmRecoveryEventAction.READBACK), access.records)
        assertFalse(access.authority.marker); assertFalse(access.store.read().consumed)
        val episode = access.journal.snapshot().episodes.single()
        assertEquals(FcmRecoveryEpisodeOutcome.CONNECTION_AFTER_REQUEST, episode.outcome)
        assertFalse(episode.requestPending); assertNotNull(episode.resultAtMillis)
        assertTrue(episode.resultElapsedMillis!! >= episode.requestElapsedMillis!!)
        assertEquals(true, access.finishedConnected); assertFalse(access.live!!.get())
    }

    @Test fun consumedAbsenceDoesNotRetryWithoutQualifiedConnection() = runBlocking {
        val access = Access().also { it.afterState = GcmConnectionState.SERVICE_ABSENT }
        FcmRecoveryCycle(access).run(); FcmRecoveryCycle(access).run()
        assertEquals(1, access.sends); assertTrue(access.store.read().consumed)
        assertEquals(FcmRecoveryEpisodeOutcome.OBSERVING, access.journal.snapshot().episodes.single().outcome)
    }

    @Test fun completeServiceReadbackRearmsWithoutInventingJointSocketRecoveryEvidence() = runBlocking {
        val access = Access().also { it.socketsUnavailable = true }
        FcmRecoveryCycle(access).run()
        assertEquals(1, access.sends)
        assertEquals(true, access.finishedConnected)
        assertFalse(access.store.read().consumed)
        assertNotEquals(FcmRecoveryEpisodeOutcome.CONNECTION_AFTER_REQUEST,
            access.journal.snapshot().episodes.single().outcome)
        // The following distinct service-absence opportunity can consume once again.
        access.reads = 0; access.afterState = GcmConnectionState.SERVICE_ABSENT
        FcmRecoveryCycle(access).run(); FcmRecoveryCycle(access).run()
        assertEquals(2, access.sends)
        assertTrue(access.store.read().consumed)
    }

    @Test fun unknownOrInadmissibleSourceNeverDispatchesMissingCandidate() = runBlocking {
        for (mode in 0..3) {
            val access = Access()
            when (mode) {
                0 -> { access.firstState = GcmConnectionState.REPORTED_DISCONNECTED; access.mcsNetwork = false }
                1 -> access.unknownFirst = true
                2 -> access.allowed = false
                3 -> access.admitted = false
            }
            FcmRecoveryCycle(access).run()
            assertEquals(0, access.sends); assertFalse(access.authority.marker)
        }
    }

    @Test fun installationBindingChangeCannotDispatch() = runBlocking {
        val access = Access(); access.authority.value = access.authority.value.copy(binding = "b".repeat(64))
        FcmRecoveryCycle(access).run(); assertTrue(access.bindingChanged); assertEquals(0, access.sends)
    }

    @Test fun inadmissibleInitialIdentityCannotStartQualifiedDiagnosticEpisode() = runBlocking {
        val access = Access().also { it.admitted = false }
        FcmRecoveryCycle(access).run()
        assertEquals(listOf(false), access.observationEligibility)
        assertTrue(access.journal.snapshot().episodes.isEmpty())
        assertEquals(0, access.sends)
    }

    @Test fun inadmissibleReadbackIdentityClosesOldRequestAssociation() = runBlocking {
        val access = Access().also { value -> value.duringRequest = { value.admitted = false } }
        FcmRecoveryCycle(access).run()
        assertEquals(listOf(true, false), access.observationEligibility)
        assertEquals(FcmRecoveryEpisodeOutcome.COVERAGE_GAP, access.journal.snapshot().episodes.single().outcome)
        assertEquals(FcmRecoveryEpisodeBlock.INELIGIBLE, access.journal.snapshot().episodes.single().lastBlock)
    }

    @Test fun hostEndsDuringRpcPreservesLateResultButNeverReadbacksOrCreditsRecovery() = runBlocking {
        val access = Access().also { it.duringRequest = { it.endHost() } }
        FcmRecoveryCycle(access).run()
        assertEquals(1, access.reads); assertEquals(1, access.sends); assertTrue(access.store.read().consumed)
        val episode = access.journal.snapshot().episodes.single()
        assertEquals(FcmRecoveryEpisodeOutcome.COVERAGE_GAP, episode.outcome)
        assertEquals(FcmRecoveryStatus.REQUESTED, episode.requestStatus); assertFalse(episode.requestPending)
        assertNotNull(episode.resultAtMillis); assertNull(access.finishedConnected); assertFalse(access.live!!.get())
    }

    @Test fun cancellationDuringRpcClosesLiveAuthorityAndPreservesUnknownOnOriginalGap() {
        val access = Access().also { a -> a.duringRequest = { a.endHost(); throw CancellationException("host ended") } }
        assertThrows(CancellationException::class.java) { runBlocking { FcmRecoveryCycle(access).run() } }
        val episode = access.journal.snapshot().episodes.single()
        assertEquals(FcmRecoveryEpisodeOutcome.COVERAGE_GAP, episode.outcome)
        assertEquals(FcmRecoveryStatus.UNKNOWN, episode.requestStatus)
        assertEquals(FcmRecoveryReason.CANCELLED, episode.reason); assertFalse(episode.requestPending)
        assertTrue(access.store.read().consumed); assertFalse(access.live!!.get()); assertEquals(1, access.reads)
    }

    @Test fun unknownReadbackCannotRearmOrCountAsRecovered() = runBlocking {
        val access = Access().also { it.unknownAfter = true }; FcmRecoveryCycle(access).run()
        assertTrue(access.store.read().consumed); assertEquals(false, access.finishedConnected)
        assertEquals(FcmRecoveryEpisodeOutcome.COVERAGE_GAP, access.journal.snapshot().episodes.single().outcome)
    }

    @Test fun optionalDiagnosticCallbackAndStorageFailuresNeverStopCoreRecovery() = runBlocking {
        for (callbackFailure in listOf(true, false)) {
            val access = Access().also { it.optionalThrows = callbackFailure; it.evidence.fail = !callbackFailure }
            FcmRecoveryCycle(access).run(); assertEquals(1, access.sends); assertEquals(true, access.finishedConnected)
            assertFalse(access.store.read().consumed); assertFalse(access.live!!.get())
        }
    }

    @Test fun failedMandatoryConsumePreventsDispatch() {
        val access = Access().also { it.authority.failConsume = true }
        assertThrows(IOException::class.java) { runBlocking { FcmRecoveryCycle(access).run() } }
        assertEquals(0, access.sends)
    }

    @Test fun freshDisconnectedUsesOnlyMcsOnceAndDoesNotConsumeAbsence() = runBlocking {
        val access = Access().also { it.firstState = GcmConnectionState.REPORTED_DISCONNECTED; it.afterState = it.firstState }
        FcmRecoveryCycle(access).run()
        assertEquals(listOf(FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS), access.operations)
        assertTrue(access.store.read().mcsConsumed); assertFalse(access.authority.marker)
        assertEquals(false, access.finishedConnected)
        assertEquals(FcmRecoveryStatus.REQUESTED, access.journal.snapshot().episodes.single().requestStatus)
        assertEquals(FcmRecoveryEpisodeOutcome.OBSERVING, access.journal.snapshot().episodes.single().outcome)
        FcmRecoveryCycle(access).run(); assertEquals(1, access.sends)
        assertEquals(FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS, access.journal.snapshot().episodes.single().requestOperation)
    }

    @Test fun exactDisconnectedWithUnknownSocketsConsumesMcsOnceAcrossRepeatedPollAndStoreRecreation() = runBlocking {
        val access = Access().also {
            it.firstState = GcmConnectionState.REPORTED_DISCONNECTED
            it.afterState = it.firstState
            it.socketsUnavailable = true
        }
        val original = access.sample(access.firstState)
        assertEquals(SocketObservation.UNKNOWN, original.observation)
        assertFalse(FcmRecoveryPolicy.disconnected(original, access.elapsed))
        FcmRecoveryCycle(access).run(); FcmRecoveryCycle(access).run()
        assertEquals(listOf(FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS), access.operations)
        assertEquals(1, access.sends)
        access.elapsed += 18_000_000L
        access.route = FcmNetwork.WIFI
        assertEquals(FcmReconnectResult.OBSERVATION_UNCLEAR, FcmRecoveryCycle(access).checkConnection())
        assertEquals(1, access.sends)
        val recreated = FcmRecoveryStore(access.authority)
        assertTrue(recreated.read().mcsConsumed)
        recreated.disable(); recreated.confirm(FcmRecoveryPolicy.binding(original))
        assertNull(recreated.consume(access.sample(access.firstState), FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS))
        assertFalse(recreated.read().consumed)
    }

    @Test fun unknownMcsResultWithUnknownSocketsCannotReplayWithoutNewCompleteConnectedReadback() = runBlocking {
        val access = Access().also {
            it.firstState = GcmConnectionState.REPORTED_DISCONNECTED
            it.afterState = it.firstState
            it.socketsUnavailable = true
            it.result = FcmRecoveryResult(1, FcmRecoveryStatus.UNKNOWN, FcmRecoveryReason.TIMED_OUT)
        }
        FcmRecoveryCycle(access).run(); FcmRecoveryCycle(access).run()
        assertEquals(1, access.sends)
        assertTrue(access.store.read().mcsConsumed)
        assertEquals(false, access.finishedConnected)
        access.reads = 0; access.unknownFirst = true
        FcmRecoveryCycle(access).run()
        assertEquals(1, access.sends)
        assertTrue(access.store.read().mcsConsumed)
    }

    @Test fun mcsCommandFailureAndUnknownReadbackCannotClaimConnectionOrReplayAttempt() = runBlocking {
        val access = Access().also {
            it.firstState = GcmConnectionState.REPORTED_DISCONNECTED; it.unknownAfter = true
            it.result = FcmRecoveryResult(1, FcmRecoveryStatus.UNKNOWN, FcmRecoveryReason.COMMAND_FAILED)
        }
        FcmRecoveryCycle(access).run()
        val request = access.journal.snapshot().episodes.first { it.requestOperation == FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS }
        assertEquals(FcmRecoveryStatus.UNKNOWN, request.requestStatus)
        assertEquals(FcmRecoveryReason.COMMAND_FAILED, request.reason)
        assertEquals(FcmRecoveryEpisodeOutcome.REQUEST_UNKNOWN, request.outcome)
        assertEquals(false, access.finishedConnected); assertTrue(access.store.read().mcsConsumed)
        assertTrue(access.journal.snapshot().episodes.none { it.outcome == FcmRecoveryEpisodeOutcome.CONNECTION_AFTER_REQUEST })
        access.unknownAfter = false; access.afterState = GcmConnectionState.REPORTED_DISCONNECTED
        FcmRecoveryCycle(access).run(); assertEquals(1, access.sends)
    }

    @Test fun mcsFailureThenServiceAbsentStillUsesLegacySendAndFreezesOriginalKind() = runBlocking {
        val access = Access().also {
            it.firstState = GcmConnectionState.REPORTED_DISCONNECTED; it.afterState = it.firstState
            it.result = FcmRecoveryResult(1, FcmRecoveryStatus.UNKNOWN, FcmRecoveryReason.TIMED_OUT)
        }
        FcmRecoveryCycle(access).run()
        access.afterState = GcmConnectionState.SERVICE_ABSENT
        FcmRecoveryCycle(access).run()
        assertEquals(listOf(FcmRecoveryOperation.PRESENT_DISCONNECTED_MCS, FcmRecoveryOperation.SERVICE_ABSENT_SEND), access.operations)
        assertTrue(access.store.read().mcsConsumed); assertTrue(access.store.read().consumed)
        val requests = access.journal.snapshot().episodes.filter { it.requestOperation != null }
        assertEquals(listOf(FcmRecoveryEpisodeKind.PRESENT_DISCONNECTED, FcmRecoveryEpisodeKind.SERVICE_ABSENT), requests.map { it.kind })
    }

    @Test fun mcsNetworkLossUnknownAndNewRuntimeCannotReplayConsumedAttempt() = runBlocking {
        val access = Access().also { it.firstState = GcmConnectionState.REPORTED_DISCONNECTED; it.afterState = it.firstState }
        access.mcsNetwork = false; FcmRecoveryCycle(access).run(); assertEquals(0, access.sends)
        access.mcsNetwork = true; FcmRecoveryCycle(access).run(); assertEquals(1, access.sends)
        access.unknownAfter = true; FcmRecoveryCycle(access).run()
        access.unknownAfter = false; FcmRecoveryCycle(access).run(); assertEquals(1, access.sends)
        access.store.disable(); access.store.confirm(FcmRecoveryPolicy.binding(access.sample(access.firstState)))
        FcmRecoveryCycle(access).run(); assertEquals(1, access.sends)
    }
}
