// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Stefan Gangefors

package se.gangefors.moto

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.ZoneId
import se.gangefors.moto.core.LatLon
import se.gangefors.moto.core.RegionOffer

/** What is stored when the steps are over. */
internal fun MapScreenScope.finishFirstRun() {
    with(state) {
        if (!firstRunFromHelp) FirstRunPrefs.store(context, FirstRunStored.DONE)
        firstRun = null
        firstRunFromHelp = false
    }
}

/** Shows [step]; the step is stored unless the steps were opened from Help. */
internal fun MapScreenScope.showFirstRunStep(step: FirstRunStep) {
    with(state) {
        firstRun = step
        if (!firstRunFromHelp) FirstRunPrefs.store(context, storedFor(step))
    }
}

/** Help's "Show the first steps again": step 1, with nothing stored. */
internal fun MapScreenScope.openFirstRunFromHelp() {
    with(state) {
        firstRunFromHelp = true
        firstRun = FirstRunStep.LOCATION
    }
}

/**
 * Plan your first loop: the steps end, then loops from the rider's position
 * (the newest fix or the phone's last known one), or, with none, the map
 * fits the region and the rider is asked to pick a start.
 */
internal fun MapScreenScope.planFirstLoop() {
    with(state) {
        val here = quietRiderStart()
        // The steps have covered how to start a loop: no map hint over this notice.
        mapHintHandled = true
        finishFirstRun()
        if (firstLoopStart(hasLocation, here != null) == FirstLoopStart.FROM_RIDER && here != null) {
            startLoop(here)
        } else {
            val engine = (region as? RegionState.Ready)?.engine
            val corners = engine?.let { e -> runCatching { e.regionInfos() }.getOrDefault(emptyList()) }
                .orEmpty()
                .flatMap { listOf(it.southWest, it.northEast) }
            if (corners.isNotEmpty()) showOnMap(listOf(corners), always = true)
            notify(resources.getString(R.string.first_run_loop_pick), long = true)
        }
    }
}

/** The first steps, over the data pages (shown from [MapScreenState.firstRun]). */
@Composable
internal fun MapScreenScope.FirstRunHost() {
    with(state) {
        val step = firstRun ?: return
        FirstRunPage(
            step = step,
            hasLocation = hasLocation,
            regionReady = region is RegionState.Ready,
            regionLoading = region is RegionState.Loading,
            onLocationChanged = { hasLocation = hasLocationPermission(context) },
            onStep = { showFirstRunStep(it) },
            onBack = { previousStep(step)?.let { showFirstRunStep(it) } ?: finishFirstRun() },
            onFinish = { finishFirstRun() },
            onPlan = { planFirstLoop() },
        )
    }
}

/**
 * The three first steps as a full-screen page over the map: a step's
 * counter, icon, title and text scroll; its buttons stay at the bottom,
 * wrapping when there is no room. Back goes to the step before; the
 * region download goes through the same queue as the Map region page.
 */
@Composable
internal fun FirstRunPage(
    step: FirstRunStep,
    hasLocation: Boolean,
    regionReady: Boolean,
    regionLoading: Boolean,
    onLocationChanged: () -> Unit,
    onStep: (FirstRunStep) -> Unit,
    onBack: () -> Unit,
    onFinish: () -> Unit,
    onPlan: () -> Unit,
) {
    val download by Regions.download.collectAsState()
    // The offers from the last lookup, kept while one of them downloads.
    var offers by remember { mutableStateOf<List<RegionOffer>?>(null) }
    LaunchedEffect(download) {
        when (val d = download) {
            is DownloadState.Offers -> offers = d.offers
            is DownloadState.Failed -> if (d.offers.isNotEmpty()) offers = d.offers
            else -> {}
        }
    }
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.safeDrawingPadding()) {
                // The notification ask and the mobile-data question, as on the Map region page.
                RegionDownloadPrompts(offers)
                when (step) {
                    FirstRunStep.LOCATION -> LocationStep(
                        hasLocation = hasLocation,
                        onLocationChanged = onLocationChanged,
                        onNext = { onStep(FirstRunStep.REGION) },
                    )
                    FirstRunStep.REGION -> RegionStep(
                        hasLocation = hasLocation,
                        offers = offers,
                        onNext = { onStep(FirstRunStep.LOOP) },
                    )
                    FirstRunStep.LOOP -> LoopStep(
                        offers = offers,
                        regionReady = regionReady,
                        regionLoading = regionLoading,
                        onFinish = onFinish,
                        onPlan = onPlan,
                    )
                }
            }
        }
    }
}

