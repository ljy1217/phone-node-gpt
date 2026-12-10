package solana

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import core.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

data class RpcEndpoint(val id: String, val url: String)
data class FixedVoteMember(val voteAccount: String, val authorityKeyHex: String, val expectedStake: Long)
data class AdapterConfig(val endpoints: List<RpcEndpoint>, val fixedMembers: List<FixedVoteMember>, val snapshotEpoch: Long = 0, val scanLagSlots: Long = 32,
                         val scanMaxSlots: Long = 64, val dataLimitBytes: Long = 20L*1024*1024, val timeoutSeconds: Long = 8,
                         val maxStakeDeltaPercent:Int=5,val requireDistinctRpcHosts:Boolean=true)

/** Uses only public JSON-RPC methods. The caller supplies public RPC URLs; no service URL is embedded. */
class SolanaCompatibleAdapter(private val config: AdapterConfig, private val http: RpcTransport = UrlConnectionTransport, private val sigVerifier: SignatureVerifier = JvmEd25519Verifier()) : ChainAdapter {
    override val adapterId = "solana-compatible-v1"
    private val used = AtomicLong(0)
    private val fingerprints = mutableListOf<String>()
    private val voteRows = mutableMapOf<String, Long>()
    private val checkpoint = mutableMapOf<Long, FinalizedPoint>()
    private val errors = mutableListOf<String>()

    init {
        require(config.endpoints.size >= 2 && config.endpoints.map { it.id }.distinct().size == config.endpoints.size) { "TWO_DISTINCT_ENDPOINT_IDS_REQUIRED" }
        require(config.endpoints.map { endpointIdentity(it.url) }.distinct().size >= 2) { "TWO_DISTINCT_RPC_URLS_REQUIRED" }
        if(config.requireDistinctRpcHosts) require(config.endpoints.map{URI(it.url).host.lowercase()}.distinct().size>=2){"RPC_HOSTS_MUST_BE_INDEPENDENT"}
        require(config.fixedMembers.map { it.voteAccount }.distinct().size == config.fixedMembers.size)
        require(config.fixedMembers.all { it.voteAccount.isNotBlank() && it.authorityKeyHex.matches(Regex("[0-9a-fA-F]{64}")) && it.expectedStake >= 0 }) { "INVALID_PINNED_TRUST_MEMBER" }
        require(config.dataLimitBytes in 1..(20L*1024*1024))
        require(config.maxStakeDeltaPercent in 0..100)
    }

    override fun latestFinalized(): FinalizedPoint {
        val results = config.endpoints.map { ep -> call(ep, "getSlot", listOf(mapOf("commitment" to "finalized"))).asLong }
        if (results.distinct().size != 1) throw EvidenceMismatchException("RPC_SLOT_DISAGREEMENT")
        val tip = results.first(); val target = (tip - config.scanLagSlots).coerceAtLeast(0)
        val blocks = config.endpoints.take(2).map { getBlock(it, target, "none") }
        if (blocks.any { it == null }) throw IllegalStateException("CHECKPOINT_BLOCK_UNAVAILABLE")
        val hashes = blocks.map { it!!.get("blockhash")?.asString ?: throw IllegalStateException("CHECKPOINT_HASH_MISSING") }
        if (hashes.distinct().size != 1) throw EvidenceMismatchException("RPC_CHECKPOINT_HASH_DISAGREEMENT")
        val hash = hashes.first()
        return FinalizedPoint(target, hash)
    }

    override fun currentEpoch(): Long? {
        reset()
        val epochs = config.endpoints.take(2).map { call(it,"getEpochInfo",listOf(mapOf("commitment" to "finalized"))).asJsonObject.get("epoch").asLong }
        if (epochs.distinct().size != 1) throw EvidenceMismatchException("RPC_EPOCH_DISAGREEMENT")
        return epochs.first()
    }

