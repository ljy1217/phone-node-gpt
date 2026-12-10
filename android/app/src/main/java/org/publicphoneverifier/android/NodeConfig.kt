package org.publicphoneverifier.android

import android.content.Context
import android.net.Uri
import core.TrustMember
import core.TrustSnapshot
import org.json.JSONObject
import solana.AdapterConfig
import solana.FixedVoteMember
import solana.RpcEndpoint
import core.sha256

internal object NodeConfig {
    private const val PREFS = "node_config_v1"
    private const val MAX_SNAPSHOT_BYTES = 1_048_576
    data class Ready(val adapter: AdapterConfig, val trust: TrustSnapshot)

    fun saveRpc(context: Context, first: String, second: String) {
        val urls = listOf(first.trim(), second.trim())
        require(urls.all { validHttps(it) } && urls.distinct().size == 2) { "TWO_DISTINCT_HTTPS_RPC_URLS_REQUIRED" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("rpc1", urls[0]).putString("rpc2", urls[1]).apply()
    }

    fun saveSnapshot(context: Context, raw: ByteArray, humanConfirmed: Boolean) {
        require(raw.size in 1..MAX_SNAPSHOT_BYTES) { "SNAPSHOT_SIZE_LIMIT" }
        require(humanConfirmed) { "TRUST_SNAPSHOT_REQUIRES_EXPLICIT_HUMAN_CONFIRMATION" }
        val json = JSONObject(raw.toString(Charsets.UTF_8))
        val members = json.getJSONArray("members")
        require(members.length() in 1..100_000) { "TRUST_SNAPSHOT_MEMBER_LIMIT" }
        val epoch = json.getLong("epoch")
        val chain = json.getString("chainIdentifier")
        val entries = (0 until members.length()).map { i -> members.getJSONObject(i) }
        val canonical = entries.map { "${it.getString("voteAccount")}|${it.getString("authorityKeyHex").lowercase()}|${it.getLong("stakeLamports")}" }
            .sorted().joinToString("\n") + "|$epoch|null|null|$chain"
        require(sha256(canonical) == json.getString("snapshotHash")) { "TRUST_SNAPSHOT_HASH_MISMATCH" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("snapshot", android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP))
            .putBoolean("snapshotHumanConfirmed", true).apply()
    }

    fun load(context: Context): Ready {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val urls = listOfNotNull(p.getString("rpc1", null), p.getString("rpc2", null))
        require(urls.size == 2 && urls.all(::validHttps)) { "TWO_HTTPS_RPC_URLS_REQUIRED" }
        val raw = android.util.Base64.decode(p.getString("snapshot", null) ?: error("TRUST_SNAPSHOT_REQUIRED"), android.util.Base64.DEFAULT)
        require(raw.size <= MAX_SNAPSHOT_BYTES) { "SNAPSHOT_SIZE_LIMIT" }
        require(p.getBoolean("snapshotHumanConfirmed", false)) { "TRUST_SNAPSHOT_REQUIRES_HUMAN_REVIEW" }
        val j = JSONObject(raw.toString(Charsets.UTF_8))
        val membersJson = j.getJSONArray("members")
        val members = (0 until membersJson.length()).map { i -> membersJson.getJSONObject(i) }
        val epoch = j.getLong("epoch")
        val chain = j.getString("chainIdentifier")
        val fixed = members.map { FixedVoteMember(it.getString("voteAccount"), it.getString("authorityKeyHex"), it.getLong("stakeLamports")) }
        val trust = TrustSnapshot(epoch, fixed.map { TrustMember(it.voteAccount, it.authorityKeyHex, it.expectedStake) }, chainIdentifier = chain)
        require(trust.canonicalHash() == j.getString("snapshotHash")) { "TRUST_SNAPSHOT_HASH_MISMATCH" }
        return Ready(AdapterConfig(urls.mapIndexed { i, u -> RpcEndpoint("rpc${i+1}", u) }, fixed, snapshotEpoch = epoch), trust)
    }

    private fun validHttps(value: String): Boolean = runCatching {
        val u = Uri.parse(value)
        u.scheme == "https" && !u.host.isNullOrBlank() && u.userInfo == null && u.fragment == null
    }.getOrDefault(false)
}
