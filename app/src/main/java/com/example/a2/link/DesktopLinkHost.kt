package com.example.a2.link

import android.content.Context
import com.example.a2.care.CareRepository
import com.example.a2.data.AppDatabase
import com.example.a2.data.CustomHabitRepository
import com.example.a2.data.DesktopLinkSettingsRepository
import com.example.a2.data.DreamRepository
import com.example.a2.data.EventRepository
import com.example.a2.data.RecurringTaskRepository
import com.example.a2.vitality.VitalityRepository
import java.time.LocalDate
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class DesktopLinkUiState(
    val running: Boolean = false,
    val port: Int = LINK_DEFAULT_PORT,
    val addresses: List<String> = emptyList(),
    val error: String? = null,
    val lastSync: LinkServerEvent.Synced? = null,
    val lastRejected: LinkServerEvent.Rejected? = null,
    val lastDreamSaved: LinkServerEvent.DreamSaved? = null,
    val lastEdit: LinkServerEvent.EditApplied? = null,
    val rejectedCount: Int = 0,
    /** When this phone last told the PC it is here (see LinkAnnouncer), or null if it hasn't since the app started. */
    val lastHelloAtMillis: Long? = null,
    /** How the phone's latest push to the PC went (see LinkPusher), or null if it hasn't pushed since the app started. */
    val lastPush: PushStatus? = null,
)

/** How one push to the PC went, for the Desktop link page: [ok] and, when it did, how many of the PC's waiting changes the phone made ([made]) and could not ([refused]); otherwise [note] says why not. */
data class PushStatus(val atMillis: Long, val ok: Boolean, val made: Int = 0, val refused: Int = 0, val note: String? = null)

/** What the Desktop link page says about a push: one plain sentence (the clock is passed in as [time], already worded). */
fun pushStatusLine(status: PushStatus, time: String): String = when {
    !status.ok -> "Couldn't send your data to your PC at $time. ${status.note.orEmpty()}".trim()
    status.made == 0 && status.refused == 0 -> "Sent your data to your PC at $time."
    status.refused == 0 -> "Sent your data to your PC at $time, and made ${status.made} change${if (status.made == 1) "" else "s"} it had waiting."
    else -> "Sent your data to your PC at $time, and made ${status.made} of the ${status.made + status.refused} changes it had waiting."
}

/**
 * True if the PC asked this phone for its data itself ([lastPullAtMillis]; null if it never has) within [DesktopLinkHost.RECENT_PULL_MILLIS] of [now]: it can open connections to the phone, so there is nothing to push
 * to it. A time in the future (the phone's clock was set back) does not count as recent.
 */
fun pcIsPulling(lastPullAtMillis: Long?, now: Long): Boolean = lastPullAtMillis != null && now - lastPullAtMillis in 0..DesktopLinkHost.RECENT_PULL_MILLIS

/** True if the PC has asked for the phone's data ([lastPullAtMillis]; null if it never has) since [changedAtMillis], so it has that change. */
fun pcHasAskedSince(lastPullAtMillis: Long?, changedAtMillis: Long): Boolean = lastPullAtMillis != null && lastPullAtMillis >= changedAtMillis

/** True if a push began at [lastStartedAtMillis] so recently that another beginning at [now] counts as the same one (a clock set back is not "recent"; 0 is "never"). */
fun pushIsTooSoon(lastStartedAtMillis: Long, now: Long): Boolean = now - lastStartedAtMillis in 0 until DesktopLinkHost.MIN_PUSH_GAP_MILLIS

/**
 * Owns the one [DesktopLinkServer] of the app, for the whole process, so it no longer depends on a
 * screen being open. The server runs for as long as at least one owner wants it:
 *  - [SERVICE_OWNER] — the always-on foreground service ([DesktopLinkService]), which keeps the link
 *    available to the desktop app whenever the phone is on the home Wi-Fi,
 *  - [SCREEN_OWNER] — the Desktop link page, which also starts it while it is open (so the page works
 *    even with the always-on switch turned off),
 *  - [APP_OWNER] — the app itself, for as long as it is on the screen (2026-11-27): while the user is looking at ME the PC can always reach it,
 *    whatever page is open and whether or not the always-on switch is on, and
 *  - [CHECK_IN_OWNER] — the phone's regular check-in on the Wi-Fi (see [LinkCheckIn]), which brings the link up for a few seconds, no notification needed.
 * When the last owner lets go the server stops and nothing listens any more.
 *
 * Whenever the server comes up, and at the moments [announce] is called for, the phone also tells the PC it is here (see [LinkAnnouncer]): the PC then
 * asks for the data at once instead of knocking on a phone that may be asleep.
 */