    override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch {
        val reasons = mutableListOf<String>(); val endpoints = config.endpoints.take(2)
        try {
            val stakeViews = endpoints.map { ep -> voteRows[ep.id] = 0; call(ep,"getVoteAccounts",listOf(mapOf("commitment" to "finalized"))) }
            val parsed = stakeViews.map { parseStakeMap(it) }
            if (parsed[0] != parsed[1]) reasons += "RPC_STAKE_TABLE_DISAGREEMENT"
            val pinned = config.fixedMembers.associate { it.voteAccount to it.expectedStake }
            val currentTotal=parsed.first().values.fold(java.math.BigInteger.ZERO){a,v->a+java.math.BigInteger.valueOf(v)}
            val totalPinned = config.fixedMembers.sumOf { it.expectedStake }
            if (totalPinned <= 0) reasons += "EMPTY_TRUST_SET"
            if (currentTotal.signum()==0 || (java.math.BigInteger.valueOf(totalPinned).subtract(currentTotal).abs().multiply(java.math.BigInteger.valueOf(100)).compareTo(currentTotal.multiply(java.math.BigInteger.valueOf(config.maxStakeDeltaPercent.toLong())))>0)) reasons += "UNVERIFIED:RPC_STAKE_DELTA_OVER_${config.maxStakeDeltaPercent}_PERCENT"
            for(member in config.fixedMembers){
                val live=parsed.first()[member.voteAccount]?:0L
                val expected=java.math.BigInteger.valueOf(member.expectedStake)
                val delta=java.math.BigInteger.valueOf(live).subtract(expected).abs()
                if(expected.signum()==0&&delta.signum()>0 || expected.signum()>0&&delta.multiply(java.math.BigInteger.valueOf(100))>expected.multiply(java.math.BigInteger.valueOf(config.maxStakeDeltaPercent.toLong()))) reasons += "UNVERIFIED:RPC_MEMBER_STAKE_DELTA_OVER_${config.maxStakeDeltaPercent}_PERCENT:${member.voteAccount}"
            }
            val genesis=endpoints.map{call(it,"getGenesisHash",emptyList()).asString}
            if(genesis.distinct().size!=1) reasons += "RPC_GENESIS_HASH_DISAGREEMENT"
            // scan only a bounded finalized window after the checkpoint; no arbitrary/chain-specific RPC is used.
            val tip = endpoints.map { call(it,"getSlot",listOf(mapOf("commitment" to "finalized"))).asLong }.min()
            val end = minOf(tip, point.height + config.scanMaxSlots)
            val blockLists = endpoints.map { call(it,"getBlocks",listOf(point.height+1,end,mapOf("commitment" to "finalized"))).asJsonArray }
            val slotsA = longs(blockLists[0]); val slotsB = longs(blockLists[1])
            if (slotsA != slotsB) reasons += "RPC_BLOCK_LIST_DISAGREEMENT"
            val collected = mutableListOf<SignedVote>()
            val canonicalHashes = mutableMapOf(point.height to point.blockHash)
            val members = config.fixedMembers.associateBy { it.voteAccount }
            var thresholdReached=false
            for (slot in slotsA.distinct().sorted()) {
                val blocks = listOf(getBlock(endpoints[0],slot,"full"),getBlock(endpoints[1],slot,"none"))
                if (blocks.any { it == null }) { reasons += "RPC_BLOCK_MISSING:$slot"; continue }
                if ((blocks[0]!!.get("blockhash")?.asString) != (blocks[1]!!.get("blockhash")?.asString)) { reasons += "RPC_BLOCKHASH_DISAGREEMENT:$slot"; continue }
                val parsedBlock = blocks[0]!!
                val observedHash=parsedBlock.get("blockhash")?.asString
                if (observedHash == null) { reasons += "BLOCK_HASH_MISSING:$slot"; continue }
                canonicalHashes[slot] = observedHash
                for (tx in parsedBlock.getAsJsonArray("transactions")) {
                    try { parseVote(tx, members, point, canonicalHashes)?.let { collected += it } }
                    catch (e: Exception) { errors += "SKIPPED_UNKNOWN_OR_INVALID_VOTE_FORMAT:${e.javaClass.simpleName}:${e.message}" }
                    val total=config.fixedMembers.fold(java.math.BigInteger.ZERO){a,m->a+java.math.BigInteger.valueOf(m.expectedStake)}
                    val rootWeight=collected.filter{it.rootSlot!=null&&it.rootSlot!!>=point.height}.map{it.subject}.distinct().sumOf{members[it]?.expectedStake?:0L}
                    if(total.signum()>0&&java.math.BigInteger.valueOf(rootWeight).multiply(java.math.BigInteger.valueOf(3))>=total.multiply(java.math.BigInteger.valueOf(2))){thresholdReached=true;break}
                }
                if(thresholdReached) break
            }
            reasons += errors.map { "WARN:$it" }
            val rpcIds = endpoints.map { sha256(endpointIdentity(it.url)) }.distinct().sorted()
            val rpcHash = sha256(rpcIds.joinToString("\n"))
            val trustHash = TrustSnapshot(config.snapshotEpoch,config.fixedMembers.map { TrustMember(it.voteAccount,it.authorityKeyHex,it.expectedStake) },chainIdentifier=genesis.firstOrNull()).canonicalHash()
            fingerprints.clear(); fingerprints += rpcIds
            val evidence = FinalityEvidence.StakeVotes(point,collected,rpcHash,trustHash,canonicalHashes,genesis.firstOrNull().orEmpty(),config.snapshotEpoch,adapterId)
            return EvidenceFetch(evidence, DataUsage(used.get(),config.dataLimitBytes), reasons, fingerprints.toList())
        } catch (e: DataLimitExceededException) { return EvidenceFetch(null,DataUsage(used.get(),config.dataLimitBytes),listOf("DATA_LIMIT_EXCEEDED"),fingerprints.toList()) }
        catch (e: Exception) { return EvidenceFetch(null,DataUsage(used.get(),config.dataLimitBytes),listOf("RPC_FAILURE:${e.javaClass.simpleName}:${e.message}"),fingerprints.toList()) }
    }
    override fun refreshTrust(current: TrustSnapshot) = current // Trust is intentionally pinned in caller-supplied config; network cannot silently rotate it.
    override fun dataUsage() = DataUsage(used.get(),config.dataLimitBytes)

