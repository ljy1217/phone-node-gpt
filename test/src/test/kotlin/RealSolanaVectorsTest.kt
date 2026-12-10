import com.google.gson.JsonParser
import solana.SolanaCompatibleAdapter
import solana.SolanaVoteInstructionParser
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Structural and original-message signature checks on captured public devnet transactions. */
class RealSolanaVectorsTest {
    private val voteProgram=decode58(SolanaCompatibleAdapter.VOTE_PROGRAM)
    private fun decode58(s:String):ByteArray {
        val alpha="123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var n=java.math.BigInteger.ZERO
        for(c in s) n=n*java.math.BigInteger.valueOf(58)+java.math.BigInteger.valueOf(alpha.indexOf(c).toLong())
        val body=n.toByteArray().dropWhile{it==0.toByte()}.toByteArray()
        return ByteArray(s.takeWhile{it=='1'}.length)+body
    }
    private fun shortVec(b:ByteArray,p0:Int):Pair<Int,Int>{var p=p0;var x=0;var shift=0;while(true){val z=b[p++].toInt() and 255;x=x or ((z and 127) shl shift);if(z and 128==0)return x to p;shift+=7;require(shift<=21)}}
    private data class Parsed(val discriminants:List<Int>,val votePayloads:List<ByteArray>,val validAuthoritySignatures:Int)
    private fun parseAndVerify(raw:ByteArray):Parsed{
        var p=0;val(sigCount,next)=shortVec(raw,p);p=next
        val signatures=List(sigCount){raw.copyOfRange(p+64*it,p+64*(it+1))};p+=64*sigCount
        val messageStart=p
        val required=raw[p].toInt() and 255;require(required and 128==0){"versioned tx fixture requires version-aware parser"};p+=3
        val(keyCount,kp)=shortVec(raw,p);p=kp
        val keys=List(keyCount){raw.copyOfRange(p+32*it,p+32*(it+1))};p+=32*keyCount+32
        val(ixCount,ip)=shortVec(raw,p);p=ip
        val out=mutableListOf<Int>();val payloads=mutableListOf<ByteArray>();var valid=0
        repeat(ixCount){
            val programIndex=raw[p++].toInt() and 255
            val(accountCount,ap)=shortVec(raw,p);p=ap
            val accounts=raw.copyOfRange(p,p+accountCount).map{it.toInt() and 255};p+=accountCount
            val(dataCount,dp)=shortVec(raw,p);p=dp
            val data=raw.copyOfRange(p,p+dataCount);p+=dataCount
            if(keys[programIndex].contentEquals(voteProgram) && data.size>=4){
                val id=ByteBuffer.wrap(data,0,4).order(ByteOrder.LITTLE_ENDIAN).int
                if(id in setOf(2,6,8,9,12,13,14,15)){
                    out+=id;payloads+=data
                    val authorityIndex=accounts.getOrNull(1)
                    if(authorityIndex!=null && authorityIndex<required){
                        val prefix=byteArrayOf(0x30,0x2a,0x30,0x05,0x06,0x03,0x2b,0x65,0x70,0x03,0x21,0x00)
                        val pub=KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(prefix+keys[authorityIndex]))
                        val ok=Signature.getInstance("Ed25519").run{initVerify(pub);update(raw,messageStart,raw.size-messageStart);verify(signatures[authorityIndex])}
                        if(ok)valid++
                    }
                }
            }
        }
        require(p==raw.size){"trailing serialized transaction bytes"}
        return Parsed(out,payloads,valid)
    }
    @Test fun realDevnetTransactionsContainAgaveVoteProgramInstructionsAndValidSignatures(){
        val vectorDir=listOf(File("test-vectors/real"),File("../test-vectors/real")).firstOrNull{it.isDirectory}
            ?: throw IllegalStateException("REAL_VECTOR_DIRECTORY_NOT_FOUND")
        val files=vectorDir.listFiles{f->f.extension=="json"&&f.name.startsWith("vote-")}!!.sortedBy{it.name}
        assertTrue(files.size>=20,"only ${files.size} real captured transactions")
        val forms=mutableMapOf<Int,Int>()
        files.forEach { file ->
            val o=JsonParser.parseString(file.readText()).asJsonObject
            assertEquals("https://api.devnet.solana.com",o.get("sourceRpc").asString)
            assertTrue(o.get("slot").asLong>0)
            assertTrue(o.get("receivedAt").asString.endsWith("Z"))
            assertEquals("success",o.get("executionStatus").asString)
            assertTrue(o.get("executionError").isJsonNull)
            val parsed=parseAndVerify(Base64.getDecoder().decode(o.get("rawTransactionBase64").asString))
            assertTrue(parsed.discriminants.isNotEmpty(),"${file.name} has no supported Vote-program instruction")
            assertTrue(parsed.validAuthoritySignatures>0,"${file.name} has no valid original-message signer signature")
            parsed.votePayloads.forEach{payload->
                val vote=SolanaVoteInstructionParser.parse(payload)
                assertTrue(vote.rootSlot!=null && vote.slots.isNotEmpty(),"${file.name} parsed without a root or lockouts")
                forms[vote.discriminant]=(forms[vote.discriminant]?:0)+1
            }
        }
        assertEquals(files.size,files.map{JsonParser.parseString(it.readText()).asJsonObject.get("signature").asString}.distinct().size)
        assertTrue(forms.isNotEmpty())
    }
}
