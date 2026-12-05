package bnbemu.netty

import bnbemu.server.KartRaceProgress
import bnbemu.server.KartRaceRule
import bnbemu.server.KartRaceRules
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class KartRaceTest {
    @Test fun usesAllEighteenInstalledMapsOriginalFourCheckpointThreeLapRules() {
        for (index in 0..17) assertEquals(KartRaceRule(4,3), KartRaceRules.forMap("Kart"+index.toString().padStart(2,'0')))
        assertNull(KartRaceRules.forMap("Village10"))
    }
    @Test fun finishesOnlyAfterAllCheckpointsInThreeFullLaps() {
        val race = KartRaceProgress(); val rule = KartRaceRule(4,3)
        for (score in 1..11) assertEquals(false, race.advance(0, score / 4, score % 4 + 1, rule))
        assertNull(race.advance(0, 3, 1, rule), "The final report must use the finish marker")
        assertEquals(true, race.advance(0, 3, 0, rule))
        assertNull(race.advance(0, 3, 0, rule), "Repeated finish does not settle twice")
    }
    @Test fun rejectsSkippedBackwardAndInvalidCheckpointReports() {
        val race = KartRaceProgress(); val rule = KartRaceRule(4,3)
        assertNull(race.advance(0,3,0,rule)); assertNull(race.advance(0,0,0,rule))
        assertNull(race.advance(0,0,5,rule)); assertNull(race.advance(0,4,1,rule))
        assertNull(race.advance(8,0,2,rule))
        assertEquals(false,race.advance(0,0,2,rule))
        assertNull(race.advance(0,0,2,rule)); assertNull(race.advance(0,0,1,rule))
        assertEquals(false,race.advance(0,0,3,rule))
    }
    @Test fun eachPlayerHasIndependentProgressAndResetStartsANewRace() {
        val race = KartRaceProgress(); val rule = KartRaceRule(4,3)
        for (score in 1..11) assertEquals(false, race.advance(1, score / 4, score % 4 + 1, rule))
        assertEquals(true, race.advance(1, 3, 0, rule))
        assertEquals(false,race.advance(0,0,2,rule))
        race.reset()
        assertEquals(false,race.advance(1,0,2,rule))
    }
}
