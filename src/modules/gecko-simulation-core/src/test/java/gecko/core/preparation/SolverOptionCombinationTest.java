package gecko.core.preparation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import gecko.core.allg.AdaptiveStepSettings;
import gecko.core.allg.PeriodicSteadyStateSettings;
import gecko.core.allg.SolverFeatures;
import gecko.core.allg.SolverType;
import gecko.core.allg.SparseSolverSettings;
import gecko.core.io.CircuitModel;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.SpiceImporter;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The accepted and refused solver option combinations, as Circuit preparation reports them. */
class SolverOptionCombinationTest {
    private static final PeriodicSteadyStateSettings PSS = new PeriodicSteadyStateSettings(10e-6, 1e-4, 100);

    /** Each circuit has a 1 us step and a 20 us duration. */
    private static CircuitModel circuit(String name) {
        String end = "\n.tran 1u 20u";
        return switch (name) {
            case "linear" -> deck("V1 in 0 1\nR1 in out 1k\nC1 out 0 1n" + end);
            case "warmup" -> {
                var model = circuit("linear");
                model.setPreSimulationTime(4e-6);
                model.setPreSimulationTimeStep(5e-7);
                yield model;
            }
            case "diode" -> deck("V1 in 0 .6\nR1 in out 1k\nD1 out 0 d\n.model d D(Is=1e-14)" + end, OptInLaw.EXPONENTIAL_DIODES);
            case "sine" -> deck("V1 in 0 SIN(0 1 150k)\nR1 in out 1k\nC1 out 0 1n" + end);
            case "uic" -> deck("V1 in 0 1\nR1 in out 1k\nC1 out 0 1n IC=.5" + end + " uic");
            case "uic warmup" -> {
                var model = circuit("uic");
                model.setPreSimulationTime(4e-6);
                model.setPreSimulationTimeStep(5e-7);
                yield model;
            }
            default -> throw new IllegalArgumentException(name);
        };
    }

    private static CircuitModel deck(String text, OptInLaw... laws) {
        return new SpiceImporter(ImportChoices.of(laws)).convert(text, "options.cir");
    }

    private static SolverFeatures options(String name) {
        return switch (name) {
            case "none" -> SolverFeatures.none();
            case "sample period" -> features(2e-6, false, false, null, null);
            case "bad sample period" -> features(Double.NaN, false, false, null, null);
            case "zero crossing" -> features(0, true, false, null, null);
            case "dc start" -> features(0, false, true, null, null);
            case "pss" -> features(0, false, false, PSS, null);
            case "adaptive" -> features(0, false, false, null, new AdaptiveStepSettings());
            case "sparse" -> SolverFeatures.none().withSparseSolver(new SparseSolverSettings());
            case "unknown sheet" -> SolverFeatures.none().withControlSubsystemPeriods(Map.of("nowhere", 1e-6));
            case "pss, off-step period" -> features(0, false, false, new PeriodicSteadyStateSettings(2.5e-6, 1e-4, 100), null);
            case "pss, off-sample period" -> features(3e-6, false, false, PSS, null);
            case "adaptive, largest step above warmup step" ->
                    features(0, false, false, null, new AdaptiveStepSettings(1e-3, Double.NaN, 8e-7));
            case "every startup option" -> features(0, true, true, PSS, new AdaptiveStepSettings());
            default -> throw new IllegalArgumentException(name);
        };
    }

    private static SolverFeatures features(double samplePeriod, boolean zeroCrossing, boolean dcStart,
            PeriodicSteadyStateSettings pss, AdaptiveStepSettings adaptive) {
        return SolverFeatures.none().withControlSamplePeriod(samplePeriod).withZeroCrossing(zeroCrossing)
                .withDcOperatingPoint(dcStart).withPeriodicSteadyState(pss).withAdaptiveStep(adaptive);
    }

