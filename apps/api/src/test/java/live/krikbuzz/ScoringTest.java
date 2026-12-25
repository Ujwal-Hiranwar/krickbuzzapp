package live.krikbuzz;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ScoringTest {
    @Test
    void bucketBoundaries() {
        assertEquals("0-5", Simulator.bucket(0));
        assertEquals("0-5", Simulator.bucket(5));
        assertEquals("6-10", Simulator.bucket(6));
        assertEquals("6-10", Simulator.bucket(10));
        assertEquals("11+", Simulator.bucket(11));
        assertEquals("11+", Simulator.bucket(36));
    }

    @Test
    void inningsEndConditions() {
        assertTrue(Simulator.ended(50, 10, 60, 0), "all out");
        assertTrue(Simulator.ended(100, 3, 120, 0), "20 overs bowled");
        assertTrue(Simulator.ended(150, 4, 100, 150), "target reached");
        assertFalse(Simulator.ended(149, 4, 100, 150), "one short of target");
        assertFalse(Simulator.ended(30, 2, 30, 0), "innings in progress");
    }
}
