import gecko.core.allg.SolverFeatures;
import gecko.core.allg.SparseSolverSettings;
import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitTopology;
import gecko.core.io.HierarchyIndex;
import gecko.core.io.importer.Main;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.ExecutionOptions;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import gecko.core.preparation.SolverOverrides;
import gecko.core.simulation.HeadlessSimulationEngine;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Runs the saved transient of an imported circuit. Writes the recorded signals as binary data and the terminal labels as JSON. */
public class RunTransient {
    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            System.err.println("Usage: RunTransient <circuit.ipes> <signals.bin> <terminals.json> <largest step in s>");
            System.exit(1);
        }
        var model = new CircuitFileParser().parse(Files.newInputStream(Path.of(args[0])), args[0]);
        // One row per part of the root sheet: the name and its net labels in SPICE order. accept.py maps labels to LTspice nodes.
        var rows = new LinkedHashMap<String, List<String>>();
        for (var data : model.getCircuitComponents()) {
            if (HierarchyIndex.parent(data.getSavedBlock()) != 0) continue;
            rows.put(data.getName(), data.getAcComponent() != null ? data.getAcComponent().aliases()
                    : Stream.concat(Stream.of(data.getTerminalXLabels()), Stream.of(data.getTerminalYLabels())).toList());
        }
        var topology = CircuitTopology.resolve(model);
        var labels = new HashMap<Integer, String>();
        for (var probe : model.getControlComponents()) {
            var net = probe.getType() == 1 ? topology.labelGroup("LK", 0, probe.getParameterStrings()[0]) : null;
            if (net != null) labels.put(net.id(), probe.getParameterStrings()[0]);
        }
        for (var pin : topology.boundaryIncidences()) {
            var block = pin.boundary().sheet();
            if (block.parent() != 0) continue;
            var formals = block.definition().formals();
            rows.computeIfAbsent(block.call().instance(), name -> new ArrayList<>(Collections.nCopies(formals.size(), "")))
                    .set(formals.indexOf(pin.boundary().formal()), labels.getOrDefault(topology.terminalGroups().get(pin.internal()), ""));
        }
        Files.writeString(Path.of(args[2]), rows.entrySet().stream()
                .map(row -> Main.json(row.getKey()) + ":[" + row.getValue().stream().map(Main::json).collect(Collectors.joining(",")) + "]")
                .collect(Collectors.joining(",\n", "{", "}\n")));
        model.setTimeStep(Math.min(model.getTimeStep(), Double.parseDouble(args[3])));
        // The engine records the start of each step. Two more steps at each end cover the declared window.
        double margin = 2 * model.getTimeStep();
        model.setOutputStartTime(Math.max(0, model.getOutputStartTime() - margin));
        model.setSimulationDuration(model.getSimulationDuration() + margin);
        var preparation = new CircuitPreparation();
        // Each iteration of a device law factorizes the matrix again. The sparse solver is 3 to 4 times faster in a large
        // schematic. Without UIC, LTspice starts a transient at the DC operating point.
        boolean laws = model.getCircuitComponents().stream().anyMatch(data -> data.getAcComponent() != null);
        var request = PreparationRequest.defaults();
        if (laws) request = new PreparationRequest(new SolverOverrides(null, null, null,
                SolverFeatures.none().withDcOperatingPoint(!model.isTransientUic())
                        .withSparseSolver(new SparseSolverSettings(SparseSolverSettings.Mode.SPARSE))), request.parameters());
        var prepared = preparation.prepare(preparation.capture(model), request);
        if (!(prepared instanceof PreparationResult.Ready ready)) {
            prepared.report().diagnostics().forEach(diagnostic -> System.err.println(diagnostic.message()));
            System.exit(2);
            return;
        }
        var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
        if (!result.isSuccess()) {
            System.err.println(result.getErrorMessage());
            System.exit(3);
        }
        String[] names = result.getSignalNames();
        double[] times = result.getTimeArray();
        float[][] values = new float[names.length][];
        for (int i = 0; i < names.length; i++) values[i] = result.getSignalData(i);
        // One text line with the number of samples and the names, then the times (double) and each signal (float), big-endian.
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(Path.of(args[1])), 1 << 20))) {
            out.write((times.length + "," + String.join(",", names) + "\n").getBytes(StandardCharsets.UTF_8));
            for (double time : times) out.writeDouble(time);
            for (float[] signal : values) for (int t = 0; t < times.length; t++) out.writeFloat(signal[t]);
        }
    }
}
