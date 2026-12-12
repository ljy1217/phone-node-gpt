package solana.alpenglow

import core.*
import java.math.BigInteger
import java.net.URI
import kotlin.math.min

class SolanaAlpenglowAdapter(
    private val config: SolanaAlpenglowConfig,
    private val http: HttpGetTransport = UrlGetTransport(),
    private val certificateProviders: List<CertificateProvider> = listOf(PipeCertificateProvider()),
    private val rankMapProviders: List<RankMapProvider> = listOf(PipeVotersRankMapProvider(), SolanaRpcRankMapProvider())
) : ChainAdapter {
    override val adapterId = "solana-alpenglow"
    private val chainIdentifier: String =
        if (config.expectedCluster == "devnet") SOLANA_DEVNET_CHAIN_ID else SOLANA_CHAIN_ID
    val evidenceVerifier = SolanaAlpenglowEvidenceVerifier()
    private val lock = Any()
    private var cachedTip: CachedTip? = null
    private var pendingSourceFailure: String? = null
    private var usedBytes = 0L
    private var lastUsage = DataUsage(0, config.dataLimitBytes)

    override fun currentEpoch(): Long = synchronized(lock) {
        failPendingSourceFailure()
        try { loadTip().certificate.epoch } catch (e: CrossSourceMismatch) { throw EvidenceMismatchException(e.reason) }
    }

    override fun latestFinalized(): FinalizedPoint = synchronized(lock) {
        failPendingSourceFailure()
        try { loadTip().point } catch (e: CrossSourceMismatch) { throw EvidenceMismatchException(e.reason) }
    }

    override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch = synchronized(lock) {
        val reasons = mutableListOf<String>()
        var rpcSetHash = ""
        try {
            val tip = loadTip()
            if (tip.point != point) return@synchronized EvidenceFetch(null, usage(), listOf("CERTIFICATE_TIP_MISMATCH"), tip.fingerprints)
            val cert = tip.certificate
            if (cert.cluster != null && cert.cluster != config.expectedCluster) return@synchronized EvidenceFetch(null, usage(), listOf("CERTIFICATE_CLUSTER_MISMATCH"), tip.fingerprints)
            if (cert.kind != "fast-finalization") {
                return@synchronized EvidenceFetch(null, usage(), listOf("UNVERIFIED_UNKNOWN_CERTIFICATE_KIND:${cert.kind}"), tip.fingerprints)
            }
            val mapResult = loadCrossCheckedRankMap(cert.epoch, cert.slot)
            rpcSetHash = fingerprintHash((tip.fingerprints + mapResult.fingerprints).distinct())
            val trust = trustSnapshot(mapResult.rankMap)
            val proof = buildProof(cert, mapResult.rankMap)
            val signatures = proof.signers.map { signer ->
                ProofSignature(proof.algorithm, signer.blsPublicKey, proof.message, proof.signature)
            }
            val evidence = FinalityEvidence.CommitteeSignatures(
                checkpoint = point,
                signatures = signatures,
                committeeHash = trust.canonicalHash(),
                rpcSetHash = rpcSetHash,
                chainIdentifier = chainIdentifier
            )
            EvidenceFetch(evidence, usage(), listOf("WARN:TRUST_LEVEL_USER_PINNED_RANK_MAP;SOURCE_COMPARISON_IS_NOT_AUTHENTICATION"), tip.fingerprints + mapResult.fingerprints)
        } catch (e: CrossSourceMismatch) {
            EvidenceFetch(null, usage(), listOf(e.reason), lastSourceFingerprints)
        } catch (e: UnsupportedCertificate) {
            EvidenceFetch(null, usage(), listOf("UNVERIFIED_CERTIFICATE_KIND:${e.message}"), lastSourceFingerprints)
        } catch (e: Exception) {
            val reason = when (e) {
                is HttpBodyTooLargeException -> "DATA_LIMIT_EXCEEDED"
                is HttpStatusException -> "HTTP_STATUS_${e.status}"
                is DataLimitExceededException -> "DATA_LIMIT_EXCEEDED"
                else -> "EVIDENCE_FETCH_FAILED:${e.javaClass.simpleName}:${e.message ?: "unknown"}"
            }
            EvidenceFetch(null, usage(), listOf(reason), lastSourceFingerprints)
        } finally {
            // A verification run must refresh its tip and rank map on the next invocation.
            cachedTip = null
            lastUsage = usage()
        }
    }

    override fun refreshTrust(current: TrustSnapshot): TrustSnapshot = synchronized(lock) {
        if (!current.chainIdentifier.isNullOrBlank() && current.chainIdentifier != chainIdentifier)
            throw EvidenceMismatchException("CHAIN_IDENTIFIER_MISMATCH")
        pendingSourceFailure = null
        try {
            val tip = loadTip()
            val map = loadCrossCheckedRankMap(tip.certificate.epoch, tip.certificate.slot).rankMap
            val trust = trustSnapshot(map)
            cachedTip = null
            lastUsage = usage()
            trust
        } catch (e: CrossSourceMismatch) {
            // Certificate/index disagreement must reach the core verification result as
            // an unverified mismatch. Rank-map disagreement remains a refresh failure.
            if (e.reason != "CERTIFICATE_INDEX_CERTIFICATE_MISMATCH") throw e
            pendingSourceFailure = e.reason
            cachedTip = null
            current
        }
    }

    override fun dataUsage(): DataUsage = synchronized(lock) { lastUsage }

    private var lastSourceFingerprints: List<String> = emptyList()

    private fun loadTip(): CachedTip {
        cachedTip?.let { return it }
        usedBytes = 0L
        // A certificate tip and its proof must agree across every configured host.
        // A single responder or silent fallback cannot produce a candidate checkpoint.
        val pointers = config.certificateSources.map { source ->
            val provider = certificateProviders.firstOrNull { it.supports(source) }
                ?: throw IllegalArgumentException("NO_CERTIFICATE_PROVIDER_FOR_SOURCE")
            val pointer = provider.latestFinalized(source) { url -> fetchText(url) }
            source to (provider to pointer)
        }
        val firstPointer = pointers.first().second.second
        if (pointers.any { (_, providerAndPointer) ->
                val other = providerAndPointer.second
                other.slot != firstPointer.slot || !other.blockId.equals(firstPointer.blockId, true) ||
                    (other.cluster != null && firstPointer.cluster != null && other.cluster != firstPointer.cluster)
            }) throw CrossSourceMismatch("CERTIFICATE_SOURCE_MISMATCH")
        val observations = pointers.map { (source, providerAndPointer) ->
            val provider = providerAndPointer.first
            val pointer = providerAndPointer.second
            if (pointer.cluster != null && pointer.cluster != config.expectedCluster)
                throw CrossSourceMismatch("CERTIFICATE_CLUSTER_MISMATCH")
            val certificate = provider.fetch(source, pointer.slot) { url -> fetchText(url) }
            if (certificate.cluster != null && certificate.cluster != config.expectedCluster)
                throw CrossSourceMismatch("CERTIFICATE_CLUSTER_MISMATCH")
            if (certificate.slot != pointer.slot || !certificate.blockId.equals(pointer.blockId, true))
                throw CrossSourceMismatch("CERTIFICATE_INDEX_CERTIFICATE_MISMATCH")
            source to certificate
        }
        val chosen = observations.first()
        val certificate = chosen.second
        if (observations.any { !sameCertificate(certificate, it.second) })
            throw CrossSourceMismatch("CERTIFICATE_SOURCE_MISMATCH")
        val point = FinalizedPoint(certificate.slot, certificate.blockId)
        val tip = CachedTip(chosen.first, point, certificate, observations.map { fingerprint(it.first) }.distinct().sorted())
        lastSourceFingerprints = tip.fingerprints
        cachedTip = tip
        return tip
    }

    private fun sameCertificate(a: AlpenglowCertificate, b: AlpenglowCertificate): Boolean {
        if (a.cluster != b.cluster || a.slot != b.slot || a.epoch != b.epoch ||
            !a.blockId.equals(b.blockId, true) || a.shredVersion != b.shredVersion ||
            a.kind != b.kind || a.footerSlot != b.footerSlot) return false
        fun aggregates(c: AlpenglowCertificate) = c.aggregates.map {
            "${it.votes}|${it.signature.hex()}|${it.bitmap.hex()}"
        }.sorted()
        return aggregates(a) == aggregates(b)
    }

    private fun loadCrossCheckedRankMap(epoch: Long, slot: Long): RankMapResult {
        if (config.rankMapSources.map { URI(it).host.lowercase() }.distinct().size < 2)
            throw CrossSourceMismatch("RANK_MAP_SOURCES_NOT_INDEPENDENT")
        val maps = config.rankMapSources.map { source ->
            val provider = rankMapProviders.firstOrNull { it.supports(source) }
                ?: throw IllegalArgumentException("NO_RANKMAP_PROVIDER_FOR_SOURCE")
            source to provider.fetch(source, epoch, slot) { url, body -> fetchText(url, body) }
        }
        if (maps.any { (_, map) -> map.cluster != null && map.cluster != config.expectedCluster })
            throw CrossSourceMismatch("RANK_MAP_CLUSTER_MISMATCH")
        val first = maps.first().second
        val summedStake = first.members.fold(BigInteger.ZERO) { acc, member -> acc + BigInteger.valueOf(member.stake) }
        if (first.epoch != epoch || first.members.size != first.members.map { it.rank }.distinct().size ||
            first.members.map { it.rank }.sorted() != first.members.indices.toList() ||
            first.members.any { it.stake < 0 || it.blsPublicKey.size != 48 || it.votePubkey.isBlank() || it.nodePubkey.isBlank() } ||
            summedStake != BigInteger.valueOf(first.totalStake))
            throw CrossSourceMismatch("RANK_MAP_SHAPE_MISMATCH")
        if (maps.any { !sameRankMap(first, it.second) }) throw CrossSourceMismatch("RANK_MAP_SOURCE_MISMATCH")
        val anchor = config.trustedRankMapAnchor ?: throw CrossSourceMismatch("RANK_MAP_TRUST_ANCHOR_REQUIRED")
        if (anchor.epoch != epoch || anchor.chainIdentifier != chainIdentifier)
            throw CrossSourceMismatch("RANK_MAP_TRUST_ANCHOR_CONTEXT_MISMATCH")
        if (rankMapCommitmentHash(first) != anchor.commitmentHash)
            throw CrossSourceMismatch("RANK_MAP_TRUST_ANCHOR_MISMATCH")
        return RankMapResult(first, maps.map { fingerprint(it.first) })
    }

    private fun fetchText(url: String, requestBody: String? = null): String {
        val remaining = config.dataLimitBytes - usedBytes
        if (remaining <= 0) throw DataLimitExceededException()
        val urlBytesPerAttempt = url.toByteArray(Charsets.UTF_8).size.toLong()
        val bodyBytesPerAttempt = requestBody?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L
        // Reserve request data for all retry slots before allowing any response body bytes.
        val retryRequestReserve = Math.multiplyExact(urlBytesPerAttempt + bodyBytesPerAttempt, MAX_HTTP_ATTEMPTS)
        val responseBudget = min(config.maxResponseBytes, remaining - retryRequestReserve)
        if (responseBudget <= 0) throw DataLimitExceededException()
        val response = if (requestBody == null) http.get(url, config.timeoutSeconds, responseBudget)
            else (http as? RpcJsonTransport)?.post(url, requestBody, config.timeoutSeconds, responseBudget)
                ?: throw IllegalArgumentException("RANK_MAP_RPC_TRANSPORT_MUST_SUPPORT_POST")
        val attempts = response.attempts.toLong().coerceIn(1L, MAX_HTTP_ATTEMPTS)
        val sentBytes = Math.addExact(
            Math.multiplyExact(urlBytesPerAttempt, attempts),
            maxOf(response.requestBytesSent, Math.multiplyExact(bodyBytesPerAttempt, attempts))
        )
        val receivedBytes = maxOf(response.responseBytesReceived, response.body.size.toLong())
        usedBytes = Math.addExact(usedBytes, Math.addExact(sentBytes, receivedBytes))
        if (usedBytes > config.dataLimitBytes) throw DataLimitExceededException()
        lastUsage = DataUsage(usedBytes, config.dataLimitBytes)
        if (response.status !in 200..299) throw HttpStatusException(response.status)
        return response.body.toString(Charsets.UTF_8)
    }

    private fun usage() = DataUsage(usedBytes, config.dataLimitBytes)

    private fun failPendingSourceFailure() {
        val failure = pendingSourceFailure ?: return
        pendingSourceFailure = null
        throw EvidenceMismatchException(failure)
    }

    private fun trustSnapshot(map: RankMap): TrustSnapshot = TrustSnapshot(
        epoch = map.epoch,
        members = map.members.sortedBy { it.rank }.map { TrustMember(it.rank.toString(), it.blsPublicKey.hex(), it.stake) },
        checkpoint = null,
        chainIdentifier = chainIdentifier
    )

    private fun buildProof(cert: AlpenglowCertificate, map: RankMap): AggregateProof {
        val bitmapProofs = cert.aggregates.map { aggregate -> decodeBitmap(aggregate.bitmap, map.members.size) to aggregate }
        if (cert.kind.lowercase().replace('_', '-') != "fast-finalization")
            throw UnsupportedCertificate("SLOW_FINALITY_REQUIRES_BLOCK_BOUND_NOTARIZATION_AND_FINALIZE_PAIR")
        val selected = bitmapProofs.firstOrNull { normalizeVote(it.second.votes) == "notarize" }
            ?: throw UnsupportedCertificate("FAST_NOTAR_AGGREGATE_MISSING")
        val message = notarMessage(cert.slot, base58Decode(cert.blockId), cert.shredVersion)
        val signerMembers = selected.first.map { map.members[it] }
        return AggregateProof("BLS12-381-AGG:NOTAR", message, selected.second.signature, signerMembers)
    }

    companion object {
        const val SOLANA_CHAIN_ID = "solana:mainnet-beta"
        const val SOLANA_DEVNET_CHAIN_ID = "solana:devnet"
    }
}

private data class CachedTip(val source: String, val point: FinalizedPoint, val certificate: AlpenglowCertificate, val fingerprints: List<String>)
private data class RankMapResult(val rankMap: RankMap, val fingerprints: List<String>)
private data class AggregateProof(val algorithm: String, val message: ByteArray, val signature: ByteArray,
                                  val signers: List<RankMember>)
private class CrossSourceMismatch(val reason: String) : RuntimeException(reason)
private class UnsupportedCertificate(reason: String) : RuntimeException(reason)

