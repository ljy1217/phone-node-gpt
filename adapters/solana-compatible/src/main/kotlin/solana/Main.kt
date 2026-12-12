package solana

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import core.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/** CLI input is local config only; endpoint URLs are chosen by the operator. */
fun main(args:Array<String>) {
    if(args.size!=1){System.err.println("Usage: verifier <config.json>");return}
    try {
        val root=JsonParser.parseString(Files.readString(Path.of(args[0]))).asJsonObject
        val endpoints=root.getAsJsonArray("endpoints").map { val o=it.asJsonObject;RpcEndpoint(o.get("id").asString,o.get("url").asString) }
        val trustPath=root.get("trustSnapshotFile")?.asString?:throw IllegalArgumentException("TRUST_SNAPSHOT_FILE_REQUIRED")
        val trustJson=JsonParser.parseString(Files.readString(Path.of(trustPath))).asJsonObject
        if(trustJson.get("humanReviewed")?.asBoolean!=true) throw IllegalArgumentException("TRUST_SNAPSHOT_REQUIRES_HUMAN_REVIEW")
        val snapshotEpoch=trustJson.get("epoch").asLong
        val members=trustJson.getAsJsonArray("members").map { o->val v=o.asJsonObject;FixedVoteMember(v.get("voteAccount").asString,v.get("authorityKeyHex").asString,v.get("stakeLamports").asLong) }
        val config=AdapterConfig(endpoints,members,snapshotEpoch=snapshotEpoch,
            scanLagSlots=root.get("scanLagSlots")?.asLong?:32,
            scanMaxSlots=root.get("scanMaxSlots")?.asLong?:64,
            dataLimitBytes=root.get("dataLimitBytes")?.asLong?:20L*1024*1024,
            timeoutSeconds=root.get("timeoutSeconds")?.asLong?:8,
            maxStakeDeltaPercent=root.get("maxStakeDeltaPercent")?.asInt?:5)
        val trust=TrustSnapshot(config.snapshotEpoch,members.map{TrustMember(it.voteAccount,it.authorityKeyHex,it.expectedStake)},chainIdentifier=trustJson.get("chainIdentifier")?.asString)
        if(trustJson.get("snapshotHash")?.asString!=trust.canonicalHash()) throw IllegalArgumentException("TRUST_SNAPSHOT_HASH_MISMATCH")
        val adapter=SolanaCompatibleAdapter(config)
        val result=VerificationEngine(JvmEd25519Verifier()).verify(adapter,trust)
        val report=linkedMapOf<String,Any?>("status" to result.status.name.lowercase(),"reasons" to result.reasons,"dataUsageBytes" to adapter.dataUsage().bytes)
        result.record?.let { report["attestation"] = linkedMapOf("slot" to it.slot,"blockHash" to it.blockHash,"voteSignaturesHash" to it.voteSignaturesHash,
            "stakeNumerator" to it.stakeNumerator,"stakeDenominator" to it.stakeDenominator,"rpcListHash" to it.rpcListHash,
            "status" to it.status.name.lowercase(),"recordFormatVersion" to it.recordFormatVersion,"chainIdentifier" to it.chainIdentifier,
            "adapterName" to it.adapterName,"trustEpoch" to it.trustEpoch,"trustSnapshotHash" to it.trustSnapshotHash,
            "blockHashSource" to it.blockHashSource,"canonicalBytesBase64" to Base64.getEncoder().encodeToString(it.canonicalBytes())) }
        println(GsonBuilder().setPrettyPrinting().create().toJson(report))
    } catch(e:Exception) { println(GsonBuilder().setPrettyPrinting().create().toJson(mapOf("status" to "error","reasons" to listOf("${e.javaClass.simpleName}:${e.message?:"unknown"}")))) }
}
