package gecko.core.preparation;

import gecko.core.ac.AcComponent;
import gecko.core.io.CircuitModel;
import gecko.core.io.CircuitTopology;
import gecko.core.io.HierarchyIndex;
import gecko.core.io.SimulationBlockClassification;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Owns a circuit. Every inspection returns a detached model. */
public final class CircuitSnapshot {
    private final CircuitModel model;
    CircuitSnapshot(CircuitModel source) {
        model = copy(Objects.requireNonNull(source, "Circuit is required"));
        SimulationBlockClassification.retainSpecialComponentIssues(model);
    }
    /**
     * Returns a detached inspection model, including detached arrays, maps, and connections.
     * Changes to this model cannot change the snapshot or another inspection view.
     *
     * @return a writable copy of the captured circuit
     */
    public CircuitModel toModel() { return copy(model); }

    private record Owner(String domain, String name) { }

    /** Creates the common active view for readiness and one numerical run. */
    CircuitModel executionModel() {
        var execution = toModel();
        var topology = CircuitTopology.resolve(execution);
        if (execution.getHierarchy() != null) {
            // The AC plan reads the occurrence scopes itself. A transient run uses only flat rows.
            if (execution.getAcSettings() == null) flatten(execution, topology);
            return execution;
        }
        execution.getConnections().removeIf(connection -> !topology.isActiveConnection(connection));
        var active = new LinkedHashSet<>(topology.activeComponents());
        var structural = new LinkedHashSet<>(topology.structuralComponents());
        var removedOwners = new LinkedHashSet<Owner>();
        var activeOwners = new LinkedHashSet<Owner>();
        retainActive("LK", execution.getCircuitComponents(), topology, active, structural, execution, removedOwners, activeOwners);
        retainActive("CONTROL", execution.getControlComponents(), topology, active, structural, execution, removedOwners, activeOwners);
        retainActive("THERMAL", execution.getThermalComponents(), topology, active, structural, execution, removedOwners, activeOwners);
        retainActive("SPECIAL", execution.getSpecialComponents(), topology, active, structural, execution, removedOwners, activeOwners);
        var subcircuitLocations = new LinkedHashSet<String>();
        execution.getSpecialComponents().stream().filter(component -> component.getType() == 27)
                .map(CircuitModel.ComponentData::getSourceLocation).filter(Objects::nonNull)
                .forEach(subcircuitLocations::add);
        execution.getImportIssues().removeIf(issue -> {
            var owner = new Owner(issue.domain(), issue.component());
            return removedOwners.contains(owner) && !activeOwners.contains(owner)
                    || issue.code().equals("UNSUPPORTED_SIMULATION_BLOCK") && "SPECIAL".equals(issue.domain())
                        && subcircuitLocations.contains(issue.sourceLocation());
        });
        return execution;
    }

    private static final Pattern PROBE = Pattern.compile("(?i)(?<![A-Za-z0-9_])([vi])\\s*\\(([^()]*)\\)");