object DesktopLinkHost {
    const val SERVICE_OWNER = "service"
    const val SCREEN_OWNER = "screen"
    const val APP_OWNER = "app"
    const val CHECK_IN_OWNER = "check-in"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { encodeDefaults = true }
    private val _state = MutableStateFlow(DesktopLinkUiState())
    val state: StateFlow<DesktopLinkUiState> = _state.asStateFlow()

    private val owners = mutableSetOf<String>()
    private var server: DesktopLinkServer? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var announcer: LinkAnnouncer? = null

    @Synchronized
    fun acquire(context: Context, owner: String) {
        appContext = context.applicationContext
        owners += owner
        if (server == null) startServer(context.applicationContext)
    }

    /** True while the server is listening (whoever asked for it). */
    fun isRunning(): Boolean = _state.value.running

    /**
     * Tells the PC this phone is here (see [LinkAnnouncer]) — off the calling thread, and never throwing. Called when the server comes up, the app
     * opens, the screen turns on, the Wi-Fi changes and at the regular check-in; hellos that come too close together count as one unless [force].
     */
    fun announce(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        scope.launch {
            if (sayHello(appCtx, force)) pushIfNotPulled(appCtx)
        }
    }

    /** Sends the "I'm here" itself (see [announce]); true if a PC was told. Never throws. */
    private fun sayHello(appCtx: Context, force: Boolean): Boolean = runCatching {
        val settings = DesktopLinkSettingsRepository.getInstance(appCtx)
        val tell = announcer ?: LinkAnnouncer(
            pairingKey = { settings.pairingKey.value },
            serverPort = { _state.value.takeIf { it.running }?.port },
            knownPcs = { settings.knownPcs.addresses() },
        ).also { announcer = it }
        (tell.announce(force) > 0).also { told -> if (told) _state.update { it.copy(lastHelloAtMillis = tell.lastAnnouncedAtMillis) } }
    }.getOrDefault(false)

    /** How long the phone waits after a change on its cards before telling the PC, so a few taps in a row go as one. */
    const val CHANGE_SETTLE_MILLIS = 1_500L

    private var changeWaiting: Job? = null

    /**
     * Something on this phone's Skin care or Supplements was changed (2026-12-21, "make sure that they are both corresponding with the same information"): the PC is told at once. It asks for the data when it hears; if it
     * has not asked since the change (a VPN running on it can stop it), the phone sends the data itself.
     */
    @Synchronized
    fun careChanged(context: Context) {
        val appCtx = context.applicationContext
        val changedAt = System.currentTimeMillis()
        changeWaiting?.cancel()
        changeWaiting = scope.launch {
            delay(CHANGE_SETTLE_MILLIS)
            sayHello(appCtx, force = true)
            delay(PULL_GRACE_MILLIS)
            if (pcHasAskedSince(_state.value.lastSync?.atMillis, changedAt)) return@launch
            // In its own coroutine, so a later tap does not cut a send off halfway; one already under way may have been read before the change, so then try once more.
            scope.launch {
                runCatching {
                    if (pushNow(appCtx, force = true) == null) {
                        delay(PULL_GRACE_MILLIS)
                        pushNow(appCtx, force = true)
                    }
                }
            }
        }
    }

    /** How long the phone gives the PC to ask for the data itself after telling it "I'm here" (it normally asks within a second or two) before it pushes the data to the PC instead. */
    const val PULL_GRACE_MILLIS = 4_000L

    /** A PC that asked for the data this recently is working (it can open connections to the phone): nothing is pushed to it. */
    const val RECENT_PULL_MILLIS = 30_000L

    /** Pushes closer together than this are one (the screen turning on, the Wi-Fi changing and the app opening arrive in the same few seconds) unless one is forced. */
    const val MIN_PUSH_GAP_MILLIS = 20_000L

    private val pushLock = Mutex()
    @Volatile private var pusher: LinkPusher? = null
    @Volatile private var lastPushStartedAt = 0L

