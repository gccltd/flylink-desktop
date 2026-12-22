// Independent acceptance boundary tests (2026-12-19, PR #12 round 2):
// locked DPAPI logout, plan-change node failure, persistence-warning
// visibility, sync-failure priority, malformed plan dates, IPC timeout
// hint. Included verbatim in intent so the 13 cases stay in-repo.
package com.flylink.desktop

import com.flylink.desktop.account.*
import com.flylink.shared.core.account.*
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

private const val CLOCK = 1_700_000_000_000L
private val goodPlan = SubscriptionSnapshot.NONE.copy(
    state = PlanState.ACTIVE, planId = "monthly", planLabel = "unit", validUntilEpochMs = CLOCK + 120000,
    totalBytes = 10, usedBytes = 2, remainingBytes = 8
)
private val unitNode = NodeItem("a","unit A","vless",true,false)
private class UnitPortal : PortalApi {
    var plan = goodPlan
    var offered = listOf(unitNode)
    var attempts = 0
    var nodeFailure = false; var subFailure=false
    override fun accountId(accessToken: String) = "unit"
    override fun subscription(accessToken: String, nowEpochMs: Long) = if(subFailure) throw AccountException.network() else plan
    override fun nodes(accessToken:String, nowEpochMs:Long, fallbackPlanId:String?):SubscriptionNodes {
        attempts++
        if (nodeFailure) throw AccountException.network()
        return SubscriptionNodes(offered, emptyMap())
    }
}
private class UnitAuth : AuthGateway {
    var refreshes = 0
    override fun login(email:String, password:String) = AuthOutcome.Authenticated(AuthTokens("dummy", "dummy", 3600))
    override fun totp(cognitoSession: String, username: String, code: String): AuthTokens = error("Unexpected MFA")
    override fun refresh(refreshToken: String): AuthTokens {
        refreshes++
        return AuthTokens("mock","dummy",3600)
    }
}
// RAM only. Advertise persistence to exercise the controller's handling of storage errors.
private class UnitStore(private val ram:MemorySecureSessionStore = MemorySecureSessionStore()): SecureSessionStore by ram {
    override val persistentAvailable = true
    override val protectionLabel = "unit"
    var rejectSave = false
    var rejectClear = false
    var failQuietly = false
    var saves = 0
    var clears = 0
    override fun saveSession(session:StoredSession) {
        saves++
        if (rejectSave) throw IOException("simulated")
        ram.saveSession(session)
    }
    override fun clearAll() {
        clears++
        if (rejectClear) throw IOException("simulated")
        if (!failQuietly) ram.clearAll()
    }
}
private class UnitRun(val api:PortalApi = UnitPortal(),val store:SecureSessionStore = UnitStore()) {
    val auth = UnitAuth()
    private val events = LinkedBlockingQueue<AccountUiState>()
    val controller = AccountController(auth, api, store, { error("unexpected browser") }, { CLOCK }, { events.add(it) })
    // Synchronize on emitted events; SIGNED_IN itself precedes the first sync.
    private fun result():AccountUiState {
        var started = false
        while (true) {
            val state = events.poll(5, TimeUnit.SECONDS) ?: fail("No terminal event")
            if (state.phase == AccountPhase.SIGNED_OUT) return state
            if (state.syncing) started = true
            if (started && !state.syncing) return state
        }
    }
    fun login():AccountUiState { controller.login("qa@example.invalid","dummy",true); return result() }
    fun sync():AccountUiState { controller.sync(); return result() }
    fun restore():AccountUiState { controller.restore(); return result() }
}
class MoreAcceptanceTest {
    private fun render(state:AccountUiState, name: String, page:Screen = Screen.Home):ByteArray {
        val scene = androidx.compose.ui.ImageComposeScene(
            width=1120, height=744, density=androidx.compose.ui.unit.Density(1f)
        ) { FlyLinkApp(initialScreen=page, account=state) }
        try {
            val bytes=scene.render().encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes
            require(bytes.size>2000)
            System.getenv("FLYLINK_UI_SHOTS")?.let { dir ->
                java.io.File(dir).mkdirs()
                java.io.File(dir, name + ".png").writeBytes(bytes)
            }
            return bytes
        } finally {scene.close()}
    }
    private fun UnitRun.restart(dir:java.io.File): Boolean {
        val next=UnitRun(store=DpapiSecureSessionStore(dir))
        return next.restore().signedIn
    }
    private fun lockedLogout(denyRead:Boolean, noPrefs:Boolean=false){
        // Real DPAPI + Windows sharing locks: Windows only (CI windows
        // runner / lucky). Elsewhere this skips, not evidence.
        org.junit.Assume.assumeTrue(DpapiSecureSessionStore.isWindows())
        val dir=java.nio.file.Files.createTempDirectory("fixture-exit-").toFile()
        val store=DpapiSecureSessionStore(dir)
        val run=UnitRun(store=store)
        try{
            assertTrue(run.login().signedIn)
            assertNotNull(store.loadSession())
            if(noPrefs){store.clearNodePrefs();assertNull(store.loadNodePrefs())}
            val path=dir.resolve("session.dpapi").toPath()
            val options = mutableSetOf<java.nio.file.OpenOption>(
                java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)
            if(denyRead) options.add(com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ)
            java.nio.channels.FileChannel.open(path, options).use {
                run.controller.logout()
            }
            val end=run.controller.currentState()
            val warning=end.error?.contains("未能清除")==true
            val claimed=end.notice?.contains("已清除")==true
            val remaining=store.loadSession()!=null
            val restored=run.restart(dir)
            println("Locked DPAPI noPrefs="+noPrefs+" denyRead="+denyRead+" warning="+warning+" claimed="+claimed+" retained="+remaining+" restored="+restored)
            render(end,(if(noPrefs)"no-prefs-" else "")+(if(denyRead)"locked-both" else "locked-delete"),Screen.Account)
            assertFalse(claimed && remaining,"logout claimed clear despite recoverable store")
            assertFalse(restored,"automatic restore succeeded after explicit logout")
        } finally {
            store.clearAll()
            dir.delete()
        }
    }
    @Test fun dpapiDeleteBlocked() = lockedLogout(false)
    @Test fun dpapiReadDeleteBlocked() = lockedLogout(true)
    @Test fun dpapiReadDeleteBlockedNoPrefs()=lockedLogout(true,true)
    @Test fun dpapiDeleteBlockedNoPrefs()=lockedLogout(false,true)
    @Test fun dpapiNormalControl() {
        org.junit.Assume.assumeTrue(DpapiSecureSessionStore.isWindows())
        val dir=java.nio.file.Files.createTempDirectory("fixture-normal-").toFile()
        val store=DpapiSecureSessionStore(dir)
        val run=UnitRun(store=store)
        try {
            assertTrue(run.login().signedIn)
            assertNotNull(store.loadSession())
            run.controller.logout()
            assertNull(store.loadSession())
            assertFalse(run.restart(dir))
        }finally{store.clearAll();dir.delete()}
    }
    @Test fun saveFailureVisibleOnLandingPage() {
        val run=UnitRun(store=UnitStore().apply {rejectSave=true})
        val s=run.login()
        assertTrue(s.notice.orEmpty().contains("保存失败"))
        val warn=render(s,"home-save-error")
        val plain=render(s.copy(notice=null),"home-no-error")
        render(s,"account-save-error",Screen.Account)
        println("Landing render identical="+warn.contentEquals(plain))
        assertFalse(warn.contentEquals(plain),"home unchanged with account warning")
    }
    @Test fun noPlanShouldNotEraseSaveFailure() {
        val s=UnitRun(api=UnitPortal().apply {plan=SubscriptionSnapshot.NONE},store=UnitStore().apply{rejectSave=true}).login()
        assertTrue((s.notice.orEmpty()+s.error.orEmpty()).contains("保存失败"),"no-plan replaced persistence warning")
    }
    @Test fun emptyNodesShouldNotEraseSaveFailure() {
        val s=UnitRun(api=UnitPortal().apply {offered=emptyList()},store=UnitStore().apply{rejectSave=true}).login()
        assertTrue((s.notice.orEmpty()+s.error.orEmpty()).contains("保存失败"),"no-nodes replaced persistence warning")
    }
    @Test fun changedPlanShouldNotOfferOldSelectionAfterNodeFailure(){
        val api=UnitPortal()
        val run=UnitRun(api=api)
        assertNotNull(run.login().nodePrefs?.selectedNodeId)
        api.plan=goodPlan.copy(planId="other",planLabel="测试套餐 B")
        api.nodeFailure=true
        val s=run.sync()
        assertEquals("other",s.subscription?.planId)
        assertNotNull(s.error)
        println("Changed plan selectable="+s.nodes.count{it.selectable}+" selected="+(s.nodePrefs?.selectedNodeId!=null))
        render(s,"home-plan-changed")
        assertTrue(s.nodes.none{it.selectable} && s.nodePrefs?.selectedNodeId==null,"previous plan selection visible")
    }
    @Test fun lastEmptySyncNowFailedShouldNotSuggestPurchase(){
        val api=UnitPortal().apply {plan=SubscriptionSnapshot.NONE}
        val run=UnitRun(api=api)
        val before=run.login()
        assertEquals(PlanState.NONE,before.subscription?.state)
        api.subFailure=true
        val after=run.sync()
        assertNotNull(after.error)
        val same=render(before,"home-no-plan").contentEquals(render(after,"home-sync-failed"))
        println("Previous empty sync failed homepage identical="+same+" noticePurchase="+after.notice.orEmpty().contains("购买"))
        assertFalse(same,"failed update identical to no-plan homepage")
    }
    @Test fun malformedPlanEndNotActive(){
        val plan=parseSubscription("""{"entitlements":[{"plan":"monthly","status":"active","validUntil":"not-a-date"}]}""",null,CLOCK)
        println("Malformed end state="+plan.state)
        assertFalse(plan.usable,"invalid explicit date treated as usable")
    }
    @Test fun ipcTimeoutNotNodeFailure(){
        assertFalse(com.flylink.shared.core.connectionFailureHint("引擎服务无响应（超时）").contains("切换节点"))
    }
    @Test fun knownServiceFailuresControl(){
        for (message in listOf("引擎服务未运行","连接授权失败","引擎服务身份校验未通过")) {
            assertFalse(com.flylink.shared.core.connectionFailureHint(message).contains("切换节点"))
        }
    }
}