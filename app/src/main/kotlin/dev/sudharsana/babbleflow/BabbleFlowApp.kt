package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavBackStackEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.LocalTopBarLift
import dev.sudharsana.babbleflow.ui.components.NoticeHost
import dev.sudharsana.babbleflow.ui.components.TopBarLiftState
import dev.sudharsana.babbleflow.ui.components.Notices
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.appearanceIsDark
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.navArgument
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController

internal val APP_MAX_CONTENT_WIDTH = 640.dp

internal fun Context.notice(message:String) = Notices.post(this,localProblem(message))
internal fun Context.openSystem(action:String,appDetails:Boolean=false) {
    runCatching { startActivity(Intent(action).apply { if(appDetails)data=Uri.parse("package:$packageName"); if(action==Settings.ACTION_APP_NOTIFICATION_SETTINGS)putExtra(Settings.EXTRA_APP_PACKAGE,packageName) }) }
        .onFailure { notice(getString(R.string.l10n_dr_app_open_settings)) }
}
/** Opens Android's battery optimization list. It takes no package: the screen is a list, so the user picks the app there. App info is the fallback. */
internal fun Context.openBatterySettings() {
    runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        .onFailure { openSystem(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true) }
}
internal fun micGranted(c:Context) = ContextCompat.checkSelfPermission(c,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED

private const val NOTE_UNSAVED="note_unsaved"
/** Set by the connection editor on the page it is open over. A flag only: what was typed, a key above all, is never put here. */
internal const val EDITOR_UNSAVED="editor_unsaved"
/** Whether this back stack entry is a note page that holds edits that are not saved. */
private fun NavBackStackEntry?.holdsNoteTyping()=this?.savedStateHandle?.get<Boolean>(NOTE_UNSAVED)==true
/** Whether closing this entry would lose typed text: a note page's edits, or a connection editor's. */
private fun NavBackStackEntry?.holdsTyping()=holdsNoteTyping() || this?.savedStateHandle?.get<Boolean>(EDITOR_UNSAVED)==true

@Composable internal fun BabbleFlowApp(activity: ComponentActivity, startScreen:String="home",
    repository:TranscriptRepository?=null,studioController:StudioViewModel?=null,
    screenRequests:kotlinx.coroutines.flow.Flow<String> = kotlinx.coroutines.flow.emptyFlow(),
    /** The top bar's lift state; a test passes its own to plant a lift that no page owns. */
    topBarLift:TopBarLiftState=remember {TopBarLiftState()}) {
    val prefs=activity.appPrefs()
    val history=repository ?: remember {TranscriptRepository.get(activity)}
    val studio=studioController ?: remember(activity,history) {ViewModelProvider(activity,StudioViewModel.Factory(activity,history))[StudioViewModel::class.java]}
    val historyRevision by history.changes.collectAsState()
    val studioState by studio.state.collectAsState()
    var entries by remember {mutableStateOf<List<TranscriptEntry>>(emptyList())}
    var historyLoading by remember {mutableStateOf(true)}
    var entriesEpoch by remember {mutableStateOf<Long?>(null)}
    var historyError by remember {mutableStateOf("")}
    var unreadableNotes by remember {mutableIntStateOf(0)}
    LaunchedEffect(historyRevision) {
        historyLoading=true
        try {
            val epoch=recapEpoch(activity);val read=history.readable()
            // A note already on screen that stops opening stays as it was loaded: its page may hold typing that is not saved.
            val kept=entries.filter {it.id in read.unreadableIds}
            entries=(read.notes+kept).sortedWith(compareByDescending<TranscriptEntry> {it.createdAt}.thenByDescending {it.id})
            unreadableNotes=read.unreadableIds.size;entriesEpoch=epoch;history.sweepLabels();history.sweepVersions()
            historyError=if(entries.isEmpty() && unreadableNotes>0)activity.getString(R.string.l10n_dr_app_history_unreadable) else ""
            studio.reconcileHistory(history.ids())
        }
        catch(cancelled:CancellationException) {throw cancelled}
        catch(_:Exception) {historyError=activity.getString(R.string.l10n_dr_app_history_unreadable)}
        finally {historyLoading=false}
    }
    var revision by remember { mutableIntStateOf(0) }
    val nav=rememberNavController()
    val backEntry by nav.currentBackStackEntryAsState()
    val screen=Routes.base(backEntry?.destination?.route) ?: Routes.HOME
    // First launch on Home asks how speech is recognised before anything else. A deep start skips it.
    var firstRun by rememberSaveable { mutableStateOf(Routes.resolve(startScreen)==Routes.HOME && FirstRun.needed(activity,prefs)) }
    var leftForRoute by rememberSaveable { mutableStateOf(false) }
    // A cloud or server choice leaves First Run open until a connection or server is saved: coming back unsaved shows the chooser again,
    // and coming back saved continues setup (polishing, microphone, floating mic) instead of landing on Home.
    val firstRunShown=firstRun
    // The phone choice alone is not a saved service: setup stores it while the model is still on its way.
    val viaProvider=leftForRoute && FirstRun.saved(prefs).let {it!=null && it!=FirstRunChoice.PHONE}
    ExistingServiceConsent(activity)
    // The note pages that hold unsaved typing, wherever they are, including one saved under another tab. Each is "entry id, space, page route", so only
    // the page that holds the typing can clear it: another page for the same note, such as one that only hands over to the meeting view, cannot.
    var typedPages by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    fun typed(entry:String,page:String,unsaved:Boolean) {val key="$entry $page";if((key in typedPages)!=unsaved)typedPages=ArrayList(if(unsaved)typedPages+key else typedPages-key)}
    fun pageOf(target:String)=runCatching {nav.getBackStackEntry(target)}.getOrNull()
    fun openTab(route:String) {nav.navigate(route) {popUpTo(nav.graph.findStartDestination().id) {saveState=true};launchSingleTop=true;restoreState=true}}
    /** Closes the pages above until [stop], never one that holds unsaved typing. */
    fun closeDownTo(stop:(NavBackStackEntry)->Boolean) {
        while(true) {val top=nav.currentBackStackEntry ?: return;if(stop(top) || top.holdsTyping() || !nav.popBackStack())return}
    }
    fun onScreen()=Routes.base(nav.currentBackStackEntry?.destination?.route) ?: Routes.HOME
    /**
     * Run before anything is put on top of Home. After Back from another tab, the pages saved when Home was last left are still set aside, and the
     * navigation library never writes over a set of saved pages: the ones opened now would be dropped when Home is next left, with what is typed on them.
     * So the saved ones are brought back and closed again, keeping any that holds typed text.
     */
    fun bringBackHome() {
        if(onScreen()!=Routes.HOME)return
        openTab(Routes.HOME)
        closeDownTo {it.destination.route==Routes.HOME}
    }
    /**
     * The page holding typing for the note [target] opens, or null. A note and a meeting's "Open as note" are two routes to the same words, so either
     * finds it. Typing left under another tab comes back with that tab, so each is brought back in turn until the page is there.
     */
    fun typedPageFor(target:String):NavBackStackEntry? {
        val id=android.net.Uri.decode(target.substringAfter('/'))
        val pages=listOf(Routes.note(id),Routes.meetingNote(id))
        if(target !in pages)return null
        val held=typedPages.filter {it.substringAfter(' ') in pages}
        if(held.isEmpty())return null
        fun find()=held.firstNotNullOfOrNull {key->pageOf(key.substringAfter(' '))?.takeIf {it.id==key.substringBefore(' ')}}
        val from=listOf(Routes.HISTORY,Routes.SETTINGS).firstOrNull {pageOf(it)!=null} ?: Routes.HOME
        var found=find()
        for(tab in listOf(Routes.HISTORY,Routes.HOME,Routes.SETTINGS))if(found==null) {openTab(tab);found=find()}
        // No tab has it, so the record is out of date.
        if(found==null) {typedPages=ArrayList(typedPages-held.toSet());openTab(from)}
        return found
    }
    /**
     * Opens a note or meeting page. One editor per note: a page already open for it is shown again. A note page never takes over another note's page,
     * whose saved text would come with it: it replaces a note page with nothing unsaved, and goes on top of one with unsaved typing.
     */
    fun openPage(target:String) {
        bringBackHome()
        val held=typedPageFor(target) ?: pageOf(target)
        // Another note's unsaved typing can sit above the page asked for. It stays on screen, and the line says what to do.
        if(held!=null) {closeDownTo {it.id==held.id};if(nav.currentBackStackEntry?.id!=held.id)activity.notice(activity.getString(R.string.na_save_first));return}
        val top=nav.currentBackStackEntry
        if(top!=null && noteOpenOverList(top.destination.route) && !top.holdsTyping())nav.navigate(target) {popUpTo(top.destination.id) {inclusive=true}}
        else nav.navigate(target)
    }
    /** The tab being left is brought back first when its pages are saved, then closed down to its first page. */
    fun toFirstPage(route:String) {
        val from=onScreen()
        if(pageOf(route)==null)openTab(route)
        // A connection editor left open under another page comes back only with the Connections page, so Settings stops there when asked from above it.
        fun holdsEditor(page:NavBackStackEntry)=route==Routes.SETTINGS && from!=Routes.PROVIDERS && page.destination.route==Routes.PROVIDERS
        fun closeDown() {if(pageOf(route)!=null)closeDownTo {it.destination.route==route || holdsEditor(it)}}
        closeDown()
        // Leaving Home for another tab saves Home's pages, even when there were none, and only restoring them clears that. Without it, pages
        // opened over Home later are not saved with it, and words typed on one are lost.
        if(route==Routes.HOME && onScreen()==Routes.HOME) {openTab(route);closeDown()}
        if(onScreen()!=route && nav.currentBackStackEntry.holdsTyping())activity.notice(activity.getString(R.string.na_save_first))
    }
    /** Tabs swap in place (state saved per tab); every other screen is pushed so Back walks up one step. */
    fun navigate(target:String) {
        // An id target ("history/<id>", "meeting-view/<id>", "meeting-note/<id>") opens as it is, e.g. from Studio's "See versions" or a meeting row.
        if(Routes.isIdTarget(target)) {openPage(target);return}
        val route=Routes.resolveInternal(target)
        if(route in Routes.tabs) {
            // Read from the controller: a bar item keeps the callback it was first given, so [screen] inside it can be old.
            val here=onScreen()
            // The tab this page sits in, which is how a page that lights no bar item, such as the Recorder, still belongs to Home.
            val inside=listOf(Routes.HISTORY,Routes.SETTINGS).firstOrNull {pageOf(it)!=null} ?: Routes.HOME
            // Opening a tab the person is already in would save the pages being left and restore them at once, so nothing would change.
            if(here!=route && (navSelected(here,route) || route==inside))toFirstPage(route) else {
                val page=nav.currentBackStackEntry?.id
                openTab(route)
                // A page pushed over a typed note can be saved and restored in one step, as above, so the tab goes to its first page instead.
                if(here!=route && nav.currentBackStackEntry?.id==page)toFirstPage(route)
            }
        } else {
            bringBackHome()
            // A second Connections page would cover the editor and what is typed in it, so the app goes back to the one that holds it.
            val editor=if(route==Routes.PROVIDERS)pageOf(route)?.takeIf {it.holdsTyping()} else null
            if(editor==null)nav.navigate(route) {launchSingleTop=true}
            else {closeDownTo {it.id==editor.id};if(nav.currentBackStackEntry?.id!=editor.id)activity.notice(activity.getString(R.string.na_save_first))}
        }
    }
    /** Opens one note over History. Back returns to where the tap came from; a repeat tap reuses the destination. */
    fun openNote(id:String)=openPage(Routes.note(id))
    var deepLinked by rememberSaveable { mutableStateOf(false) }
    var refusedStep by remember { mutableStateOf<RefusedModelAction?>(null) }
    LaunchedEffect(Unit) { OpenRefusedStep.take()?.let { refusedStep = refusedModelAction(activity, it.stepId, it.task) } }
    LaunchedEffect(backEntry) {
        if(backEntry!=null && !deepLinked) {
            deepLinked=true
            val start=Routes.resolve(startScreen)
            if(start!=Routes.HOME) {Routes.parents(start).forEach(::navigate);navigate(start)}
        }
    }
    // A new intent for a running activity moves the existing navigation; it never rebuilds the screen, so unsaved input survives.
    // A parent already on the stack is not asked for again: its tab would close the pages above it, and what is typed there.
    val currentScreen by rememberUpdatedState(screen)
    LaunchedEffect(screenRequests) {
        screenRequests.collect {requested->
            OpenRefusedStep.take()?.let { refusedStep = refusedModelAction(activity, it.stepId, it.task) }
            val toNotes=Routes.resolve(requested)==Routes.HISTORY
            val note=if(toNotes)OpenNote.take() else null
            val list=toNotes && OpenNote.takeList()
            // Notes asked for from outside while the open note holds unsaved typing: push over it, never pop it.
            if(toNotes && nav.currentBackStackEntry.holdsNoteTyping()) {
                if(note!=null)openNote(note) else if(list || !currentScreen.startsWith("history"))nav.navigate(Routes.HISTORY)
            }
            else if(list && note==null) {if(noteOpenOverList(currentScreen)) {
                fun onList()=nav.currentBackStackEntry?.destination?.route==Routes.HISTORY
                if(pageOf(Routes.HISTORY)!=null)closeDownTo {it.destination.route==Routes.HISTORY}
                if(!onList() && !nav.currentBackStackEntry.holdsTyping())openTab(Routes.HISTORY)
                if(!onList())nav.navigate(Routes.HISTORY)
            } else routeChange(currentScreen,requested)?.let {route->Routes.parents(route).filter {pageOf(it)==null}.forEach(::navigate);navigate(route)}}
            else if(note!=null) {if(!currentScreen.startsWith("history"))navigate(Routes.HISTORY);openNote(note)}
            else routeChange(currentScreen,requested)?.let {route->Routes.parents(route).filter {pageOf(it)==null}.forEach(::navigate);navigate(route)}
        }
    }
    // The keyboard picker is a dialog that does not pause the activity, so watch the keyboard settings directly.
    DisposableEffect(activity) {
        val stop=ImeSetup.observe(activity) {revision++}
        onDispose(stop)
    }
    var previousScreen by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(screen) {
        if(previousScreen!=null && screen!=Routes.STUDIO)studio.onHidden()
        previousScreen=screen
    }
    val snackbar=remember {SnackbarHostState()}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    refusedStep?.let { action ->
        RefusedModelDialog(activity, action, onDismiss = { refusedStep = null }, onUpdated = { refusedStep = null; revision++ })
    }
    var foreground by remember {mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
    DisposableEffect(prefs,lifecycle) {
        val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,_ -> revision++ }
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME) {revision++;foreground=true}
            if(event==Lifecycle.Event.ON_PAUSE)foreground=false
            if(event==Lifecycle.Event.ON_STOP && !activity.isChangingConfigurations)studio.onHidden()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener);lifecycle.addObserver(observer)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener);lifecycle.removeObserver(observer) }
    }
    val appearance=remember(revision) { prefs.getString("appearance","System") ?: "System" }
    val notifications=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {revision++}
    // Asked once, with the recording that needs its notices; a share asks the same way (ShareAudioActivity) and a denial is never asked again.
    LaunchedEffect(micGranted(activity)) {
        if(micGranted(activity) && NotificationAsk.consume(activity))notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    val mic=rememberMicLauncher(activity) {revision++}
    /** The one way the app starts a take from outside the Recorder: the bottom mic and Home's Record button both land here. */
    val quickGate=remember {QuickTakeGate()}
    fun beginQuickTake():Boolean {
        if(!micGranted(activity)) {mic.launch(Manifest.permission.RECORD_AUDIO);activity.notice(activity.getString(R.string.l10n_fin_c_mic_tap_again));return false}
        if(studio.state.value.phase in setOf(StudioPhase.RECORDING,StudioPhase.PROCESSING))return false
        studio.start(copyOnReady=true)
        return studio.state.value.phase==StudioPhase.RECORDING
    }
    // On the Recorder, text that is not saved is asked about first, like its own New recording; the bar's gesture then sees "nothing started".
    // Text that is not saved is asked about first, like the Recorder's New recording; the bar's gesture then sees "nothing started".
    fun startQuickTake():Boolean=quickGate.guard(studio.state.value,::beginQuickTake)
    /** Home's Record a thought and the empty Notes and Insights buttons: one callback, so the gate, the lock and the permission path are the same. */
    fun recordInPlace() {if(startQuickTake())studio.lock()}
    LaunchedEffect(studioState.copyPending,foreground) {
        if(foreground && !VoiceKeyboardPresence.owns(studio.state.value.sessionId))studio.consumeClipboardText()?.let {text->
            val copied=runCatching {TranscriptActions.copy(activity,text)}.getOrDefault(false)
            studio.clipboardFinished(copied)
        }
    }
    val score=remember(entries,revision) {WeeklyScorecard.calculate(entries)}
    // The owner allows screenshots throughout the app, including after navigation.
    SideEffect { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    val motionDistance = with(androidx.compose.ui.platform.LocalDensity.current) { 12.dp.roundToPx() }
    val dark=appearanceIsDark(appearance)
    // A change made in Settings (or restored from a backup) moves the window and system bars too. It recreates this activity once, as an OS dark mode switch does.
    SideEffect {AppearanceMode.apply(appearance)}
    BabbleFlowTheme(dark) {
        SideEffect {
            androidx.core.view.WindowCompat.getInsetsController(activity.window,activity.window.decorView).apply {
                isAppearanceLightStatusBars=!dark;isAppearanceLightNavigationBars=!dark
            }
        }
        // A new page starts with a flat bar; a page that is already scrolled when it arrives reports that itself.
        LaunchedEffect(backEntry?.id) {topBarLift.reset()}
        CompositionLocalProvider(LocalTopBarLift provides topBarLift) {
        // Landscape: every bar and page clears a display cutout and a navigation bar at the side. The background still reaches the edges.
        Scaffold(Modifier.background(MaterialTheme.colorScheme.background).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            containerColor=MaterialTheme.colorScheme.background,
            snackbarHost={NoticeHost(snackbar)},
            topBar={
                if(screen==Routes.HOME) AppTopBar(stringResource(R.string.app_name),
                    leading={Icon(painterResource(R.drawable.ic_brand_mark),null,Modifier.size(28.dp),tint=MaterialTheme.colorScheme.primary)})
                // The note page and the Meeting view draw their own top bar: each holds a More menu.
                else if(screen !in Routes.tabs && screen!=Routes.NOTE && screen!=Routes.MEETING_NOTE && screen!=Routes.MEETING_VIEW) AppTopBar(Routes.title(activity,screen),onBack={nav.popBackStack()},
                    backDescription=activity.getString(R.string.routes_back_to,Routes.backLabel(activity,nav.previousBackStackEntry?.destination?.route)))
            },
            bottomBar={ if(screen in Routes.withBottomBar && !(firstRunShown && screen==Routes.HOME))BottomBar(screen,studioState,::navigate,
                start=::startQuickTake,stop=studio::stop,cancel=studio::cancel,lock=studio::lock,pause=studio::pauseResume,lockByTap=studio::lockByTap,interacted=studio::interacted,dismissError=studio::dismissError)
            }
        ) { padding ->
            Box(
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(Modifier.widthIn(max = APP_MAX_CONTENT_WIDTH).fillMaxSize().testTag("app-content-frame")) {
                NavHost(nav,Routes.HOME,
                    enterTransition = { fadeIn(tween(180)) + slideInVertically(tween(180)) { motionDistance } },
                    exitTransition = { fadeOut(tween(120)) },
                    popEnterTransition = { fadeIn(tween(180)) },
                    popExitTransition = { fadeOut(tween(120)) + slideOutVertically(tween(120)) { motionDistance } },
                ) {
                    composable(Routes.MODELS_PATTERN,arguments=listOf(navArgument(Routes.LANGUAGE_ARG) {type=NavType.StringType;nullable=true;defaultValue=null})) {entry->
                        // The filter comes from a route argument that an outside intent can set, so only a known code counts.
                        ModelsScreenFor(activity,prefs,revision,entry.arguments?.getString(Routes.LANGUAGE_ARG)?.takeIf {it in TranscriptionLanguages.CODES},::navigate)
                    }
                    composable(Routes.SETTINGS) {SettingsScreen(activity,prefs,revision,::navigate)}
                    composable(Routes.SPEECH) {SpeechSettingsScreen(activity,prefs,revision,entries,::navigate)}
                    composable(Routes.POLISHING) {PolishingSettingsScreen(activity,prefs,revision,privateSession=studioState.gatesPrivate,navigate=::navigate)}
                    composable(Routes.WRITING) {WritingSettingsScreen(activity,prefs,revision)}
                    composable(Routes.TYPING) {TypingSettingsScreen(activity,prefs,revision,::navigate)}
                    composable(Routes.MORE) {MoreSettingsScreen(activity,prefs,revision,history,entries,::navigate)}
                    composable(Routes.ADVANCED) {AdvancedSettingsScreen(activity,prefs,revision,::navigate)}
                    composable(Routes.SETUP) {SetupScreen(activity,revision,{mic.launch(Manifest.permission.RECORD_AUDIO)},::navigate)}
                    composable(Routes.PROVIDERS) {ProvidersScreen(activity,prefs,revision,::navigate)}
                    composable(Routes.FLOW) {FlowScreen(activity,revision,entries,::navigate)}
                    composable(Routes.POLISH_FLOW) {PolishFlowScreen(activity,revision,entries,::navigate)}
                    composable(Routes.SPEAKER_FLOW) {SpeakerFlowScreen(activity,revision,::navigate)}
                    composable(Routes.SERVER) {ServerScreen(activity,revision,::navigate)}
                    composable(Routes.BACKUP) {
                        val backup=remember(activity,history) {ViewModelProvider(activity,BackupViewModel.Factory(activity,history))[BackupViewModel::class.java]}
                        BackupScreen(activity,backup)
                    }
                    composable(Routes.LICENCES) {LicencesScreen(activity)}
                    composable(Routes.MODEL_LICENCES) {ModelLicencesScreen(activity)}
                    composable(Routes.USAGE) {UsageScreen(activity)}
                    composable(Routes.SNIPPETS) {SnippetsScreen(activity)}
                    composable(Routes.MEETING) {MeetingScreen(activity,studio,{mic.launch(Manifest.permission.RECORD_AUDIO)},::navigate)}
                    composable(Routes.MEETING_VIEW,arguments=listOf(navArgument(Routes.NOTE_ARG) {type=NavType.StringType})) {entry->
                        // The screen draws its own top bar, so it gets the back action and its description the shell's bar would have had.
                        val backTo=remember(entry.id) {activity.getString(R.string.routes_back_to,Routes.backLabel(activity,nav.previousBackStackEntry?.destination?.route))}
                        MeetingViewScreen(activity,entry.arguments?.getString(Routes.NOTE_ARG).orEmpty(),onBack={nav.popBackStack()},backDescription=backTo,navigate=::navigate)
                    }
                    composable(Routes.STUDIO) {StudioScreen(activity,prefs,history,studio,micGranted(activity),{mic.launch(Manifest.permission.RECORD_AUDIO)},::navigate)}
                    composable(Routes.PERSONAL_VOICE) {PersonalVoiceScreen(activity)}
                    composable(Routes.HISTORY) {
                        val index=rememberNotesIndex(activity,history,studio)
                        HistoryScreen(activity,prefs,history,entries,score,historyLoading,historyError,::navigate,index=index,onRecord=::recordInPlace,unreadable=unreadableNotes)
                    }
                    for(noteRoute in listOf(Routes.NOTE,Routes.MEETING_NOTE)) composable(noteRoute,arguments=listOf(navArgument(Routes.NOTE_ARG) {type=NavType.StringType})) {entry->
                        val id=entry.arguments?.getString(Routes.NOTE_ARG).orEmpty()
                        // The id names a note or, for a take without words, its recording. One that is neither (deleted, cleared, never saved)
                        // falls back to Notes with a notice. Closing the detail (including after deleting from it) pops this entry; do not also report it as missing.
                        var closed by remember(id) {mutableStateOf(false)}
                        val pageRoute=if(noteRoute==Routes.MEETING_NOTE)Routes.meetingNote(id) else Routes.note(id)
                        val index=rememberNotesIndex(activity,history,studio)
                        val indexRows by index.rows.collectAsState()
                        // A page opened before the typing, left behind under Home for one, must not show the saved text in its place: it gives way to
                        // the page that holds the typing. It is closed first, so Back from there does not come here again.
                        LaunchedEffect(backEntry?.id,typedPages) {
                            if(closed || nav.currentBackStackEntry?.id!=entry.id)return@LaunchedEffect
                            val holders=typedPages.filter {it.substringAfter(' ') in listOf(Routes.note(id),Routes.meetingNote(id))}
                            if(holders.isEmpty() || holders.any {it.substringBefore(' ')==entry.id})return@LaunchedEffect
                            closed=true
                            nav.popBackStack()
                            openPage(pageRoute)
                        }
                        LaunchedEffect(id,historyLoading,entries,indexRows) {
                            if(closed || historyLoading) return@LaunchedEffect
                            // exists() reads the disk, so the check runs on the IO dispatcher.
                            val missing=withContext(Dispatchers.IO) {NoteRouteCheck.isMissing(id,entries,indexRows,{VoiceRecordingStore.get(activity).exists(it)}) {
                                // A stale index must not bounce a take that was just saved: build again, and say nothing while that cannot run.
                                if(studio.state.value.phase==StudioPhase.RECORDING) null
                                else index.freshRows()
                            }}
                            // Back on main explicitly: the IO check above must not leave these calls on its thread (they touch the UI and the nav state).
                            if(missing && !closed) withContext(Dispatchers.Main.immediate) {
                                closed=true
                                typed(entry.id,pageRoute,false)
                                activity.notice(activity.getString(R.string.notes_note_missing))
                                nav.popBackStack()
                                navigate(Routes.HISTORY)
                            }
                        }
                        NotePage(activity,history,entries,id,::navigate,{closed=true;typed(entry.id,pageRoute,false);nav.popBackStack()},controller=studio,index=index,openAsNote=noteRoute==Routes.MEETING_NOTE,
                            // A page that is closing still recomposes with its old text, so it no longer counts.
                            onUnsaved={if(!closed) {entry.savedStateHandle[NOTE_UNSAVED]=it;typed(entry.id,pageRoute,it)}})
                    }
                    composable(Routes.INSIGHTS) {InsightsScreen(activity,prefs,entries,revision,historyLoading,historyError,::navigate,onRecord=::recordInPlace,unreadable=unreadableNotes)}
                    composable(Routes.RECAP) {RecapScreen(activity,prefs,entries,historyLoading,historyError,revision=revision,loadedEpoch=entriesEpoch,unreadable=unreadableNotes)}
                    composable(Routes.HOME) {
                        if(firstRunShown)FirstRunFlow(activity,prefs,studio,studioState,{choice->
                            val route=FirstRun.choose(prefs,choice)
                            if(choice==FirstRunChoice.PHONE)firstRun=false else leftForRoute=true
                            navigate(route)
                        },{firstRun=false},viaProvider=viaProvider,onRestart={prefs.edit().remove(FirstRun.KEY).apply();leftForRoute=false}) else HomeScreen(activity,prefs,revision,score,studioState,historyError,entries,{mic.launch(Manifest.permission.RECORD_AUDIO)},::navigate,::openNote,::recordInPlace,unreadableNotes=unreadableNotes)}
                }
                }
            }
        }
        }
        QuickTakeGateDialog(quickGate) {studio.cancel();if(beginQuickTake())studio.lock()}
    }
}
