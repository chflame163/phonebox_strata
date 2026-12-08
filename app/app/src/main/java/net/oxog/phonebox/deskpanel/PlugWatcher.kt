package net.oxog.phonebox.deskpanel

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * Phone-side plug watcher — the successor to the Synology NAS's plug_watcher.py
 * (plug-control/plug-delay/). Same job, different observer: this phone is fed by the very server whose supply
 * it may cut, so it rides on battery through the shutdown. Decision semantics follow 手机替代NASWatcher开发计划_20261124 §4:
 *
 *   idle ──(agent silent ≥ BOOT_CONFIRM_S while booted, or UDP "SHUTDOWN")──► armed ──(+SHUTDOWN_DELAY_S after
 *   the ErP power-loss edge; a plain arm waits until stale)──► fired ──(server data/USB back / manual --on)──► idle(rearm)
 *
 * off 语义定稿 = **掉电沿 + SHUTDOWN_DELAY_S**（不是握手+180）：boot 场景由 <45s 解除、≥60s 确认甄别，reboot 永不 fire。
 * 取消路（T4 同构）：armed 期间 agent 数据恢复或 USB 重新 configured → cancelled 回 idle。
 * stale 兜底（ErP 失效/插常供电口）：静默满 max(300s, 2×delay) 仍未见掉电沿 → 强制 fire(dry)。
 * 电池下限：level < CRIT_LEVEL 拒绝进入 armed，只推面板告警。
 * dry=true（默认，Phase 3 全程）：判决与发火照常执行并打日志+push，但从不写插座；get_properties 验据照常。
 *
 * The app's watcher is only ever the plug's writer while the NAS unit is disabled (二者互斥二选一, §4.5) — and in
 * dry-run mode neither writes at all.
 */
