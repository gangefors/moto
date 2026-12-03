// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Stefan Gangefors

package se.gangefors.moto

import java.util.IllformedLocaleException
import java.util.Locale

/** The three first steps: location, a map region, a first loop. */
enum class FirstRunStep { LOCATION, REGION, LOOP }

/** What is stored about the first steps: the step to resume at, or done. */
enum class FirstRunStored(val key: String) {
    LOCATION("location"),
    REGION("region"),
    LOOP("loop"),
    DONE("done"),
}

/** The stored value for being at [step]. */
fun storedFor(step: FirstRunStep): FirstRunStored = when (step) {
    FirstRunStep.LOCATION -> FirstRunStored.LOCATION
    FirstRunStep.REGION -> FirstRunStored.REGION
    FirstRunStep.LOOP -> FirstRunStored.LOOP
}

/** A stored value read back as untrusted: anything but a known key (or a
 * value of another type, which the caller reads as null) is absent. */
fun firstRunStateOf(stored: String?): FirstRunStored? = FirstRunStored.entries.firstOrNull { it.key == stored }

/** What to do at app start. */
sealed interface FirstRunStart {
    data object Nothing : FirstRunStart
    /** Store done and show nothing: a rider who already has a map region. */
    data object MarkDone : FirstRunStart
    data class Show(val step: FirstRunStep) : FirstRunStart
}

/**
 * The first steps at app start. Done shows nothing. Nothing stored and a
 * region on the phone (on or off) or a download queued: an existing rider,
 * who sees nothing and is stored as done. Otherwise the steps resume where
 * the rider was: at the loop once a region is on the phone or queued, at
 * the region when that step or the next was reached or location is
 * granted, else at location.
 */
fun firstRunAtStart(
    stored: FirstRunStored?,
    regionsOnPhone: Boolean,
    queueActive: Boolean,
    hasLocation: Boolean,
): FirstRunStart {
    if (stored == FirstRunStored.DONE) return FirstRunStart.Nothing
    val haveRegion = regionsOnPhone || queueActive
    if (stored == null && haveRegion) return FirstRunStart.MarkDone
    val step = when {
        haveRegion -> FirstRunStep.LOOP
        stored == FirstRunStored.REGION || stored == FirstRunStored.LOOP || hasLocation -> FirstRunStep.REGION
        else -> FirstRunStep.LOCATION
    }
    return FirstRunStart.Show(step)
}

fun nextStep(step: FirstRunStep): FirstRunStep? = FirstRunStep.entries.getOrNull(step.ordinal + 1)

fun previousStep(step: FirstRunStep): FirstRunStep? = FirstRunStep.entries.getOrNull(step.ordinal - 1)

/** What step 1 offers for location. */
enum class LocationAsk { GRANTED, ASK, BLOCKED }

/**
 * Granted: nothing to ask. Asked before and Android no longer explains
 * ([showRationale] false): permanently denied, only the settings can
 * change it. Otherwise Android's prompt can be launched.
 */
fun locationAsk(granted: Boolean, askedBefore: Boolean, showRationale: Boolean): LocationAsk = when {
    granted -> LocationAsk.GRANTED
    askedBefore && !showRationale -> LocationAsk.BLOCKED
    else -> LocationAsk.ASK
}

/** A region on offer with the box it covers, from the manifest. */
data class OfferArea(
    val id: String,
    val name: String,
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
)

private fun OfferArea.contains(p: se.gangefors.moto.core.LatLon): Boolean =
    p.lat in south..north && p.lon in west..east

/** The English country name of an ISO region code, or null for a code that
 * is malformed. Never asks the network or a geocoder. */
private fun countryName(code: String): String? = try {
    Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.ENGLISH).takeIf { it.isNotBlank() }
} catch (_: IllformedLocaleException) {
    null
}

private fun OfferArea.matches(code: String): Boolean {
    val country = countryName(code) ?: return false
    return country.equals(name, ignoreCase = true) || country.equals(id, ignoreCase = true)
}

/**
 * The offer to suggest, as its id, or null. With a [position], the offers
 * whose box holds it (edges included): one is it; several (boxes overlap)
 * the one that matches the first matching phone country code, else the
 * first in manifest order; none go on to the country codes. The first
 * phone country code that matches an offer is next; otherwise none. A code
 * matches an offer when its English country name equals the offer's name
 * or id, ignoring case; a malformed code is skipped.
 */
fun suggestRegion(
    offers: List<OfferArea>,
    position: se.gangefors.moto.core.LatLon?,
    countries: List<String>,
): String? {
    if (position != null) {
        val here = offers.filter { it.contains(position) }
        if (here.size == 1) return here.first().id
        if (here.size > 1) {
            for (code in countries) here.firstOrNull { it.matches(code) }?.let { return it.id }
            return here.first().id
        }
    }
    for (code in countries) offers.firstOrNull { it.matches(code) }?.let { return it.id }
    return null
}

/** What step 3 shows. */
enum class FirstLoopState { NO_REGION, DOWNLOADING, FAILED, READY }

/**
 * A ready network is [READY][FirstLoopState.READY]; a queue with a failure
 * [FAILED][FirstLoopState.FAILED]; a region queued or installing
 * [DOWNLOADING][FirstLoopState.DOWNLOADING]; else no region.
 */
fun firstLoopState(regionReady: Boolean, queueActive: Boolean, queueFailed: Boolean): FirstLoopState = when {
    regionReady -> FirstLoopState.READY
    queueFailed -> FirstLoopState.FAILED
    queueActive -> FirstLoopState.DOWNLOADING
    else -> FirstLoopState.NO_REGION
}

/** Where Plan your first loop starts from. */
enum class FirstLoopStart { FROM_RIDER, PICK_ON_MAP }

/** From the rider when they allowed location and a position is known
 * ([hasFix]: a fix or the phone's last known one); else they pick. */
fun firstLoopStart(hasLocation: Boolean, hasFix: Boolean): FirstLoopStart =
    if (hasLocation && hasFix) FirstLoopStart.FROM_RIDER else FirstLoopStart.PICK_ON_MAP
