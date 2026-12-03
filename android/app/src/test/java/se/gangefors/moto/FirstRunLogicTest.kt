// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Stefan Gangefors

package se.gangefors.moto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import se.gangefors.moto.core.LatLon

class FirstRunLogicTest {
    @Test
    fun storedValuesAreReadDefensively() {
        assertEquals(FirstRunStored.LOCATION, firstRunStateOf("location"))
        assertEquals(FirstRunStored.REGION, firstRunStateOf("region"))
        assertEquals(FirstRunStored.LOOP, firstRunStateOf("loop"))
        assertEquals(FirstRunStored.DONE, firstRunStateOf("done"))
        for (bad in listOf(null, "", "Done", "DONE", " done", "done ", "2", "map", "location,region", "\u0000")) {
            assertNull("'$bad'", firstRunStateOf(bad))
        }
    }

    @Test
    fun everyStepHasItsStoredValue() {
        assertEquals(FirstRunStored.LOCATION, storedFor(FirstRunStep.LOCATION))
        assertEquals(FirstRunStored.REGION, storedFor(FirstRunStep.REGION))
        assertEquals(FirstRunStored.LOOP, storedFor(FirstRunStep.LOOP))
    }

    @Test
    fun doneShowsNothingWhateverElse() {
        for (region in listOf(false, true)) for (queue in listOf(false, true)) for (loc in listOf(false, true)) {
            assertEquals(FirstRunStart.Nothing, firstRunAtStart(FirstRunStored.DONE, region, queue, loc))
        }
    }

    @Test
    fun noStoredStateAndARegionOrQueueMarksDone() {
        for (loc in listOf(false, true)) {
            assertEquals(FirstRunStart.MarkDone, firstRunAtStart(null, true, false, loc))
            assertEquals(FirstRunStart.MarkDone, firstRunAtStart(null, false, true, loc))
            assertEquals(FirstRunStart.MarkDone, firstRunAtStart(null, true, true, loc))
        }
    }

    @Test
    fun aFreshInstallStartsAtLocationOrRegion() {
        assertEquals(FirstRunStart.Show(FirstRunStep.LOCATION), firstRunAtStart(null, false, false, false))
        assertEquals(FirstRunStart.Show(FirstRunStep.REGION), firstRunAtStart(null, false, false, true))
    }

    @Test
    fun storedStepsResume() {
        for (loc in listOf(false, true)) {
            assertEquals(
                FirstRunStart.Show(if (loc) FirstRunStep.REGION else FirstRunStep.LOCATION),
                firstRunAtStart(FirstRunStored.LOCATION, false, false, loc),
            )
            assertEquals(FirstRunStart.Show(FirstRunStep.REGION), firstRunAtStart(FirstRunStored.REGION, false, false, loc))
            assertEquals(FirstRunStart.Show(FirstRunStep.REGION), firstRunAtStart(FirstRunStored.LOOP, false, false, loc))
        }
    }

    @Test
    fun aRegionOrQueueAfterAStoredStepResumesAtTheLoop() {
        for (stored in listOf(FirstRunStored.LOCATION, FirstRunStored.REGION, FirstRunStored.LOOP)) {
            for (loc in listOf(false, true)) {
                assertEquals(FirstRunStart.Show(FirstRunStep.LOOP), firstRunAtStart(stored, true, false, loc))
                assertEquals(FirstRunStart.Show(FirstRunStep.LOOP), firstRunAtStart(stored, false, true, loc))
            }
        }
    }

    @Test
    fun stepsGoForwardAndBackAndStopAtTheEnds() {
        assertEquals(FirstRunStep.REGION, nextStep(FirstRunStep.LOCATION))
        assertEquals(FirstRunStep.LOOP, nextStep(FirstRunStep.REGION))
        assertNull(nextStep(FirstRunStep.LOOP))
        assertEquals(FirstRunStep.REGION, previousStep(FirstRunStep.LOOP))
        assertEquals(FirstRunStep.LOCATION, previousStep(FirstRunStep.REGION))
        assertNull(previousStep(FirstRunStep.LOCATION))
    }

    @Test
    fun locationAskCoversEveryCombination() {
        for (asked in listOf(false, true)) for (rationale in listOf(false, true)) {
            assertEquals(LocationAsk.GRANTED, locationAsk(true, asked, rationale))
        }
        assertEquals(LocationAsk.ASK, locationAsk(false, false, false))
        assertEquals(LocationAsk.ASK, locationAsk(false, false, true))
        assertEquals(LocationAsk.ASK, locationAsk(false, true, true))
        assertEquals(LocationAsk.BLOCKED, locationAsk(false, true, false))
    }

    private val sweden = OfferArea("sweden", "Sweden", 55.0, 10.9, 69.1, 24.2)
    private val denmark = OfferArea("denmark", "Denmark", 54.5, 8.0, 57.8, 15.3)
    private val norway = OfferArea("norway", "Norway", 57.9, 4.4, 71.2, 31.2)