class PlugWatcher(
    private val context: Context,
    /** Reads one config snapshot per arm decision: keys under display.* of the agent's config.json. */
    private val cfg: () -> Map<String, Any?>,
    /** Same clock as MainActivity.standby: elapsedRealtime of the last byte from the agent (SSE or probe). 0 before first frame. */
    private val agentDataAt: () -> Long,
    /** The phone's own USB data link to the server (sticky USB_STATE), truthy = that computer is up. */
    private val usbLinkUp: () -> Boolean,
    /** Sticky BATTERY_CHANGED level in percent, -1 unknown. */
    private val batteryLevel: () -> Int,
    /** Push one event through the agent's loopback API (POST /api/push/plug_delay_state via AgentLink.request). The
     *  server is off most of the time this matters, so a failure is simply dropped — the panel's own floor net and
     *  logcat carry the story instead (开发计划 §6: 判据 = App 日志 + push key). */
    private val pushEvent: (JSONObject) -> Unit,
) {
    enum class State { IDLE, ARMED, FIRED }

    @Volatile var state = State.IDLE; private set
    @Volatile private var lastLog = ""   // dedupe the logcat spam of tick-driven transitions

    // The tick loop is a dedicated PLAIN thread (not an executor worker): pool threads on this ROM get reaped
    // while idle and their parked runnables are never picked up again — the tickLoop() submit silently vanished
    // twice (T3 dry-run, 2026-11-24). A plain Thread survives doze exactly like MainActivity's 60 s probe loop.
    @Volatile private var tickThread: Thread? = null
    // Lane discipline (real-off #2 post-mortem, 2026-11-25): the SUPPLY-CUT write gets its OWN thread — it must
    // never share a queue with the cosmetic panel pushes. Observed on the wire: FIRE at +187.9s but OFF_OK only
    // at +313s. Root cause = pushEvent's HTTP POST to the reverse tunnel whose agent endpoint lives ON THE DYING
    // SERVER; ECONNREFUSED on loopback makes Android back off reconnects (1s/2s/4s…) and those retries held the
    // single-threaded io executor hostage, writeOff queued behind it. The tunnel is a server-side unit, so after
    // poweroff nobody re-arms it until boot — pushes are pure best-effort by design (log file is the real record).
    private val plugIo = Executors.newSingleThreadExecutor()      // miio writes/reads: the only lane that may cut power
    @Volatile private var pushThread: Thread? = null              // one-shot plain thread per event (pool workers get reaped on this ROM — tick-loop lesson)
    private fun pushAsync(r: Runnable) {
        val t = Thread(r, "plug-push"); t.isDaemon = true
        pushThread = t
        try { t.start() } catch (_: OutOfMemoryError) { pushThread = null }  // thread storm is worse than a lost panel card
    }
    private val main = Handler(Looper.getMainLooper())
    private var socket: DatagramSocket? = null
    @Volatile private var running = false

    // decision bookkeeping (elapsedRealtime basis, immune to wall-clock jumps)
    @Volatile private var armedAt = 0L            // when the arm happened (stale clock starts here)
    @Volatile private var powerOffAt = 0L         // ErP edge observed while armed; 0 = no edge yet
    @Volatile private var firedAt = 0L
    @Volatile private var prevPlugged = true      // plug-edge memory shared with MainActivity's receivers
    @Volatile private var lastPluggedFlag = true  // live plug state as far as the watcher knows (sticky + edges)
    @Volatile private var lastArmByUdp = false    // true when the most recent arm came from a UDP SHUTDOWN (handshake, not boot silence)
    @Volatile private var edgeWasHb = false       // provenance of powerOffAt: HB-silence edges keep the hostDead gate
    @Volatile private var fireRunnable: Runnable? = null   // event-driven FIRE verdict body (shared by alarm & Handler fallback)
    @Volatile private var fireAlarm: android.app.PendingIntent? = null   // monotonic exact alarm backing armFireTimer (#9)
    @Volatile private var fireAlarmBackup: android.app.PendingIntent? = null  // 12-08: one-shot backstop at deadline+30s
    // 12-08 fire-window wake lock: from the loss edge until deadline+40s keep the CPU awake so the exact alarm and
    // the tick loop cannot be doze-starved (20:12 supervised poweroff: primary alarm no-ring AND tick loop deferred
    // ~4-6 min together — verdict landed at edge+402s instead of +150). Bounded by design: episode end (fire/cancel/
    // rearm/reset/stop) or the hard guard releases it; a reboot blip holds it only seconds.
    private var fireWake: android.os.PowerManager.WakeLock? = null
    private var fireWindowGuard: Runnable? = null
    private val alarmSeq = java.util.concurrent.atomic.AtomicInteger(0)  // #10c generation counter for unique PIs
    // #10b watchdog plumbing: the receiver stamps alarmBeatAt on every delivery (proof the ROM honors us); decide()
    // compares it against our own schedule (alarmScheduledAt) and fires honestly itself when the clock went silent
    // past the deadline — real-off #10 proved mid-rearm alarms can vanish without a trace (no pending alarm in
    // dumpsys, verdict gone with it). No more trusting luck.
    @Volatile private var alarmBeatAt = 0L
    @Volatile private var alarmScheduledAt = 0L
    fun noteAlarmBeat() { alarmBeatAt = SystemClockElapsed.get() }
    @Volatile private var lastDiag = ""                    // decide() per-state clock dump (dedupe by content)

    companion object {
        // #9 exact-alarm lane: PlugFireAlarmReceiver (manifest, .DeskPanelExported? no — internal only) posts here;
        // the running watcher instance is reached via the static set by start() (service owns the lifecycle).
        const val FIRE_ALARM_ACTION = "net.oxog.phonebox.PLUGW_FIRE_ALARM"
        const val FIRE_ALARM_REQ_CODE = 0x9E7
        @Volatile var live: PlugWatcher? = null

        /** BatteryManager.BATTERY_STATUS_FULL sentinel passed through batteryLevel() by MainActivity when the HAL
         *  reports FULL while still charging — mirrors MainActivity's "charged phone keeps EXTRA_PLUGGED dropped" guard. */
        const val FULL_TRICK_LEVEL = 101
    }

    private data class Cfg(
        val enabled: Boolean, val dry: Boolean, val delayS: Int, val bootConfirmS: Int,
        val bootClearS: Int, val staleMaxS: Int, val critLevel: Int, val listenPort: Int,
        val plugIp: String, val plugToken: String,
    )

    private var lastCfgKeys = ""   // one-line cfg tracer: fires whenever the snapshot's key set CHANGES (rare —
                                   // config edits), cheap enough to keep in production as a deploy-time breadcrumb

    private fun readCfg(): Cfg {
        val c = cfg()
        if (c.keys.sorted().joinToString(",") != lastCfgKeys) {
            lastCfgKeys = c.keys.sorted().joinToString(",")
            android.util.Log.i("PlugWatcher", "CFG keys=${lastCfgKeys.take(300)} delay=${c["display.plugDelaySec"]} dry=${c["display.plugDryRun"]}")
        }
        // field default 90 s (real-off #4 tuning chain: event FIRE killed the tick tax; residual audit costs are
        // the confirm-gate catch-up (~50-70 s, only bites when data lanes died pre-SIGTERM) + the outlet's own
        // ErP reboot window (~19 s, physical); delay now offsets them. REBOOT CAVEAT: bootConfirm(60)+POST-load
        // can exceed 90 on cold boots — if a reboot ever cuts power, raise plugDelaySec (agent config display.plug*)
        // back toward 150-180; poweroff's ~2.5 min is worth the trade at current settings.
        val delay = (c["display.plugDelaySec"] as? Number)?.toInt()?.coerceIn(15, 3600) ?: 90
        return Cfg(
            enabled = (c["display.plugWatcher"] as? Boolean) ?: true,
            dry = (c["display.plugDryRun"] as? Boolean) ?: true,
            delayS = delay,
            bootConfirmS = (c["display.plugBootConfirmSec"] as? Number)?.toInt()?.coerceIn(10, 600) ?: 60,
            bootClearS = (c["display.plugBootClearSec"] as? Number)?.toInt()?.coerceIn(5, 300) ?: 45,
            // #9: stale backstop follows the tuned delay (was max(300, 2×delay) — with delay=90 it read a flat 300 s,
            // which is EXACTLY where real-offs #7/#8's verdicts kept landing because the exact alarm never rang;
            // backstop now sits at delay+120 floor 180 s so even an alarm failure lands near the tuned target).
            staleMaxS = maxOf(180, delay + 120),
            critLevel = (c["display.plugCritLevel"] as? Number)?.toInt()?.coerceIn(1, 50) ?: 8,
            listenPort = (c["display.plugUdpPort"] as? Number)?.toInt()?.coerceIn(1024, 65535) ?: 12345,
            plugIp = c["display.plugIp"] as? String ?: "",
            plugToken = c["display.plugToken"] as? String ?: "",
        )
    }

    /** MainActivity wires this from its power receiver as a FAST path (plugged == false is the ErP loss edge);
     *  tick also samples batteryLevel()/USB independently, so a broadcast swallowed by doze never loses the edge. */
    fun onPlugEdge(plugged: Boolean) {
        prevPlugged = plugged
        if (!running) return
        main.post { val c = readCfg(); if (c.enabled && state == State.ARMED) captureEdge(c, hbSilenceMs()) }
    }

    /** USB data-link edge from either receiver (Activity or service): link down = the host's stack stopped —
     *  the ErP-equivalent moment on this wiring (VBUS can stay hot while the hub port dies, and vice versa). */
    fun onUsbLink(up: Boolean) {
        if (!running || !readCfg().enabled) return
        if (up) usbLinkDownCount.set(0) else usbLinkDownCount.incrementAndGet()
        if (!up && state == State.IDLE) {
            // host link died without a handshake: arm with the loss edge ALREADY set (this is the real-shutdown moment)
            lastArmByUdp = false
            val c = readCfg()
            arm(c, "USB 数据链断开（掉电沿即时成立）", fromBoot = true)
            powerOffAt = SystemClockElapsed.get()   // §4.2 counts from this instant
            pushState(c, reason = "power-edge(usb-down)")
        } else if (!up && state == State.ARMED) {
            main.post { captureEdge(readCfg()) }    // armed already (handshake first): start the clock now
        }
        // up=true needs no action here: decide()'s cancel path sees agent-data freshness (the authoritative signal;
        // a reboot's fresh frames retire this episode), never raw USB liveness — that could cancel on a blip.
    }

    /** Capture the ErP loss edge exactly once while armed. Idempotent; also used by the tick sampler.
     *  T3/T15 field lesson (2026-11-24): on this hub wiring VBUS never truly drops AND the framework battery
     *  view can lag/stale, so the plug-edge alone is not trusted — onUsbLink(down) is the primary edge source
     *  (gadget suspend == host gone), and captureEdge fires whenever EITHER says loss. */
    private fun captureEdge(c: Cfg, hbSilentMs: Long = -1L) {
        if (state != State.ARMED || powerOffAt != 0L) return
        // Real-off field lesson (2026-11-24 late night): on this wiring VBUS never drops and USB stays "configured",
        // so the ErP edge class is structurally DEAD here — only battery/USB-loss can satisfy the old predicate, and
        // neither happens when the server dies while the phone keeps charging. FIRE therefore came from the
        // handshake-fallback lane at ARM+306 s (agent-HTTP silence crossed bootClear 45 s + a tick ~126 s after
        // the UDP heartbeat died — the countdown mis-timed by exactly that gap). Fix: heartbeat silence >= 15 s is
        // ITSELF the loss edge (HB interval 5 s; 3 misses = the host's stack stopped talking), captured from
        // decide()'s tick where hbAt is fresh. Reboot safety keeps its shape: any HB/agent-data resume within
        // bootClearS still cancels the episode BEFORE delay can elapse, same semantics as the NAS design.
        val byHb = hbSilentMs >= 15_000L
        if (!pluggedNow() || usbLinkDownCount.get() > 0 && !usbLinkUp() || byHb) {
            powerOffAt = SystemClockElapsed.get()
            // provenance reclass (real-off #5 audit, edge+303 s instead of +90): a SHUTDOWN-handshake arm is its
            // OWN death certificate — the host announced its dying seconds before SIGTERM, so "agent HTTP silent >=
            // bootConfirm" adds nothing but latency there. The lane lied because agentDataAt kept getting refreshed
            // by the Wi-Fi cfg-GET zombie flapping (TCP hangs -> read timeouts -> every failed attempt logged as a
            // fresh frame; #4 dragged 50 s, #5 dragged 291 s). HB edges WITHOUT a handshake keep the strict gate —
            // there, agent silence is still the only thing distinguishing Wi-Fi flake from dead host.
            edgeWasHb = byHb && !lastArmByUdp
            log("掉电沿捕获（plugged=${pluggedNow()} usb=${usbLinkUp()}），${c.delayS}s 后发火（dry=${c.dry}）")
            armFireTimer(c)   // event-driven FIRE: land at powerOffAt+delayS exactly, not whenever the next tick feels like it
            holdFireWindow()  // 12-08: CPU stays awake through the countdown so neither alarm lane nor tick can starve
            pushState(c, reason = "power-edge")
        }
    }

    /** One-shot main-thread timer that starts the countdown's END at capture time instead of sampling its start
     *  every 15 s (real-off #3 audit: a perfectly-timed edge still died one tick late — +228.8 s vs +180). The
     *  tick stays as backstop; whoever lands the verdict first wins (fire() is idempotent via state!=IDLE guard
     *  on both sides). HB provenance needs bootConfirmS of agent silence, but every delay floor (15 s) ≥ the
     *  confirm default (60 s)? no — floors allow 15: with delay<bootConfirm the timer fires early-ish, decide()
     *  simply re-arms it until the proof window closes. */
    private fun armFireTimer(c: Cfg) {
        val p = powerOffAt
        if (state != State.ARMED || p == 0L) return
        fireRunnable?.let { main.removeCallbacks(it) }
        // #9 redesign, gate source of truth: provenance, not flags. captureEdge classifies EVERY edge — handshake-
        // preceded HB edges are structural (edgeWasHb=false, planned death), pure-silence edges keep the strict
        // bootConfirm lane. The old lastArmByUdp exemption was fragile (cleared by cancel/rearm/fire/episode churn)
        // and its half-written entry gate is exactly what silently disarmed the timer in real-offs #7/#8 (DIAG:
        // hb=4s at edge, gate read blind => return, no alarm ever scheduled => stale-300s fired it). Provenance is
        // set once per episode and needs no survival — the verdict reads it at fire time anyway. No entry gate:
        // ALWAYS schedule; the alarm body re-evaluates LAN/hold lanes when it rings.
        val a = agentDataAt()
        val silentFor = if (a == 0L) SystemClockElapsed.get() else SystemClockElapsed.get() - a   // no frame yet: treat as fully silent (boot phase never rides this lane anyway)
        // handshake arms skip the confirm gate for the same reason captureEdge reclasses their provenance —
        // intent is a stronger death proof than HTTP silence (see captureEdge's comment, real-off #5).
        val gate = if (edgeWasHb && !lastArmByUdp) c.bootConfirmS * 1000L - silentFor.coerceAtLeast(0L) else 0L
        val delayLeft = c.delayS * 1000L - (SystemClockElapsed.get() - p).coerceAtLeast(0L)
        val r = Runnable {
            fireRunnable = null
            if (powerOffAt !== p) return@Runnable   // stale timer: edge re-captured (flap) moved the clock — a fresher one owns this
            if (!running || state != State.ARMED || powerOffAt == 0L) return@Runnable  // cancelled/rearmed/structural change — tick owns the rest
            val c2 = readCfg()
            val now2 = SystemClockElapsed.get()
            val silent2 = if (agentDataAt() == 0L) 0L else now2 - agentDataAt()
            val proven2 = !edgeWasHb || silent2 >= c2.bootConfirmS * 1000L
            // a flapping edge can re-arm the timer forever while silence stays young (the T3 phantom-port case:
            // edges land on an ALIVE host — silence never grows, cancel never triggers). Bound the loop: once
            // edge+delayS+60 s passes, silence is YOUNGER than bootConfirm and still no cancel happened — that
            // is a live-host weirdness; hand the verdict to decide()'s fallback branches (no unbounded churn).
            val overdue = now2 - powerOffAt >= (c2.delayS + 60) * 1000L
            if (!proven2 && !overdue) { armFireTimer(c2); return@Runnable }             // proof window still open — recheck later
            // LAN gate at timer time, not capture time. #8's strictness upgrade (drill 10:37 semantics): the
            // handshake exemption covers only "HB died WITH/just before the SHUTDOWN" (quiet < 90 s == the host
            // announced its death around now); an episode that was ALREADY blind when armed (host alive, Wi-Fi dead
            // -> armed on LAN death, drills froze HB for exactly this) stays held — the user's "双哑=不发" policy.
            // #8 drill-5 correction: the previous exemption window read "quiet < delay(90 s)" and matched nothing —
            // in this wiring HB ALWAYS dies with the host, so quiet only ever reads >=600 s (watcher keeps listening
            // after ErP drops VBUS; no new beats, ever). The window's true purpose is excluding a blind episode that
            // armed LONG ago on an alive-but-WiFi-dead host, i.e. quiet measured since ARM: delay+180 s covers the
            // whole legitimate countdown (arm→HB dies at bootClear-ish→verdict at arm+delay+) with margin.
            // #9: delivery truth is the pre-fire miio probe (writeOff), not HB/HB-age heuristics — HB rides Wi-Fi LAN
            // (ip route: eno2 -> .208, no usb0) so its silence is host-death AND blind-phone indistinguishable. The
            // timer's ONLY remaining job after the delay deadline + provenance proof is to hand the verdict to fire();
            // if the phone can't reach the plug at that instant, writeOff's probe fails fast and retries every 30 s —
            // which IS the "双哑=不发" policy enforced at delivery time, with retries dying out on their own.
            val lanOk2 = true   // (probe owns delivery; keep name for the audit trail in code)
            if (now2 - powerOffAt >= c2.delayS * 1000L && proven2 && lanOk2) fire(c2, "掉电沿后已满 ${c2.delayS}s（event）")
            // else: fall through silently — decide()'s lanes own this verdict from here on (hold while blind,
            // stale backstop for no-edge anomalies; the timer's recheck loop is deliberately NOT extended past
            // its delay+60 bound, #8's +305 s stall was that loop handing off into gates that refuse to act).
        }
        fireRunnable = r
        // #9 monotonic-exact lane: Handler.postDelayed drifts minutes when the main thread is wedged in WebView/
        // agent teardown churn (real-offs #7/#8: the 90 s alarm rang ~4-5 min late or not at all, every verdict fell
        // to stale-300s). AlarmManager ELAPSED_REALTIME_WAKEUP + setExact* is immune (fires even in doze), and we
        // still hop back to main.post so the verdict body keeps its single-threaded discipline.
        val whenMs = maxOf(500L, minOf(delayLeft, if (gate > 0L) gate else Long.MAX_VALUE))
        // #10c root cause of the vanished re-arm: getBroadcast(rc, SAME intent action+package) produces an EQUAL
        // PendingIntent across every armFireTimer generation — FLAG_UPDATE_CURRENT then made each new alarm REPLACE
        // the previous one (AlarmManager semantics: same PI + set = cancel-then-set), so the verdict body's proof-
        // window re-arm silently cancelled its own predecessor and any interleaving (episode churn, service restart)
        // could strand ARMED with NO pending clock at all. Fix = unique requestCode per generation: every schedule
        // is a distinct PI; old ones die with their rings (ONE_SHOT) or with cancelFireAlarm (episode end).
        val gen = alarmSeq.incrementAndGet()
        try {
            val am = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
            val pi = android.app.PendingIntent.getBroadcast(
                context, FIRE_ALARM_REQ_CODE + gen,   // #10c unique per generation — no more cross-alarm canceling
                android.content.Intent(FIRE_ALARM_ACTION).setPackage(context.packageName)
                    .putExtra("gen", gen),            // carrier to distinguish rings in logcat forensics
                android.app.PendingIntent.FLAG_ONE_SHOT or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                    or (if (android.os.Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0),
            )
            fireAlarm = pi
            alarmScheduledAt = SystemClockElapsed.get() + whenMs   // deadline bookkeeping for the tick watchdog (#10b)
            if (android.os.Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
                am.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + whenMs, pi)   // legacy inexact window; tick backstop still judges honestly
            else
                am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + whenMs, pi)
        } catch (_: Exception) {
            main.postDelayed(r, whenMs)   // alarm refused (policy/ROM quirks) — Handler fallback, same verdict body
        }
        // 12-08 backstop alarm: same verdict lane, +30s past the primary deadline. The 20:12 supervised poweroff
        // proved the primary exact alarm can be doze-swallowed while the tick loop starves alongside it (verdict at
        // edge+402s via tick-rescue); a second one-shot gives the alarm lane a second shot before the tick watchdog
        // (now at deadline+45s) takes over. Unique requestCode per generation keeps #10c discipline.
        try {
            val am = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
            val pi2 = android.app.PendingIntent.getBroadcast(
                context, FIRE_ALARM_REQ_CODE + 1_000_000 + gen,
                android.content.Intent(FIRE_ALARM_ACTION).setPackage(context.packageName)
                    .putExtra("gen", gen).putExtra("backup", true),
                android.app.PendingIntent.FLAG_ONE_SHOT or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                    or (if (android.os.Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0),
            )
            fireAlarmBackup = pi2
            am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + whenMs + 30_000L, pi2)
        } catch (_: Exception) {}
        // bounded hold: even if every lane dies, the wake lock releases at deadline+40s
        val guard = Runnable { releaseFireWindow() }
        fireWindowGuard = guard
        main.postDelayed(guard, maxOf(500L, delayLeft + 40_000L))
    }

    /** Fired by the manifest-registered PlugFireAlarmReceiver: hops to main and runs the armed verdict body. The
     *  receiver (process-wide, may outlive our start()) also posts a fallback runnable when no watcher is attached,
     *  so an alarm that rings across a service restart still lands as a verdict on the next live instance. */
    fun onFireAlarm() {
        val r = fireRunnable ?: return
        main.post(r)
    }

    private fun cancelFireAlarm() {
        try {
            val am = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
            fireAlarm?.let { am.cancel(it); it.cancel() }
            fireAlarmBackup?.let { am.cancel(it); it.cancel() }
        } catch (_: Exception) {}
        fireAlarm = null
        fireAlarmBackup = null
    }

    /** 12-08: hold the CPU awake through the countdown window (edge → deadline+40s hard guard). PARTIAL lock only —
     *  screen stays off; the point is that doze cannot defer our alarms or the tick loop mid-episode. */
    private fun holdFireWindow() {
        try {
            val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            val w = fireWake ?: pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "PhoneBox:fireWindow")
                .also { it.setReferenceCounted(false); fireWake = it }
            if (!w.isHeld) { w.acquire(); log("fire-window 唤醒锁 持有（沿起，deadline+40s 硬闸封顶）") }
        } catch (_: Exception) {}
    }

    private fun releaseFireWindow() {
        try {
            fireWindowGuard?.let { main.removeCallbacks(it) }; fireWindowGuard = null
            val w = fireWake
            if (w != null && w.isHeld) { w.release(); log("fire-window 唤醒锁 释放") }
        } catch (_: Exception) {}
    }

    private val usbLinkDownCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** UDP heartbeat freshness clock — handleUdp stamps it on every "HB" beat; the watcher's own 5-s-window truth.
     *  Field lesson (real-off, 2026-11-24): HB silence is the ONLY structural loss edge on this wiring (VBUS never
     *  drops, USB stays configured while the host dies) — >=15 s quiet == capture it, countdown starts NOW. */
    @Volatile private var hbAt = 0L
    private fun hbSilenceMs(): Long = if (hbAt == 0L) -1L else SystemClockElapsed.get() - hbAt

    /** "Still powered" per the phone's own battery — the service refreshes this from its sticky read every tick. */
    private fun pluggedNow(): Boolean = lastPluggedFlag

    /** The service pushes the live plug verdict here each tick (doze-swallowed broadcasts can't stale it). */
    fun setPlugged(v: Boolean) { lastPluggedFlag = v }

    /** MainActivity/service calls this once the sticky battery state has settled, before enabling the watcher. */
    fun seed(plugged: Boolean) { prevPlugged = plugged; lastPluggedFlag = plugged }

    fun start() {
        if (running) return
        running = true
        live = this
        bindUdp()
        val t = Thread({ tickLoop() }, "plug-tick").apply { isDaemon = true }
        tickThread = t
        t.start()
        log("watcher 启动（tick 循环 + UDP ${readCfg().listenPort}）")
    }

    fun stop() {
        running = false
        if (live === this) live = null
        cancelFireAlarm(); releaseFireWindow()
        fireRunnable = null
        runCatching { socket?.close() }
        socket = null
        runCatching { tickThread?.interrupt() }
        tickThread = null
    }

    /** Re-bind after a config port change (MainActivity calls this when the agent's config frame moves plugUdpPort). */
    fun rebind(port: Int) {
        val cur = socket?.localPort
        if (cur != null && cur == port) return
        runCatching { socket?.close() }
        bindUdp()
        log("UDP 重绑到 $port")
    }

    private fun bindUdp() {
        Thread({
            try {
                val c = readCfg()
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.bind(InetSocketAddress(c.listenPort))
                socket = s
                // SO_TIMEOUT turns the blocking receive into a ~4 s slice: on every wake we check whether HB has
                // been silent >= 15 s while ARMED and capture the edge RIGHT THEN — event-driven, no waiting for
                // decide()'s next 15 s tick (real-off #2 timing audit: that sampling cost 29.7 s of pure phase on
                // top of the intended 15 s threshold). A timed-out receive is NOT an error; only stop()/rebind()'s
                // close() exits the loop via the running guard. HB cadence is 5 s, so slices never starve handleUdp.
                s.soTimeout = 4_000
                val buf = ByteArray(64)
                while (running) {
                    val p = DatagramPacket(buf, buf.size)
                    try {
                        s.receive(p)
                        val payload = String(buf, 0, p.length, Charsets.UTF_8).trim()
                        if (payload.startsWith("SHUTDOWN") || payload.startsWith("HB")) handleUdp(payload, readCfg())
                    } catch (_: java.net.SocketTimeoutException) {
                        hbWatchTick()
                        continue
                    } catch (_: Exception) {
                        continue // closed by stop()/rebind(): loop guard ends it
                    }
                }
            } catch (e: Exception) {
                log("UDP 监听失败: ${e.message}")
            }
        }, "plug-udp").apply { isDaemon = true }.start()
    }

    /** Fast-path edge capture on the UDP thread — the same predicate captureEdge() uses, minus its idempotence
     *  guard (which makes this a no-op if the tick already got there first). CANCEL discipline is untouched:
     *  any HB resume still cancels while inside bootClearS, so a Wi-Fi flake can never cut our own supply. */
    private fun hbWatchTick() {
        if (state != State.ARMED || powerOffAt != 0L) return
        val c = readCfg()
        if (!c.enabled) return
        captureEdge(c, hbSilenceMs())
    }

    /** Debug aid for the dry-run matrix (broadcast entry, never a production path). */
    fun debugArm() { val c = readCfg(); if (state == State.IDLE) { lastArmByUdp = true; arm(c, "DEBUG broadcast", fromBoot = false) } }

    /** UDP 冗余路：SHUTDOWN 直接确立 armed（Wi-Fi 曾掉线时握手可补救）；HB 证明服务器在线 → 取消。 */
    private fun handleUdp(payload: String, c: Cfg) {
        if (!c.enabled) return
        when {
            payload.startsWith("SHUTDOWN") -> if (state == State.IDLE) {
                lastArmByUdp = true
                arm(c, "UDP SHUTDOWN 握手", fromBoot = false)
            } else if (state == State.FIRED) log("fired 态收到 $payload（已发火，忽略）")
            payload.startsWith("HB") -> {
                hbAt = SystemClockElapsed.get()   // beat clock: any resume also proves the host is back
                when (state) {
                    State.ARMED -> cancel("UDP 心跳恢复")
                    State.FIRED -> rearm(c, "UDP 心跳恢复")
                    else -> {}
                }
            }
        }
    }

    private fun tickLoop() {
        var n = 0
        while (running) {
            try {
                // fresh battery state FIRST: decide()/captureEdge must never act on a stale sticky snapshot —
                // the hub's phantom "connected" (data dead, VBUS hot) is exactly that case (T3 lesson, 11-24).
                batteryLevel()               // side effect: service refreshes the watcher's plug flag from the sticky intent
                val c = readCfg()
                decide(c)
                if (++n % 5 == 0) log("tick alive（state=$state tickCount=$n）")   // heartbeat line ~75 s cadence
            } catch (e: Exception) {
                log("tick 异常: ${e.message}")
            }
            // tick cadence mirrors standby polling: armed/IDLE every 15 s (awake rhythm; deep sleep's 60 s probe
            // windows still bound the countdown), fired slows to 30 s rearm polls. Doze whitelisting keeps this
            // honest (README red line #4); a swallowed broadcast is no risk because decide() samples battery itself.
            sleepMs(if (state == State.FIRED) 30_000L else 15_000L)
        }
    }

    /** The state machine, one pass. Mirrors plug_watcher.py's loop() with the phone-side edges folded in. */
    private fun decide(c: Cfg) {
        if (!c.enabled) {
            if (state != State.IDLE) resetToIdle("watcher 已停用")
            return
        }
        val now = SystemClockElapsed.get()
        val silentFor = if (agentDataAt() == 0L) 0L else now - agentDataAt() // no frame yet: treat as fresh (boot phase)
        // heartbeat clock: UDP HB frames land in hbAt via handleUdp; >=15 s of silence == the host stopped talking.
        val hbQuiet = hbSilenceMs()
        val usbUp = usbLinkUp()
        // #7 lesson, permanent forensics lane: every decide() tick while not IDLE dumps the three clocks that drive
        // every gate (HB/agent silence + USB link) — one line per state, deduped by content changes; post-mortem
        // then needs zero guessing about which clock dragged which gate (#4/#5/#6 each mis-diagnosed once).
        if (state != State.IDLE) {
            val line = "DIAG hb静默=${if (hbQuiet < 0) "never" else "${hbQuiet / 1000}s"} agent静默=${silentFor / 1000}s usb链=$usbUp 态=$state"
            if (line != lastDiag) { lastDiag = line; log(line); pushDiagTrail() }
        }
        // The ErP edge itself is captured by onPlugEdge (Activity receiver, fast path) and decide()'s next tick;
        // here we only enforce §4.2's timing gate: an armed-with-edge episode may not fire before the phone has
        // also gone fully silent for bootClearS (the cable dies seconds after SIGTERM, while agent frames are
        // still in flight — arming on that would mis-time the countdown).
        when (state) {
            State.IDLE -> {
                // silence+arm without handshake is boot-phase noise ONLY while the battery says VBUS is still on;
                // once unplugged, persistent silence = dead host (ErP wiring), so the UDP-less anomaly path must arm too.
                val bootPhase = silentFor >= c.bootConfirmS * 1000L && !usbUp && pluggedNow()
                if (!bootPhase && silentFor >= c.staleMaxS * 1000L) {
                    lastArmByUdp = false
                    arm(c, "agent 静默 ${silentFor / 1000}s（stale 阈值确认，非开机相位）", fromBoot = true)
                }
            }
            State.ARMED -> {
                // 取消路主判据 = AGENT DATA FRESHNESS (USB 框架态与插座 VBUS 在本 wiring 下会滞留假阳性，
                // T3/T6 dry-run 实测：hub 断电后 configured=true 与 Charging 都能挂 40 s+)。数据重新在流即视为复活；
                // USB link up 仅作辅助信号（真关机它必随 agent 静默而下，reboot 它是开机早期证据 — 两者都保留）。
                val armedAgo = now - armedAt
                // cancel gate (real-off #6 root cause): "data resumed" must mean NEW bytes, not the Wi-Fi SSE
                // socket draining its dead-server backlog minutes after SIGTERM (lastDataAt lags real death by up
                // to the OS read timeout; delivered callbacks trail it further). HB frames are datagram truth and
                // cancel unconditionally; agent-data-driven cancels need the stream's own freshness signal, i.e.
                // silence young AND still receiving within AGENT_SILENCE (12 s) of the last DATA line — a reboot
                // that really comes back answers fresh SSE/cfg GETs within its first minute anyway (bootClearS=45).
                val aNow = agentDataAt()
                // #7 drill forensics (11:12 run, DIAG caught it red-handed): a FRESH process (reinstall/start
                // mid-episode) has agentDataAt==0 — decide() treats 0 as "boot-phase fresh" → silentFor=0 → this
                // cancel hit on its very first tick and killed a legitimate episode. But an episode already
                // bootClear old that still sees ZERO bytes was never revived by anything — silence==0 there is a
                // clock artifact, not life (agentDataAt is companion-static per the T3 lesson: ==0 means no data
                // since process start, full stop). Freshness therefore requires real stamps OR an old-enough episode.
                // (sharedAgentClock's floor already zeroes stamps younger than 15 s — seeds/installs can't pose as
                // revival; only an agent that has been ANSWERING for >=15 s in this process reads as alive)
                val agentFresh = if (aNow == 0L) armedAgo >= c.bootClearS * 1000L && silentFor < c.bootClearS * 1000L
                    else silentFor < c.bootClearS * 1000L && now - aNow <= 12_000L
                if (armedAgo >= c.bootClearS * 1000L && agentFresh) {
                    cancel("agent 数据恢复（静默 ${silentFor / 1000}s < ${c.bootClearS}s）")
                    return
                }
                // §4.2 off 语义：掉电沿(或握手 arm 后 agent 确已死透)+delay；无沿则等 stale 兜底。
                // LAN-alive gate (user call, 2026-11-25 late): every fire lane rides a miio UDP frame the phone can
                // only deliver while its OWN Wi-Fi/LAN is up — a dead LAN means writeOff drowns in retries and the
                // outlet stays hot anyway, so "Wi-Fi 坏了且主机也哑" now holds ARMED indefinitely (cancel still
                // releases it when any lane recovers). SHUTDOWN-handshake arms are exempt: a planned shutdown is
                // proven by intent (the host announced its own death seconds ago), which no Wi-Fi flake can fake.
                val lanOk = hbQuiet in 0..14_999L          // fresh HB = my LAN path demonstrably works right now
                val armedByHandshake = lastArmByUdp
                if (!lanOk && !armedByHandshake) {
                    // blind phone with a verdict due → hold, don't cut through a LAN that can't deliver. Pre-verdict
                    // silence-only episodes fall through so captureEdge keeps the countdown honestly clocked (the
                    // 10:06 real-off audit: gate placed AFTER edge-capture left the event timer armed on a blind
                    // phone; it then re-armed every tick — harmless but noisy, and the stale lane still fired at
                    // the exact verdict instant). This ordering is the honest fix.
                    if (powerOffAt != 0L || silentFor >= c.staleMaxS * 1000L) return
                }
                captureEdge(c, hbQuiet)   // tick-sampled edge: HB silence >=15s arms the countdown immediately
                val edgeAgo = if (powerOffAt == 0L) -1L else now - powerOffAt
                val hostDead = silentFor >= c.bootConfirmS * 1000L   // agent 静默过 boot 确认阈值 = 主机确死
                // HB-backed edges still need agent-death confirmation (a Wi-Fi flake must not cut the server's own
                // supply); structural edges (plug-loss / USB-gadget-death) are self-proving and fire on delay alone.
                val edgeProven = if (edgeWasHb) silentFor >= c.bootConfirmS * 1000L else true
                // #10 THE structural bug behind every "late" verdict (#7 +311, #8 +322, #9 +191 — all landed on
                // staleMax, none on delay): this branch was gated by the old `powerOffAt == 0L` hold AND the stale
                // branch below by `edgeAgo < 0`, so once captureEdge set powerOffAt (every real-off sets it within
                // ~5 s) NEITHER lane could ever fire again and only staleMax remained reachable — delay was dead
                // code by construction. Now: proven edge + delay elapsed fires here, full stop; the LAN hold above
                // still guards the blind-phone case BEFORE this point (return), delivery truth = writeOff probe+retries.
                if (edgeAgo >= c.delayS * 1000L && edgeProven) {
                    // #10b watchdog, two failure signatures of the exact-alarm lane (#10 forensics: alarm rang at
                    // edge+~90s per DIAG, verdict body re-armed a proof-window timer that then VANISHED — dumpsys
                    // showed no pending PLUGW alarm and stale saved the day ~2 min later):
                    //   (a) schedule deadline passed with NO receiver beat  => ROM dropped it            -> rescue now
                    //   (b) a beat happened but the verdict body still didn't run (hop dead: startService refused
                    //       or live==null — #9's signature, alarm delivered yet state stayed ARMED)        -> rescue now
                    // Healthy path stays untouched: when the ring is on time, fire() runs from the alarm and this
                    // branch never sees an overdue deadline (alarmScheduledAt is cleared inside fire()'s cancel).
                    val deadline = alarmScheduledAt
                    // 12-08: the backup alarm owns deadline+30s; the tick watchdog only takes over past deadline+45s
                    // so it never pre-empts the backup's shot (was +25s, which could preempt it).
                    val alarmLostSilent = deadline != 0L && now > deadline + 45_000L && alarmBeatAt < deadline - 1_000L
                    val hopDead = deadline != 0L && now > deadline + 45_000L && alarmBeatAt >= deadline - 1_000L &&
                        state == State.ARMED && powerOffAt != 0L   // beat rang, verdict still didn't land
                    if ((alarmLostSilent || hopDead) && state == State.ARMED && powerOffAt != 0L) {
                        log("DIAG 闹钟异常(${if (hopDead) "响但hop未落地" else "无响"}) deadline+${(now - deadline) / 1000}s →tick 接管")
                        fire(c, "掉电沿后已满 ${c.delayS}s（tick-rescue）")
                    } else {
                        fire(c, "掉电沿后已满 ${c.delayS}s（tick）")   // normal tick backstop (alarm usually wins ms earlier)
                    }
                } else if (powerOffAt == 0L && armedAgo >= c.delayS * 1000L && hostDead) {
                    // 握手 arm + delay 过点 + agent 确死 — ErP/hub 沿没捕获（本 wiring VBUS 假上电）时的兜底火路
                    fire(c, "握手 arm+${armedAgo / 1000}s 且 agent 确死（沿未捕获，hub/VBUS 假上电）")
                } else if (edgeAgo < 0 && silentFor >= c.staleMaxS * 1000L && hbQuiet >= 15_000L) {
                    // HB gate (reboot-misfire post-mortem, 2026-11-25): the stale lane used to cut with ZERO grace —
                    // a Wi-Fi-only outage ≥300 s would silently disarm the reboot tolerance, so every planned reboot
                    // after it died instantly on the handshake (this is what ate the 09:44 reboot: my drill-killed
                    // agent left silence=345s, stale fired 8 ms after ARM). Fresh HB == host alive-but-WiFi-dead →
                    // hold; the cancel path still releases within bootClearS once any data lane resumes. Real-off
                    // semantics unchanged (HB dies with the host, so hbQuiet is trivially ≥15 s there).
                    fire(c, "stale 兜底：静默 ${silentFor / 1000}s ≥ ${c.staleMaxS}s 且未见掉电沿（ErP 失效？）")
                }
            }
            State.FIRED -> {
                // LAN gate for the fired-but-hot state (real-off #4 + the user's "Wi-Fi坏了且主机也哑=不发" call):
                // writeOff's pre-probe retries every 30 s while the outlet stays ON, and a phone whose own Wi-Fi is
                // down probes nothing but its dead LAN. FIRED-with-no-OFF_OK == the supply never actually dropped
                // (powerOn() sets firedAt=0 on a confirmed ON, so this branch only lives while the cut is pending) —
                // if we can't even hear the host's UDP heartbeat, the episode is blind-by-definition: back to IDLE,
                // no signal sent. A planned SHUTDOWN-handshake arm keeps its verdict (intent proven; and its LAN
                // demonstrably worked seconds ago when the handshake arrived). HB silence >=15 s also satisfies the
                // gate the same way — decide() is a tick path, so hbQuiet there == "the host's beats stopped", which
                // is exactly the dead-host proof this lane needs. Fresh HB inside 15 s == host alive -> hold for
                // the cancel path (bootClearS releases within its window; stale re-arm covers the rest).
                if (firedAt != 0L && now - firedAt >= c.delayS * 1000L) {
                    val hbQuietF = hbSilenceMs()
                    // a beat seen ONCE at any point in this episode's life is the host-died-with-the-LAN proof —
                    // the strict "fresh within 15 s" window is only for pre-cut lanes; post-FIRE hold just needs to
                    // know we're not talking to a wall (hbAt==0 == UDP rebind/never heard: that IS blind).
                    val lanOkF = hbQuietF >= 0L || lastArmByUdp
                    if (!lanOkF && silentFor >= c.bootClearS * 1000L) resetToIdle("发火后未关成且主机/插座双哑（LAN hold，不发关闭信号）")
                }
                // rearm 路：服务器重新在线（插座已手动 --on、服务器已回来）——同样以数据新鲜度为准
                if (silentFor < c.bootClearS * 1000L) rearm(c, "agent 数据恢复在线")
            }
        }
    }

    private fun arm(c: Cfg, why: String, fromBoot: Boolean) {
        val level = batteryLevel()
        // CRIT is a floor on the BATTERY side — plugged (FULL_TRICK_LEVEL sentinel) means "never cut supply", so it
        // must NEVER be crit-rejected. An in-range-but-huge threshold once read 74% phone as crit vs a 99 config; the
        // level >= 100 guard keeps charging phones arming exactly like before (开发计划 §4.2's battery floor story).
        // FULL_TRICK_LEVEL(101) is the sentinel MainActivity/the service pass when the HAL says FULL while plugged —
        // it sits OUTSIDE the 0..crit range only by luck; guard explicitly so a config crit ≥ 101 (or a future level
        // scale change) can never reject a charging phone. Battery floor logic per 开发计划 §4.2.
        if (level in 0 until c.critLevel && level != FULL_TRICK_LEVEL) {
            log("拒 arm（电量 $level% < CRIT ${c.critLevel}%）：$why")
            pushState(c, "idle", "crit-battery($level%)", dry = c.dry)
            return
        }
        state = State.ARMED
        armedAt = SystemClockElapsed.get()
        // A UDP handshake arm IS a planned-shutdown signal — the ErP loss that follows is the event §4.2 counts
        // from, whenever it lands (edge capture in decide()/onPlugEdge starts the delay clock). A silence-only arm
        // with the cable already out is boot-phase noise: never start the countdown from it (T2 must stay silent).
        // The USB-link path pre-sets powerOffAt right after calling arm() (that instant IS its loss edge).
        powerOffAt = 0L
        val routeTag = if (!fromBoot) "，握手路" else ""   // templates with in-expression conditionals can confuse older parsers; keep it boring
        log("ARM：$why（dry=${c.dry}$routeTag）")
        pushState(c, reason = if (fromBoot) "arm(silence)" else "arm(handshake)")
    }

    private fun cancel(why: String) {
        // clear the handshake provenance too (the 10:06 post-audit finding): a stale UDP SHUTDOWN frame — e.g. one
        // buffered/delivered late across a reboot, or left over from a previous episode — used to re-arm with
        // lastArmByUdp=true and its exemption then leaked into the NEXT episode's gates (LAN hold/stale gates read
        // it as "planned shutdown"). It is set true only at real handshake arms and must die with the episode.
        state = State.IDLE; armedAt = 0L; powerOffAt = 0L; lastArmByUdp = false
        cancelFireAlarm(); fireRunnable = null; releaseFireWindow()   // #9 + 12-08: episode owns the alarm AND the wake window
        log("CANCEL：$why")
        pushState(readCfg(), reason = "cancelled($why)")
    }

    private fun fire(c: Cfg, why: String) {
        state = State.FIRED
        firedAt = SystemClockElapsed.get()
        powerOffAt = 0L; lastArmByUdp = false   // verdict delivered — the exemption served its one episode (see cancel())
        fireRunnable?.let { main.removeCallbacks(it) }; fireRunnable = null; cancelFireAlarm(); releaseFireWindow()   // #9 + 12-08: verdict delivered — window ends here (writeOff retries ride plugIo, not the lock)
        // Order discipline (see plugIo's comment above): the verdict line + write FIRST, panel card SECOND —
        // pushState must never sit in front of the supply cut, even as a queued task. log()'s own pushes ride
        // throwaway threads now, so nothing cosmetic can delay OFF any more.
        log("FIRE：$why | dry=${c.dry}")
        if (c.dry) {
            // dry-run 只读验据照常：证明协议/凭据到得了插座，唯独不写。
            plugIo.execute { verifyReadOnly(c) }
        } else {
            plugIo.execute { writeOff(c) }
        }
        pushState(c, reason = "fired($why)")
    }

    private fun rearm(c: Cfg, why: String) {
        state = State.IDLE; armedAt = 0L; powerOffAt = 0L; firedAt = 0L; lastArmByUdp = false
        cancelFireAlarm(); fireRunnable = null; releaseFireWindow()   // #9 + 12-08: alarm and wake window belong to the episode — REARM ends it
        log("REARM：$why（本轮已复位）")
        pushState(c, reason = "rearm")
    }

    private fun resetToIdle(why: String) {
        state = State.IDLE; armedAt = 0L; powerOffAt = 0L; lastArmByUdp = false
        cancelFireAlarm(); fireRunnable = null; releaseFireWindow()   // #9 + 12-08: same discipline — no orphan alarm or held lock into an IDLE state
        log("回 idle：$why")
        pushState(readCfg(), reason = why)
    }

    // ---- plug side ----

    private fun propsGet(): JSONArray = JSONArray()
        .put(JSONObject().put("siid", 2).put("piid", 1))
        .put(JSONObject().put("siid", 11).put("piid", 2))

    /** --check 等价路：handshake + get_properties，一个写操作都没有。返回可读结果串或异常文本。 */
    private fun checkOnce(c: Cfg): String = try {
        val r = MiioClient(c.plugIp, c.plugToken).call("get_properties", propsGet())
        "CHECK_OK ${r.optJSONArray("result") ?: r}"
    } catch (e: Exception) {
        "CHECK_FAIL ${e.message}"
    }

    /** adb-smoke entry point: read-only credential probe with the current config snapshot. */
    fun checkNow(): String = checkOnce(readCfg())

    /** Timed diagnostic (real-off #2 hunt, 2026-11-25): runs the SAME get_properties exchange writeOff rides and
     *  logs CHECK_OK + wall ms. Entry = debug broadcast (same pattern as PLUGW_DRY_ARM); expect <1000 ms online —
     *  anything slower is the plug/transport, not our queuing. */
    fun debugCheck() {
        pushAsync {
            val r = try {
                val c = readCfg()
                val d = MiioClient(c.plugIp, c.plugToken)
                val (obj, ms) = d.callTimed("get_properties", propsGet())
                "CHECK_OK ${ms}ms ${obj.optJSONArray("result") ?: obj}"
            } catch (e: Exception) { "CHECK_FAIL ${e.message}" }
            log("DEBUG $r")
        }
    }

    fun checkNowSync(): String = try {
        val c = readCfg()
        val d = MiioClient(c.plugIp, c.plugToken)
        val (r, ms) = d.callTimed("get_properties", propsGet())
        "CHECK_OK ${ms}ms ${r.optJSONArray("result") ?: r}"
    } catch (e: Exception) {
        "CHECK_FAIL ${e.message}"
    }

    private fun verifyReadOnly(c: Cfg) {
        if (c.plugIp.isBlank() || c.plugToken.length != 32) {
            log("dry fire：插座凭据未配置，跳过只读验据")
            return
        }
        log("dry fire 只读验据 → ${checkOnce(c)}")
    }

    /** 真发火：set siid2/piid1=false + 回读确认；失败按 FIRE_RETRY=30s 由 tick 重试（幂等：fired 态下重复调）。 */
    private fun writeOff(c: Cfg) {
        if (c.plugIp.isBlank() || c.plugToken.length != 32) {
            log("fire 写插座跳过：凭据未配置")
            return
        }
        try {
            val d = MiioClient(c.plugIp, c.plugToken)
            // pre-probe gate (real-off #4 audit: FIRE→OFF_OK ate 18.9 s because the outlet itself was mid-reboot
            // from its own ErP drop — the handshake's set simply vanished into a device that couldn't answer):
            // one cheap get_properties first; no reply == the plug isn't listening yet, skip the whole exchange
            // and let the retry below catch it once the outlet is back. The probe doubles as proof-of-LAN for the
            // user's "Wi-Fi 坏了且主机也哑 = 不发" policy at the one moment it physically matters (delivery time).
            try { d.call("get_properties", JSONArray().put(JSONObject().put("siid", 2).put("piid", 1))) }
            catch (e: Exception) {
                log("fire 预检无应答（插座/Wi-Fi 未就绪），30s 后重试：${e.message}")
                main.postDelayed({ if (running && state == State.FIRED) plugIo.execute { writeOff(c) } }, 30_000L)
                return
            }
            val set = JSONArray().put(JSONObject().put("siid", 2).put("piid", 1).put("value", false))
            d.call("set_properties", set)
            val back = d.call("get_properties", JSONArray().put(JSONObject().put("siid", 2).put("piid", 1)))
            log("OFF_OK verify $back")
        } catch (e: Exception) {
            log("fire 写插座失败：${e.message}（30s 后随 tick 重试）")
            // keep FIRED but retry the write — mirrors NAS fire()'s rc!=0 retry path
            main.postDelayed({ if (running && state == State.FIRED) plugIo.execute { writeOff(c) } }, 30_000L)
        }
    }

    /** Manual trigger for adb/broadcast entry: --on semantics. Kept off the hot path; watcher never powers back up by itself. */
    fun powerOn() = plugIo.execute {
        val c = readCfg()
        if (c.dry) { log("powerOn 在 dry 模式下被忽略（真上电请走 NAS nas_off.py --on 或米家 App）"); return@execute }
        try {
            MiioClient(c.plugIp, c.plugToken).call(
                "set_properties",
                JSONArray().put(JSONObject().put("siid", 2).put("piid", 1).put("value", true)),
            )
            log("ON_OK")
        } catch (e: Exception) { log("powerOn 失败：${e.message}") }
    }

    private fun pushState(c: Cfg, forced: String? = null, reason: String = "", dry: Boolean = c.dry) {
        val name = forced ?: state.name.lowercase()
        try {
            pushEvent(JSONObject()
                .put("value", name)
                .put("title", "插座判决")
                .put("sub", if (reason.length > 60) reason.take(60) + "…" else reason)
                .put("level", when (name) { "fired" -> "error"; "armed" -> "warn"; else -> "ok" })
                .put("icon", "🔌")
                // ttl must outlive the gaps between events (a fired marker lingers an hour; idle/armed heartbeat
                // every tick with 300 s), otherwise PushStore expires the key and the panel's floor net hides it.
                .put("ttl", if (name == "fired") 3600 else 300))
        } catch (_: Exception) {}
    }

    /** Verdict history lives where the agent's own API cannot reach — the phone watches ITS OWN supply, so a local
     *  append-only log (files/plug_watch.log) is the only record that survives a power cut. The panel card shows the
     *  tail over USB reverse; this file is the post-mortem source. */
    private val histFile by lazy { File(context.filesDir, "plug_watch.log") }

    private fun logLine(msg: String): String =
        java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + msg

    /** Rolling DIAG-trail card: last 12 clock dumps survive in a push key so the panel's System page shows live
     *  gate state during an episode (and the tail survives via USB reverse after the server is back). */
    private val diagRing = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private fun pushDiagTrail() {
        while (diagRing.size >= 12) diagRing.poll()
        diagRing.add(logLine(lastDiag))
        try {
            pushEvent(JSONObject()
                .put("value", diagRing.joinToString("\n"))
                .put("title", "diag trail")
                .put("level", "info")
                .put("ttl", 3600))
        } catch (_: Exception) {}
    }

    /** Push the whole journal tail (the watcher's own lines) under a second push key — the panel's Watch Log card. */
    private fun pushLogTail() {
        try {
            if (!histFile.exists()) return
            val bytes = histFile.inputStream().use { ins ->
                if (histFile.length() > 4_000) ins.skip(histFile.length() - 4_000)
                ins.readBytes()
            }
            pushEvent(JSONObject()
                .put("value", String(bytes, Charsets.UTF_8).trim())
                .put("title", "watch log")
                .put("level", "info")
                .put("ttl", 3600))
        } catch (_: Exception) {}
    }

    private fun log(msg: String) {
        if (msg == lastLog) return
        lastLog = msg
        android.util.Log.i("PlugWatcher", msg)
        try {
            // rotation keeps the file bounded; tail-first means a push at any moment carries the newest lines
            histFile.appendText(logLine(msg) + "\n")
            if (histFile.length() > 60_000) {
                val tail = histFile.inputStream().use { it.skip(histFile.length() - 30_000); it.readBytes() }
                histFile.writeBytes(tail)
            }
        } catch (_: Exception) {}   // logging must never kill a decision
        pushAsync { pushLogTail() }  // off any shared lane: a dead tunnel may burn threads, it may never burn the OFF path
    }

    private fun sleepMs(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}
}

/** Tiny indirection so unit-testable pure logic can swap the clock (SystemClock lives in android.* and is final-ish). */
object SystemClockElapsed {
    @Volatile var override: (() -> Long)? = null
    fun get(): Long = override?.invoke() ?: android.os.SystemClock.elapsedRealtime()
}
