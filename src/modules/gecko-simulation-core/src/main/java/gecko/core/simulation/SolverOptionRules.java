package gecko.core.simulation;

import static gecko.core.simulation.SimulationTiming.positive;

import gecko.core.ac.AcComponent;
import gecko.core.allg.AdaptiveStepSettings;
import gecko.core.allg.PeriodicSteadyStateSettings;
import gecko.core.allg.SolverSettingsCore;
import gecko.core.allg.SolverType;
import gecko.core.circuit.SourceType;
import gecko.core.circuit.netlist.CircuitNetlist;
import gecko.core.circuit.netlist.NetlistBuilder;
import gecko.core.io.CircuitModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Owns every rule about solver options: the valid range of each option, the combinations that cannot run together,
 * and the options that a circuit does not support. Circuit preparation applies the rules once, before any run state
 * exists. The session and the solver do not check the options again. A run without a circuit has no preparation, so
 * the engine applies {@link #validateSettings} to it.
 */
public final class SolverOptionRules {
    private static final double WHOLE_STEP = 1e-9;

    private SolverOptionRules() { }

    /**
     * Describes one option that cannot execute.
     *
     * @param parameterPath the setting name used by preparation diagnostics
     * @param message the reason the setting cannot execute
     */
    public record SettingIssue(String parameterPath, String message) { }

    /**
     * Checks every rule that needs no circuit: the timing of both phases, the solver, and the opt-in features.
     * A finite, nonpositive warmup time disables its unused step setting.
     *
     * @param settings the captured execution settings
     * @return immutable findings, or an empty list for valid settings
     * @throws NullPointerException if settings is null
     */
    public static List<SettingIssue> settingsIssues(SolverSettingsCore settings) {
        Objects.requireNonNull(settings, "Solver settings are required.");
        var issues = new ArrayList<SettingIssue>();
        double step = settings.getStepWidth();
        double duration = settings.getSimulationDuration();
        double preTime = settings.getPreCalculationTime();
        double preStep = settings.getPreCalculationStepWidth();
        if (!positive(step)) issues.add(new SettingIssue("timeStep", SimulationTiming.STEP_MESSAGE));
        if (!positive(duration)) issues.add(new SettingIssue("duration", SimulationTiming.DURATION_MESSAGE));
        if (settings.getSolverType() == null) issues.add(new SettingIssue("solver", "A solver type is required."));
        int mainCapacity = capacityIssue(step, duration, "duration", issues);
        int warmupCapacity = 0;
        if (!Double.isFinite(preTime)) {
            issues.add(new SettingIssue("preSimulationTime", "Pre-calculation time must be finite."));
        } else if (preTime > 0) {
            if (!positive(preStep)) issues.add(new SettingIssue("preSimulationTimeStep", "Pre-calculation step width must be finite and positive."));
            warmupCapacity = capacityIssue(preStep, preTime, "preSimulationTime", issues);
            if (positive(duration) && !Double.isFinite(preTime + duration)) {
                issues.add(new SettingIssue("duration", "The simulation end time must be finite."));
            }
        }
        if (mainCapacity > 0 && (long) mainCapacity + warmupCapacity > SimulationTiming.MAXIMUM_STEPS) {
            issues.add(new SettingIssue("duration", "Combined simulation step count is too large."));
        }
        issues.addAll(ControlSubsystems.keyIssues(settings.getFeatures().controlSubsystemPeriods()));
        issues.addAll(featureIssues(settings));
        return List.copyOf(issues);
    }

    /**
     * Checks the opt-in features against each other, the solver and the resolved timing. Invalid timing itself is not
     * a finding here. The check of the CONTROL subsystem paths needs the circuit, see {@link #circuitIssues}.
     *
     * @param settings the resolved execution settings
     * @return one issue per violation, each with its parameter path
     */
    public static List<SettingIssue> featureIssues(SolverSettingsCore settings) {
        var issues = new ArrayList<SettingIssue>();
        var features = settings.getFeatures();
        double samplePeriod = features.controlSamplePeriod();
        if (!Double.isFinite(samplePeriod) || samplePeriod < 0) {
            issues.add(new SettingIssue("controlSamplePeriod", "CONTROL sample period must be finite and non-negative"));
        }
        if (features.zeroCrossing() && settings.getSolverType() == SolverType.SOLVER_GS) {
            issues.add(new SettingIssue("zeroCrossing", "Zero-crossing location does not support the Gear-Shichman solver."));
        }
        issues.addAll(periodicSteadyStateIssues(features.periodicSteadyState(), settings.getStepWidth(),
                settings.getSimulationDuration(), settings.getPreCalculationTime(), samplePeriod,
                features.controlSubsystemPeriods()));
        issues.addAll(adaptiveStepIssues(features.adaptiveStep(), settings.getSolverType(), settings.getStepWidth(),
                settings.getPreCalculationTime(), settings.getPreCalculationStepWidth()));
        return issues;
    }

    /**
     * Checks the options that depend on the circuit: transient semiconductor laws, UIC, CONTROL subsystem periods and
     * the periodic steady-state search. The search check assembles the CONTROL chain, so it runs only for options that
     * no other rule rejected.
     *
     * @param model the execution model
     * @param settings the resolved execution settings
     * @param alreadyRejected true when an earlier check rejected the settings
     * @return one issue per violation, each with its parameter path
     */
    public static List<SettingIssue> circuitIssues(CircuitModel model, SolverSettingsCore settings, boolean alreadyRejected) {
        var issues = new ArrayList<SettingIssue>();
        var features = settings.getFeatures();
        boolean semiconductors = model.getCircuitComponents().stream().anyMatch(component ->
                component.getAcComponent() != null && needsDeviceIteration(component.getAcComponent().law()));
        if (semiconductors && (model.getHierarchy() != null || model.isTransientUic() || features.dcOperatingPoint()
                || features.periodicSteadyState() != null || settings.getSolverType() == SolverType.SOLVER_GS)) {
            issues.add(new SettingIssue("solver", "Use backward Euler or trapezoidal integration on a flat circuit "
                    + "without DC start, periodic steady state, or UIC for transient semiconductor models."));
        }
        if (model.isTransientUic()) {
            String problem;
            try {
                problem = uicProblem(model, settings);
            } catch (IllegalArgumentException error) {
                problem = error.getMessage();
            }
            if (problem != null) issues.add(new SettingIssue("transientUic", problem));
        }
        double step = settings.getStepWidth();
        double samplePeriod = features.controlSamplePeriod();
        var subsystemPeriods = features.controlSubsystemPeriods();
        issues.addAll(controlSubsystemIssues(model, step, samplePeriod, subsystemPeriods));
        if (!alreadyRejected && issues.isEmpty()) {
            issues.addAll(periodicSteadyStateCircuitIssues(model, step, samplePeriod, subsystemPeriods,
                    features.periodicSteadyState()));
        }
        return issues;
    }

    /** Tells whether the electrical step solves this law by iteration. Such a law limits the solver options. */
    public static boolean needsDeviceIteration(AcComponent.Law law) {
        return law instanceof AcComponent.ExponentialDiode diode && diode.transientLaw()
                || law instanceof AcComponent.Mosfet || law instanceof AcComponent.Behavioural;
    }

    /**
     * Rejects settings that break a rule of {@link #settingsIssues}.
     *
     * @param settings the captured execution settings
     * @throws IllegalArgumentException if a timing, solver or feature setting is invalid
     * @throws NullPointerException if settings is null
     */
    public static void validateSettings(SolverSettingsCore settings) {
        var issues = settingsIssues(settings);
        if (!issues.isEmpty()) throw new IllegalArgumentException(issues.getFirst().message());
    }

    /**
     * Checks the adaptive-step settings against the grid steps, before any allocation.
     * An explicit clamp must be finite and positive, the smallest step cannot exceed the largest, and the
     * largest cannot exceed the main grid step or, when a warmup exists, the warmup grid step.
     *
     * @param adaptive the settings, or null for off
     * @param solver the solver type, which cannot be Gear-Shichman
     * @param step the main grid step in seconds
     * @param preTime the pre-calculation time, zero or negative for none
     * @param preStep the warmup grid step in seconds
     * @return one issue per violation, each with its parameter path
     */
    private static List<SettingIssue> adaptiveStepIssues(AdaptiveStepSettings adaptive, SolverType solver, double step,
            double preTime, double preStep) {
        var issues = new ArrayList<SettingIssue>();
        if (adaptive == null) return issues;
        if (solver == SolverType.SOLVER_GS) {
            issues.add(new SettingIssue("adaptiveStep", "The adaptive step does not support the Gear-Shichman solver."));
        }
        if (!(adaptive.tolerance() > 0 && adaptive.tolerance() <= AdaptiveStepSettings.MAX_TOLERANCE)) {
            issues.add(new SettingIssue("adaptiveStep.tolerance", "Tolerance must be above 0 and at most 0.1."));
        }
        boolean minValid = Double.isNaN(adaptive.minStep()) || positive(adaptive.minStep());
        boolean maxValid = Double.isNaN(adaptive.maxStep()) || positive(adaptive.maxStep());
        if (!minValid) issues.add(new SettingIssue("adaptiveStep.minStep", "Smallest step must be finite and positive."));
        if (!maxValid) issues.add(new SettingIssue("adaptiveStep.maxStep", "Largest step must be finite and positive."));
        if (!positive(step)) return issues;
        if (minValid && maxValid && adaptive.resolvedMinStep(step) > adaptive.resolvedMaxStep(step)) {
            issues.add(new SettingIssue("adaptiveStep.minStep", "Smallest step must not exceed the largest step."));
        }
        if (maxValid && !Double.isNaN(adaptive.maxStep())) {
            if (adaptive.maxStep() > step) {
                issues.add(new SettingIssue("adaptiveStep.maxStep", "Largest step must not exceed the main step."));
            } else if (preTime > 0 && positive(preStep) && adaptive.maxStep() > preStep) {
                issues.add(new SettingIssue("adaptiveStep.maxStep", "Largest step must not exceed the warmup step."));
            }
        }
        return issues;
    }

    /**
     * Checks the scalar periodic steady-state settings against the resolved step, duration and sample period.
     * A null setting is off and has no issues.
     *
     * @param pss the settings, or null
     * @param step the main electrical step in seconds
     * @param duration the main duration in seconds
     * @param preTime the pre-calculation time, which cannot combine with the search
     * @param samplePeriod the CONTROL sample period, zero for every step
     * @param subsystemPeriods the sample period by CONTROL subsystem sheet path, each a divisor of the period
     * @return one issue per violation, each with its parameter path
     */
    private static List<SettingIssue> periodicSteadyStateIssues(PeriodicSteadyStateSettings pss, double step,
            double duration, double preTime, double samplePeriod, Map<String, Double> subsystemPeriods) {
        var issues = new ArrayList<SettingIssue>();
        if (pss == null) return issues;
        double period = pss.period();
        boolean periodValid = positive(period);
        if (!periodValid) issues.add(new SettingIssue("periodicSteadyState.period", "Period must be finite and positive."));
        if (!(pss.tolerance() > 0 && pss.tolerance() <= PeriodicSteadyStateSettings.MAX_TOLERANCE)) {
            issues.add(new SettingIssue("periodicSteadyState.tolerance", "Tolerance must be above 0 and at most 0.1."));
        }
        if (pss.maxPeriods() < PeriodicSteadyStateSettings.MIN_PERIODS || pss.maxPeriods() > PeriodicSteadyStateSettings.MAX_PERIODS) {
            issues.add(new SettingIssue("periodicSteadyState.maxPeriods", "Period limit must be from 3 to 1000000."));
        }
        if (preTime > 0) {
            issues.add(new SettingIssue("preSimulationTime", "Pre-calculation time cannot combine with the periodic steady-state search."));
        }
        if (periodValid && positive(step)) {
            double steps = Math.rint(period / step);
            if (steps < 2 || Math.abs(steps * step - period) > WHOLE_STEP * period) {
                issues.add(new SettingIssue("periodicSteadyState.period", "Period must be a whole number of steps, at least 2."));
            } else if (positive(duration) && pss.maxPeriods() >= PeriodicSteadyStateSettings.MIN_PERIODS
                    && pss.maxPeriods() * steps + Math.ceil(duration / step) + 1 > SimulationTiming.MAXIMUM_STEPS) {
                issues.add(new SettingIssue("periodicSteadyState.maxPeriods", "Search and main step count is too large."));
            }
        }
        if (periodValid && positive(samplePeriod) && !isWholeMultiple(period, samplePeriod)) {
            issues.add(new SettingIssue("periodicSteadyState.period", "Period must be a whole multiple of the CONTROL sample period."));
        }
        for (var entry : subsystemPeriods.entrySet()) {
            Double value = entry.getValue();
            if (!periodValid || value == null || !positive(value)) continue;
            if (!isWholeMultiple(period, value)) {
                issues.add(new SettingIssue("periodicSteadyState.period", "Period must be a whole multiple of the CONTROL sample period of '"
                        + entry.getKey() + "'."));
            }
        }
        return issues;
    }

    private static boolean isWholeMultiple(double period, double samplePeriod) {
        double ratio = period / samplePeriod;
        double nearest = Math.rint(ratio);
        // An infinite ratio exceeds the precision of the whole-period tolerance.
        return nearest >= 1 && (Double.isInfinite(ratio) || Math.abs(ratio - nearest) <= WHOLE_STEP * ratio);
    }

    /**
     * Checks the circuit parts of the periodic steady-state settings on an execution model, before any session exists.
     * It assembles the CONTROL chain only to inspect it and closes it again. A model that cannot be assembled has
     * no issues here, because preparation reports its own findings.
     *
     * @param model the execution model
     * @param step the main electrical step in seconds
     * @param samplePeriod the CONTROL sample period, zero for every step
     * @param subsystemPeriods the sample period by CONTROL subsystem sheet path
     * @param pss the settings, or null
     * @return one issue per violation, each with its parameter path
     */
    private static List<SettingIssue> periodicSteadyStateCircuitIssues(CircuitModel model, double step,
            double samplePeriod, Map<String, Double> subsystemPeriods, PeriodicSteadyStateSettings pss) {
        if (pss == null || !positive(pss.period()) || !positive(step) || !Double.isFinite(samplePeriod) || samplePeriod < 0) {
            return List.of();
        }
        // Only active thermal elements count, like the runtime. If the network cannot be built, any element counts.
        CircuitNetlist thermalNetlist = null;
        boolean thermal;
        try {
            thermalNetlist = NetlistBuilder.buildThermalFromCircuitModel(model);
            thermal = thermalNetlist.getElementCount() > 0;
        } catch (RuntimeException unbuildable) {
            thermal = model.getThermalComponents().stream().anyMatch(component -> component.getType() != 49
                    && component.getType() != 50);
        }
        ControlRuntime runtime = null;
        try {
            var netlist = NetlistBuilder.buildFromCircuitModel(model);
            // The thermal netlist resolves TEMP and FLOW probes. Without it they would fail before the check runs.
            runtime = ControlRuntime.fromDeferred(model, step, netlist, samplePeriod,
                    thermalNetlist == null || thermalNetlist.getElementCount() == 0 ? null : thermalNetlist,
                    subsystemPeriods);
            return PeriodicSteadyStateValidation.circuitIssues(pss.period(), netlist, runtime.calculators(), thermal);
        } catch (RuntimeException unassembled) {
            // A thermal circuit is rejected whatever else fails to assemble.
            return thermal ? PeriodicSteadyStateValidation.circuitIssues(pss.period(), null, List.of(), true) : List.of();
        } finally {
            if (runtime != null) runtime.close();
        }
    }

    /**
     * Checks the per-subsystem CONTROL periods against the execution model, before any session exists.
     * Each path must name one sheet that holds a CONTROL block, and the wired blocks must have no instantaneous
     * dependency cycle at the controller step of each group. A model that cannot be assembled for another reason
     * has no cycle finding here, because preparation reports its own findings.
     *
     * @param model the execution model
     * @param step the main electrical step in seconds
     * @param samplePeriod the global CONTROL sample period
     * @param subsystemPeriods the sample period by sheet path
     * @return one issue per violation, each with its parameter path. Empty for an empty map.
     */
    private static List<SettingIssue> controlSubsystemIssues(CircuitModel model, double step,
            double samplePeriod, Map<String, Double> subsystemPeriods) {
        var spec = new ControlSubsystems.Spec(samplePeriod, subsystemPeriods);
        if (!spec.grouped()) return List.of();
        var plan = ControlSubsystems.plan(model, spec);
        if (!plan.issues().isEmpty()) return plan.issues();
        if (!positive(step)) return List.of();
        try {
            var netlist = NetlistBuilder.buildFromCircuitModel(model);
            // Only an active thermal network counts, like the runtime.
            var thermalNetlist = NetlistBuilder.buildThermalFromCircuitModel(model);
            new ControlCalculatorFactory().buildCircuit(model, step, netlist,
                    thermalNetlist.getElementCount() == 0 ? null : thermalNetlist, spec);
        } catch (ControlCalculatorFactory.DependencyCycleException cycle) {
            return List.of(new SettingIssue(ControlSubsystems.PATH, cycle.getMessage()));
        } catch (RuntimeException unassembled) {
            return List.of();
        }
        return List.of();
    }

    private static String uicProblem(CircuitModel model, SolverSettingsCore settings) {
        var features = settings.getFeatures();
        if (features.dcOperatingPoint() || features.periodicSteadyState() != null
                || features.adaptiveStep() != null || features.zeroCrossing()
                || settings.getPreCalculationTime() > 0 || settings.getSolverType() != SolverType.SOLVER_BE) {
            return "UIC requires fixed backward Euler and cannot be combined with DC or other startup features.";
        }
        if (!model.getThermalComponents().isEmpty() || !model.getSpecialComponents().isEmpty()
                || model.getControlComponents().stream().anyMatch(component -> component.getType() != 1 && component.getType() != 5)) {
            return "UIC supports only a grounded series RC circuit with voltage observation.";
        }
        var netlist = NetlistBuilder.buildFromCircuitModel(model);
        int voltage = -1, resistor = -1, capacitor = -1;
        if (netlist != null && netlist.getElementCount() == 3 && netlist.getNodeMax() == 2) {
            for (int i = 0; i < netlist.getElementCount(); i++) {
                switch (netlist.getType(i)) {
                    case LK_U -> voltage = i;
                    case LK_R -> resistor = i;
                    case LK_C -> capacitor = i;
                    default -> { }
                }
            }
        }
        if (voltage < 0 || resistor < 0 || capacitor < 0) {
            return "UIC requires one constant voltage source, one resistor, and one capacitor.";
        }
        var resistorValues = netlist.getParameter(resistor);
        var capacitorValues = netlist.getParameter(capacitor);
        if (resistorValues.length == 0 || capacitorValues.length < 2
                || !positive(resistorValues[0]) || !positive(capacitorValues[0])
                || !Double.isFinite(capacitorValues[1])) {
            return "UIC requires finite capacitor initial voltage and positive finite resistance and capacitance.";
        }
        var source = netlist.getParameter(voltage);
        int input = netlist.getNodeX(voltage);
        int output = netlist.getNodeX(capacitor);
        if (source.length < 2 || !Double.isFinite(source[1])
                || source[0] != SourceType.QUELLE_DC
                && source[0] != SourceType.QUELLE_DC_NEW
                || input == 0 || output == 0 || input == output
                || netlist.getNodeY(voltage) != 0 || netlist.getNodeY(capacitor) != 0
                || netlist.getNodeX(resistor) != input || netlist.getNodeY(resistor) != output) {
            return "UIC requires the signed source and capacitor terminals of a grounded series RC circuit.";
        }
        return null;
    }

    private static int capacityIssue(double step, double duration, String path, List<SettingIssue> issues) {
        if (!positive(step) || !positive(duration)) return 0;
        try { return SimulationTiming.recordingCapacity(step, duration); }
        catch (IllegalArgumentException failure) {
            issues.add(new SettingIssue(path, failure.getMessage()));
            return 0;
        }
    }
}
