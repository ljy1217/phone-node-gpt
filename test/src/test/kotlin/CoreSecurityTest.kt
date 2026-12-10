import core.*
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreSecurityTest {
    private data class Fixture(val keys: List<KeyPair>, val trust: TrustSnapshot, val point: FinalizedPoint, val votes: List<SignedVote>)
    private fun fixture(): Fixture {
        val gen=KeyPairGenerator.getInstance("Ed25519"); val keys=List(4){gen.generateKeyPair()}
        val names=listOf("vote-A","vote-B","vote-C","vote-D"); val stakes=listOf(40L,30L,20L,10L)
        fun raw(k:KeyPair)=k.public.encoded.takeLast(32).joinToString(""){"%02x".format(it)}
        val trust=TrustSnapshot(0,names.indices.map{TrustMember(names[it],raw(keys[it]),stakes[it])},chainIdentifier="test-genesis")
        val point=FinalizedPoint(100,"block-100")
        val votes=names.indices.map { i ->
            val msg="vote|${names[i]}|100|block-100".toByteArray(); val sig=Signature.getInstance("Ed25519").run{initSign(keys[i].private);update(msg);sign()}
            SignedVote(names[i],raw(keys[i]),100,"bank-hash-not-blockhash",msg,sig,rootSlot=100,instructionType="UpdateVoteState")
        }
        return Fixture(keys,trust,point,votes)
    }
    private class Fake(private val f:Fixture, private val edits:(MutableList<SignedVote>)->Unit={}, private val extraReasons:List<String> = emptyList(), private val bytes:Long=100) : ChainAdapter {
        override val adapterId="test-fixture"
        override fun latestFinalized()=f.point
        override fun fetchEvidence(point:FinalizedPoint):EvidenceFetch {
            val rows=f.votes.toMutableList(); edits(rows)
            val ids=listOf("rpc-A","rpc-B")
            val ev=FinalityEvidence.StakeVotes(point,rows,sha256(ids.joinToString("\n")),f.trust.canonicalHash(),mapOf(point.height to point.blockHash),f.trust.chainIdentifier!!,f.trust.epoch)
            return EvidenceFetch(ev,DataUsage(bytes,20L*1024*1024),extraReasons,ids)
        }
        override fun refreshTrust(current:TrustSnapshot)=current
        override fun dataUsage()=DataUsage(bytes,20L*1024*1024)
    }
    private fun run(a:ChainAdapter,f:Fixture)=VerificationEngine(JvmEd25519Verifier()).verify(a,f.trust)

    @Test fun normalAtTwoThirdsMintsOnlyVerifiedRecord() {
        val f=fixture(); val r=run(Fake(f,edits={it.removeAt(3)}),f)
        assertEquals(ResultStatus.VERIFIED,r.status); assertNotNull(r.record)
        assertEquals(90L,r.record!!.stakeNumerator); assertEquals(100L,r.record!!.stakeDenominator)
    }
    @Test fun belowTwoThirdsIsMismatch() { val f=fixture(); val r=run(Fake(f,edits={it.removeAt(0);it.removeAt(1)}),f); assertEquals(ResultStatus.MISMATCH,r.status); assertNull(r.record) }
    @Test fun badSignatureIsCaught() { val f=fixture(); val r=run(Fake(f,edits={ val v=it[0];it[0]=v.copy(signature=v.signature.copyOf().also{b->b[0]=(b[0].toInt() xor 1).toByte()}) }),f); assertTrue("BAD_SIGNATURE:vote-A" in r.reasons);assertNull(r.record) }
    @Test fun authorityMismatchIsCaught() { val f=fixture(); val r=run(Fake(f,edits={it[0]=it[0].copy(authorityKeyHex=it[1].authorityKeyHex)}),f);assertTrue(r.reasons.any{it.contains("AUTHORITY_MISMATCH")}) }
    @Test fun bankHashIsNotComparedToBlockhashAndRootControlsConfirmation() { val f=fixture(); val changedBankHash=run(Fake(f,edits={it[0]=it[0].copy(votedBlockHash="any-different-bank-hash")}),f);assertEquals(ResultStatus.VERIFIED,changedBankHash.status)
        val oldRoot=run(Fake(f,edits={it[0]=it[0].copy(rootSlot=99)}),f);assertEquals(ResultStatus.MISMATCH,oldRoot.status);assertNull(oldRoot.record) }
    @Test fun duplicateVoteCannotAddStakeTwice() { val f=fixture(); val r=run(Fake(f,edits={it += it[0]}),f);assertEquals(ResultStatus.VERIFIED,r.status);assertEquals(100L,r.record!!.stakeNumerator) }
    @Test fun rootlessVoteAndVoteSwitchAreAuxiliaryOnly() { val f=fixture();val r=run(Fake(f,edits={rows->rows.indices.forEach{i->rows[i]=rows[i].copy(rootSlot=null,instructionType=if(i%2==0)"Vote" else "VoteSwitch")}}),f);assertEquals(ResultStatus.MISMATCH,r.status);assertNull(r.record) }
    @Test fun evidenceReplayedFromAnotherChainIsRejected(){val f=fixture();val base=Fake(f);val foreign=object:ChainAdapter by base {
        override fun fetchEvidence(point:FinalizedPoint):EvidenceFetch {val fetched=base.fetchEvidence(point);val e=fetched.evidence as FinalityEvidence.StakeVotes;return fetched.copy(evidence=e.copy(chainIdentifier="other-genesis"))}
    };val result=run(foreign,f);assertEquals(ResultStatus.MISMATCH,result.status);assertTrue(result.reasons.contains("CHAIN_IDENTIFIER_MISMATCH"));assertNull(result.record)}
    @Test fun untrustedValidatorAndPinnedStakeMutationAreCaught() {
        val f=fixture(); val r=run(Fake(f,edits={it[0]=it[0].copy(subject="forged")}),f);assertTrue(r.reasons.any{it.contains("UNTRUSTED_VOTE_ACCOUNT")}); r.record?.let{ assertTrue(it.stakeNumerator*3 >= it.stakeDenominator*2) }
        val changed=f.trust.copy(members=f.trust.members.mapIndexed{i,m->if(i==0)m.copy(stakeUnits=41)else m})
        assertTrue(changed.canonicalHash()!=f.trust.canonicalHash())
        val invalid=f.trust.copy(members=f.trust.members.mapIndexed{i,m->if(i==0)m.copy(stakeUnits=-1)else m})
        val invalidResult=VerificationEngine(JvmEd25519Verifier()).verify(Fake(f),invalid)
        assertEquals(ResultStatus.MISMATCH,invalidResult.status);assertTrue(invalidResult.reasons.contains("INVALID_TRUST_MEMBER"))
    }
    @Test fun twoRpcSameForgedStakeTableStillFailsPinnedTrustHash() { val f=fixture(); val bad=f.trust.copy(members=f.trust.members.map{if(it.subject=="vote-A")it.copy(stakeUnits=45)else it}); val r=VerificationEngine(JvmEd25519Verifier()).verify(Fake(f),bad);assertEquals(ResultStatus.MISMATCH,r.status);assertTrue(r.reasons.contains("TRUST_SET_MISMATCH")) }
    @Test fun rpcDisagreementAndFailuresNeverVerify() { val f=fixture(); val disagree=run(Fake(f,extraReasons=listOf("RPC_STAKE_TABLE_DISAGREEMENT")),f);assertNull(disagree.record);assertEquals(ResultStatus.MISMATCH,disagree.status) }
    @Test fun finalizedSlotDisagreementIsMismatch() { val f=fixture();val a=object:ChainAdapter{override val adapterId="split";override fun latestFinalized():FinalizedPoint=throw EvidenceMismatchException("RPC_SLOT_DISAGREEMENT");override fun fetchEvidence(point:FinalizedPoint)=error("unreachable");override fun refreshTrust(current:TrustSnapshot)=current;override fun dataUsage()=DataUsage(0,100)};val r=run(a,f);assertEquals(ResultStatus.MISMATCH,r.status);assertNull(r.record) }
    @Test fun oversizedPayloadAndTransportErrorsNeverVerify() { val f=fixture(); val big=run(Fake(f,bytes=20L*1024*1024+1),f);assertNull(big.record);assertTrue(big.reasons.contains("DATA_LIMIT_EXCEEDED"))
        val broken=object:ChainAdapter {override val adapterId="broken";override fun latestFinalized()=throw java.net.SocketTimeoutException("timeout");override fun fetchEvidence(point:FinalizedPoint)=error("unreachable");override fun refreshTrust(current:TrustSnapshot)=current;override fun dataUsage()=DataUsage(0,1)}
        assertEquals(ResultStatus.ERROR,run(broken,f).status)
    }
    @Test fun recordHasNoPublicConstructorOrExternalMintApi() {
        assertTrue(AttestationRecord::class.java.constructors.isEmpty())
        assertFalse(AttestationRecord::class.java.methods.any{it.name == "mint" || it.name.startsWith("createVerified")})
    }
    @Test fun thirdProofFamiliesAttachThroughSamePortWithoutChangingCore() {
        val f=fixture(); val fake=object:ChainAdapter {override val adapterId="future-proof";override fun latestFinalized()=f.point
            override fun fetchEvidence(point:FinalizedPoint)=EvidenceFetch(FinalityEvidence.CommitteeSignatures(point,emptyList(),"committee",sha256("rpc-A\nrpc-B"),"test-genesis"),DataUsage(1,10),emptyList(),listOf("rpc-A","rpc-B"))
            override fun refreshTrust(current:TrustSnapshot)=current;override fun dataUsage()=DataUsage(1,10)}
        val plugin=object:EvidenceVerifier {
            override fun supports(evidence:FinalityEvidence)=evidence is FinalityEvidence.CommitteeSignatures
            override fun assess(evidence:FinalityEvidence,trust:TrustSnapshot,signatures:SignatureVerifier)=EvidenceAssessment(f.point,"fixture-only-digest",2,3)
        }
        val result=VerificationEngine(JvmEd25519Verifier(),evidenceVerifiers=listOf(plugin)).verify(fake,f.trust)
        assertEquals(ResultStatus.VERIFIED,result.status);assertNotNull(result.record)
    }
}
