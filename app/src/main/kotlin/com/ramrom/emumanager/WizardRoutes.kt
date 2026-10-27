package com.ramrom.emumanager

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import com.ramrom.emumanager.access.AccessMode
import com.ramrom.emumanager.access.AppOpMode
import com.ramrom.emumanager.run.StepChip
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.ramrom.emumanager.engine.Executor
import com.ramrom.emumanager.engine.StepStatus
import com.ramrom.emumanager.engine.StepType
import com.ramrom.emumanager.engine.run.RunState
import com.ramrom.emumanager.engine.run.StepRunStatus
import com.ramrom.emumanager.nav.Navigator
import com.ramrom.emumanager.nav.Route
import com.ramrom.emumanager.run.ActiveRun
import com.ramrom.emumanager.run.GuidedAction
import com.ramrom.emumanager.run.StepText
import com.ramrom.emumanager.screens.GuidedStepScreen
import com.ramrom.emumanager.screens.WizardRow
import com.ramrom.emumanager.screens.WizardScreen
import com.ramrom.emumanager.ui.handheld.Badge
import com.ramrom.emumanager.ui.handheld.HandheldState
import com.ramrom.emumanager.ui.handheld.HandheldTile
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** S12 bound to the live run. */
@Composable
fun WizardRoute(run: ActiveRun, nav: Navigator, onFinished: (complete: Boolean) -> Unit) {
    val state by run.runner.state.collectAsState()
    val scope = rememberCoroutineScope()
    // Re-score the device a moment after each finished step, so the percentage climbs during setup.
    val health = (androidx.compose.ui.platform.LocalContext.current.applicationContext as EmuApplication).health
    val report by health.report.collectAsState()
    val from = remember { health.lastSeenPercent }
    androidx.compose.runtime.LaunchedEffect(state.doneCount) { kotlinx.coroutines.delay(1500); runCatching { health.check() } }
    val titles = remember(run) { run.plan.steps.associate { it.id to StepText.copy(it, run.bundle).title } }
    val rows = run.plan.steps.mapNotNull { s ->
        val p = state.stepProgress[s.id] ?: return@mapNotNull null
        WizardRow(s.id, titles.getValue(s.id), p.status, s.executor == Executor.Guided, (p.status as? StepRunStatus.Blocked)?.by?.let(titles::get))
    }
    // Back from another app: anything the user did there (granted, installed) shows up as done.
    LifecycleResumeEffect(run) {
        scope.launch {
            run.plan.steps.filter { s -> state.stepProgress[s.id]?.status is StepRunStatus.NeedsYou && StepText.copy(s, run.bundle).verifiable }
                .forEach { run.runner.recheck(it.id) }
        }
        onPauseOrDispose { }
    }
    WizardScreen(
        state, rows, handheldFor(run, state),
        percent = report?.score?.percent, fromPercent = from,
        onOpenStep = { nav.push(Route.Guided(it)) },
        onRetry = { scope.launch { run.runner.retryStep(it) } },
        onSkip = { scope.launch { run.runner.skipStepForNow(it) } },
        onPause = { scope.launch { run.runner.pause() } },
        onResume = { scope.launch { run.runner.resume() } },
        onFinished = { onFinished(state.isComplete) },
    )
}

