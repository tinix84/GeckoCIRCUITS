package gecko.core.preparation;

import gecko.core.ac.AcComponent;
import gecko.core.ac.AcExecutionPlan;
import gecko.core.io.CircuitModel;
import gecko.core.io.HierarchyIndex;
import gecko.core.io.HierarchyMetadataCodec;
import gecko.core.io.ImportIssue;
import gecko.core.simulation.SimulationTiming;
import gecko.core.simulation.SolverOptionRules;
import gecko.core.simulation.SolverOptionRules.SettingIssue;
import java.util.ArrayList;
import java.util.List;

/** Captures circuit ownership and resolves an execution description. */
public final class CircuitPreparation {
    /**
     * Lists supported writable numeric fields without changing the snapshot.
     * CONTROL SIGNAL phaseDegrees and phase use degrees. Their param3 alias uses radians.
     *
     * @param source the captured circuit to inspect
     * @return an immutable field list with immutable alias lists
     */
    public List<ConfigurationField> configurationFields(CircuitSnapshot source) {
        var model = source.toModel();
        var hierarchy = model.getHierarchy() == null || model.getAcSettings() != null ? null : new HierarchyIndex(model);
        return CircuitConfiguration.components(model).stream()
                .flatMap(component -> CircuitConfiguration.fields(component).stream().map(field ->
                        new ConfigurationField(component.domain(),
                                CircuitConfiguration.executionName(hierarchy, component), field.name(),
                                "param" + field.slot(), field.aliases())))
                .toList();
    }

    /**
     * Copies model data, settings, connections, and parser evidence into an owned snapshot.
     * Later caller changes cannot change the captured input. This method does not run preflight.
     *
     * @param source the model to capture
     * @return an immutable snapshot with detached inspection views
     * @throws NullPointerException if source is null
     * @throws IllegalArgumentException if a parameter contains an unsupported mutable value
     */
    public CircuitSnapshot capture(CircuitModel source) { return new CircuitSnapshot(source); }
    /**
     * Normalizes captured configuration, applies assignments atomically, and checks readiness without time steps.
     * A Rejected result publishes no changed circuit. An Inspectable result retains accepted changes but cannot execute.
     * A Ready result contains an immutable execution description. Readiness does not guarantee numerical convergence.
     * The base snapshot remains unchanged for every outcome.
     *
     * @param base the captured input whose omitted settings are inherited
     * @param request the owned settings and numeric assignments
     * @return the effective circuit and readiness report, or a rejection report
     */
    public PreparationResult prepare(CircuitSnapshot base, PreparationRequest request) {
        return prepare(base, request, false);
    }

    /** Applies edits to the saved configuration of the circuit. */
    public PreparationResult prepareForSave(CircuitSnapshot base, PreparationRequest request) {
        return prepare(base, request, true);
    }