    private fun parseStakeMap(o: com.google.gson.JsonElement): Map<String,Long> {
        val result=mutableMapOf<String,Long>(); val root=o.asJsonObject
        for (bucket in listOf("current","delinquent")) for (row in root.getAsJsonArray(bucket)) {
            val v=row.asJsonObject; val key=v.get("votePubkey").asString; val n=v.get("activatedStake").asLong
            if (result.put(key,n)!=null) errors += "DUPLICATE_STAKE_ROW:$key"
        }
        return result
    }
    private fun parseVote(tx: com.google.gson.JsonElement, members: Map<String,FixedVoteMember>, point: FinalizedPoint, canonicalHashes: Map<Long,String>): SignedVote? {
        val obj=tx.asJsonObject; val meta=obj.getAsJsonObject("meta") ?: return null; if(!meta.get("err").isJsonNull) return null
        // getBlock(base64) encodes transaction as [base64, "base64"]. Gson represents the array directly.
        val arr=obj.get("transaction").asJsonArray
        val wire=Base64.getDecoder().decode(arr[0].asString); val decoded=decodeLegacy(wire)
        val instructions=decoded.instructions
        for (ix in instructions) {
            if (decoded.keys.getOrNull(ix.programIndex) != VOTE_PROGRAM) continue
            val voteAccount=decoded.keys.getOrNull(ix.accountIndices.firstOrNull()?.toInt() ?: -1) ?: continue
            val trusted=members[voteAccount] ?: continue
            val authorityIndex=ix.accountIndices.getOrNull(1)?.toInt() ?: continue
            val authority=decoded.keys.getOrNull(authorityIndex) ?: continue
            if (!authority.equals(hexToBase58(trusted.authorityKeyHex),true)) { errors += "AUTHORITY_CHANGED:$voteAccount"; continue }
            val signerIndex=decoded.keys.take(decoded.requiredSignatures).indexOf(authority)
            if (signerIndex < 0) { errors += "VOTE_AUTHORITY_NOT_TRANSACTION_SIGNER:$voteAccount"; continue }
            val voteData=decodeVoteData(ix.data); val voted=voteData.slots.maxOrNull() ?: continue
            // Root-bearing updates prove S when root >= S. Legacy Vote/VoteSwitch
            // carry a bank hash but no root; they are retained only as auxiliary
            // evidence when S is explicitly in their voted-slot list.
            if (voteData.rootSlot == null && point.height !in voteData.slots) continue
            val signature=decoded.signatures.getOrNull(signerIndex) ?: continue
            if(!sigVerifier.verify("Ed25519",decodeHex(trusted.authorityKeyHex),decoded.message,signature)){errors += "BAD_ORIGINAL_MESSAGE_SIGNATURE:$voteAccount";continue}
            return SignedVote(voteAccount,trusted.authorityKeyHex,voted,voteData.bankHash,decoded.message,signature,voteData.slots,voteData.rootSlot,voteData.instructionType)
        }
        return null
    }
    private fun getBlock(ep:RpcEndpoint, slot:Long, transactionDetails:String="full"):JsonObject? = try {
        val v=call(ep,"getBlock",listOf(slot,mapOf("commitment" to "finalized","encoding" to "base64","transactionDetails" to transactionDetails,"rewards" to false,"maxSupportedTransactionVersion" to 1)))
        if(v.isJsonNull) null else v.asJsonObject
    } catch (e: DataLimitExceededException) { throw e } catch (_: Exception) { null }
    private fun call(ep:RpcEndpoint, method:String, params:List<Any>):com.google.gson.JsonElement {
        val requestBody=com.google.gson.Gson().toJson(mapOf("jsonrpc" to "2.0","id" to 1,"method" to method,"params" to params))
        val requestBytes=requestBody.toByteArray(Charsets.UTF_8)
        val before=used.get();if(before+requestBytes.size>config.dataLimitBytes||before+requestBytes.size>20L*1024*1024)throw DataLimitExceededException()
        used.addAndGet(requestBytes.size.toLong())
        val remaining=(minOf(config.dataLimitBytes,20L*1024*1024)-used.get()).coerceAtLeast(0)
        val response=http.post(ep.url,requestBytes,config.timeoutSeconds,remaining)
        val bodyBytes=response.body
        val n=used.addAndGet(bodyBytes.size.toLong())
        val sourceFingerprint=sha256(endpointIdentity(ep.url))
        if(sourceFingerprint !in fingerprints) fingerprints += sourceFingerprint
        if(n>config.dataLimitBytes || n>20L*1024*1024) throw DataLimitExceededException()
        if(response.status !in 200..299) throw IllegalStateException("HTTP_${response.status}")
        val json=JsonParser.parseString(bodyBytes.toString(Charsets.UTF_8)).asJsonObject
        if(json.has("error")) throw IllegalStateException("JSON_RPC_ERROR:${json.get("error")}")
        return json.get("result") ?: throw IllegalStateException("RPC_RESULT_MISSING")
    }
    private fun reset(){ used.set(0); fingerprints.clear(); errors.clear() }
    private fun longs(a:JsonArray)=a.map { it.asLong }
    private fun canonical(o:JsonObject)=com.google.gson.Gson().toJson(o)
    private data class Ix(val programIndex:Int,val accountIndices:ByteArray,val data:ByteArray)
    private data class Message(val requiredSignatures:Int,val keys:List<String>,val instructions:List<Ix>,val message:ByteArray,val signatures:List<ByteArray>)
    private fun decodeLegacy(wire:ByteArray):Message {
        val c=Cursor(wire); val sigCount=c.shortVec(); val sigs=List(sigCount){c.bytes(64)}; val msgStart=c.p
        val first=c.u8(); if(first and 0x80 != 0) throw IllegalArgumentException("VERSIONED_TX_UNSUPPORTED")
        val required=first; c.u8(); c.u8(); val keyCount=c.shortVec(); val keys=List(keyCount){base58(c.bytes(32))}; c.bytes(32)
        val ixCount=c.shortVec(); val ix=List(ixCount){ val program=c.u8(); val ac= c.bytes(c.shortVec()); val data=c.bytes(c.shortVec()); Ix(program,ac,data) }
        if(c.p != wire.size) throw IllegalArgumentException("TRAILING_TX_BYTES")
        return Message(required,keys,ix,wire.copyOfRange(msgStart,wire.size),sigs)
    }
    private fun decodeVoteData(data:ByteArray)=SolanaVoteInstructionParser.parse(data)
    private class Cursor(val b:ByteArray){var p=0; fun u8()=b[p++].toInt() and 255; fun u32():Int=ByteBuffer.wrap(bytes(4)).order(ByteOrder.LITTLE_ENDIAN).int; fun i64():Long=ByteBuffer.wrap(bytes(8)).order(ByteOrder.LITTLE_ENDIAN).long; fun u64Count():Int { val n=ByteBuffer.wrap(bytes(8)).order(ByteOrder.LITTLE_ENDIAN).long; require(n in 0..100000); return n.toInt() }; fun shortVec():Int { var x=0;var shift=0;while(true){val z=u8();x=x or ((z and 0x7f) shl shift);if(z and 0x80==0)return x;shift+=7;require(shift<=21)} }; fun varint():Long { var x=0L;var shift=0;while(true){val z=u8();require(shift<64);x=x or ((z and 0x7f).toLong() shl shift);if(z and 0x80==0)return x;shift+=7} }; fun optionI64():Long?=when(u8()){0->null;1->i64();else->throw IllegalArgumentException("INVALID_OPTION_TAG")}; fun compactLockouts(base:Long=0):List<Long>{val n=shortVec();require(n in 0..100000);var last=base;return List(n){val delta=varint();val slot=Math.addExact(last,delta);varint();last=slot;slot}}; fun bytes(n:Int):ByteArray {require(n>=0&&p+n<=b.size);return b.copyOfRange(p,p+n).also{p+=n}} }
    private fun base58(bytes:ByteArray):String { val alpha="123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"; var n=java.math.BigInteger(1,bytes); val sb=StringBuilder(); while(n>java.math.BigInteger.ZERO){val qr=n.divideAndRemainder(java.math.BigInteger.valueOf(58));sb.append(alpha[qr[1].toInt()]);n=qr[0]}; for(b in bytes.takeWhile{it==0.toByte()})sb.append('1');return sb.reverse().toString() }
    private fun hexToBase58(hex:String)=runCatching{base58(hex.chunked(2).map{it.toInt(16).toByte()}.toByteArray())}.getOrDefault("")
    companion object {
        const val VOTE_PROGRAM="Vote111111111111111111111111111111111111111"
        private fun endpointIdentity(url:String):String { val u=URI(url); return "${u.scheme?.lowercase()}://${u.host?.lowercase()}:${u.port.takeIf{it>=0} ?: if(u.scheme=="https")443 else 80}${u.path.orEmpty()}" }
    }
}