/** S13 for one step; moves on to the next thing for the user once this one is done or skipped. */
@Composable
fun GuidedRoute(run: ActiveRun, stepId: String, nav: Navigator) {
    val context = LocalContext.current
    val state by run.runner.state.collectAsState()
    val scope = rememberCoroutineScope()
    val step = run.plan.steps.firstOrNull { it.id == stepId } ?: run { LaunchedEffect(Unit) { nav.pop() }; return }
    val copy = remember(step) { StepText.copy(step, run.bundle) }
    val status = state.stepProgress[stepId]?.status ?: StepRunStatus.Pending
    // Set when we send the user elsewhere; on return we look again.
    var away by remember(stepId) { mutableStateOf(false) }
    var returned by remember(stepId) { mutableStateOf(false) }

    val advance = {
        val next = state.stepProgress.values.firstOrNull { it.stepId != stepId && it.status is StepRunStatus.NeedsYou }?.stepId
        if (next != null) nav.replace(Route.Guided(next)) else nav.pop()
    }
    LaunchedEffect(status.isSatisfied) { if (status.isSatisfied) { delay(1000); advance() } }
    // Overlay permission can change while we're away; read it again on every return.
    var canOverlay by remember { mutableStateOf(StepChip.canOverlay(context)) }
    LifecycleResumeEffect(stepId) {
        StepChip.hide(context)
        canOverlay = StepChip.canOverlay(context)
        if (away) {
            away = false; returned = true
            scope.launch {
                // Our own file access came back granted: do the step now rather than asking again.
                if (copy.action == GuidedAction.OwnAllFiles && Environment.isExternalStorageManager()) run.runner.runNow(stepId)
                else run.runner.recheck(stepId)
            }
        } else if (copy.verifiable && status is StepRunStatus.NeedsYou) {
            // Done some other way (installed from a file manager, say): notice that too, quietly.
            scope.launch { run.runner.recheck(stepId) }
        }
        onPauseOrDispose { }
    }

    val pkg = copy.appId?.let(run.executor::launchPackageOf)
    val elevated = (context.applicationContext as EmuApplication).access.mode.collectAsState().value == AccessMode.Elevated
    val goAway = { intent: Intent? ->
        scope.launch {
            // Elevated mode can allow the chip itself; limited mode falls back to a notification.
            val access = (context.applicationContext as EmuApplication).access
            if (!StepChip.canOverlay(context) && access.mode.value == AccessMode.Elevated) {
                val me = context.packageName
                access.access.setAppOp(me, context.packageManager.getApplicationInfo(me, 0).uid, "SYSTEM_ALERT_WINDOW", AppOpMode.ALLOW)
            }
            // Their own task, so "Back to setup" can bring ours forward over it.
            if (intent != null && context.tryStart(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                away = true
                // Our own settings pages need no chip: the user is one toggle from coming back.
                if (copy.action != GuidedAction.OwnAllFiles) StepChip.show(context, copy.title, copy.value, copy.valueLabel, autoReturn = copy.verifiable)
                // A controller can't reach the chip: for a step we can check, watch for it and come back by ourselves.
                if (copy.verifiable) scope.launch {
                    repeat(300) {
                        delay(2000)
                        if (!away) return@launch
                        if (runCatching { run.executor.verify(step) }.getOrDefault(false)) { StepChip.back(context); return@launch }
                    }
                }
            } else run.runner.recheck(stepId)
        }
        Unit
    }
    val guided = run.plan.steps.filter { it.executor == Executor.Guided && it.status == StepStatus.Pending }
    // This step's place among the user's: the ones settled before it, plus one.
    val position = (guided.count { it.id != stepId && state.stepProgress[it.id]?.status?.let { s -> s.isSatisfied || s == StepRunStatus.Skipped } == true } + 1) to guided.size

    // A folder pick that didn't take: say where the app was pointed instead.
    val pickedInstead by androidx.compose.runtime.produceState<String?>(null, status, returned) {
        value = if (step.type == com.ramrom.emumanager.engine.StepType.GuidedFolderPick && returned && status is StepRunStatus.NeedsYou)
            run.executor.pickedInstead(step.subject) else null
    }
    GuidedStepScreen(
        copy, status, position, handheldFor(run, state), returned, pickedInstead = pickedInstead,
        onAction = {
            when (copy.action) {
                GuidedAction.RunNow -> scope.launch { run.runner.runNow(stepId) }
                GuidedAction.OpenApp -> goAway(pkg?.let { context.packageManager.getLaunchIntentForPackage(it) })
                GuidedAction.OpenPage -> goAway(copy.url?.let { Intent(Intent.ACTION_VIEW, Uri.parse(it)) })
                GuidedAction.AppSettings -> goAway(pkg?.let { Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$it")) })
                GuidedAction.AllFilesSettings -> goAway(pkg?.let { Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$it")) })
                GuidedAction.OwnAllFiles ->
                    if (Environment.isExternalStorageManager()) scope.launch { run.runner.runNow(stepId) }
                    else goAway(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")))
                GuidedAction.None -> scope.launch { run.runner.recheck(stepId) }
            }
        },
        onDidIt = { if (status.isSatisfied) advance() else scope.launch { run.runner.markGuidedDone(stepId) } },
        onSkip = { scope.launch { run.runner.skipStepForNow(stepId) }; advance() },
        // Elevated mode allows the chip itself on the way out (goAway), so there's nothing to ask.
        onAllowOverlay = if (canOverlay || elevated || copy.action == GuidedAction.None || copy.action == GuidedAction.RunNow) null
            else ({ context.tryStart(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) }),
    )
}

private fun Context.tryStart(intent: Intent): Boolean = try { startActivity(intent); true } catch (_: ActivityNotFoundException) { false }

/** The handheld narrates installs: tiles fly in as apps land, ghosts wait for the rest. */
private fun handheldFor(run: ActiveRun, state: RunState): HandheldState {
    val appSteps = run.plan.steps.filter { it.type == StepType.InstallApp || it.type == StepType.GuidedObtainApp }
    val here = appSteps.filter { state.stepProgress[it.id]?.status?.isSatisfied == true }
    val names = (run.bundle.emulators.associate { it.id to it.name } + run.bundle.frontends.associate { it.id to StepText.frontendName(it) })
    val tiles = here.mapIndexed { i, s -> HandheldTile(s.subject, tileLabel(names[s.subject] ?: s.subject), Detection.tileColor(i)) }
    val failedApps = appSteps.filter { state.stepProgress[it.id]?.status is StepRunStatus.Failed }.map { it.subject }
    return HandheldState(
        awake = true, tiles = tiles, ghosts = appSteps.size - here.size,
        badges = failedApps.associateWith { Badge.Missing },
        celebrate = if (state.isComplete) 1 else 0,
    )
}

private fun tileLabel(name: String) = name.filter { it.isLetterOrDigit() }.take(2).replaceFirstChar { it.uppercase() }
