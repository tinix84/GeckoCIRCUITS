package gecko.core.allg;

import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SolverFeaturesTest {
    @Test
    void eachWithMethodChangesOnlyItsOwnFeature() {
        var search = new PeriodicSteadyStateSettings(1e-3);
        var adaptive = new AdaptiveStepSettings();
        var sparse = new SparseSolverSettings();
        var periods = Map.of("sheet", 1e-5);
        var none = SolverFeatures.none();
        var empty = Map.<String, Double>of();
        assertEquals(new SolverFeatures(0, false, false, null, null, null, empty), none);
        assertEquals(new SolverFeatures(1e-6, false, false, null, null, null, empty), none.withControlSamplePeriod(1e-6));
        assertEquals(new SolverFeatures(0, true, false, null, null, null, empty), none.withZeroCrossing(true));
        assertEquals(new SolverFeatures(0, false, true, null, null, null, empty), none.withDcOperatingPoint(true));
        assertEquals(new SolverFeatures(0, false, false, search, null, null, empty), none.withPeriodicSteadyState(search));
        assertEquals(new SolverFeatures(0, false, false, null, adaptive, null, empty), none.withAdaptiveStep(adaptive));
        assertEquals(new SolverFeatures(0, false, false, null, null, sparse, empty), none.withSparseSolver(sparse));
        assertEquals(new SolverFeatures(0, false, false, null, null, null, periods), none.withControlSubsystemPeriods(periods));
        assertEquals(new SolverFeatures(1e-6, true, true, search, adaptive, sparse, periods),
                none.withControlSamplePeriod(1e-6).withZeroCrossing(true).withDcOperatingPoint(true)
                        .withPeriodicSteadyState(search).withAdaptiveStep(adaptive).withSparseSolver(sparse)
                        .withControlSubsystemPeriods(periods));
    }
}
