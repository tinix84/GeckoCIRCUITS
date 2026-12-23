package gecko.core.io;

import gecko.core.allg.SolverType;
import gecko.core.simulation.SimulationTiming;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The timing, start and solver values that a Circuit file stores. This type owns their keys, defaults and checks. */
public record RunSettings(double duration, double outputStartTime, boolean transientUic, double timeStep,
                          double pauseTime, double preSimulationTime, double preSimulationTimeStep,
                          SolverType solver) {
    private static final String DURATION = "tDURATION";
    private static final String OUTPUT_START = "tOUTPUT_START";
    private static final String UIC = "transientUic";
    private static final String TIME_STEP = "dt";
    private static final String PAUSE = "tPAUSE";
    private static final String PRE_TIME = "T_pre";
    private static final String PRE_TIME_STEP = "dt_pre";
    private static final String SOLVER = "solverType";

    /** The key of each setting in a Circuit file. */
    public static final Set<String> KEYS = Set.of(
            DURATION, OUTPUT_START, UIC, TIME_STEP, PAUSE, PRE_TIME, PRE_TIME_STEP, SOLVER);

    /** A saved line with a bad value. The line number starts at 1. */
    public record Invalid(String key, int line, String parameterPath) { }

    /** The settings of a Circuit file and its bad lines. A bad value is replaced by a value that is safe to inspect. */
    public record Reading(RunSettings settings, List<Invalid> invalid) {
        public Reading {
            invalid = List.copyOf(invalid);
        }
    }

    /** Reads the settings from all lines of a Circuit file. It ignores script text and file contents. */
    public static Reading read(String[] lines) {
        var saved = new SavedLines(lines);
        var settings = new RunSettings(
                saved.number(DURATION, "duration", 0, 0.02),
                saved.outputStart(),
                saved.uic(),
                saved.number(TIME_STEP, "timeStep", 0, 1e-6),
                saved.number(PAUSE, "pauseTime", -1, -1),
                saved.number(PRE_TIME, "preSimulationTime", -1, -1),
                saved.number(PRE_TIME_STEP, "preSimulationTimeStep", 0, 0),
                saved.solver());
        return new Reading(settings.withDefaultPreSimulationTimeStep(), saved.invalid);
    }

    /** Uses the time step when the pre-calculation time step is not positive. It does not copy a bad time step. */
    RunSettings withDefaultPreSimulationTimeStep() {
        if (preSimulationTimeStep > 0 || !Double.isFinite(timeStep)) return this;
        return new RunSettings(duration, outputStartTime, transientUic, timeStep,
                pauseTime, preSimulationTime, timeStep, solver);
    }

    /** Refuses an output start that is not between zero and the stop time. */
    public RunSettings requireOutputStart() {
        if (!SimulationTiming.validOutputStart(outputStartTime, duration)) {
            throw new IllegalArgumentException("Output start time must be finite and between zero and the stop time.");
        }
        return this;
    }

    /** Returns the saved keys and values in file order. */
    public Map<String, String> tokens() {
        var tokens = new LinkedHashMap<String, String>();
        tokens.put(DURATION, Double.toString(duration));
        if (outputStartTime != 0) tokens.put(OUTPUT_START, Double.toString(outputStartTime));
        if (transientUic) tokens.put(UIC, "1");
        tokens.put(TIME_STEP, Double.toString(timeStep));
        tokens.put(PAUSE, Double.toString(pauseTime));
        tokens.put(PRE_TIME, Double.toString(preSimulationTime));
        tokens.put(PRE_TIME_STEP, Double.toString(preSimulationTimeStep));
        tokens.put(SOLVER, Integer.toString(solver.getOldGeckoIndex()));
        return tokens;
    }

    /** Appends one line for each saved setting. */
    public void appendTo(StringBuffer text) {
        tokens().forEach((key, value) -> text.append('\n').append(key).append(' ').append(value));
    }

    /** The first line of each key, and the bad lines that the read operations find. */
    private static final class SavedLines {
        private final Map<String, String[]> words = new HashMap<>();
        private final Map<String, Integer> lineNumbers = new HashMap<>();
        private final List<Invalid> invalid = new ArrayList<>();
        private boolean repeatedUic;

        SavedLines(String[] lines) {
            String[] visible = CircuitFileParser.maskOpaqueContent(lines);
            for (int i = 0; i < visible.length; i++) {
                String line = visible[i].strip();
                String key = line.split("\\s+", 2)[0];
                if (!KEYS.contains(key)) continue;
                if (lineNumbers.putIfAbsent(key, i + 1) == null) words.put(key, line.split("\\s+"));
                else if (key.equals(UIC) && !repeatedUic) {
                    repeatedUic = true;
                    lineNumbers.put(key, i + 1);
                }
            }
        }

        private String value(String key) {
            String[] line = words.get(key);
            return line.length > 1 ? line[1] : "";
        }

        private void reject(String key, String parameterPath) {
            invalid.add(new Invalid(key, lineNumbers.get(key), parameterPath));
        }

        double number(String key, String parameterPath, double missing, double replacement) {
            if (!words.containsKey(key)) return missing;
            try {
                double value = Double.parseDouble(value(key));
                if (Double.isFinite(value)) return value;
            } catch (NumberFormatException error) {
                // The line is rejected below.
            }
            reject(key, parameterPath);
            return replacement;
        }

        double outputStart() {
            double value = number(OUTPUT_START, "outputStartTime", 0, 0);
            if (value >= 0) return value;
            reject(OUTPUT_START, "outputStartTime");
            return 0;
        }

        boolean uic() {
            if (!words.containsKey(UIC)) return false;
            String value = value(UIC);
            if (!repeatedUic && words.get(UIC).length == 2 && (value.equals("0") || value.equals("1"))) {
                return value.equals("1");
            }
            reject(UIC, "transientUic");
            return false;
        }

        SolverType solver() {
            if (!words.containsKey(SOLVER)) return SolverType.SOLVER_BE;
            try {
                int index = Integer.parseInt(value(SOLVER));
                var solver = Arrays.stream(SolverType.values()).filter(item -> item.getOldGeckoIndex() == index).findFirst();
                if (solver.isPresent()) return solver.get();
            } catch (NumberFormatException error) {
                // The line is rejected below.
            }
            reject(SOLVER, "solver");
            return SolverType.SOLVER_BE;
        }
    }
}
