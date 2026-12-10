import solana.SolanaVoteInstructionParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SolanaVoteInstructionParserTest {
    private fun le32(n:Int)=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun le64(n:Long)=ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()
    private fun varint(n:Int)=if(n<128) byteArrayOf(n.toByte()) else byteArrayOf(((n and 127) or 128).toByte(),(n ushr 7).toByte())
    private fun payload(id:Int):ByteArray=ByteArrayOutputStream().apply {
        write(le32(id))
        when(id){
            2,6->{write(le64(1));write(le64(101));write(ByteArray(32){1});write(0);if(id==6)write(ByteArray(32){2})}
            8,9->{write(le64(1));write(le64(101));write(le32(1));write(1);write(le64(100));write(ByteArray(32){1});write(0);if(id==9)write(ByteArray(32){2})}
            12,13->{write(le64(100));write(1);write(varint(1));write(varint(1));write(ByteArray(32){1});write(0);if(id==13)write(ByteArray(32){2})}
            14,15->{write(le64(100));write(1);write(varint(1));write(varint(1));write(ByteArray(32){1});write(0);write(ByteArray(32){3});if(id==15)write(ByteArray(32){2})}
        }
    }.toByteArray()
    @Test fun allEightAgaveVoteFormatsParseWithoutGuessedFallbacks(){
        val expected=mapOf(2 to "Vote",6 to "VoteSwitch",8 to "UpdateVoteState",9 to "UpdateVoteStateSwitch",12 to "CompactUpdateVoteState",13 to "CompactUpdateVoteStateSwitch",14 to "TowerSync",15 to "TowerSyncSwitch")
        expected.forEach{(id,name)->val p=SolanaVoteInstructionParser.parse(payload(id));assertEquals(name,p.instructionType);assertEquals(id,p.discriminant)}
        assertNull(SolanaVoteInstructionParser.parse(payload(2)).rootSlot)
        for(id in listOf(8,9,12,13,14,15)){val p=SolanaVoteInstructionParser.parse(payload(id));assertEquals(100L,p.rootSlot);assertTrue(p.slots.contains(101L))}
    }
    @Test fun unknownAndTruncatedFormatsFailClosed(){
        assertFailsWith<IllegalArgumentException>{SolanaVoteInstructionParser.parse(le32(77))}
        assertFailsWith<IllegalArgumentException>{SolanaVoteInstructionParser.parse(le32(12)+byteArrayOf(1,2,3))}
    }
}