    private PreparationResult prepare(CircuitSnapshot base, PreparationRequest request, boolean saveEdits) {
        var model = base.toModel();
        if (model.getAcSettings() != null) {
            if (model.isTransientUic()) {
                return new PreparationResult.Rejected(new ReadinessReport(ReadinessReport.Outcome.INVALID,
                        List.of(invalidSetting("transientUic", "UIC applies only to transient analysis."))));
            }
            return prepareAc(base, model, request);
        }
        boolean hierarchy = model.getHierarchy() != null;
        var inductor = model.getCircuitComponents().stream().map(CircuitModel.ComponentData::getAcComponent)
                .filter(owned -> owned != null && owned.law() instanceof AcComponent.Inductance).findFirst();
        if ((hierarchy && !supportsTransientHierarchy(model)) || inductor.isPresent()) {
            return new PreparationResult.Rejected(new ReadinessReport(ReadinessReport.Outcome.UNSUPPORTED,
                    List.of(new Diagnostic("UNSUPPORTED_TRANSIENT_LAW", Diagnostic.Category.CAPABILITY, Diagnostic.Severity.ERROR,
                            hierarchy ? "Transient hierarchy requires ordinary R/C, constant electrical sources and root voltage observation."
                                    : inductor.get().law().refusal(AcComponent.RunMode.CORE_TRANSIENT, inductor.get().instance()),
                            "LK", null, "analysis", model.getFilePath()))));
        }
        for (var finding : CircuitConfiguration.normalize(model)) {
            var issue = new ImportIssue(finding.code(), finding.domain(), finding.component(), finding.message(),
                    finding.sourceLocation(), false, finding.parameterPath());
            if (!model.getImportIssues().contains(issue)) model.getImportIssues().add(issue);
        }
        List<Diagnostic> diagnostics = new ArrayList<>();
        List<Diagnostic> overrideDiagnostics;
        try {
            overrideDiagnostics = CircuitConfiguration.apply(model, request.parameters(), saveEdits);
        } catch (IllegalArgumentException error) {
            if (!hierarchy) throw error;
            return new PreparationResult.Rejected(new ReadinessReport(ReadinessReport.Outcome.INVALID,
                    List.of(new Diagnostic("INVALID_TOPOLOGY", Diagnostic.Category.TOPOLOGY, Diagnostic.Severity.ERROR,
                            error.getMessage(), null, null, null, model.getFilePath()))));
        }
        diagnostics.addAll(overrideDiagnostics);
        var settings = request.settings();
        if (settings.solver() != null) model.setSolverType(settings.solver());
        if (settings.timeStep() != null) {
            if (positive(settings.timeStep())) model.setTimeStep(settings.timeStep());
            else diagnostics.add(invalidSetting("timeStep", "Time step must be finite and positive"));
        }
        if (settings.duration() != null) {
            if (positive(settings.duration())) model.setSimulationDuration(settings.duration());
            else diagnostics.add(invalidSetting("duration", "Simulation duration must be finite and positive"));
        }
        if (!SimulationTiming.validOutputStart(model.getOutputStartTime(), model.getSimulationDuration())) {
            diagnostics.add(invalidSetting("outputStartTime", "Output start time must be finite and between zero and the stop time"));
        }
        var solverSettings = CircuitReadiness.fileSettings(model).withFeatures(settings.features());
        SolverOptionRules.featureIssues(solverSettings).forEach(issue -> diagnostics.add(invalidSetting(issue)));
        model.getImportIssues().removeIf(issue -> issue.code().equals("INVALID_SETTING")
                && switch (issue.parameterPath() == null ? "" : issue.parameterPath()) {
                    case "solver" -> settings.solver() != null;
                    case "timeStep" -> settings.timeStep() != null && positive(settings.timeStep());
                    case "duration" -> settings.duration() != null && positive(settings.duration());
                    default -> false;
                });
        boolean rejected = !overrideDiagnostics.isEmpty() || diagnostics.stream().anyMatch(item -> item.code().equals("INVALID_SETTING"));
        CircuitConfiguration.derive(model);
        if (model.getHierarchy() != null && !supportsTransientHierarchy(model)) {
            diagnostics.add(new Diagnostic("UNSUPPORTED_TRANSIENT_LAW", Diagnostic.Category.CAPABILITY,
                    Diagnostic.Severity.ERROR, "The configured hierarchy uses a source or element outside the transient subset.",
                    "LK", null, "analysis", model.getFilePath()));
            return new PreparationResult.Rejected(new ReadinessReport(ReadinessReport.Outcome.UNSUPPORTED, diagnostics));
        }
        var snapshot = capture(model);
        CircuitModel execution;
        try {
            execution = snapshot.executionModel();
        } catch (IllegalArgumentException error) {
            CircuitReadiness.appendImportDiagnostics(model, diagnostics);
            diagnostics.add(new Diagnostic("INVALID_TOPOLOGY", Diagnostic.Category.TOPOLOGY, Diagnostic.Severity.ERROR,
                    error.getMessage(), null, null, null, model.getFilePath()));
            CircuitReadiness.appendTimingDiagnostics(model, diagnostics);
            var report = new ReadinessReport(ReadinessReport.Outcome.INVALID, diagnostics);
            return rejected ? new PreparationResult.Rejected(report) : new PreparationResult.Inspectable(snapshot, report);
        }
        diagnostics.addAll(CircuitConfiguration.validate(execution));
        var optionIssues = SolverOptionRules.circuitIssues(execution, solverSettings, rejected);
        if (optionIssues.stream().noneMatch(issue -> issue.parameterPath().equals("solver"))) {
            var lawIssues = lawIssues(execution);
            rejected |= !lawIssues.isEmpty();
            diagnostics.addAll(lawIssues);
        }
        rejected |= !optionIssues.isEmpty();
        optionIssues.forEach(issue -> diagnostics.add(invalidSetting(issue)));
        diagnostics.addAll(CircuitReadiness.check(execution, diagnostics));
        boolean invalid = diagnostics.stream().anyMatch(item -> item.severity() == Diagnostic.Severity.ERROR
                && item.category() != Diagnostic.Category.CAPABILITY);
        var outcome = invalid ? ReadinessReport.Outcome.INVALID
                : diagnostics.stream().anyMatch(item -> item.category() == Diagnostic.Category.CAPABILITY)
                    ? ReadinessReport.Outcome.UNSUPPORTED : ReadinessReport.Outcome.READY;
        var report = new ReadinessReport(outcome, diagnostics);
        if (rejected) return new PreparationResult.Rejected(report);
        if (!report.readyForHeadless()) return new PreparationResult.Inspectable(snapshot, report);
        return new PreparationResult.Ready(snapshot, new PreparedCircuit(snapshot, settings.features()), report);
    }

