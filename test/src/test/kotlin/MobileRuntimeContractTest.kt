import core.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.security.MessageDigest

class MobileRuntimeContractTest {
    private val chain = ChainRef("mobile1-test-chain", "testnet-a")
    private val anchorPoint = ChainCheckpoint(chain, "0", "genesis")
    private val currentPoint = ChainCheckpoint(chain, "10", "block-10")
    private val nextPoint = ChainCheckpoint(chain, "11", "block-11")
    private val anchor = TrustAnchor(chain, anchorPoint, "anchor-fixture", byteArrayOf(1, 2, 3))
    private val body = byteArrayOf(1, 2, 3)

    private fun source(id: String, assurance: IdentityAssurance = IdentityAssurance.CONFIGURED_REGISTRY) =
        SourceDescriptor(SourceIdentity(id, "operator-$id", "group-$id", assurance), "https://$id.example", "https")

    private val sources = listOf(source("source-a"), source("source-b"))

    private fun budget(
        maxRequests: Int = 2,
        maxAttempts: Int = 4,
        maxResponse: Long = 1024,
        maxReceived: Long = 2048,
        maxSent: Long = 1024,
        deadline: Long = 30_000
    ) = RunBudget(maxRequests, maxAttempts, maxResponse, maxReceived, maxSent, deadline)

    private fun comparator() = CheckpointComparator { previous, candidate ->
        val a = previous.position.toLongOrNull()
        val b = candidate.position.toLongOrNull()
        if (a == null || b == null) CheckpointOrder.INCOMPARABLE
        else when { b < a -> CheckpointOrder.BEFORE; b > a -> CheckpointOrder.AFTER; else -> CheckpointOrder.EQUAL }
    }

