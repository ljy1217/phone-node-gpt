package org.publicphoneverifier.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LiveChainHeadMonitorTest {
    @Test fun readsAndSeparatesThreeChainsObservationFromProofVerification() {
        val hash = "a".repeat(64)
        val root = "b".repeat(64)
        val monitor = LiveChainHeadMonitor(
            get = { url -> when {
                url.endsWith("/blocks/tip/height") -> "100".toByteArray()
                url.endsWith("/block-height/100") -> hash.toByteArray()
                url.endsWith("/eth/v1/beacon/headers/finalized") ->
                    """{"data":{"root":"0x$root","header":{"message":{"slot":"200"}}}}""".toByteArray()
                else -> error("Unexpected GET path")
            } },
            post = { url, _ ->
                require(url.startsWith("https://solana"))
                """{"jsonrpc":"2.0","id":1,"result":300}""".toByteArray()
            }
        )

        val results = monitor.observeSources(
            bitcoin = listOf("https://btc-one.example/api", "https://btc-two.example/api"),
            ethereum = listOf("https://eth-one.example", "https://eth-two.example"),
            solana = listOf("https://solana-one.example", "https://solana-two.example"),
        )

        assertEquals(listOf("비트코인", "이더리움", "솔라나"), results.map { it.chain })
        assertTrue(results.all { it.state.contains("관측 일치") })
        assertEquals("100", results[0].position)
        assertEquals("200", results[1].position)
        assertEquals("300", results[2].position)
        assertTrue(results.all { it.state.contains("증명 아님") || it.state.contains("증명 미지원") })
    }

    @Test fun missingSolanaSourcesAreReportedInsteadOfInventingAStatus() {
        val monitor = LiveChainHeadMonitor(
            get = { url -> when {
                url.endsWith("/blocks/tip/height") -> "1".toByteArray()
                url.endsWith("/block-height/1") -> "c".repeat(64).toByteArray()
                else -> """{"data":{"root":"0x${"d".repeat(64)}","header":{"message":{"slot":"2"}}}}""".toByteArray()
            } },
            post = { _, _ -> error("No Solana RPC should be called") }
        )
        val results = monitor.observeSources(
            listOf("https://btc-one.example/api", "https://btc-two.example/api"),
            listOf("https://eth-one.example", "https://eth-two.example"),
            emptyList(),
        )

        assertTrue(results.last().state.startsWith("관측 실패"))
        assertEquals(null, results.last().position)
    }
}