    /**
     * Replaces the occurrences of a detached execution copy with rows of one flat circuit (ADR-0043). Each row has its
     * execution name, one label per electrical node, and the parameter scope of its sheet.
     */
    private static void flatten(CircuitModel execution, CircuitTopology topology) {
        topology.validatePhysicalConnections();
        var index = new HierarchyIndex(execution);
        var scopes = index.parameterScopes(execution.rootParameterMap());
        var active = Set.copyOf(topology.activeComponents());
        var rows = new ArrayList<CircuitModel.ComponentData>();
        for (var component : execution.getCircuitComponents()) {
            if (!active.contains(topology.identity(component))) continue;
            long sheet = HierarchyIndex.parent(component.getSavedBlock());
            var row = copy(component, index.executionName(component));
            row.setSourceOrdinal(rows.size());
            row.setScalarBindings(Map.of());
            row.setLawScope(scopes.get(sheet));
            // The saved label tokens of the block would replace the labels of the row.
            row.setSavedBlock(null);
            // Labels alone connect the rows, because the sheets use the same grid points.
            row.getTerminalData().clear();
            row.setTerminalXLabels(nodeLabels(topology, component, CircuitTopology.Side.INPUT, row));
            row.setTerminalYLabels(nodeLabels(topology, component, CircuitTopology.Side.OUTPUT, row));
            var owned = component.getAcComponent();
            if (owned != null && owned.law() instanceof AcComponent.Behavioural law) {
                String expression = PROBE.matcher(law.expression()).replaceAll(match -> Matcher.quoteReplacement(
                        match.group(1) + "(" + Arrays.stream(match.group(2).split(",", -1)).map(String::strip)
                                .map(name -> match.group(1).equalsIgnoreCase("i") ? index.executionName(sheet, name)
                                        : nodeLabel(topology, topology.spiceLabelGroup("LK", sheet, name), name))
                                .collect(Collectors.joining(",")) + ")"));
                var aliases = owned.aliases().stream()
                        .map(name -> nodeLabel(topology, topology.spiceLabelGroup("LK", sheet, name), name)).toList();
                row.setAcComponent(new AcComponent(owned.instance(), owned.spiceOrders(), aliases, owned.mirrored(),
                        new AcComponent.Behavioural(expression, law.current())));
            }
            rows.add(row);
        }
        for (var probe : execution.getControlComponents()) {
            if (probe.getType() != 1) continue;
            String[] labels = probe.getParameterStrings();
            for (int i = 0; i < Math.min(2, labels.length); i++) {
                labels[i] = nodeLabel(topology, topology.labelGroup("LK", 0, labels[i]), labels[i]);
            }
            probe.setParameterStrings(labels);
        }
        execution.getCircuitComponents().clear();
        execution.getCircuitComponents().addAll(rows);
        execution.getSpecialComponents().clear();
        execution.getConnections().removeIf(connection -> "LK".equals(connection.getType()));
        execution.setHierarchy(null);
    }

    private static String[] nodeLabels(CircuitTopology topology, CircuitModel.ComponentData component,
            CircuitTopology.Side side, CircuitModel.ComponentData row) {
        var labels = new ArrayList<String>();
        for (var group = topology.group(component, side, 0); group != null; group = topology.group(component, side, labels.size())) {
            row.getTerminalData().add(new CircuitModel.TerminalData(group.domain(), 0, side, labels.size(), 0, 0, false));
            labels.add(nodeLabel(topology, group, ""));
        }
        return labels.toArray(String[]::new);
    }

    /** Keeps a root label. An internal node gets a number, because two occurrences can use the same local label. */
    private static String nodeLabel(CircuitTopology topology, CircuitTopology.Group group, String unresolved) {
        if (group == null) return unresolved;
        String label = group.canonicalLabel();
        return !label.isEmpty() && group.equals(topology.labelGroup("LK", 0, label)) ? label : "#" + group.id();
    }

    private static void retainActive(String domain, List<CircuitModel.ComponentData> components,
            CircuitTopology topology, Set<CircuitTopology.ComponentIdentity> active,
            Set<CircuitTopology.ComponentIdentity> structural, CircuitModel execution,
            Set<Owner> removedOwners, Set<Owner> activeOwners) {
        components.removeIf(component -> {
            var owner = new Owner(domain, component.getName());
            if (active.contains(topology.identity(component))) {
                activeOwners.add(owner);
                return false;
            }
            if (structural.contains(topology.identity(component))) {
                execution.getStructuralComponents().add(new CircuitModel.StructuralComponent(domain, component));
                activeOwners.add(owner);
                return true;
            }
            removedOwners.add(owner);
            return true;
        });
    }