    /**
     * After the phone has told the PC it is here: if the PC has not asked for the data within [PULL_GRACE_MILLIS] — and has not been asking lately — it cannot open a connection to the phone (a VPN running on it blocks
     * them), so the phone connects to the PC and pushes its data there instead (see [LinkPusher]). A PC that does ask is left alone.
     */
    private fun pushIfNotPulled(context: Context) {
        scope.launch {
            delay(PULL_GRACE_MILLIS)
            if (!pcIsPulling(_state.value.lastSync?.atMillis, System.currentTimeMillis())) runCatching { pushNow(context) }
        }
    }

    /**
     * Pushes the phone's data to the PC now and takes the changes made on the PC that are waiting for it (see [LinkPusher]); returns how it went, or null if another push is running or one went a moment ago (unless [force]).
     * Never throws except for being cancelled. The outcome is also in [state] for the Desktop link page.
     */
    suspend fun pushNow(context: Context, force: Boolean = false): PushOutcome? {
        if (!pushLock.tryLock()) return null
        try {
            val now = System.currentTimeMillis()
            if (!force && pushIsTooSoon(lastPushStartedAt, now)) return null
            lastPushStartedAt = now
            val appCtx = context.applicationContext
            val settings = DesktopLinkSettingsRepository.getInstance(appCtx)
            val active = pusher ?: LinkPusher(
                pairingKey = { settings.pairingKey.value },
                knownPcs = { settings.knownPcs.addresses() },
                snapshot = { DesktopLinkSnapshotBuilder(appCtx).build() },
                applyEdit = { path, body -> applyEditFromDesktop(appCtx, path, body) },
                onPcReached = { host -> runCatching { settings.knownPcs.remember(host) } },
            ).also { pusher = it }
            val outcome = try {
                active.push()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                PushOutcome.Failed(PushFailure.BAD_REPLY, "Something went wrong sending to the PC (${e::class.simpleName}).")
            }
            val status = when (outcome) {
                is PushOutcome.Pushed -> PushStatus(outcome.atMillis, ok = true, made = outcome.made, refused = outcome.refused)
                is PushOutcome.Failed -> PushStatus(System.currentTimeMillis(), ok = false, note = outcome.message)
            }
            _state.update { it.copy(lastPush = status) }
            return outcome
        } finally {
            pushLock.unlock()
        }
    }

    @Synchronized
    fun release(owner: String) {
        owners -= owner
        if (owners.isEmpty()) stopServer()
    }

    /** Re-reads the Wi-Fi address (it can change while the link is running). */
    fun refreshAddresses() {
        _state.update { it.copy(addresses = localNetworkAddresses()) }
    }

    private fun startServer(context: Context) {
        val settings = DesktopLinkSettingsRepository.getInstance(context)
        val snapshotBuilder = DesktopLinkSnapshotBuilder(context)
        // Normally the default port; if something else holds it, step up a few ports and show the
        // one actually used (the screen always displays the full address).
        for (port in LINK_DEFAULT_PORT..LINK_DEFAULT_PORT + 9) {
            val candidate = DesktopLinkServer(
                pairingKey = { settings.pairingKey.value },
                snapshotJson = { json.encodeToString(snapshotBuilder.build()) },
                saveDream = { edit -> saveDreamFromDesktop(context, edit) },
                applyEdit = { path, body -> applyEditFromDesktop(context, path, body) },
                port = port,
                onEvent = ::onServerEvent,
            )
            try {
                val bound = candidate.start(scope)
                server = candidate
                _state.update { it.copy(running = true, port = bound, addresses = localNetworkAddresses(), error = null) }
                announce(context, force = true) // the server is up: tell the PC at once
                return
            } catch (_: IOException) {
                // port busy — try the next one
            }
        }
        _state.update { it.copy(running = false, error = "Couldn't start — no free port was available.") }
    }

    private fun stopServer() {
        server?.stop()
        server = null
        _state.update { it.copy(running = false) }
    }

    private fun onServerEvent(event: LinkServerEvent) {
        // A request that passed the key check came from this phone's PC: remember where it is, so the phone knows who to tell it is here.
        val pc = when (event) {
            is LinkServerEvent.Synced -> event.from
            is LinkServerEvent.DreamSaved -> event.from
            is LinkServerEvent.EditApplied -> event.from
            is LinkServerEvent.Rejected -> null
        }
        if (pc != null) appContext?.let { runCatching { DesktopLinkSettingsRepository.getInstance(it).knownPcs.remember(pc) } }
        _state.update {
            when (event) {
                is LinkServerEvent.Synced -> it.copy(lastSync = event)
                is LinkServerEvent.Rejected -> it.copy(lastRejected = event, rejectedCount = it.rejectedCount + 1)
                is LinkServerEvent.DreamSaved -> it.copy(lastDreamSaved = event)
                is LinkServerEvent.EditApplied -> it.copy(lastEdit = event)
            }
        }
    }