/**
 * A step's page: [scroll body][body] with the counter, icon [icon], title
 * and [text], and the [buttons] below it. The secondary button goes at the
 * start and the primary at the end; with only a primary one, it still
 * sits at the end.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.StepPage(
    step: FirstRunStep,
    icon: Int,
    title: Int,
    text: Int?,
    buttons: @Composable () -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    Column(
        Modifier
            .weight(1f)
            .fillMaxWidth()
            .scrollHints(scroll)
            .verticalScroll(scroll)
            .padding(start = 24.dp, end = 24.dp, top = 16.dp),
    ) {
        Text(
            stringResource(R.string.first_run_step, step.ordinal + 1, FirstRunStep.entries.size),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 24.dp).size(48.dp),
        )
        Text(
            stringResource(title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(top = 16.dp).semantics { heading() },
        )
        if (text != null) {
            Text(stringResource(text), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 12.dp))
        }
        Column(Modifier.padding(top = 16.dp, bottom = 24.dp), content = body)
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) { buttons() }
}

/** A line of text with a small icon before it ("Location is on."). */
@Composable
private fun Note(icon: Int, text: String, error: Boolean = false) {
    Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Step 1: why location, then Android's prompt (or, when blocked, the settings). */
@Composable
private fun ColumnScope.LocationStep(hasLocation: Boolean, onLocationChanged: () -> Unit, onNext: () -> Unit) {
    val context = LocalContext.current
    // Looked at again whenever the app comes back to the front (the settings).
    var resumes by remember { mutableIntStateOf(0) }
    var asked by remember { mutableStateOf(FirstRunPrefs.locationAsked(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onLocationChanged()
                resumes++
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onLocationChanged()
        val granted = hasLocationPermission(context)
        val rationale = context.findActivity()?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.ACCESS_FINE_LOCATION)
        } ?: false
        // Any answer moves on, except an instant refusal (denied for good):
        // the step stays and explains it.
        if (granted || rationale) onNext() else resumes++
    }
    val ask = remember(hasLocation, asked, resumes) {
        val rationale = context.findActivity()?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.ACCESS_FINE_LOCATION)
        } ?: false
        locationAsk(hasLocation, asked, rationale)
    }
    StepPage(
        step = FirstRunStep.LOCATION,
        icon = R.drawable.ic_my_location,
        title = R.string.first_run_location_title,
        text = R.string.first_run_location_text,
        buttons = {
            when (ask) {
                LocationAsk.GRANTED -> {
                    Spacer(Modifier.width(0.dp))
                    Button(onClick = onNext) { OneLine(stringResource(R.string.first_run_next)) }
                }
                LocationAsk.ASK -> {
                    TextButton(onClick = onNext) { OneLine(stringResource(R.string.first_run_not_now)) }
                    Button(
                        onClick = {
                            FirstRunPrefs.markLocationAsked(context)
                            asked = true
                            launcher.launch(
                                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                            )
                        },
                    ) { OneLine(stringResource(R.string.first_run_location_allow)) }
                }
                LocationAsk.BLOCKED -> {
                    TextButton(onClick = onNext) { OneLine(stringResource(R.string.first_run_not_now)) }
                    Button(
                        onClick = {
                            val details = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            )
                            try {
                                context.startActivity(details)
                            } catch (_: ActivityNotFoundException) {
                                // No settings app to open: the rider carries on with Not now.
                            }
                        },
                    ) { OneLine(stringResource(R.string.first_run_open_settings)) }
                }
            }
        },
    ) {
        when (ask) {
            LocationAsk.GRANTED -> Note(R.drawable.ic_check, stringResource(R.string.first_run_location_on))
            LocationAsk.BLOCKED -> Note(R.drawable.ic_info, stringResource(R.string.first_run_location_blocked))
            LocationAsk.ASK -> Unit
        }
    }
}