    private class FixturePlugin(
        private val chain: ChainRef,
        var assessment: PluginAssessment = PluginAssessment(ResultStatus.VERIFIED, ChainCheckpoint(chain, "11", "block-11"), "digest-11"),
        private val requestOverride: ((List<SourceDescriptor>, Long) -> List<EvidenceRequest>)? = null,
        private val assessOverride: ((TrustAnchor, ChainCheckpoint, List<EvidenceResponse>) -> PluginAssessment)? = null,
        sourcePolicy: SourcePolicy = SourcePolicy(),
        private val requestMaxResponseBytes: Long = 3
    ) : ChainPlugin {
        override val descriptor = ChainDescriptor(chain, CheckpointComparator { previous, candidate ->
            val a = previous.position.toLongOrNull()
            val b = candidate.position.toLongOrNull()
            if (a == null || b == null) CheckpointOrder.INCOMPARABLE
            else when { b < a -> CheckpointOrder.BEFORE; b > a -> CheckpointOrder.AFTER; else -> CheckpointOrder.EQUAL }
        }, sourcePolicy)
        override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>): List<EvidenceRequest> =
            requestOverride?.invoke(sources, requestMaxResponseBytes) ?: sources.map {
                EvidenceRequest(chain, it.identity.sourceId, "finality-proof", maxResponseBytes = requestMaxResponseBytes)
            }
        override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl): PluginAssessment {
            control.checkActive()
            return assessOverride?.invoke(anchor, current, responses) ?: assessment
        }
    }

    @Test fun guardedControlStopsForLowBattery() {
        val control = GuardedRunControl(BoundedRunControl(budget())) { RunSafetySample(false, 250, charging = true) }
        val error = runCatching { control.checkActive() }.exceptionOrNull()
        assertTrue(error is RunLimitException)
        assertEquals("BATTERY_LOW", (error as RunLimitException).reason)
    }

    @Test fun guardedControlStopsAtBatteryTemperatureLimit() {
        val control = GuardedRunControl(BoundedRunControl(budget())) { RunSafetySample(true, 400, charging = true) }
        val error = runCatching { control.checkActive() }.exceptionOrNull()
        assertTrue(error is RunLimitException)
        assertEquals("BATTERY_TEMPERATURE_LIMIT", (error as RunLimitException).reason)
    }

    @Test fun guardedControlAllowsSafeChargingSample() {
        val control = GuardedRunControl(BoundedRunControl(budget())) { RunSafetySample(true, 399, charging = true) }
        control.checkActive()
        control.reserveRequest()
        assertEquals(1, control.usage().requests)
    }

    @Test fun guardedControlStopsWhenChargerIsRemoved() {
        val control = GuardedRunControl(BoundedRunControl(budget())) { RunSafetySample(true, 250, charging = false) }
        val error = runCatching { control.checkActive() }.exceptionOrNull()
        assertTrue(error is RunLimitException)
        assertEquals("CHARGER_DISCONNECTED", (error as RunLimitException).reason)
    }

    @Test fun stagedWorkflowUsesBoundedGatewayAndRequiresBothEvidenceSources() {
        val plugin = object : EvidenceWorkflowPlugin {
            override val descriptor = ChainDescriptor(chain, comparator(), SourcePolicy(minSuccessfulSources = 2))
            override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>) = emptyList<EvidenceRequest>()
            override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl) =
                PluginAssessment(ResultStatus.ERROR, reasons = listOf("STAGED_PATH_EXPECTED"))
            override fun assessWithTransport(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>,
                exchange: EvidenceExchange, control: RunControl): PluginAssessment {
                val first = exchange.get(sources[0].identity.sourceId, "phase-one", 16)
                assertEquals("proof".toByteArray().toList(), first.body.toList())
                exchange.get(sources[1].identity.sourceId, "phase-two", 16)
                return PluginAssessment(ResultStatus.VERIFIED, nextPoint, "staged-evidence-digest")
            }
        }
        val transport = FixtureTransport(body = "proof".toByteArray())
        val result = MobileVerifier(mapOf(chain to plugin), transport).verify(
            MobileVerificationRequest(anchor, currentPoint, sources, budget(maxRequests = 2, maxAttempts = 2, maxResponse = 16, maxReceived = 32)))
        assertEquals(ResultStatus.VERIFIED, result.status)
        assertNotNull(result.verifiedRecord)
        assertEquals(2, result.requestCount)
        assertEquals(2, transport.calls)
    }

    @Test fun thermalLimitAfterProofAssessmentPreventsVerifiedRecord() {
        var temperature = 250
        val plugin = FixturePlugin(chain, assessOverride = { _, _, _ ->
            temperature = 400
            PluginAssessment(ResultStatus.VERIFIED, nextPoint, "proof-digest")
        })
        val controlFactory: (RunBudget) -> RunControl = { budget ->
            GuardedRunControl(BoundedRunControl(budget)) { RunSafetySample(true, temperature, charging = true) }
        }
        val result = MobileVerifier(mapOf(chain to plugin), FixtureTransport(body = byteArrayOf(1)), controlFactory)
            .verify(MobileVerificationRequest(anchor, currentPoint, sources, budget()))
        assertEquals(ResultStatus.UNVERIFIED, result.status)
        assertNull(result.verifiedRecord)
        assertNull(result.candidateUpdate)
        assertTrue(result.reasons.contains("BATTERY_TEMPERATURE_LIMIT"))
    }

    private class FixtureTransport(
        private val body: ByteArray = "proof".toByteArray(),
        private val status: Int? = 200,
        private val statusFor: ((SourceDescriptor) -> Int?)? = null,
        private val wrongChain: ChainRef? = null,
        private val sentBytes: Long = 0,
        private val attempts: Int = 1,
        private val cancelAfterResponse: String? = null,
        private val omitLedger: Boolean = false
    ) : EvidenceTransport {
        var calls = 0
        val calledSourceIds = mutableListOf<String>()
        override fun exchange(source: SourceDescriptor, request: EvidenceRequest, control: RunControl): EvidenceResponse {
            calls++
            calledSourceIds += source.identity.sourceId
            repeat(attempts) { control.reserveAttempt(sentBytes / attempts) }
            if (!omitLedger) control.recordReceived(body.size.toLong())
            val response = EvidenceResponse(
                chain = wrongChain ?: request.chain,
                sourceId = source.identity.sourceId,
                statusCode = statusFor?.invoke(source) ?: status,
                body = body,
                payloadBytesReceived = body.size.toLong(),
                payloadBytesSent = sentBytes,
                attempts = attempts,
                contentType = "application/octet-stream"
            )
            cancelAfterResponse?.let(control::cancel)
            return response
        }
    }

    private fun verify(
        plugin: ChainPlugin = FixturePlugin(chain),
        transport: EvidenceTransport = FixtureTransport(body),
        request: MobileVerificationRequest = MobileVerificationRequest(anchor, currentPoint, sources, budget())
    ) = MobileVerifier(mapOf(chain to plugin), transport).verify(request)

    @Test fun validEvidenceReturnsVerifiedAndEngineIssuedAdvanceToken() {
        val result = verify()
        assertEquals(ResultStatus.VERIFIED, result.status)
        val update = requireNotNull(result.candidateUpdate)
        assertEquals(currentPoint, update.previous)
        assertEquals(nextPoint, update.candidate)
        assertEquals("digest-11", update.evidenceDigest)
        val record = assertNotNull(result.verifiedRecord)
        assertEquals(ResultStatus.VERIFIED, record.status)
        assertEquals(chain, record.chain)
        assertEquals("anchor-fixture", record.trustAnchorId)
        assertEquals(sha256Hex(byteArrayOf(1, 2, 3)), record.trustAnchorHash)
        assertEquals(currentPoint, record.previousCheckpoint)
        assertEquals(nextPoint, record.verifiedCheckpoint)
        assertEquals("digest-11", record.evidenceDigest)
        assertEquals(6L, record.receivedBytes)
        assertEquals(0L, record.sentBytes)
        assertEquals(2, record.requestCount)
        assertEquals(2, record.attemptCount)
        assertEquals(64, record.sourceProvenanceDigest.length)
    }

    @Test fun pluginMismatchUnavailableAndErrorNeverIssueToken() {
        for (status in listOf(ResultStatus.MISMATCH, ResultStatus.UNVERIFIED, ResultStatus.ERROR)) {
            val plugin = FixturePlugin(chain, PluginAssessment(status, nextPoint, "digest-11", listOf("fixture-$status")))
            val result = verify(plugin)
            assertEquals(status, result.status)
            assertNull(result.candidateUpdate)
            assertNull(result.verifiedRecord)
        }
    }

    @Test fun wrongNetworkCurrentCheckpointIsMismatchBeforeTransport() {
        val wrongNetwork = ChainRef(chain.chainId, "mainnet")
        val request = MobileVerificationRequest(anchor, ChainCheckpoint(wrongNetwork, "10", "block-10"), sources, budget())
        val transport = FixtureTransport(body)
        val result = verify(transport = transport, request = request)
        assertEquals(ResultStatus.MISMATCH, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
        assertEquals(0, transport.calls)
    }

    @Test fun pluginNetworkMismatchIsRejectedBeforeTransport() {
        val other = ChainRef("mobile1-test-chain", "mainnet")
        val plugin = FixturePlugin(other, PluginAssessment(ResultStatus.VERIFIED, ChainCheckpoint(other, "11", "other-block"), "other-digest"))
        val transport = FixtureTransport(body)
        val result = verify(plugin, transport)
        assertEquals(ResultStatus.MISMATCH, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
        assertEquals(0, transport.calls)
    }

    @Test fun currentCheckpointBeforeTrustAnchorIsRejectedBeforeTransport() {
        val stale = ChainCheckpoint(chain, "-1", "old-block")
        val transport = FixtureTransport(body)
        val result = verify(transport = transport, request = MobileVerificationRequest(anchor, stale, sources, budget()))
        assertEquals(ResultStatus.MISMATCH, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
        assertEquals(0, transport.calls)
    }

    @Test fun missingOrDuplicateSourcesRemainUnverified() {
        val empty = verify(request = MobileVerificationRequest(anchor, currentPoint, emptyList(), budget()))
        assertEquals(ResultStatus.UNVERIFIED, empty.status)
        assertNull(empty.candidateUpdate)
        val duplicate = listOf(source("same"), source("same"))
        val repeated = verify(request = MobileVerificationRequest(anchor, currentPoint, duplicate, budget()))
        assertEquals(ResultStatus.UNVERIFIED, repeated.status)
        assertNull(repeated.candidateUpdate)
    }

    @Test fun unknownSourceAssuranceIsConditionalOnExplicitPluginPolicy() {
        // A profile with a cryptographically self-verifying proof may explicitly accept one source.
        val oneUnknown = listOf(source("self-verifying", IdentityAssurance.UNKNOWN))
        val allowed = verify(request = MobileVerificationRequest(anchor, currentPoint, oneUnknown, budget()))
        assertEquals(ResultStatus.VERIFIED, allowed.status)
        assertNotNull(allowed.candidateUpdate)
        assertNotNull(allowed.verifiedRecord)

        // A profile requiring configured independent operators refuses to issue requests without them.
        val requiresIndependentOperators = FixturePlugin(chain,
            sourcePolicy = SourcePolicy(minSuccessfulSources = 2, minConfiguredOperatorGroups = 2))
        val rejected = verify(requiresIndependentOperators, FixtureTransport(body), MobileVerificationRequest(anchor, currentPoint,
            listOf(source("untrusted-a", IdentityAssurance.UNKNOWN), source("untrusted-b", IdentityAssurance.UNKNOWN)), budget()))
        assertEquals(ResultStatus.UNVERIFIED, rejected.status)
        assertEquals(ResultStatus.VERIFIED, rejected.proofStatus)
        assertNull(rejected.candidateUpdate)
        assertNull(rejected.verifiedRecord)
    }

    @Test fun sourcePolicyRequiresMinimumSuccessfulDistinctSources() {
        val policy = FixturePlugin(chain, sourcePolicy = SourcePolicy(minSuccessfulSources = 2))
        val transport = FixtureTransport(body = byteArrayOf(1), statusFor = {
            if (it.identity.sourceId == "source-a") 503 else 200
        })
        val result = verify(policy, transport, MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(2, transport.calls, "later independent source must still be queried after a failed first source")
        assertEquals(ResultStatus.UNVERIFIED, result.status)
        assertEquals(ResultStatus.VERIFIED, result.proofStatus)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun duplicateRequestsToOneSourceCountAsOneSuccessfulSource() {
        val oneSource = listOf(source("only"))
        val plugin = FixturePlugin(chain,
            requestOverride = { _, maxResponse -> listOf(
                EvidenceRequest(chain, "only", "proof-a", maxResponseBytes = maxResponse),
                EvidenceRequest(chain, "only", "proof-b", maxResponseBytes = maxResponse)
            ) },
            sourcePolicy = SourcePolicy(minSuccessfulSources = 2))
        val transport = FixtureTransport(body = byteArrayOf(1))
        val result = verify(plugin, transport, MobileVerificationRequest(anchor, currentPoint, oneSource, budget(maxRequests = 2, maxAttempts = 2, maxResponse = 4, maxReceived = 8)))
        assertEquals(listOf("only", "only"), transport.calledSourceIds)
        assertEquals(ResultStatus.UNVERIFIED, result.status)
        assertEquals(ResultStatus.VERIFIED, result.proofStatus)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun userDeclaredOperatorNamesDoNotSatisfyConfiguredRegistryQuorum() {
        val declared = listOf(
            SourceDescriptor(SourceIdentity("declared-a", "operator-a", "net-a", IdentityAssurance.USER_DECLARED), "https://a.example", "https"),
            SourceDescriptor(SourceIdentity("declared-b", "operator-b", "net-b", IdentityAssurance.USER_DECLARED), "https://b.example", "https")
        )
        val plugin = FixturePlugin(chain, sourcePolicy = SourcePolicy(minSuccessfulSources = 2, minConfiguredOperatorGroups = 2, minConfiguredNetworkGroups = 2))
        val result = verify(plugin, FixtureTransport(body = byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, declared, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.UNVERIFIED, result.status)
        assertEquals(ResultStatus.VERIFIED, result.proofStatus)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun configuredIndependentGroupsCanSatisfyExplicitSourcePolicy() {
        val plugin = FixturePlugin(chain, sourcePolicy = SourcePolicy(minSuccessfulSources = 2, minConfiguredOperatorGroups = 2, minConfiguredNetworkGroups = 2))
        val result = verify(plugin, FixtureTransport(body = byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.VERIFIED, result.status)
        assertEquals(ResultStatus.VERIFIED, result.proofStatus)
        assertNotNull(result.candidateUpdate)
        assertNotNull(result.verifiedRecord)
    }

    @Test fun emptyRequestPlanIsUnverifiedAndDoesNotReachTransport() {
        val plugin = FixturePlugin(chain, requestOverride = { _, _ -> emptyList() })
        val transport = FixtureTransport(body)
        val result = verify(plugin, transport)
        assertEquals(ResultStatus.UNVERIFIED, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
        assertEquals(0, transport.calls)
    }

    @Test fun requestBudgetExceededStopsBeforeAnyNetworkCall() {
        val transport = FixtureTransport(body)
        val result = verify(transport = transport, request = MobileVerificationRequest(anchor, currentPoint, sources, budget(maxRequests = 1, maxAttempts = 1)))
        assertEquals(ResultStatus.ERROR, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
        assertEquals(0, transport.calls)
    }

    @Test fun attemptBudgetExceededFailsClosed() {
        val transport = FixtureTransport(body, attempts = 3)
        val result = verify(transport = transport, request = MobileVerificationRequest(anchor, currentPoint, sources, budget(maxAttempts = 2)))
        assertEquals(ResultStatus.ERROR, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun receivedByteBudgetOverrunFailsClosed() {
        val transport = FixtureTransport(body = byteArrayOf(1, 2, 3))
        val result = verify(transport = transport, request = MobileVerificationRequest(anchor, currentPoint, sources,
            budget(maxResponse = 3, maxReceived = 4)))
        assertEquals(ResultStatus.ERROR, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun sentByteBudgetOverrunFailsClosed() {
        val transport = FixtureTransport(body = byteArrayOf(1), sentBytes = 2)
        val result = verify(transport = transport, request = MobileVerificationRequest(anchor, currentPoint, sources,
            budget(maxResponse = 4, maxReceived = 8, maxSent = 1)))
        assertEquals(ResultStatus.ERROR, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun deadlineCancellationReturnsUnavailableWithoutToken() {
        val transport = FixtureTransport(body = byteArrayOf(1), cancelAfterResponse = "RUN_DEADLINE_EXCEEDED")
        val result = verify(transport = transport, request = MobileVerificationRequest(anchor, currentPoint, sources,
            budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.UNVERIFIED, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun mismatchedTransportChainCannotBeVerified() {
        val other = ChainRef("other-chain", "testnet-a")
        val result = verify(transport = FixtureTransport(body = byteArrayOf(1), wrongChain = other),
            request = MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.MISMATCH, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun rollbackAndEqualPositionConflictingRootAreRejected() {
        val before = FixturePlugin(chain, PluginAssessment(ResultStatus.VERIFIED, ChainCheckpoint(chain, "9", "block-9"), "digest-9"))
        val rollback = verify(before, FixtureTransport(byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.MISMATCH, rollback.status)
        assertNull(rollback.candidateUpdate)
        assertNull(rollback.verifiedRecord)
        val sameHeightOtherRoot = FixturePlugin(chain, PluginAssessment(ResultStatus.VERIFIED, ChainCheckpoint(chain, "10", "fork-10"), "fork-digest"))
        val conflict = verify(sameHeightOtherRoot, FixtureTransport(byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.MISMATCH, conflict.status)
        assertNull(conflict.candidateUpdate)
        assertNull(conflict.verifiedRecord)
    }

    @Test fun equalPositionSameBlockIsVerifiedButDoesNotIssueAdvanceToken() {
        val same = FixturePlugin(chain, PluginAssessment(ResultStatus.VERIFIED, currentPoint, "same-digest"))
        val result = verify(same, FixtureTransport(byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.VERIFIED, result.status)
        assertNull(result.candidateUpdate)
        val record = assertNotNull(result.verifiedRecord)
        assertEquals(currentPoint, record.verifiedCheckpoint)
    }

    @Test fun incomparableCheckpointOrderIsUnavailable() {
        val incomparable = FixturePlugin(chain, PluginAssessment(ResultStatus.VERIFIED, ChainCheckpoint(chain, "unknown", "block-x"), "digest-x"))
        val result = verify(incomparable, FixtureTransport(byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.UNVERIFIED, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun verifiedWithoutCandidateOrDigestFailsClosed() {
        val noCandidate = FixturePlugin(chain, PluginAssessment(ResultStatus.VERIFIED))
        val missing = verify(noCandidate, FixtureTransport(byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.ERROR, missing.status)
        assertNull(missing.candidateUpdate)
        assertNull(missing.verifiedRecord)
        val noDigest = FixturePlugin(chain, PluginAssessment(ResultStatus.VERIFIED, nextPoint, " "))
        val result = verify(noDigest, FixtureTransport(byteArrayOf(1)), MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.ERROR, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun checkpointUpdateHasPrivatePrimaryConstructorAndSyntheticBridgeOnly() {
        val constructors = VerifiedCheckpointUpdate::class.java.declaredConstructors
        assertTrue(constructors.any { java.lang.reflect.Modifier.isPrivate(it.modifiers) && !it.isSynthetic })
        assertTrue(constructors.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }.all {
            it.isSynthetic && it.parameterTypes.lastOrNull()?.name == "kotlin.jvm.internal.DefaultConstructorMarker"
        })
    }

    @Test fun responseLedgerMustMatchTransportAccounting() {
        val transport = FixtureTransport(body = byteArrayOf(1), omitLedger = true)
        val result = verify(transport = transport, request = MobileVerificationRequest(anchor, currentPoint, sources, budget(maxResponse = 4, maxReceived = 8)))
        assertEquals(ResultStatus.ERROR, result.status)
        assertNull(result.candidateUpdate)
        assertNull(result.verifiedRecord)
    }

    @Test fun verifiedRunRecordCanonicalBytesAreStableBoundedAndDoNotContainRawRoutes() {
        val first = assertNotNull(verify().verifiedRecord)
        val second = assertNotNull(verify().verifiedRecord)
        val canonical = first.canonicalBytes()
        assertTrue(canonical.size <= VerifiedRunRecord.MAX_CANONICAL_BYTES)
        assertTrue(canonical.contentEquals(first.canonicalBytes()))
        assertTrue(canonical.contentEquals(second.canonicalBytes()), "same verification input must encode deterministically")
        val binaryText = canonical.toString(Charsets.ISO_8859_1)
        assertFalse(binaryText.contains("https://source-a.example"))
        assertFalse(binaryText.contains("https://source-b.example"))
        assertFalse(binaryText.contains("secret-token"))
        assertEquals(VerifiedRunRecord.FORMAT_VERSION, java.nio.ByteBuffer.wrap(canonical).int)
        val changedEvidence = FixturePlugin(chain, PluginAssessment(ResultStatus.VERIFIED, nextPoint, "different-evidence-digest"))
        val altered = assertNotNull(verify(plugin = changedEvidence).verifiedRecord)
        assertFalse(canonical.contentEquals(altered.canonicalBytes()), "record encoding must bind evidence digest")
        assertFalse(first.evidenceDigest == altered.evidenceDigest)
    }

    @Test fun verifiedRunRecordHasPrivatePrimaryConstructorAndSyntheticBridgeOnly() {
        val constructors = VerifiedRunRecord::class.java.declaredConstructors
        assertTrue(constructors.any { java.lang.reflect.Modifier.isPrivate(it.modifiers) && !it.isSynthetic })
        assertTrue(constructors.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }.all {
            it.isSynthetic && it.parameterTypes.lastOrNull()?.name == "kotlin.jvm.internal.DefaultConstructorMarker"
        })
    }

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

}
