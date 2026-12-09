package com.unitrading.tradovate

import kotlin.test.*

class ContinuousDailyFingerprintTest {
    @Test fun actualUploadedMesDailyValuesIdentifyTheDecemberContract() {
        val continuous = DailyFingerprint(7_411_000_000, 1_349_429)
        val matches = matchingDailyFingerprints(continuous, mapOf(
            "MESZ6" to DailyFingerprint(7_411_000_000, 1_349_429),
            "MESH7" to DailyFingerprint(7_481_250_000, 5_509),
            "MESM7" to DailyFingerprint(7_566_000_000, 108),
        ))
        assertEquals(setOf("MESZ6"), matches)
    }

    @Test fun priceAndVolumeMustBothMatchAndTiesStayAmbiguous() {
        val reference = DailyFingerprint(550_000, 1_000)
        assertEquals(setOf("A", "B"), matchingDailyFingerprints(reference, mapOf(
            "A" to reference, "B" to reference, "C" to DailyFingerprint(550_000, 999))))
        assertEquals(emptySet(), matchingDailyFingerprints(reference, mapOf("A" to DailyFingerprint(550_025, 1_000))))
        assertFailsWith<IllegalArgumentException> { matchingDailyFingerprints(reference.copy(volume = 0), mapOf("A" to reference)) }
        assertFailsWith<IllegalArgumentException> { matchingDailyFingerprints(reference, emptyMap()) }
    }

    @Test fun incompleteCandidateDoesNotBlockACompleteMatch() {
        val reference = DailyFingerprint(3_810_400_000, 18_450)
        val candidates = mapOf("MGCZ6" to null, "MGCG7" to reference, "MGCJ7" to reference.copy(volume = 72))
        assertEquals(setOf("MGCG7"), matchingDailyFingerprints(reference, candidates))
        assertTrue(matchingDailyFingerprints(reference, candidates + ("MGCG7" to null)).isEmpty())
    }
}
