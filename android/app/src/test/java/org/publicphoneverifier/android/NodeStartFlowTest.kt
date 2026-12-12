package org.publicphoneverifier.android

import android.app.AlertDialog
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import core.ChainCheckpoint
import core.ChainPlugin
import core.ChainRef
import core.ChainDescriptor
import core.CheckpointComparator
import core.CheckpointOrder
import core.SourcePolicy
import core.EvidenceRequest
import core.EvidenceResponse
import core.EvidenceTransport
import core.PluginAssessment
import core.RunControl
import core.SourceDescriptor
import core.SourceIdentity
import core.TrustAnchor
import core.RunBudget
import core.GuardedRunControl
import core.IdentityAssurance
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class NodeStartFlowTest {
    private val chain = ChainRef("test-chain", "test-network")
    private val checkpoint = ChainCheckpoint(chain, "10", "block-10")
    private val source = SourceDescriptor(SourceIdentity("source-a", "operator-a", "group-a", IdentityAssurance.USER_DECLARED), "https://example.invalid", "https")
    private val budget = RunBudget(2, 4, 1024, 2048, 512, 5_000)

    @Test fun missingTrustProfileCannotQueueWork() {
        withStore { store ->
            var enqueued = false
            val result = MobileNodeController(store, registry()).start(null, ready(), { enqueued = true; true })
            assertEquals(MobileNodeState.UNAVAILABLE, result.state)
            assertEquals("USER_CONFIRMED_PROFILE_REQUIRED", result.reason)
            assertFalse(enqueued)
        }
    }

    @Test fun endpointDataAloneDoesNotCreateOrTrustProfile() {
        withStore { store ->
            val profile = profile()
            try { store.put(profile, explicitTrustConfirmation = false); fail("must require explicit trust confirmation") }
            catch (e: IllegalArgumentException) { assertEquals("USER_CONFIRMATION_REQUIRED_FOR_START_POINT", e.message) }
            assertNull(store.selected())
        }
    }

    @Test fun importedProfileDoesNotTrustEmbeddedFlagsOrOperatorClaims() {
        withStore { store ->
            val claimed = profile().copy(sources = listOf(source.copy(
                identity = source.identity.copy(assurance = IdentityAssurance.CONFIGURED_REGISTRY)
            )))
            store.put(claimed, explicitTrustConfirmation = true)
            val stored = File(RuntimeEnvironment.getApplication().filesDir, "mobile-node-profiles-v1.json").readText()
            val root = JSONObject(stored)
            val raw = root.getJSONObject("profiles").getJSONObject(root.getString("selected"))
                .toString().toByteArray(Charsets.UTF_8)
            val imported = NodeProfileStore(RuntimeEnvironment.getApplication()).parseUntrustedImport(raw)
            assertFalse(imported.trustConfirmed)
            assertEquals(IdentityAssurance.USER_DECLARED, imported.sources.single().identity.assurance)
        }
    }

    @Test fun importedProfileIsStoredOnlyAfterExplicitConfirmation() {
        withStore { store ->
            val controller = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
            try {
                val activity = controller.get()
                var message: String? = null
                val coordinator = ProfileConfirmationCoordinator(activity, {}, { message = it }, {}, {})
                coordinator.confirmImported(profile())
                assertNull("opening the confirmation must not save the profile", store.selected())
                ShadowAlertDialog.getLatestAlertDialog()
                    .getButton(AlertDialog.BUTTON_POSITIVE)
                    .performClick()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals("프로필 저장됨. 플러그인 지원 여부를 확인합니다.", message)
                assertTrue(requireNotNull(store.selected()).trustConfirmed)
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    @Test fun oversizedProfileImportIsRejected() {
        withStore { store ->
            try { store.parseUntrustedImport(ByteArray(NodeProfileStore.MAX_PROFILE_IMPORT_BYTES + 1)); fail("oversized import must fail") }
            catch (e: IllegalArgumentException) { assertEquals("PROFILE_IMPORT_SIZE_INVALID", e.message) }
        }
    }

    @Test fun missingAuditedPluginIsUnavailableAndDoesNotQueue() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            var enqueued = false
            val result = MobileNodeController(store, MobileProviderRegistry()).start(profileId(), ready(), { enqueued = true; true })
            assertEquals(MobileNodeState.UNAVAILABLE, result.state)
            assertTrue(result.reason.startsWith("CHAIN_PLUGIN_UNAVAILABLE"))
            assertFalse(enqueued)
        }
    }

    @Test fun onlyRegisteredAlpenglowChainIdIsRecognizedByTheRuntime() {
        withStore { store ->
            val solanaChain = solana.alpenglow.SolanaMobilePlugin.CHAIN
            val solanaCheckpoint = ChainCheckpoint(solanaChain, "100", "slot-100")
            val solanaProfile = MobileNodeProfile(
                NodeProfileStore.profileId(solanaChain),
                TrustAnchor(solanaChain, solanaCheckpoint, "user-anchor", byteArrayOf(7)),
                solanaCheckpoint,
                listOf(source), budget, true
            )
            store.put(solanaProfile, explicitTrustConfirmation = true)
            val solanaPlugin = solana.alpenglow.SolanaMobilePlugin()
            val ethereumPlugin = ethereum.EthereumMobilePlugin()
            val registry = MobileProviderRegistry(listOf(ethereumPlugin, solanaPlugin), transport())
            val result = MobileNodeController(store, registry).preflight(solanaProfile.profileId)
            assertEquals(MobileNodeState.UNAVAILABLE, result?.state)
            assertNotNull(registry.plugin(ethereum.EthereumMobilePlugin.CHAIN))
            assertNotNull(registry.plugin(solana.alpenglow.SolanaMobilePlugin.CHAIN))
            assertNull(registry.plugin(ChainRef("solana-compatible", "mainnet")))
        }
    }

    @Test fun userDeclaredOperatorLabelsDoNotMeetConfiguredRegistryPolicy() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            val stricter = MobileProviderRegistry(listOf(plugin(SourcePolicy(minConfiguredOperatorGroups = 1))), transport())
            val controller = MobileNodeController(store, stricter)
            val preflight = controller.preflight(profileId())
            assertEquals("SOURCE_POLICY_OPERATOR_GROUPS_UNCONFIRMED", preflight?.reason)
            var enqueued = false
            val result = controller.start(profileId(), ready()) { enqueued = true; true }
            assertEquals(MobileNodeState.UNAVAILABLE, result.state)
            assertEquals("SOURCE_POLICY_OPERATOR_GROUPS_UNCONFIRMED", result.reason)
            assertFalse(enqueued)
        }
    }

    @Test fun userDeclaredSourcesKeepStartDisabledAndExplainRegistryRequirement() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            val registryPolicy = SourcePolicy(
                minSuccessfulSources = 1,
                minConfiguredOperatorGroups = 1,
                minConfiguredNetworkGroups = 1
            )
            MobileRuntimeBindings.install(MobileProviderRegistry(listOf(plugin(registryPolicy)), transport()))
            try {
                val activityController = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                val activity = activityController.get()
                awaitText(activityController, "출처 운영자 그룹이 신뢰 registry에 등록되지 않았습니다")
                val views = allViews(activity.window.decorView)
                val start = views.filterIsInstance<Button>().single { it.text.toString() == "검증 시작" }
                val explanation = views.filterIsInstance<TextView>().first { it.text.toString().contains("시작 불가:") }
                assertFalse("policy-incomplete profile must not enable start", start.isEnabled)
                assertTrue(explanation.text.toString().contains("출처 운영자 그룹이 신뢰 registry에 등록되지 않았습니다"))
                activityController.pause().stop().destroy()
            } finally {
                MobileRuntimeBindings.install(MobileProviderRegistry())
            }
        }
    }

    @Test fun reviewedEthereumProfileConnectsAppStartToCommonRuntimePolicy() {
        withStore { store ->
            val root = "11".repeat(32)
            val profile = EthereumProfileFactory.create(EthereumSettings(
                listOf("https://ethereum-beacon-api.publicnode.com", "https://lodestar-mainnet.chainsafe.io"),
                listOf("publicnode", "chainsafe"), root, 1931, 15_818_818
            )).copy(trustConfirmed = true)
            assertEquals(2, profile.sources.size)
            assertEquals(2, profile.sources.map { it.identity.operatorId }.distinct().size)
            assertEquals(setOf("ethereum-mainnet"), profile.sources.mapNotNull { it.identity.networkGroup }.toSet())
            assertTrue(profile.sources.all { it.identity.assurance == IdentityAssurance.CONFIGURED_REGISTRY })
            store.put(profile, explicitTrustConfirmation = true)
            val plugin = ethereum.EthereumMobilePlugin()
            assertEquals(2, plugin.descriptor.sourcePolicy.minSuccessfulSources)
            assertEquals(2, plugin.descriptor.sourcePolicy.minConfiguredOperatorGroups)
            assertEquals(1, plugin.descriptor.sourcePolicy.minConfiguredNetworkGroups)
            val controller = MobileNodeController(store, MobileProviderRegistry(listOf(plugin), transport()))
            assertNull("official two-operator profile should pass app preflight", controller.preflight(profile.profileId))
        }
    }

    @Test fun ethereumProfileDoesNotTrustAnOperatorLabelForAnUnknownEndpoint() {
        try {
            EthereumProfileFactory.create(EthereumSettings(
                listOf("https://ethereum-beacon-api.publicnode.com", "https://attacker.example"),
                listOf("publicnode", "chainsafe"), "11".repeat(32), 1931, 15_818_818
            ))
            fail("unregistered endpoint must not be elevated to configured registry")
        } catch (e: IllegalStateException) {
            assertEquals("ETHEREUM_BEACON_OPERATOR_NOT_IN_APP_REGISTRY", e.message)
        }
    }

    @Test fun verifiedEthereumAdvanceRollsTheTrustBootstrapForwardWithoutRollback() {
        withStore { store ->
            val period = 1931L
            val anchorProfile = EthereumProfileFactory.create(EthereumSettings(
                listOf("https://ethereum-beacon-api.publicnode.com", "https://lodestar-mainnet.chainsafe.io"),
                listOf("publicnode", "chainsafe"), "22".repeat(32), period, 15_818_818
            )).copy(trustConfirmed = true)
            store.put(anchorProfile, explicitTrustConfirmation = true)
            val otherChain = ChainRef("other-chain", "other-network")
            val otherPoint = ChainCheckpoint(otherChain, "1", "other-block")
            val otherProfile = MobileNodeProfile(
                NodeProfileStore.profileId(otherChain), TrustAnchor(otherChain, otherPoint, "other-anchor", byteArrayOf(9)),
                otherPoint, anchorProfile.sources, anchorProfile.budget, true
            )
            store.put(otherProfile, explicitTrustConfirmation = true)
            val old = anchorProfile.current
            val periodContext = java.nio.ByteBuffer.allocate(8).putLong(period).array()
            val candidate = ChainCheckpoint(old.chain, "15818819", "33".repeat(32), periodContext)
            val plugin = object : ChainPlugin {
                override val descriptor = ethereum.EthereumMobilePlugin().descriptor
                override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>) =
                    sources.map { EvidenceRequest(old.chain, it.identity.sourceId, "test-proof", maxResponseBytes = 100) }
                override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl) =
                    PluginAssessment(core.ResultStatus.VERIFIED, candidate, "44".repeat(32))
            }
            val transport = object : EvidenceTransport {
                override fun exchange(source: SourceDescriptor, request: EvidenceRequest, control: RunControl): EvidenceResponse {
                    control.reserveAttempt(0)
                    control.recordReceived(1)
                    return EvidenceResponse(request.chain, request.sourceId, 200, byteArrayOf(1), 1, 0, 1)
                }
            }
            val proof = core.MobileVerifier(mapOf(old.chain to plugin), transport).verify(
                core.MobileVerificationRequest(anchorProfile.anchor, old, anchorProfile.sources, anchorProfile.budget)
            )
            assertEquals(core.ResultStatus.VERIFIED, proof.status)
            val update = requireNotNull(proof.candidateUpdate)
            store.select(otherProfile.profileId)
            val advanced = store.advance(anchorProfile.profileId, update,
                ethereum.EthereumMobilePlugin().descriptor.checkpointComparator)
            assertEquals("checkpoint commit must preserve a profile selected during verification",
                otherProfile.profileId, store.selected()?.profileId)
            assertEquals(candidate, advanced.current)
            assertEquals(candidate, advanced.anchor.checkpoint)
            assertEquals("ethereum-verified-roll-forward", advanced.anchor.anchorId)
            assertEquals(period, java.nio.ByteBuffer.wrap(advanced.anchor.payload).long)
        }
    }

    @Test fun policyPreflightDoesNotClaimOsOrScreenOffExecutionIsGuaranteed() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            MobileRuntimeBindings.install(MobileProviderRegistry(listOf(plugin()), transport()))
            try {
                val activityController = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                val activity = activityController.get()
                awaitText(activityController, "정책 사전검사 통과")
                val views = allViews(activity.window.decorView)
                val start = views.filterIsInstance<Button>().single { it.text.toString() == "검증 시작" }
                val summary = views.filterIsInstance<TextView>().first { it.text.toString().contains("정책 사전검사 통과") }
                assertTrue("passing policy preflight enables the start action", start.isEnabled)
                assertTrue(summary.text.toString().contains("OS가 지연할 수 있습니다"))
                assertTrue(summary.text.toString().contains("화면 꺼짐 중 실행은 보장되지 않습니다"))
                activityController.pause().stop().destroy()
            } finally {
                MobileRuntimeBindings.install(MobileProviderRegistry())
            }
        }
    }

    private fun allViews(root: View): List<View> = buildList {
        add(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) addAll(allViews(root.getChildAt(index)))
    }

    @Test fun oneTapQueuesAndReportsOsDeferredConditionsTruthfully() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            var queuedId: String? = null
            val result = MobileNodeController(store, registry()).start(profileId(), MobileRuntimeReadiness(false, true)) {
                queuedId = it; true
            }
            assertEquals(profileId(), queuedId)
            assertEquals(MobileNodeState.OS_DEFERRED, result.state)
            assertEquals("OS_DEFERRED_WAITING_FOR_NETWORK", result.reason)
        }
    }

    @Test fun readyOneTapQueuesExactlyOncePerControllerCall() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            var count = 0
            val result = MobileNodeController(store, registry()).start(profileId(), ready()) { count++; true }
            assertEquals(MobileNodeState.QUEUED, result.state)
            assertEquals(1, count)
        }
    }

    @Test fun backwardsCheckpointBlocksStart() {
        withStore { store ->
            val earlier = ChainCheckpoint(chain, "9", "block-9")
            store.put(profile(current = earlier), explicitTrustConfirmation = true)
            var count = 0
            val result = MobileNodeController(store, registry()).start(profileId(), ready()) { count++; true }
            assertEquals(MobileNodeState.MISMATCH, result.state)
            assertEquals("CURRENT_CHECKPOINT_BEFORE_TRUST_ANCHOR", result.reason)
            assertEquals(0, count)
        }
    }

    @Test fun profileRoundTripsAndSelectionPersists() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            val loaded = store.selected()!!
            assertEquals(profileId(), loaded.profileId)
            assertEquals(checkpoint, loaded.current)
            assertEquals(source, loaded.sources.single())
            assertEquals("user-anchor", loaded.anchor.anchorId)
            assertEquals(IdentityAssurance.USER_DECLARED, loaded.sources.single().identity.assurance)
        }
    }

    @Test fun guardedRunStopsWhenBatteryIsLow() {
        val control = GuardedRunControl(core.BoundedRunControl(budget)) { core.RunSafetySample(false, 250, charging = true) }
        try { control.checkActive(); fail("low battery must stop verification") }
        catch (e: core.RunLimitException) { assertEquals("BATTERY_LOW", e.reason) }
    }

    @Test fun guardedRunStopsAtBatteryTemperatureLimit() {
        val control = GuardedRunControl(core.BoundedRunControl(budget)) { core.RunSafetySample(true, 400, charging = true) }
        try { control.checkActive(); fail("thermal limit must stop verification") }
        catch (e: core.RunLimitException) { assertEquals("BATTERY_TEMPERATURE_LIMIT", e.reason) }
    }

    @Test fun guardedRunAllowsUnpluggedNormalBatteryAndTemperature() {
        val control = GuardedRunControl(core.BoundedRunControl(budget)) { core.RunSafetySample(true, 399, charging = true) }
        control.checkActive()
        control.reserveRequest()
        assertEquals(1, control.usage().requests)
    }

    @Test fun screenDoesNotAttributePreviousProfileResultToNewSelection() {
        withStore { store ->
            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
            prefs.edit().clear().putString("lastResultProfileId", profileId())
                .putString("mobileRuntimeProfileId", profileId())
                .putString("mobileRuntimeStatus", "VERIFIED").putString("proofStatus", "VERIFIED")
                .putString("sourcePolicyStatus", "ACCEPTED").commit()
            store.put(profile(), explicitTrustConfirmation = true)
            val otherChain = ChainRef("other-chain", "other-network")
            val otherPoint = ChainCheckpoint(otherChain, "1", "other-block")
            val other = MobileNodeProfile(NodeProfileStore.profileId(otherChain),
                TrustAnchor(otherChain, otherPoint, "other-anchor", byteArrayOf(9)), otherPoint,
                profile().sources, budget, true)
            store.put(other, explicitTrustConfirmation = true)
            MobileRuntimeBindings.install(registry())
            try {
                val activity = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                awaitText(activity, "test-chain (현재 선택 프로필과 다름)", "현재 실행 결과 없음")
                val text = allViews(activity.get().window.decorView).filterIsInstance<TextView>().mapNotNull { it.text?.toString() }
                assertTrue(text.any { it.contains("test-chain (현재 선택 프로필과 다름)") })
                assertTrue(text.any { it.contains("현재 실행 결과 없음") })
                assertTrue(text.any { it.contains("선택 프로필 상태 없음") })
                assertFalse(text.any { it.contains("검증 상태   VERIFIED") })
                assertTrue(text.any { it.contains("other-chain/other-network · position=1 · root=other-block") })
                activity.pause().stop().destroy()
            } finally {
                MobileRuntimeBindings.install(MobileProviderRegistry())
                prefs.edit().clear().commit()
            }
        }
    }

    @Test fun screenDoesNotShowLegacyDefaultCheckpointAsMobileTrustAnchorWithoutProfile() {
        withStore { store ->
            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            MobileRuntimeBindings.install(MobileProviderRegistry())
            try {
                val activity = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                awaitText(activity, "사용자 확인된 모바일 프로필 없음 · 신뢰 시작점 미사용")
                val text = allViews(activity.get().window.decorView)
                    .filterIsInstance<TextView>().mapNotNull { it.text?.toString() }
                assertTrue(text.any { it.contains("신뢰 시작점   사용자 확인된 모바일 프로필 없음 · 신뢰 시작점 미사용") })
                assertFalse(text.any { it.contains("신뢰 시작점   978000") })
                activity.pause().stop().destroy()
            } finally {
                MobileRuntimeBindings.install(MobileProviderRegistry())
                prefs.edit().clear().commit()
            }
        }
    }

    @Test fun firstSolanaSetupShortcutOpensSolanaFieldsWithoutCreatingAProfile() {
        withStore { store ->
            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            MobileRuntimeBindings.install(MobileProviderRegistry())
            var activity: org.robolectric.android.controller.ActivityController<StatusActivity>? = null
            try {
                activity = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                allViews(activity.get().window.decorView).filterIsInstance<Button>()
                    .single { it.text.toString() == "첫 시험: 솔라나 프로필 설정" }.performClick()
                awaitText(activity, "Alpenglow 빠른 최종화 증명")
                val views = allViews(activity.get().window.decorView)
                assertTrue(views.filterIsInstance<RadioButton>().single { it.text.toString() == "SOL" }.isChecked)
                assertTrue(views.filterIsInstance<EditText>().any { it.hint?.contains("인증서 피드 1") == true && it.isShown })
                assertNull("opening setup must not create a profile", store.selected())
            } finally {
                activity?.let { runCatching { it.pause().stop().destroy() } }
                MobileRuntimeBindings.install(MobileProviderRegistry())
                prefs.edit().clear().commit()
            }
        }
    }

    @Test fun startingAgainClearsPreviousVerifiedResultForTheSameProfile() {
        withStore { store ->
            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
            store.put(profile(), explicitTrustConfirmation = true)
            prefs.edit().putString("lastResultProfileId", profileId())
                .putString("mobileRuntimeProfileId", profileId())
                .putString("mobileRuntimeStatus", "VERIFIED").putString("proofStatus", "VERIFIED")
                .putString("sourcePolicyStatus", "ACCEPTED")
                .putLong("lastConfirmedHeight", 1234L).putString("lastConfirmedHash", "old-root")
                .putLong("lastBytesReceived", 456L).commit()
            MobileRuntimeBindings.install(registry())
            try {
                val activity = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                allViews(activity.get().window.decorView).filterIsInstance<Button>()
                    .single { it.text.toString() == "검증 시작" }.performClick()
                awaitText(activity, "현재 실행 결과 없음")
                assertFalse(prefs.contains("lastResultProfileId"))
                assertFalse(prefs.contains("lastConfirmedHeight"))
                assertFalse(prefs.contains("lastConfirmedHash"))
                assertFalse(prefs.contains("lastBytesReceived"))
                assertEquals("NOT_RUN", prefs.getString("proofStatus", null))
                val text = allViews(activity.get().window.decorView).filterIsInstance<TextView>().mapNotNull { it.text?.toString() }
                assertFalse(text.any { it.contains("1234") || it.contains("old-root") })
                activity.pause().stop().destroy()
            } finally {
                MobileRuntimeBindings.install(MobileProviderRegistry())
                prefs.edit().clear().commit()
            }
        }
    }

    @Test fun activityRecreationRestoresTheSameRunningExecutionState() {
        withStore { store ->
            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            store.put(profile(), explicitTrustConfirmation = true)
            val generation = VerificationRunState.newGeneration()
            val execution = VerificationRunState.newExecutionId()
            val verifiedCheckpoint = ChainCheckpoint(chain, "11", "block-11")
            VerificationRunState.prepare(prefs, generation)
            assertTrue(VerificationRunState.begin(prefs, generation, execution, profileId()))
            MobileRuntimeBindings.install(registry())
            var first: org.robolectric.android.controller.ActivityController<StatusActivity>? = null
            var second: org.robolectric.android.controller.ActivityController<StatusActivity>? = null
            try {
                first = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                awaitStatus(first, "실행 중", execution.take(8))
                assertTrue(VerificationRunState.finish(
                    prefs, generation, execution, profileId(), "VERIFIED", "proof accepted", "VERIFIED", "ACCEPTED",
                    12, verifiedCheckpoint
                ))
                first.pause().resume()
                awaitStatus(first, "검증 완료", "판정 결과   VERIFIED")
                first.pause().stop().destroy()

                second = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                awaitStatus(second, "검증 완료", "판정 결과   VERIFIED")
                val text = allViews(second.get().window.decorView).filterIsInstance<TextView>()
                    .mapNotNull { it.text?.toString() }.joinToString("\n")
                assertTrue(text.contains("test-chain/test-network"))
                assertTrue(text.contains("최근 확정 높이   11"))
                assertTrue(text.contains("최근 확정 해시   block-11"))
            } finally {
                first?.let { runCatching { it.pause().stop().destroy() } }
                second?.let { runCatching { it.pause().stop().destroy() } }
                MobileRuntimeBindings.install(MobileProviderRegistry())
                prefs.edit().clear().commit()
            }
        }
    }

    @Test fun activityRecreationKeepsPendingPreflightVisibleAndCancellable() {
        withStore { store ->
            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            store.put(profile(), explicitTrustConfirmation = true)
            VerificationRunState.prepare(prefs, VerificationRunState.newGeneration())
            MobileRuntimeBindings.install(registry())
            var activity: org.robolectric.android.controller.ActivityController<StatusActivity>? = null
            try {
                activity = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                awaitStatus(activity, "프로필 사전검사 중", "현재 실행 결과 없음")
                assertTrue("recreated screen should allow cancelling preflight", allViews(
                    activity.get().window.decorView
                ).filterIsInstance<Button>().single { it.text.toString() == "검증 중지" }.isEnabled)
                activity.pause().stop().destroy()
                activity = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                awaitStatus(activity, "프로필 사전검사 중")
                assertTrue("pending preflight should remain cancellable after recreation", allViews(
                    activity.get().window.decorView
                ).filterIsInstance<Button>().single { it.text.toString() == "검증 중지" }.isEnabled)
            } finally {
                activity?.let { runCatching { it.pause().stop().destroy() } }
                MobileRuntimeBindings.install(MobileProviderRegistry())
                prefs.edit().clear().commit()
            }
        }
    }

    @Test fun startClickDoesNotWaitForSlowProfilePreflightOnTheMainThread() {
        withStore { store ->
            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            store.put(profile(), explicitTrustConfirmation = true)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val slowPlugin = object : ChainPlugin {
                override val descriptor = ChainDescriptor(chain, CheckpointComparator { _, _ ->
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    CheckpointOrder.EQUAL
                }, SourcePolicy(minSuccessfulSources = 1))
                override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>) = emptyList<EvidenceRequest>()
                override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl) =
                    PluginAssessment(core.ResultStatus.ERROR)
            }
            MobileRuntimeBindings.install(MobileProviderRegistry(listOf(slowPlugin), transport()))
            var activity: org.robolectric.android.controller.ActivityController<StatusActivity>? = null
            try {
                activity = org.robolectric.Robolectric.buildActivity(StatusActivity::class.java).setup()
                assertTrue("background preflight did not start", entered.await(2, TimeUnit.SECONDS))
                val start = allViews(activity.get().window.decorView).filterIsInstance<Button>()
                    .single { it.text.toString() == "검증 시작" }
                start.isEnabled = true
                start.performClick()
                assertEquals("STARTING", VerificationRunState.snapshot(prefs).status)
                val generation = VerificationRunState.snapshot(prefs).generation!!
                VerificationRunState.requestCancel(prefs, generation)
            } finally {
                release.countDown()
                activity?.let { runCatching { it.pause().stop().destroy() } }
                MobileRuntimeBindings.install(MobileProviderRegistry())
                prefs.edit().clear().commit()
            }
        }
    }

    private fun awaitStatus(
        controller: org.robolectric.android.controller.ActivityController<StatusActivity>,
        vararg expected: String
    ) {
        val deadline = System.currentTimeMillis() + 5_000
        var text = ""
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            text = allViews(controller.get().window.decorView).filterIsInstance<TextView>()
                .mapNotNull { it.text?.toString() }.joinToString("\n")
            if (expected.all(text::contains)) return
            Thread.sleep(10)
        }
        assertTrue("screen did not render expected state $expected; got $text", expected.all(text::contains))
    }

    private fun awaitText(
        controller: org.robolectric.android.controller.ActivityController<StatusActivity>,
        vararg expected: String
    ) {
        val deadline = System.currentTimeMillis() + 5_000
        var text = ""
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            text = allViews(controller.get().window.decorView).filterIsInstance<TextView>()
                .mapNotNull { it.text?.toString() }.joinToString("\n")
            if (expected.all(text::contains)) return
            Thread.sleep(10)
        }
        assertTrue("screen did not render expected text $expected; got $text", expected.all(text::contains))
    }

    @Test fun profileReplacementCannotRollBackStoredCheckpoint() {
        withStore { store ->
            store.put(profile(), explicitTrustConfirmation = true)
            val earlier = ChainCheckpoint(chain, "9", "block-9")
            try { store.put(profile(current = earlier), explicitTrustConfirmation = true); fail("profile overwrite must not reset progress") }
            catch (e: IllegalArgumentException) { assertEquals("PROFILE_EXISTS_USE_FORWARD_CHECKPOINT_UPDATE", e.message) }
            assertEquals(checkpoint, store.selected()!!.current)
        }
    }

    private fun registry(): MobileProviderRegistry = MobileProviderRegistry(listOf(plugin()), transport())

    private fun transport(): EvidenceTransport = object : EvidenceTransport {
        override fun exchange(source: SourceDescriptor, request: EvidenceRequest, control: RunControl) =
            EvidenceResponse(request.chain, request.sourceId, 200, byteArrayOf(1), 1, 0, 1, "application/octet-stream")
    }

    private fun plugin(sourcePolicy: SourcePolicy = SourcePolicy(minSuccessfulSources = 1)): ChainPlugin = object : ChainPlugin {
        override val descriptor = ChainDescriptor(chain, CheckpointComparator { previous, candidate ->
            val a = previous.position.toLongOrNull(); val b = candidate.position.toLongOrNull()
            if (a == null || b == null) CheckpointOrder.INCOMPARABLE
            else when { b < a -> CheckpointOrder.BEFORE; b == a -> CheckpointOrder.EQUAL; else -> CheckpointOrder.AFTER }
        }, sourcePolicy)
        override fun requests(anchor: TrustAnchor, current: ChainCheckpoint, sources: List<SourceDescriptor>) =
            listOf(EvidenceRequest(chain, sources.first().identity.sourceId, "head", maxResponseBytes = 100))
        override fun assess(anchor: TrustAnchor, current: ChainCheckpoint, responses: List<EvidenceResponse>, control: RunControl): PluginAssessment {
            control.checkActive()
            return PluginAssessment(core.ResultStatus.VERIFIED)
        }
    }

    private fun profile(current: ChainCheckpoint = checkpoint) = MobileNodeProfile(
        profileId(), TrustAnchor(chain, checkpoint, "user-anchor", byteArrayOf(7)), current,
        listOf(source), budget, true
    )

    private fun profileId() = NodeProfileStore.profileId(chain)
    private fun ready() = MobileRuntimeReadiness(true, true, charging = true)

    private inline fun withStore(block: (NodeProfileStore) -> Unit) {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "mobile-node-profiles-v1.json")
        File(context.filesDir, "mobile-node-profiles-v1.json.bak").delete()
        file.delete()
        try { block(NodeProfileStore(context)) }
        finally { file.delete(); File(context.filesDir, "mobile-node-profiles-v1.json.bak").delete() }
    }
}