    /**
     * A habit, event or task asked for by the desktop — added, or (for an event or task it already holds) changed or deleted.
     * Each is first checked by the phone's own rules
     * ([decideHabitEdit], [decideNewEvent], [decideNewTask], [decideEventUpdate], [decideEventDelete], [decideTaskUpdate],
     * [decideTaskDelete]) and then written by the same repositories
     * the phone's screens use — a habit goes through [CustomHabitRepository.toggleHabitExclusive], the
     * very function a tap in the Log Habit panel calls, so the link rules behave identically. Returns
     * the plain JSON of a [LinkEditReply], or null for a path it doesn't know.
     */
    private suspend fun applyEditFromDesktop(context: Context, path: String, body: String): String? {
        val db = AppDatabase.getInstance(context)
        val changes = LinkChangeLog.getInstance(context)
        val reply: LinkEditReply = when (path) {
            "/v1/habit" -> {
                val edit = json.decodeFromString<LinkHabitEdit>(body)
                val repository = CustomHabitRepository(db.customHabitDao())
                when (val decision = decideHabitEdit(repository.allHabitsOnce(), edit)) {
                    is HabitEditDecision.Refuse -> LinkEditReply(ok = false, message = decision.message)
                    is HabitEditDecision.Apply -> {
                        val date = LocalDate.ofEpochDay(edit.dateEpochDay)
                        val current = db.customHabitDao().logsForDateFlow(edit.dateEpochDay).first().map { it.habitId }.toSet()
                        if ((decision.habit.id in current) != decision.logged) {
                            repository.toggleHabitExclusive(date, decision.habit, repository.allHabitsOnce(), current)
                        }
                        val now = db.customHabitDao().logsForDateFlow(edit.dateEpochDay).first().map { it.habitId }.sorted()
                        LinkEditReply(ok = true, dateEpochDay = edit.dateEpochDay, habitIds = now)
                    }
                }
            }
            "/v1/event" -> {
                val request = json.decodeFromString<LinkEventCreate>(body)
                if (request.requestId != null && changes.alreadyHandled(request.requestId)) {
                    LinkEditReply(ok = true, message = "Already added.") // the same add, sent again after its answer was lost
                } else when (val decision = decideNewEvent(request)) {
                    is NewEventDecision.Refuse -> LinkEditReply(ok = false, message = decision.message)
                    is NewEventDecision.Accept -> {
                        EventRepository(context, db.eventDao()).save(decision.event)
                        request.requestId?.let(changes::remember)
                        LinkEditReply(ok = true)
                    }
                }
            }
            "/v1/task" -> {
                val request = json.decodeFromString<LinkTaskCreate>(body)
                if (request.requestId != null && changes.alreadyHandled(request.requestId)) {
                    LinkEditReply(ok = true, message = "Already added.")
                } else when (val decision = decideNewTask(request)) {
                    is NewTaskDecision.Refuse -> LinkEditReply(ok = false, message = decision.message)
                    is NewTaskDecision.Accept -> {
                        RecurringTaskRepository(context, db.recurringTaskDao()).save(decision.task)
                        request.requestId?.let(changes::remember)
                        LinkEditReply(ok = true)
                    }
                }
            }
            "/v1/event/update" -> {
                val request = json.decodeFromString<LinkEventUpdate>(body)
                val current = db.eventDao().byId(request.id)
                val key = LinkChangeLog.eventKey(request.id)
                if (current != null && phoneChangedLater(changes.stampOf(key), request.madeAtMillis)) {
                    LinkEditReply(ok = false, message = CHANGED_ON_PHONE_LATER.format("event"))
                } else when (val decision = decideEventUpdate(current, request)) {
                    is EventUpdateDecision.Refuse -> LinkEditReply(ok = false, message = decision.message)
                    is EventUpdateDecision.Accept -> {
                        EventRepository(context, db.eventDao()).save(decision.event) // same row, so its reminder is rescheduled for the new date
                        if (request.madeAtMillis > 0) changes.touch(key, request.madeAtMillis) // dated when the change was made, not when it arrived
                        LinkEditReply(ok = true)
                    }
                }
            }
            "/v1/event/delete" -> {
                val request = json.decodeFromString<LinkEventDelete>(body)
                val current = db.eventDao().byId(request.id)
                if (current == null) {
                    LinkEditReply(ok = true, message = "Already deleted.") // deleted on the phone too: nothing left to do
                } else if (phoneChangedLater(changes.stampOf(LinkChangeLog.eventKey(request.id)), request.madeAtMillis)) {
                    LinkEditReply(ok = false, message = CHANGED_ON_PHONE_LATER.format("event"))
                } else when (val decision = decideEventDelete(current)) {
                    is EventDeleteDecision.Refuse -> LinkEditReply(ok = false, message = decision.message)
                    is EventDeleteDecision.Accept -> {
                        EventRepository(context, db.eventDao()).delete(decision.event) // what the Delete button of the event window calls
                        LinkEditReply(ok = true)
                    }
                }
            }
            "/v1/task/update" -> {
                val request = json.decodeFromString<LinkTaskUpdate>(body)
                val current = db.recurringTaskDao().allTasksOnce().firstOrNull { it.id == request.id }
                val key = LinkChangeLog.taskKey(request.id)
                if (current != null && phoneChangedLater(changes.stampOf(key), request.madeAtMillis)) {
                    LinkEditReply(ok = false, message = CHANGED_ON_PHONE_LATER.format("task"))
                } else when (val decision = decideTaskUpdate(current, request)) {
                    is TaskUpdateDecision.Refuse -> LinkEditReply(ok = false, message = decision.message)
                    is TaskUpdateDecision.Accept -> {
                        RecurringTaskRepository(context, db.recurringTaskDao()).save(decision.task)
                        if (request.madeAtMillis > 0) changes.touch(key, request.madeAtMillis)
                        LinkEditReply(ok = true)
                    }
                }
            }
            "/v1/task/delete" -> {
                val request = json.decodeFromString<LinkTaskDelete>(body)
                val current = db.recurringTaskDao().allTasksOnce().firstOrNull { it.id == request.id }
                if (current == null || !current.isActive) {
                    LinkEditReply(ok = true, message = "Already deleted.")
                } else if (phoneChangedLater(changes.stampOf(LinkChangeLog.taskKey(request.id)), request.madeAtMillis)) {
                    LinkEditReply(ok = false, message = CHANGED_ON_PHONE_LATER.format("task"))
                } else when (val decision = decideTaskDelete(current)) {
                    is TaskDeleteDecision.Refuse -> LinkEditReply(ok = false, message = decision.message)
                    is TaskDeleteDecision.Accept -> {
                        RecurringTaskRepository(context, db.recurringTaskDao()).setActive(decision.task, false) // switched off, as the phone's Delete does
                        LinkEditReply(ok = true)
                    }
                }
            }
            "/v1/care" -> {
                handleCareRequest(CareRepository.getInstance(context), json.decodeFromString<LinkCareRequest>(body)) { habitId, days, atMillis ->
                    VitalityRepository.getInstance(context).setBreak(habitId, days, atMillis)
                }
            }
            else -> return null
        }
        return json.encodeToString(reply)
    }

    /**
     * A dream saved on the desktop. The phone decides ([decideDreamEdit]) and does the writing
     * itself, through the same [DreamRepository.save] the Record Dream screen uses — so it ends up
     * exactly as if it had been saved here — and answers with its own copy of the saved dream.
     */
    private suspend fun saveDreamFromDesktop(context: Context, edit: LinkDreamEdit): LinkDreamReply {
        val dao = AppDatabase.getInstance(context).dreamDao()
        val current = dao.byId(edit.id).first()
        return when (val decision = decideDreamEdit(current, edit)) {
            is DreamEditDecision.Refuse -> LinkDreamReply(ok = false, message = decision.message)
            is DreamEditDecision.Accept -> {
                DreamRepository(dao).save(decision.dream)
                val saved = dao.byId(edit.id).first()
                    ?: return LinkDreamReply(ok = false, message = "The dream couldn't be read back after saving.")
                LinkDreamReply(ok = true, dream = linkDream(saved))
            }
        }
    }
}