    // Southern Sweden is in both boxes.
    private val overlap = LatLon(55.6, 13.0)

    @Test
    fun aPositionInOneBoxSuggestsThatOffer() {
        assertEquals("norway", suggestRegion(listOf(sweden, denmark, norway), LatLon(60.0, 10.0), listOf("SE")))
        assertEquals("denmark", suggestRegion(listOf(sweden, denmark, norway), LatLon(55.0, 9.0), emptyList()))
    }

    @Test
    fun edgesAreInclusive() {
        assertEquals("denmark", suggestRegion(listOf(denmark), LatLon(54.5, 8.0), emptyList()))
        assertEquals("denmark", suggestRegion(listOf(denmark), LatLon(57.8, 15.3), emptyList()))
        assertNull(suggestRegion(listOf(denmark), LatLon(57.8001, 15.3), emptyList()))
    }

    @Test
    fun overlappingBoxesGoByTheCountryCode() {
        val offers = listOf(denmark, sweden)
        assertEquals("sweden", suggestRegion(offers, overlap, listOf("SE")))
        assertEquals("denmark", suggestRegion(offers, overlap, listOf("DK")))
        // The first code that matches one of the candidates decides.
        assertEquals("sweden", suggestRegion(offers, overlap, listOf("FR", "SE", "DK")))
        assertEquals("denmark", suggestRegion(offers, overlap, listOf("de", "dk", "se")))
    }

    @Test
    fun overlappingBoxesWithNoMatchingCodeTakeTheFirstInManifestOrder() {
        assertEquals("denmark", suggestRegion(listOf(denmark, sweden), overlap, listOf("FR")))
        assertEquals("sweden", suggestRegion(listOf(sweden, denmark), overlap, emptyList()))
    }

    @Test
    fun aPositionInNoBoxFallsBackToTheCountryCode() {
        assertEquals("sweden", suggestRegion(listOf(denmark, sweden), LatLon(0.0, 0.0), listOf("SE")))
        assertNull(suggestRegion(listOf(denmark, sweden), LatLon(0.0, 0.0), listOf("FR")))
    }

    @Test
    fun noPositionUsesTheCountryCodes() {
        assertEquals("denmark", suggestRegion(listOf(sweden, denmark), null, listOf("DK", "SE")))
        assertEquals("sweden", suggestRegion(listOf(sweden, denmark), null, listOf("FR", "SE")))
        assertNull(suggestRegion(listOf(sweden, denmark), null, emptyList()))
    }

    @Test
    fun aCountryWithNoOfferSuggestsNothing() {
        assertNull(suggestRegion(listOf(sweden, denmark), null, listOf("JP")))
    }

    @Test
    fun aCodeMatchesTheOffersNameOrIdIgnoringCase() {
        assertEquals("x1", suggestRegion(listOf(OfferArea("x1", "SWEDEN", 0.0, 0.0, 1.0, 1.0)), null, listOf("se")))
        assertEquals("sweden", suggestRegion(listOf(OfferArea("sweden", "Region one", 0.0, 0.0, 1.0, 1.0)), null, listOf("SE")))
    }

    @Test
    fun aMalformedCodeIsSkipped() {
        val offers = listOf(sweden, denmark)
        for (bad in listOf("", " ", "1", "S", "SEE", "S€", "\u0000", "toolongcode", "--")) {
            assertNull("'$bad'", suggestRegion(offers, null, listOf(bad)))
            assertEquals("sweden", suggestRegion(offers, null, listOf(bad, "SE")))
        }
    }

    @Test
    fun noOffersSuggestNothing() {
        assertNull(suggestRegion(emptyList(), overlap, listOf("SE")))
        assertNull(suggestRegion(emptyList(), null, emptyList()))
    }

    @Test
    fun theFirstLoopStateFollowsTheNetworkAndTheQueue() {
        for (active in listOf(false, true)) for (failed in listOf(false, true)) {
            assertEquals(FirstLoopState.READY, firstLoopState(true, active, failed))
        }
        assertEquals(FirstLoopState.FAILED, firstLoopState(false, true, true))
        assertEquals(FirstLoopState.FAILED, firstLoopState(false, false, true))
        assertEquals(FirstLoopState.DOWNLOADING, firstLoopState(false, true, false))
        assertEquals(FirstLoopState.NO_REGION, firstLoopState(false, false, false))
    }

    @Test
    fun theFirstLoopStartsFromTheRiderOnlyWithPermissionAndAPosition() {
        assertEquals(FirstLoopStart.FROM_RIDER, firstLoopStart(true, true))
        assertEquals(FirstLoopStart.PICK_ON_MAP, firstLoopStart(true, false))
        assertEquals(FirstLoopStart.PICK_ON_MAP, firstLoopStart(false, true))
        assertEquals(FirstLoopStart.PICK_ON_MAP, firstLoopStart(false, false))
    }
}