    /** Checks the parameters of each transient semiconductor law against the root parameters. */
    private static List<Diagnostic> lawIssues(CircuitModel execution) {
        var issues = new ArrayList<Diagnostic>();
        for (var component : execution.getCircuitComponents()) {
            var owned = component.getAcComponent();
            if (owned == null || !SolverOptionRules.needsDeviceIteration(owned.law())) continue;
            try {
                owned.law().validate(execution.rootParameterMap());
            } catch (IllegalArgumentException error) {
                issues.add(invalidSetting(component.getName(), error.getMessage()));
            }
        }
        return issues;
    }

    private static boolean supportsTransientHierarchy(CircuitModel model) {
        if (!model.getThermalComponents().isEmpty() || !model.getResources().isEmpty()
                || !model.getResourceFailures().isEmpty() || !model.getStructuralComponents().isEmpty()
                || model.isTransientUic()) return false;
        if (model.getSpecialComponents().isEmpty() || model.getSpecialComponents().stream().anyMatch(component ->
                component.getType() != 27 || component.getSavedBlock() == null
                        || !component.getSavedBlock().sections().isEmpty()
                        || !component.getSavedBlock().tokens().containsKey(HierarchyMetadataCodec.OCCURRENCE)
                        || component.getSavedBlock().enabledState() != 1)) return false;
        return model.getCircuitComponents().stream().allMatch(component -> {
            if (!enabled(component) || component.getAcComponent() != null) return false;
            if (component.getType() == 1 || component.getType() == 3) return true;
            if (component.getType() == 29) {
                var saved = component.getSavedBlock();
                return HierarchyIndex.parent(saved) != 0
                        && saved.tokens().containsKey(HierarchyMetadataCodec.BOUNDARY_LOCATION);
            }
            double[] values = component.getNumericParameters();
            return (component.getType() == 4 || component.getType() == 5) && values.length > 0
                    && (values[0] == 0 || values[0] == 401);
        }) && model.getControlComponents().stream().allMatch(component ->
                (component.getType() == 1 || component.getType() == 5) && enabled(component)
                        && HierarchyIndex.parent(component.getSavedBlock()) == 0);
    }

    private static boolean enabled(CircuitModel.ComponentData component) {
        return component.getSavedBlock() == null || component.getSavedBlock().enabledState() == 1;
    }

    private PreparationResult prepareAc(CircuitSnapshot snapshot, CircuitModel model, PreparationRequest request) {
        if (!request.equals(PreparationRequest.defaults())) {
            return new PreparationResult.Rejected(new ReadinessReport(ReadinessReport.Outcome.INVALID,
                    List.of(invalidSetting("analysis", "AC does not accept transient settings or numeric overrides."))));
        }
        var diagnostics = new ArrayList<Diagnostic>();
        AcExecutionPlan plan = null;
        // Before the plan: a hierarchy document reaches the same rejection.
        for (var component : model.getThermalComponents()) {
            diagnostics.add(new Diagnostic("UNSUPPORTED_DOMAIN", Diagnostic.Category.CAPABILITY, Diagnostic.Severity.ERROR,
                    "AC analysis does not support THERMAL elements.", "THERMAL", component.getName(), null,
                    component.getSourceLocation()));
        }
        try {
            if (model.getHierarchy() == null) model = snapshot.executionModel();
            plan = new AcExecutionPlan(model);
        } catch (IllegalArgumentException error) {
            diagnostics.add(new Diagnostic("INVALID_AC", Diagnostic.Category.CONFIGURATION, Diagnostic.Severity.ERROR,
                    error.getMessage(), "LK", null, "analysis", model.getFilePath()));
        }
        var parserTimingIssues = model.getSavedTransientSettingIssues();
        var conversionIssues = model.getConversionIssues();
        model.getImportIssues().removeIf(issue -> parserTimingIssues.contains(issue) && !conversionIssues.contains(issue));
        CircuitReadiness.appendImportDiagnostics(model, diagnostics);
        for (var component : model.getThermalComponents()) {
            diagnostics.add(new Diagnostic("UNSUPPORTED_DOMAIN", Diagnostic.Category.CAPABILITY, Diagnostic.Severity.ERROR,
                    "AC analysis does not support THERMAL elements.", "THERMAL", component.getName(), null,
                    component.getSourceLocation()));
        }
        if (diagnostics.stream().anyMatch(diagnostic -> diagnostic.severity() == Diagnostic.Severity.ERROR)) {
            return new PreparationResult.Inspectable(snapshot, new ReadinessReport(ReadinessReport.Outcome.INVALID, diagnostics));
        }
        return new PreparationResult.Ready(snapshot, new PreparedCircuit(snapshot, plan),
                new ReadinessReport(ReadinessReport.Outcome.READY, diagnostics));
    }

    private static boolean positive(double value) { return Double.isFinite(value) && value > 0; }
    private static Diagnostic invalidSetting(SettingIssue issue) {
        return invalidSetting(issue.parameterPath(), issue.message());
    }
    private static Diagnostic invalidSetting(String path, String message) {
        return new Diagnostic("INVALID_SETTING", Diagnostic.Category.CONFIGURATION, Diagnostic.Severity.ERROR,
                message, null, null, path, null);
    }
}