data class ParsedVoteInstruction(val instructionType:String,val discriminant:Int,val slots:List<Long>,val bankHash:String,val rootSlot:Long?)

/** Decoder for Agave vote instruction wire data; exposed so captured real vectors exercise the same parser. */
object SolanaVoteInstructionParser {
    fun parse(data:ByteArray):ParsedVoteInstruction {
        val c=VoteCursor(data);val id=c.u32()
        val result=when(id){
            2,6->{val n=c.u64Count();val slots=List(n){c.i64()};val hash=base58(c.bytes(32));c.optionI64();if(id==6)c.bytes(32);ParsedVoteInstruction(if(id==2)"Vote" else "VoteSwitch",id,slots,hash,null)}
            8,9->{val n=c.u64Count();val slots=List(n){val s=c.i64();c.u32();s};val root=c.optionI64();val hash=base58(c.bytes(32));c.optionI64();if(id==9)c.bytes(32);ParsedVoteInstruction(if(id==8)"UpdateVoteState" else "UpdateVoteStateSwitch",id,slots,hash,root)}
            12,13->{val root=c.i64().takeIf{it>0};val slots=c.compactLockouts(root?:0);val hash=base58(c.bytes(32));c.optionI64();if(id==13)c.bytes(32);ParsedVoteInstruction(if(id==12)"CompactUpdateVoteState" else "CompactUpdateVoteStateSwitch",id,slots,hash,root)}
            14,15->{val root=c.i64().takeIf{it>0};val slots=c.compactLockouts(root?:0);val hash=base58(c.bytes(32));c.optionI64();c.bytes(32);if(id==15)c.bytes(32);ParsedVoteInstruction(if(id==14)"TowerSync" else "TowerSyncSwitch",id,slots,hash,root)}
            else->throw IllegalArgumentException("UNSUPPORTED_VOTE_INSTRUCTION:$id")
        }
        require(c.position==data.size){"TRAILING_VOTE_INSTRUCTION_BYTES"}
        return result
    }
    private class VoteCursor(private val b:ByteArray){var position=0;private set
        fun u8()=b[position++].toInt() and 255
        fun bytes(n:Int):ByteArray{require(n>=0&&position+n<=b.size);return b.copyOfRange(position,position+n).also{position+=n}}
        fun u32():Int=ByteBuffer.wrap(bytes(4)).order(ByteOrder.LITTLE_ENDIAN).int
        fun i64():Long=ByteBuffer.wrap(bytes(8)).order(ByteOrder.LITTLE_ENDIAN).long
        fun u64Count():Int{val n=i64();require(n in 0..100000);return n.toInt()}
        fun shortVec():Int{var x=0;var shift=0;while(true){val z=u8();x=x or((z and 127) shl shift);if(z and 128==0)return x;shift+=7;require(shift<=21)}}
        fun varint():Long{var x=0L;var shift=0;while(true){val z=u8();require(shift<64);x=x or((z and 127).toLong() shl shift);if(z and 128==0)return x;shift+=7}}
        fun optionI64():Long?=when(u8()){0->null;1->i64();else->throw IllegalArgumentException("INVALID_OPTION_TAG")}
        fun compactLockouts(base:Long=0):List<Long>{val n=shortVec();require(n in 0..100000);var last=base;return List(n){val delta=varint();val s=Math.addExact(last,delta);varint();last=s;s}}
    }
    private fun base58(bytes:ByteArray):String{val alpha="123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";var n=java.math.BigInteger(1,bytes);val out=StringBuilder();while(n>java.math.BigInteger.ZERO){val qr=n.divideAndRemainder(java.math.BigInteger.valueOf(58));out.append(alpha[qr[1].toInt()]);n=qr[0]};for(b in bytes.takeWhile{it==0.toByte()})out.append('1');return out.reverse().toString()}
}