    private static PreparationResult prepare(String circuit, SolverType solver, String options) {
        var preparation = new CircuitPreparation();
        return preparation.prepare(preparation.capture(circuit(circuit)),
                new PreparationRequest(new SolverOverrides(solver, null, null, options(options)), Map.of()));
    }

    /** "ready", or the parameter path of each diagnostic of the refusal in order. */
    private static String outcome(PreparationResult result) {
        if (result instanceof PreparationResult.Ready) return "ready";
        return assertInstanceOf(PreparationResult.Rejected.class, result).report().diagnostics().stream()
                .map(Diagnostic::parameterPath).collect(Collectors.joining(" "));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', textBlock = """
            # circuit | options | backward Euler | trapezoidal | Gear-Shichman
            linear     | none                                     | ready                                        | ready                                        | ready
            linear     | sample period                            | ready                                        | ready                                        | ready
            linear     | bad sample period                        | controlSamplePeriod                          | controlSamplePeriod                          | controlSamplePeriod
            linear     | zero crossing                            | ready                                        | ready                                        | zeroCrossing
            linear     | dc start                                 | ready                                        | ready                                        | ready
            linear     | pss                                      | ready                                        | ready                                        | ready
            linear     | adaptive                                 | ready                                        | ready                                        | adaptiveStep
            linear     | sparse                                   | ready                                        | ready                                        | ready
            linear     | unknown sheet                            | controlSubsystemPeriods.nowhere              | controlSubsystemPeriods.nowhere              | controlSubsystemPeriods.nowhere
            linear     | pss, off-step period                     | periodicSteadyState.period                   | periodicSteadyState.period                   | periodicSteadyState.period
            linear     | pss, off-sample period                   | periodicSteadyState.period                   | periodicSteadyState.period                   | periodicSteadyState.period
            linear     | adaptive, largest step above warmup step | ready                                        | ready                                        | adaptiveStep
            linear     | every startup option                     | ready                                        | ready                                        | zeroCrossing adaptiveStep
            warmup     | pss                                      | preSimulationTime                            | preSimulationTime                            | preSimulationTime
            warmup     | pss, off-step period                     | preSimulationTime periodicSteadyState.period | preSimulationTime periodicSteadyState.period | preSimulationTime periodicSteadyState.period
            warmup     | pss, off-sample period                   | preSimulationTime periodicSteadyState.period | preSimulationTime periodicSteadyState.period | preSimulationTime periodicSteadyState.period
            warmup     | adaptive, largest step above warmup step | adaptiveStep.maxStep                         | adaptiveStep.maxStep                         | adaptiveStep adaptiveStep.maxStep
            warmup     | every startup option                     | preSimulationTime                            | preSimulationTime                            | zeroCrossing preSimulationTime adaptiveStep
            diode      | none                                     | ready                                        | ready                                        | solver
            diode      | sample period                            | ready                                        | ready                                        | solver
            diode      | bad sample period                        | controlSamplePeriod                          | controlSamplePeriod                          | controlSamplePeriod solver
            diode      | zero crossing                            | ready                                        | ready                                        | zeroCrossing solver
            diode      | dc start                                 | solver                                       | solver                                       | solver
            diode      | pss                                      | solver                                       | solver                                       | solver
            diode      | adaptive                                 | ready                                        | ready                                        | adaptiveStep solver
            diode      | sparse                                   | ready                                        | ready                                        | solver
            diode      | unknown sheet                            | controlSubsystemPeriods.nowhere              | controlSubsystemPeriods.nowhere              | solver controlSubsystemPeriods.nowhere
            diode      | pss, off-step period                     | periodicSteadyState.period solver            | periodicSteadyState.period solver            | periodicSteadyState.period solver
            diode      | pss, off-sample period                   | periodicSteadyState.period solver            | periodicSteadyState.period solver            | periodicSteadyState.period solver
            diode      | adaptive, largest step above warmup step | ready                                        | ready                                        | adaptiveStep solver
            diode      | every startup option                     | solver                                       | solver                                       | zeroCrossing adaptiveStep solver
            sine       | pss                                      | periodicSteadyState.period                   | periodicSteadyState.period                   | periodicSteadyState.period
            sine       | every startup option                     | periodicSteadyState.period                   | periodicSteadyState.period                   | zeroCrossing adaptiveStep
            uic        | none                                     | ready                                        | transientUic                                 | transientUic
            uic        | sample period                            | ready                                        | transientUic                                 | transientUic
            uic        | bad sample period                        | controlSamplePeriod                          | controlSamplePeriod transientUic             | controlSamplePeriod transientUic
            uic        | zero crossing                            | transientUic                                 | transientUic                                 | zeroCrossing transientUic
            uic        | dc start                                 | transientUic                                 | transientUic                                 | transientUic
            uic        | pss                                      | transientUic                                 | transientUic                                 | transientUic
            uic        | adaptive                                 | transientUic                                 | transientUic                                 | adaptiveStep transientUic
            uic        | sparse                                   | ready                                        | transientUic                                 | transientUic
            uic        | unknown sheet                            | controlSubsystemPeriods.nowhere              | transientUic controlSubsystemPeriods.nowhere | transientUic controlSubsystemPeriods.nowhere
            uic        | pss, off-step period                     | periodicSteadyState.period transientUic      | periodicSteadyState.period transientUic      | periodicSteadyState.period transientUic
            uic        | pss, off-sample period                   | periodicSteadyState.period transientUic      | periodicSteadyState.period transientUic      | periodicSteadyState.period transientUic
            uic        | adaptive, largest step above warmup step | transientUic                                 | transientUic                                 | adaptiveStep transientUic
            uic        | every startup option                     | transientUic                                 | transientUic                                 | zeroCrossing adaptiveStep transientUic
            uic warmup | none                                     | transientUic                                 | transientUic                                 | transientUic
            """)
    void eachCombinationHasOneOutcomePerSolver(String circuit, String options, String euler, String trapezoidal, String gear) {
        assertEquals(List.of(euler, trapezoidal, gear), Stream.of(SolverType.SOLVER_BE, SolverType.SOLVER_TRZ, SolverType.SOLVER_GS)
                .map(solver -> outcome(prepare(circuit, solver, options))).toList());
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', textBlock = """
            linear | bad sample period      | controlSamplePeriod  | CONTROL sample period must be finite and non-negative
            linear | zero crossing          | zeroCrossing         | Zero-crossing location does not support the Gear-Shichman solver.
            linear | adaptive               | adaptiveStep         | The adaptive step does not support the Gear-Shichman solver.
            warmup | adaptive, largest step above warmup step | adaptiveStep.maxStep | Largest step must not exceed the warmup step.
            warmup | pss                    | preSimulationTime    | Pre-calculation time cannot combine with the periodic steady-state search.
            linear | pss, off-step period   | periodicSteadyState.period | Period must be a whole number of steps, at least 2.
            linear | pss, off-sample period | periodicSteadyState.period | Period must be a whole multiple of the CONTROL sample period.
            linear | unknown sheet          | controlSubsystemPeriods.nowhere | No subcircuit sheet has the path 'nowhere'.
            uic    | none                   | transientUic         | UIC requires fixed backward Euler and cannot be combined with DC or other startup features.
            diode  | none                   | solver               | Use backward Euler or trapezoidal integration on a flat circuit without DC start, periodic steady state, or UIC for transient semiconductor models.
            """)
    void eachRuleKeepsItsCodeAndMessage(String circuit, String options, String path, String message) {
        var diagnostics = prepare(circuit, SolverType.SOLVER_GS, options).report().diagnostics().stream()
                .filter(item -> path.equals(item.parameterPath())).toList();
        assertEquals(List.of("INVALID_SETTING", message), diagnostics.stream()
                .flatMap(item -> Stream.of(item.code(), item.message())).toList());
    }
}
