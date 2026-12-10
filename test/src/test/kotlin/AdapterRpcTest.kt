import com.google.gson.Gson
import com.sun.net.httpserver.HttpServer
import core.*
import solana.*
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdapterRpcTest {
    private val members=listOf(FixedVoteMember("Vote111", "11".repeat(32),70),FixedVoteMember("Vote222", "22".repeat(32),30))
    private inner class FixtureServer(private val changeStake:Boolean=false, private val delayMs:Long=0, private val bigVoteReply:Boolean=false, private val largeBlockBytes:Int=0) : AutoCloseable {
        private val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val url:String get()="http://127.0.0.1:${server.address.port}"
        init { server.createContext("/") { x ->
            if(delayMs>0) Thread.sleep(delayMs)
            val req=Gson().fromJson(x.requestBody.readBytes().toString(StandardCharsets.UTF_8),Map::class.java)
            val method=req["method"] as String; val params=req["params"] as List<*>
            val result:Any=when(method){
                "getSlot" -> 100
                "getEpochInfo" -> mapOf("epoch" to 0)
                "getGenesisHash" -> "devnet-genesis"
                "getBlock" -> if(largeBlockBytes>0 && (params[1] as Map<*,*>)["transactionDetails"]=="full") mapOf("blockhash" to "hash-${(params[0] as Number).toLong()}","transactions" to emptyList<Any>(),"testPadding" to "x".repeat(largeBlockBytes)) else mapOf("blockhash" to "hash-${(params[0] as Number).toLong()}","transactions" to emptyList<Any>())
                "getVoteAccounts" -> {
                    val rows=members.mapIndexed{i,m->mapOf("votePubkey" to m.voteAccount,"nodePubkey" to "identity-$i","activatedStake" to (if(changeStake && i==0) 99 else m.expectedStake),"commission" to 0,"epochVoteAccount" to true,"lastVote" to 100,"rootSlot" to 90)}
                    val o=mapOf("current" to rows,"delinquent" to emptyList<Any>())
                    if(bigVoteReply) mapOf("current" to (rows + mapOf("padding" to "x".repeat(5000))),"delinquent" to emptyList<Any>()) else o
                }
                "getBlocks" -> if(largeBlockBytes>0) listOf(69L) else emptyList<Long>()
                else -> error("unexpected rpc $method")
            }
            val response=Gson().toJson(mapOf("jsonrpc" to "2.0","id" to 1,"result" to result)).toByteArray()
            x.responseHeaders.add("Content-Type","application/json"); x.sendResponseHeaders(200,response.size.toLong());x.responseBody.use{it.write(response)}
        }; server.start() }
        override fun close(){server.stop(0)}
    }
    private fun adapter(a:FixtureServer,b:FixtureServer,limit:Long=20L*1024*1024,timeout:Long=2)=SolanaCompatibleAdapter(AdapterConfig(listOf(RpcEndpoint("rpc-A",a.url),RpcEndpoint("rpc-B",b.url)),members,scanLagSlots=32,scanMaxSlots=64,dataLimitBytes=limit,timeoutSeconds=timeout,requireDistinctRpcHosts=false))

    @Test fun standardRpcMethodsProducePinnedEvidenceEnvelope() {
        FixtureServer().use { a -> FixtureServer().use { b ->
            val adapter=adapter(a,b); val p=adapter.latestFinalized(); assertEquals(68,p.height);assertEquals("hash-68",p.blockHash)
            val f=adapter.fetchEvidence(p);assertTrue(f.reasons.isEmpty(),f.reasons.toString());assertEquals(2,f.rpcFingerprints.size);assertTrue(f.dataUsage.bytes>0)
            assertEquals(sha256(f.rpcFingerprints.sorted().joinToString("\n")),(f.evidence as FinalityEvidence.StakeVotes).rpcSetHash)
        } }
    }
    @Test fun refusesOneRpcCopiedUnderTwoIds() {
        FixtureServer().use { a -> assertFailsWith<IllegalArgumentException> {
            SolanaCompatibleAdapter(AdapterConfig(listOf(RpcEndpoint("a",a.url),RpcEndpoint("b",a.url)),members))
        } }
    }
    @Test fun twoRpcsAgreeingWithEachOtherOutsideFivePercentRemainUnverifiedAgainstSnapshot() {
        FixtureServer(changeStake=true).use { a -> FixtureServer(changeStake=true).use { b ->
            val adapter=adapter(a,b);val p=adapter.latestFinalized();val f=adapter.fetchEvidence(p)
            assertTrue(f.reasons.contains("UNVERIFIED:RPC_STAKE_DELTA_OVER_5_PERCENT"),f.reasons.toString());assertTrue(f.reasons.contains("RPC_STAKE_TABLE_DISAGREEMENT").not())
        } }
    }
    @Test fun trustEpochMismatchIsUnverifiedAndNeverAutoRefreshed(){
        FixtureServer().use{a->FixtureServer().use{b->
            val x=adapter(a,b);val result=VerificationEngine(JvmEd25519Verifier()).verify(x,TrustSnapshot(9,members.map{TrustMember(it.voteAccount,it.authorityKeyHex,it.expectedStake)}))
            assertEquals(ResultStatus.UNVERIFIED,result.status);assertTrue(result.reasons.contains("TRUST_EPOCH_STALE"))
        }}
    }
    @Test fun rpcDisagreementTimeoutAndLimitAreReported() {
        FixtureServer().use { a -> FixtureServer(changeStake=true).use { b -> val x=adapter(a,b);val f=x.fetchEvidence(x.latestFinalized());assertTrue(f.reasons.contains("RPC_STAKE_TABLE_DISAGREEMENT"),f.reasons.toString()) } }
        FixtureServer().use { a -> FixtureServer(delayMs=1500).use { b -> val x=adapter(a,b,timeout=1);assertTrue(runCatching{x.latestFinalized()}.isFailure) } }
        FixtureServer(bigVoteReply=true).use { a -> FixtureServer(bigVoteReply=true).use { b -> val x=adapter(a,b,limit=1500);val p=x.latestFinalized();val f=x.fetchEvidence(p);assertTrue(f.reasons.contains("DATA_LIMIT_EXCEEDED")) } }
        FixtureServer().use { a -> FixtureServer().use { b ->
            val x=adapter(a,b,limit=1);val result=VerificationEngine(JvmEd25519Verifier()).verify(x,TrustSnapshot(0,emptyList()))
            assertEquals(ResultStatus.UNVERIFIED,result.status);assertTrue(result.reasons.contains("DATA_LIMIT_EXCEEDED"))
        } }
        FixtureServer(largeBlockBytes=21*1024*1024).use { a -> FixtureServer().use { b ->
            val x=adapter(a,b);val trust=TrustSnapshot(0,members.map{TrustMember(it.voteAccount,it.authorityKeyHex,it.expectedStake)},chainIdentifier="devnet-genesis")
            val result=VerificationEngine(JvmEd25519Verifier()).verify(x,trust)
            assertEquals(ResultStatus.UNVERIFIED,result.status);assertTrue(result.reasons.contains("DATA_LIMIT_EXCEEDED"),result.reasons.toString())
        } }
        FixtureServer(largeBlockBytes=15*1024*1024).use { a -> FixtureServer().use { b ->
            val x=adapter(a,b);val p=x.latestFinalized();val f=x.fetchEvidence(p)
            assertTrue(f.dataUsage.bytes<20L*1024*1024,"usage=${f.dataUsage}")
            assertTrue(f.evidence!=null)
        } }
    }

    @Test fun rawLegacyVoteTransactionIsParsedAndItsEd25519SignatureIsVerified() {
        val kp=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();val authority=kp.public.encoded.takeLast(32).toByteArray()
        val voteKey=ByteArray(32){0x45};val voteAccount=b58(voteKey);val program=b58(b58decode(SolanaCompatibleAdapter.VOTE_PROGRAM))
        val bankHash=ByteArray(32){(it*7+3).toByte()};val bankHash58=b58(bankHash)
        fun shortvec(n:Int)=if(n<128) byteArrayOf(n.toByte()) else byteArrayOf(((n and 127) or 128).toByte(),(n ushr 7).toByte())
        fun le64(n:Long)=ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()
        // Official Agave discriminant 8 = UpdateVoteState: root 68 proves slot 68;
        // this transaction's bank hash intentionally differs from every getBlock blockhash.
        val voteData=ByteArrayOutputStream().apply { write(byteArrayOf(8,0,0,0));write(le64(1));write(le64(70));write(byteArrayOf(1,0,0,0));write(byteArrayOf(1));write(le64(68));write(bankHash);write(byteArrayOf(0)) }.toByteArray()
        val message=ByteArrayOutputStream().apply {
            write(byteArrayOf(1,0,1));write(shortvec(3));write(authority);write(voteKey);write(b58decode(program));write(ByteArray(32){1})
            write(shortvec(1));write(2);write(shortvec(2));write(byteArrayOf(1,0));write(shortvec(voteData.size));write(voteData)
        }.toByteArray()
        val sig=Signature.getInstance("Ed25519").run { initSign(kp.private);update(message);sign() }
        val raw=ByteArrayOutputStream().apply { write(shortvec(1));write(sig);write(message) }.toByteArray()
        val tx=mapOf("transaction" to listOf(Base64.getEncoder().encodeToString(raw),"base64"),"meta" to mapOf("err" to null))
        fun makeRpc():HttpServer {
            val s=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
            s.createContext("/") { x ->
                val req=Gson().fromJson(x.requestBody.readBytes().toString(StandardCharsets.UTF_8),Map::class.java);val method=req["method"] as String;val params=req["params"] as List<*>
                val slot=(params.firstOrNull() as? Number)?.toLong()
                val result:Any=when(method){
                    "getSlot"->100
                    "getEpochInfo"->mapOf("epoch" to 0)
                    "getGenesisHash"->"devnet-genesis"
                    "getBlock"->mapOf("blockhash" to when(slot){68L->"checkpoint";69L->"hash69";70L->"different-rpc-blockhash";else->"other"},"transactions" to if(slot==70L)listOf(tx)else emptyList<Any>())
                    "getVoteAccounts"->mapOf("current" to listOf(mapOf("votePubkey" to voteAccount,"nodePubkey" to "identity","activatedStake" to 100,"commission" to 0,"epochVoteAccount" to true,"lastVote" to 70,"rootSlot" to 68)),"delinquent" to emptyList<Any>())
                    "getBlocks"->listOf(69,70)
                    else->error("unexpected method $method")
                }
                val data=com.google.gson.GsonBuilder().serializeNulls().create().toJson(mapOf("jsonrpc" to "2.0","id" to 1,"result" to result)).toByteArray();x.responseHeaders.add("Content-Type","application/json");x.sendResponseHeaders(200,data.size.toLong());x.responseBody.use{it.write(data)}
            };s.start();return s
        }
        val a=makeRpc();val b=makeRpc()
        try {
            val fixed=listOf(FixedVoteMember(voteAccount,authority.joinToString(""){"%02x".format(it)},100))
            val adapter=SolanaCompatibleAdapter(AdapterConfig(listOf(RpcEndpoint("rpc-A","http://127.0.0.1:${a.address.port}"),RpcEndpoint("rpc-B","http://127.0.0.1:${b.address.port}")),fixed,scanLagSlots=32,requireDistinctRpcHosts=false))
            val trust=TrustSnapshot(0,fixed.map{TrustMember(it.voteAccount,it.authorityKeyHex,it.expectedStake)},chainIdentifier="devnet-genesis")
            val p=adapter.latestFinalized();val fetched=adapter.fetchEvidence(p);assertEquals(1,(fetched.evidence as FinalityEvidence.StakeVotes).votes.size,"reasons=${fetched.reasons}; data=${fetched.dataUsage}")
            val result=VerificationEngine(JvmEd25519Verifier()).verify(object:ChainAdapter{override val adapterId="fixture";override fun latestFinalized()=p;override fun fetchEvidence(point:FinalizedPoint)=fetched;override fun refreshTrust(current:TrustSnapshot)=current;override fun dataUsage()=fetched.dataUsage},trust)
            assertEquals(ResultStatus.VERIFIED,result.status,result.reasons.toString());assertTrue(result.record!=null)
        } finally {a.stop(0);b.stop(0)}
    }
    private fun b58(b:ByteArray):String { val alpha="123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";var n=BigInteger(1,b);val out=StringBuilder();while(n>BigInteger.ZERO){val r=n.divideAndRemainder(BigInteger.valueOf(58));out.append(alpha[r[1].toInt()]);n=r[0]};for(x in b.takeWhile{it==0.toByte()})out.append('1');return out.reverse().toString() }
    private fun b58decode(s:String):ByteArray {val alpha="123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";var n=BigInteger.ZERO;for(c in s)n=n*BigInteger.valueOf(58)+BigInteger.valueOf(alpha.indexOf(c).toLong());val bytes=n.toByteArray().dropWhile{it==0.toByte()}.toByteArray();return ByteArray(s.takeWhile{it=='1'}.length)+bytes }
}
