package gecko.core.simulation;

/** Clock and step-count arithmetic for preparation and execution. {@link SolverOptionRules} owns the option rules. */
public final class SimulationTiming {
    static final int MAXIMUM_STEPS = Integer.MAX_VALUE - 2;
    static final String STEP_MESSAGE = "Step width must be finite and positive.";
    static final String DURATION_MESSAGE = "Simulation duration must be finite and positive.";

    private SimulationTiming() { }

    static void validateInitial(double step, double duration) {
        if (!positive(step)) throw new IllegalArgumentException(STEP_MESSAGE);
        if (!positive(duration)) throw new IllegalArgumentException(DURATION_MESSAGE);
        recordingCapacity(step, duration);
    }

    static int recordingCapacity(double step, double duration) {
        double steps = Math.ceil(duration / step);
        if (!Double.isFinite(steps) || steps > MAXIMUM_STEPS) {
            throw new IllegalArgumentException("Simulation step count is too large.");
        }
        return Math.max(1, (int) steps) + 1;
    }

    static int remainingSteps(double start, double end, double step, int committedSteps) {
        if (!positive(step)) throw new IllegalArgumentException(STEP_MESSAGE);
        if (!Double.isFinite(start) || start < 0 || !Double.isFinite(end) || end < 0) {
            throw new IllegalArgumentException("Simulation timestamps must be finite and non-negative.");
        }
        if (start > end) return 0;
        nextTime(start, step);
        double steps = Math.ceil((end - start) / step) + 1;
        if (!Double.isFinite(steps) || steps > MAXIMUM_STEPS - (long) committedSteps) {
            throw new IllegalArgumentException("Cumulative simulation step count is too large.");
        }
        return (int) steps;
    }

    static void validateTotalSteps(long steps) {
        if (steps > MAXIMUM_STEPS) throw new IllegalArgumentException("Combined simulation step count is too large.");
    }

    /** Returns whether an optional recording start fits the effective stop time. */
    public static boolean validOutputStart(double start, double stop) {
        return start == 0 || Double.isFinite(start) && Double.isFinite(stop) && start > 0 && start <= stop;
    }

    static double nextTime(double time, double step) {
        double next = time + step;
        if (!Double.isFinite(next) || !(next > time)) {
            throw new IllegalArgumentException("Step width cannot advance the absolute simulation timestamp.");
        }
        return next;
    }

    static boolean positive(double value) { return Double.isFinite(value) && value > 0; }
}