/** Minimal HTTP transport so the adapter runs on both JVM and Android (no java.net.http). */
data class RpcResponse(val status:Int, val body:ByteArray)
fun interface RpcTransport { fun post(url:String, body:ByteArray, timeoutSeconds:Long, maxBytes:Long): RpcResponse }
object UrlConnectionTransport : RpcTransport {
    /** Public RPCs rate-limit (HTTP 429/503). Retry a few times with bounded backoff. */
    override fun post(url:String, body:ByteArray, timeoutSeconds:Long, maxBytes:Long): RpcResponse {
        var wait=1000L
        repeat(3) {
            val r=once(url,body,timeoutSeconds,maxBytes)
            if(r.status!=429 && r.status!=503) return r
            Thread.sleep(wait); wait*=2
        }
        return once(url,body,timeoutSeconds,maxBytes)
    }
    private fun once(url:String, body:ByteArray, timeoutSeconds:Long, maxBytes:Long): RpcResponse {
        val c=java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            c.instanceFollowRedirects=false
            c.connectTimeout=(timeoutSeconds*1000).toInt(); c.readTimeout=(timeoutSeconds*1000).toInt()
            c.requestMethod="POST"; c.doOutput=true
            c.setRequestProperty("Content-Type","application/json")
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            val status=c.responseCode
            val stream=(if(status in 200..299) c.inputStream else c.errorStream) ?: return RpcResponse(status,ByteArray(0))
            val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(8192); val cap=maxBytes+1
            stream.use { ins -> while(out.size()<cap){ val n=ins.read(buf,0,minOf(buf.size.toLong(),cap-out.size()).toInt()); if(n<0)break; out.write(buf,0,n) } }
            return RpcResponse(status,out.toByteArray())
        } finally { c.disconnect() }
    }
}
