package de.fgna.library

import org.junit.Assert.*
import org.junit.Test

class ScanModelSelectionTest {
    @Test fun explicitImageAndTextUseTheExactLocalId() {
        val selection = ScanModelSelection("stable-id")
        val expected = ScanModelSelection.Route.Explicit("on-device", "stable-id")
        assertEquals(expected, selection.route(api = 6, image = true))
        assertEquals(expected, selection.route(api = 2, image = false))
    }

    @Test fun legacyDefaultWorksOnOldAndNewService() {
        for (api in listOf(0, 2, 6)) {
            val selection = ScanModelSelection()
            assertEquals(ScanModelSelection.Route.Legacy, selection.route(api, image = true))
            assertEquals(ScanModelSelection.Route.Legacy, selection.route(api, image = false))
            assertEquals(ScanModelSelection.Status.READY, selection.status(api, emptyList(), true))
        }
    }

    @Test fun oldApiNeverFallsBackForExplicitSelection() {
        val selection = ScanModelSelection("chosen")
        assertThrows(IllegalArgumentException::class.java) { selection.route(5, image = true) }
        assertThrows(IllegalArgumentException::class.java) { selection.route(1, image = false) }
        assertEquals(ScanModelSelection.Status.OLD_API, selection.status(5, listOf("chosen"), true))
    }

    @Test fun availabilityIsBasedOnStableIdNotDefaultOrName() {
        val selection = ScanModelSelection("chosen")
        assertEquals(ScanModelSelection.Status.READY, selection.status(6, listOf("chosen"), false))
        assertEquals(ScanModelSelection.Status.MODEL_REMOVED, selection.status(6, listOf("other"), true))
        assertEquals(ScanModelSelection.Status.MODEL_REMOVED, selection.status(6, emptyList(), false))
    }

    @Test fun defaultReadinessDistinguishesMissingModels() {
        val selection = ScanModelSelection()
        assertEquals(ScanModelSelection.Status.NO_MODELS, selection.status(6, emptyList(), false))
        assertEquals(ScanModelSelection.Status.DEFAULT_NOT_READY, selection.status(6, listOf("other"), false))
    }
}