    private static CircuitModel copy(CircuitModel source) {
        var target = new CircuitModel();
        target.setAcSettings(source.getAcSettings());
        target.setRootParameterDefinitions(source.getRootParameterDefinitions());
        target.setHierarchy(source.getHierarchy());
        target.setAcProvenance(source.getAcProvenance());
        target.setRunSettings(source.getRunSettings());
        target.setFilePath(source.getFilePath());
        target.setFileVersion(source.getFileVersion());
        target.setUniqueFileId(source.getUniqueFileId());
        target.setCreationDate(source.getCreationDate());
        target.setDisplayPixels(source.getDisplayPixels());
        target.setFontSize(source.getFontSize());
        target.setFontType(source.getFontType());
        target.setWindowWidth(source.getWindowWidth());
        target.setWindowHeight(source.getWindowHeight());
        target.setScripterCode(source.getScripterCode());
        target.setScripterImports(source.getScripterImports());
        target.setScripterDeclarations(source.getScripterDeclarations());
        target.getOptimizerParameters().putAll(source.getOptimizerParameters());
        target.getImportIssues().addAll(source.getImportIssues());
        source.getSavedTransientSettingIssues().forEach(target::addSavedTransientSettingIssue);
        source.getConversionIssues().forEach(target::addConversionIssue);
        target.getSavedBlocks().addAll(source.getSavedBlocks());
        target.getSavedSettings().putAll(source.getSavedSettings());
        target.getSavedSections().addAll(source.getSavedSections());
        target.getResources().putAll(source.getResources());
        target.getResourceFailures().putAll(source.getResourceFailures());
        if (source.getDataContainerSignals() != null) target.setDataContainerSignals(source.getDataContainerSignals().clone());
        copyComponents(source.getCircuitComponents(), target.getCircuitComponents());
        copyComponents(source.getControlComponents(), target.getControlComponents());
        copyComponents(source.getThermalComponents(), target.getThermalComponents());
        copyComponents(source.getSpecialComponents(), target.getSpecialComponents());
        for (var structural : source.getStructuralComponents()) {
            var components = new ArrayList<CircuitModel.ComponentData>();
            copyComponents(List.of(structural.component()), components);
            target.getStructuralComponents().add(new CircuitModel.StructuralComponent(structural.domain(), components.getFirst()));
        }
        for (var connection : source.getConnections()) {
            var copy = new CircuitModel.ConnectionData(connection.getType(),
                    (int[][]) copyValue(connection.getPoints()), connection.getLabel());
            copy.setSavedBlock(connection.getSavedBlock());
            target.addConnection(copy);
        }
        return target;
    }

    private static void copyComponents(List<CircuitModel.ComponentData> source, List<CircuitModel.ComponentData> target) {
        for (var component : source) {
            var copy = copy(component, component.getName());
            copy.setSourceOrdinal(component.getSourceOrdinal() < 0 ? target.size() : component.getSourceOrdinal());
            target.add(copy);
        }
    }

    private static CircuitModel.ComponentData copy(CircuitModel.ComponentData component, String name) {
        int[] position = component.getPosition();
        var copy = new CircuitModel.ComponentData(component.getType(), name, position[0], position[1], component.getOrientation());
        copy.setAcComponent(component.getAcComponent());
        component.getParameters().forEach((key, value) -> copy.setParameter(key, copyValue(value)));
        copy.setTerminalXLabels(component.getTerminalXLabels().clone());
        copy.setTerminalYLabels(component.getTerminalYLabels().clone());
        copy.setParameterStrings(component.getParameterStrings().clone());
        copy.setNumericParameters(component.getNumericParameters().clone());
        copy.setScalarBindings(component.getScalarBindings());
        copy.setParsedInput(component.isParsedInput());
        copy.getImportTokens().putAll(component.getImportTokens());
        copy.setConfigurationNormalized(component.isConfigurationNormalized());
        copy.setImportedParameterCount(component.getImportedParameterCount());
        copy.setSourceLocation(component.getSourceLocation());
        copy.setSavedBlock(component.getSavedBlock());
        copy.setLawScope(component.getLawScope());
        copy.getTerminalData().addAll(component.getTerminalData());
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Character
                || value instanceof Enum<?> || value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof Float || value instanceof Double
                || value instanceof BigInteger || value instanceof BigDecimal) return value;
        if (value.getClass().isArray()) {
            int length = Array.getLength(value);
            Object copy = Array.newInstance(value.getClass().getComponentType(), length);
            for (int i = 0; i < length; i++) Array.set(copy, i, copyValue(Array.get(value, i)));
            return copy;
        }
        if (value instanceof Map<?, ?> values) {
            var copy = new LinkedHashMap<>();
            values.forEach((key, item) -> copy.put(copyValue(key), copyValue(item)));
            return copy;
        }
        if (value instanceof List<?> values) {
            var copy = new ArrayList<>();
            values.forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        if (value instanceof Set<?> values) {
            var copy = new LinkedHashSet<>();
            values.forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        throw new IllegalArgumentException("Unsupported mutable circuit value: " + value.getClass().getName());
    }
}
