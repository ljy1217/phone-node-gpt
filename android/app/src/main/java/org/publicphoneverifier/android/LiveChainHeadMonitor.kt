package org.publicphoneverifier.android

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Bounded, read-only chain-head observations for the foreground dashboard.
 * These observations are deliberately not presented as cryptographic verification. */
internal class LiveChainHeadMonitor(
    private val get: (String) -> ByteArray = ::httpsGet,
    private val post: (String, ByteArray) -> ByteArray = ::httpsPost,
) {
    data class Observation(
        val chain: String,
        val state: String,
        val position: String? = null,
        val identifier: String? = null,
        val positionLabel: String = "현재 높이/슬롯",
        val identifierLabel: String = "체크포인트 식별자",
        val updatedAtMillis: Long? = null,
        val detail: String? = null,
    ) {
        fun display(): String = buildString {
            append(chain).append(" · ").append(state)
            if (position != null) append("\n").append(positionLabel).append(": ").append(position)
            if (identifier != null) append("\n").append(identifierLabel).append(": ").append(identifier)
            if (updatedAtMillis != null) append("\n관측 시각: ")
                .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(updatedAtMillis)))
            if (!detail.isNullOrBlank()) append("\n").append(detail)
        }
    }

    fun observe(context: Context): List<Observation> {
        val prefs = context.getSharedPreferences("node_config_v1", Context.MODE_PRIVATE)
        val bitcoin = NodePreferences.bitcoin(context).sources
        val ethPrefs = EthereumPreferences.load(context)
        val eth = ethPrefs.endpoints.mapIndexed { i, value -> value.ifBlank {
            listOf("https://ethereum-beacon-api.publicnode.com", "https://lodestar-mainnet.chainsafe.io")[i]
        } }
        val solana = listOfNotNull(prefs.getString("rpc1", null), prefs.getString("rpc2", null))
        return observeSources(bitcoin, eth, solana)
    }

    internal fun observeSources(bitcoin: List<String>, ethereum: List<String>, solana: List<String>): List<Observation> {
        val pool = Executors.newFixedThreadPool(3)
        return try {
            val tasks = listOf(
                Callable { observeBitcoin(bitcoin) },
                Callable { observeEthereum(ethereum) },
                Callable { observeSolana(solana) },
            ).map { task -> pool.submit(task) }
            tasks.mapIndexed { index, future ->
                runCatching { future.get() }.getOrElse {
                    Observation(listOf("비트코인", "이더리움", "솔라나")[index], "관측 실패", detail = safeReason(it))
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun observeBitcoin(sources: List<String>): Observation = try {
        require(sources.size >= 2) { "두 개의 비트코인 출처가 필요합니다" }
        val selected = sources.take(2)
        requireIndependentHosts(selected)
        val heads = selected.map { source ->
            val base = safeBase(source)
            val height = String(get("$base/blocks/tip/height"), Charsets.UTF_8).trim().toLongOrNull()
                ?: error("높이 응답 형식 오류")
            require(height >= 0) { "높이 값 오류" }
            val hash = String(get("$base/block-height/$height"), Charsets.UTF_8).trim().lowercase()
            require(hash.matches(Regex("[0-9a-f]{64}"))) { "블록 해시 응답 형식 오류" }
            height to hash
        }
        val agreed = heads.distinct().size == 1
        Observation("비트코인", if (agreed) "두 출처 관측 일치 · 합의 증명 아님" else "두 출처 관측 불일치",
            position = heads.minOf { it.first }.toString(), identifier = heads.joinToString(" / ") { it.second },
            positionLabel = "현재 팁 높이", identifierLabel = "두 출처 블록 해시", updatedAtMillis = System.currentTimeMillis())
    } catch (t: Throwable) { Observation("비트코인", "관측 실패", detail = safeReason(t)) }

    private fun observeEthereum(endpoints: List<String>): Observation = try {
        require(endpoints.size >= 2) { "두 개의 이더리움 출처가 필요합니다" }
        val selected = endpoints.take(2)
        requireIndependentHosts(selected)
        val heads = selected.map { endpoint ->
            val json = JSONObject(String(get(apiUrl(endpoint, "eth/v1/beacon/headers/finalized")), Charsets.UTF_8))
            val header = json.getJSONObject("data")
            val message = header.getJSONObject("header").getJSONObject("message")
            val slot = message.getString("slot").toLongOrNull() ?: error("finalized slot 형식 오류")
            val root = header.getString("root").removePrefix("0x").lowercase()
            require(slot >= 0 && root.matches(Regex("[0-9a-f]{64}"))) { "finalized header 형식 오류" }
            slot to root
        }
        val agreed = heads.distinct().size == 1
        Observation("이더리움", if (agreed) "두 출처 관측 일치 · 합의 증명 아님" else "두 출처 관측 불일치",
            position = heads.minOf { it.first }.toString(), identifier = heads.joinToString(" / ") { it.second },
            positionLabel = "최종화 슬롯", identifierLabel = "두 출처 finalized root", updatedAtMillis = System.currentTimeMillis())
    } catch (t: Throwable) { Observation("이더리움", "관측 실패", detail = safeReason(t)) }

    private fun observeSolana(sources: List<String>): Observation = try {
        require(sources.size >= 2) { "솔라나 RPC 두 주소를 설정해야 합니다" }
        val selected = sources.take(2)
        requireIndependentHosts(selected)
        val body = """{"jsonrpc":"2.0","id":1,"method":"getSlot","params":[{"commitment":"finalized"}]}""".toByteArray()
        val slots = selected.map { source ->
            val result = JSONObject(String(post(safeBase(source), body), Charsets.UTF_8))
            require(!result.has("error") && result.has("result")) { "RPC 응답 오류" }
            result.getLong("result").also { require(it >= 0) { "finalized slot 값 오류" } }
        }
        val agreed = slots.distinct().size == 1
        Observation("솔라나", if (agreed) "두 RPC 슬롯 관측 일치 · Alpenglow 증명 미지원" else "두 RPC 슬롯 관측 불일치",
            position = slots.minOrNull().toString(), positionLabel = "finalized 슬롯", updatedAtMillis = System.currentTimeMillis())
    } catch (t: Throwable) { Observation("솔라나", "관측 실패 · Alpenglow 증명 미지원", detail = safeReason(t)) }

    private fun safeBase(raw: String): String {
        val uri = Uri.parse(raw.trim())
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.query == null && uri.fragment == null) { "HTTPS 주소 설정을 확인하세요" }
        return uri.toString().trimEnd('/')
    }

    private fun apiUrl(endpoint: String, path: String): String = safeBase(endpoint) + "/" + path

    private fun requireIndependentHosts(sources: List<String>) {
        val hosts = sources.map { java.net.URI(safeBase(it)).host.lowercase(Locale.ROOT) }
        require(hosts.distinct().size == sources.size) { "서로 다른 운영자 호스트 두 곳이 필요합니다" }
    }

    private fun safeReason(t: Throwable): String = (t.cause?.message ?: t.message ?: "응답 없음")
        .replace(Regex("https?://[^\\s]+"), "출처 주소").take(120)

    companion object {
        private const val MAX_RESPONSE_BYTES = 32 * 1024
        private const val TIMEOUT_MS = 5_000

        private fun httpsGet(address: String): ByteArray = request(address, "GET", null)
        private fun httpsPost(address: String, body: ByteArray): ByteArray = request(address, "POST", body)

        private fun request(address: String, method: String, body: ByteArray?): ByteArray {
            val uri = java.net.URI(address)
            require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null &&
                uri.query == null && uri.fragment == null) { "HTTPS 주소만 허용됩니다" }
            val connection = URL(uri.toASCIIString()).openConnection() as? HttpURLConnection
                ?: error("HTTPS 연결을 만들 수 없습니다")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            connection.requestMethod = method
            connection.setRequestProperty("Accept", "application/json, text/plain")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(body.size)
            }
            try {
                if (body != null) connection.outputStream.use { it.write(body) }
                val code = connection.responseCode
                require(code in 200..299) { "HTTP $code" }
                require(connection.getHeaderFieldLong("Content-Length", -1) <= MAX_RESPONSE_BYTES) { "응답 크기 제한 초과" }
                val bytes = connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(output.size() + n <= MAX_RESPONSE_BYTES) { "응답 크기 제한 초과" }
                        output.write(buffer, 0, n)
                    }
                    output.toByteArray()
                }
                return bytes
            } finally { connection.disconnect() }
        }
    }
}
