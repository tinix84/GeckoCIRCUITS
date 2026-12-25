import gecko.core.allg.SolverFeatures;
import gecko.core.allg.SparseSolverSettings;
import gecko.core.io.CircuitFileParser;
import gecko.core.io.HierarchyIndex;
import gecko.core.io.importer.Main;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.ExecutionOptions;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import gecko.core.preparation.SolverOverrides;
import gecko.core.simulation.HeadlessSimulationEngine;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Runs the saved transient of an imported circuit. Writes the recorded signals as CSV and the terminal labels as JSON. */
public class RunTransient {
    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            System.err.println("Usage: RunTransient <circuit.ipes> <signals.csv> <terminals.json> <largest step in s>");
            System.exit(1);
        }
        var model = new CircuitFileParser().parse(Files.newInputStream(Path.of(args[0])), args[0]);
        // One row per component: the name and its terminal labels, X side first. accept.py maps labels to LTspice nodes.
        Files.writeString(Path.of(args[2]), model.getCircuitComponents().stream()
                .filter(data -> HierarchyIndex.parent(data.getSavedBlock()) == 0)
                .map(data -> Main.json(data.getName()) + ":[" + (data.getAcComponent() != null ? data.getAcComponent().aliases().stream()
                        : Stream.concat(Stream.of(data.getTerminalXLabels()), Stream.of(data.getTerminalYLabels())))
                        .map(Main::json).collect(Collectors.joining(",")) + "]")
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
        try (var out = new PrintWriter(Files.newBufferedWriter(Path.of(args[1])))) {
            out.println("time," + String.join(",", names));
            for (int t = 0; t < times.length; t++) {
                var row = new StringBuilder().append(times[t]);
                for (float[] signal : values) row.append(',').append(signal[t]);
                out.println(row);
            }
        }
    }
}