/** One region's row, with the download state the Map region page shows. */
@Composable
private fun FirstRunOfferRow(offer: RegionOffer, download: DownloadState) {
    val zone = remember { ZoneId.systemDefault() }
    val active by Regions.active.collectAsState()
    val queue by Regions.queue.collectAsState()
    val installing by Regions.installing.collectAsState()
    val running by Regions.running.collectAsState()
    val policy by Regions.policy.collectAsState()
    val network by Regions.network.collectAsState()
    OfferRow(
        offer,
        active.installed,
        zone,
        phase = rowPhase(offer.id, queue, running, policy, network, installing),
        download = download,
        canAsk = mobileDataAsk(policy, network) != null,
        busy = active.state is RegionState.Loading,
    )
}

/** The countries the phone is set to, in order. */
@Composable
private fun phoneCountries(): List<String> {
    val locales = LocalConfiguration.current.locales
    return remember(locales) { (0 until locales.size()).map { locales[it].country }.filter { it.isNotEmpty() } }
}

private fun RegionOffer.area() = OfferArea(id, name, southWest.lat, southWest.lon, northEast.lat, northEast.lon)

/** Step 2: the regions on offer, the rider's country first, one tap to download. */
@Composable
private fun ColumnScope.RegionStep(hasLocation: Boolean, offers: List<RegionOffer>?, onNext: () -> Unit) {
    val context = LocalContext.current
    val download by Regions.download.collectAsState()
    val queue by Regions.queue.collectAsState()
    val network by Regions.network.collectAsState()
    val mobileData by Regions.mobileData.collectAsState()
    val d = download
    val failedWithoutOffers = d is DownloadState.Failed && d.offers.isEmpty() && offers == null

    // The list is looked up on entry, and again by itself when the phone connects.
    LaunchedEffect(Unit) {
        if (download is DownloadState.Idle || failedWithoutOffers) Regions.check(context)
    }
    LaunchedEffect(network.connected) {
        if (network.connected && failedWithoutOffers) Regions.check(context)
    }
    // Download queues the region (the row's own button): on to the loop.
    var wasQueued by remember { mutableStateOf(queue.active) }
    LaunchedEffect(queue.active) {
        if (queue.active && !wasQueued) onNext()
        wasQueued = queue.active
    }

    val shown = (d as? DownloadState.Offers)?.offers ?: offers ?: when (d) {
        is DownloadState.Downloading -> listOf(d.offer)
        is DownloadState.Installing -> listOf(d.offer)
        else -> null
    }
    val position = remember(hasLocation) {
        if (hasLocation) lastKnownPosition(context)?.let { LatLon(it.latitude, it.longitude) } else null
    }
    val countries = phoneCountries()
    val suggestedId = remember(shown, position, countries) {
        shown?.let { suggestRegion(it.map(RegionOffer::area), position, countries) }
    }
    var othersOpen by remember { mutableStateOf(false) }

    val OfferLine: @Composable (RegionOffer) -> Unit = { FirstRunOfferRow(it, d) }

    StepPage(
        step = FirstRunStep.REGION,
        icon = R.drawable.ic_map,
        title = R.string.first_run_region_title,
        text = R.string.first_run_region_text,
        buttons = {
            TextButton(onClick = onNext) { OneLine(stringResource(R.string.first_run_skip)) }
            if (failedWithoutOffers) {
                Button(onClick = { Regions.check(context) }) { OneLine(stringResource(R.string.region_retry)) }
            }
        },
    ) {
        when {
            failedWithoutOffers -> Text(stringResource(R.string.first_run_region_offline), style = MaterialTheme.typography.bodyLarge)
            shown != null && shown.isEmpty() -> Text(stringResource(R.string.region_no_offers), style = MaterialTheme.typography.bodyLarge)
            shown != null -> {
                val suggested = shown.firstOrNull { it.id == suggestedId }
                if (suggested != null) {
                    Text(
                        stringResource(R.string.first_run_region_suggested),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                    OfferLine(suggested)
                    val others = shown.filter { it.id != suggested.id }
                    if (others.isNotEmpty()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { othersOpen = !othersOpen },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                stringResource(R.string.first_run_region_others),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Icon(
                                painterResource(if (othersOpen) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (othersOpen) others.forEach { OfferLine(it) }
                    }
                } else {
                    Text(stringResource(R.string.first_run_region_none_here), style = MaterialTheme.typography.bodyLarge)
                    shown.forEach { OfferLine(it) }
                }
                MobileDataRow(mobileData) { Regions.setMobileData(context, it) }
            }
            else -> Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                Text(stringResource(R.string.region_checking), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** Step 3: Plan your first loop once the region is installed; tips while it downloads. */
@Composable
private fun ColumnScope.LoopStep(
    offers: List<RegionOffer>?,
    regionReady: Boolean,
    regionLoading: Boolean,
    onFinish: () -> Unit,
    onPlan: () -> Unit,
) {
    val context = LocalContext.current
    val download by Regions.download.collectAsState()
    val queue by Regions.queue.collectAsState()
    val installing by Regions.installing.collectAsState()
    // After a restart nothing has looked the offers up: do it for the queued region's row.
    LaunchedEffect(Unit) {
        if (offers == null && queue.active && download is DownloadState.Idle) Regions.check(context)
    }
    // Between the install and the opened network the region is loading.
    val state = firstLoopState(regionReady, queue.active || installing != null || regionLoading, queue.failed != null)
    StepPage(
        step = FirstRunStep.LOOP,
        icon = R.drawable.ic_loop,
        title = R.string.first_run_loop_title,
        text = null,
        buttons = {
            when (state) {
                FirstLoopState.READY -> {
                    Spacer(Modifier.width(0.dp))
                    Button(onClick = onPlan) { OneLine(stringResource(R.string.first_run_loop_go)) }
                }
                FirstLoopState.DOWNLOADING -> TextButton(onClick = onFinish) { OneLine(stringResource(R.string.first_run_skip)) }
                FirstLoopState.FAILED -> {
                    TextButton(onClick = onFinish) { OneLine(stringResource(R.string.first_run_skip)) }
                    Button(onClick = { Regions.retry(context) }) { OneLine(stringResource(R.string.region_retry)) }
                }
                FirstLoopState.NO_REGION -> {
                    Spacer(Modifier.width(0.dp))
                    Button(onClick = onFinish) { OneLine(stringResource(R.string.first_run_done)) }
                }
            }
        },
    ) {
        when (state) {
            FirstLoopState.READY -> Note(R.drawable.ic_check, stringResource(R.string.first_run_loop_ready))
            FirstLoopState.NO_REGION -> Text(stringResource(R.string.first_run_loop_no_region), style = MaterialTheme.typography.bodyLarge)
            FirstLoopState.FAILED -> Text(
                stringResource(R.string.region_failed_download, queue.failed.orEmpty()),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.error,
            )
            FirstLoopState.DOWNLOADING -> {
                // The region being installed, else the queue's first.
                val id = installing ?: queue.ids.firstOrNull()
                val offer = offers?.firstOrNull { it.id == id }
                    ?: (download as? DownloadState.Downloading)?.offer?.takeIf { it.id == id }
                    ?: (download as? DownloadState.Installing)?.offer?.takeIf { it.id == id }
                if (offer != null) {
                    FirstRunOfferRow(offer, download)
                }
                Text(
                    stringResource(R.string.first_run_loop_downloading),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                )
            }
        }
        Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Tip(R.drawable.ic_add_road, R.string.first_run_tip_favourites)
            Tip(R.drawable.ic_curvy, R.string.first_run_tip_curvy)
            Tip(R.drawable.ic_share, R.string.first_run_tip_gpx)
        }
    }
}

@Composable
private fun Tip(icon: Int, text: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
