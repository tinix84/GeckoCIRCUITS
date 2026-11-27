package gecko.core.simulation;

import gecko.core.allg.SolverType;
import gecko.core.circuit.waveform.PiecewiseLinearWaveform;
import gecko.core.io.CircuitModel;
import gecko.core.io.CircuitResource;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.ExecutionOptions;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import static gecko.core.simulation.ControlReviewRegressionTest.component;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Spike #162 (throwaway): two archive schematics with LTspice B sources, hand-built as CONTROL blocks driving
 * signal-controlled LK sources (ADR-0008). Writes one CSV per time step to $SPIKE162_OUT; skipped when it is unset.
 * Only the B sources are rewritten; every other element keeps its authored value.
 */
class BehaviouralSourceSpike162Test {
    private static final double[] STEPS = {100e-9, 50e-9, 25e-9, 12.5e-9};

    /** Tof/Test files/test comparator.asc (archive id 451): hysteresis B1 in the loop, comparator B2. */
    static CircuitModel comparator(double dt) {
        var model = model(dt, 200e-6);
        model.addCircuitComponent(dc("V1", 1, "n001", "0"));
        // V2 in 0 PULSE(0 2 0 99u 99u 2u 200u) as the identical native PWL, so the stimulus has no CONTROL delay.
        model.addCircuitComponent(pwl(model, "V2", new double[]{0, 99e-6, 101e-6, 200e-6}, new double[]{0, 2, 2, 0}, "in", "0"));
        model.addCircuitComponent(resistor("R2", 1e6, "n001", "0"));   // X1:R2 INV G 1Meg
        model.addCircuitComponent(resistor("R1", 10, "b2", "out"));    // X1:R1 N001 OUT 10
        model.addCircuitComponent(capacitor("C1", 10e-12, "out", "0")); // X1:C1 OUT G 10p
        // B1 HYS NINV V=IF(V(out) > (VHIGH+VLOW)/2, VHYS, 0)
        model.addControlComponent(volt("P.out", "out", "0", "vout"));
        model.addControlComponent(component(3, "K.half", new double[]{(5 + 0.1) / 2}, new String[0], "half"));
        model.addControlComponent(component(46, "GT.b1", new double[0], new String[]{"vout", "half"}, "b1gt"));
        model.addControlComponent(component(7, "G.b1", new double[]{0.1}, new String[]{"b1gt"}, "b1"));
        model.addCircuitComponent(signalSource(4, "B1", "b1", "hys", "in"));
        // B2 N001 G V=IF(V(HYS,INV)>0, VHIGH, VLOW) = VLOW + (VHIGH-VLOW)*[V(HYS,INV)>0]
        model.addControlComponent(volt("P.hys", "hys", "n001", "vhys"));
        model.addControlComponent(component(3, "K.zero", new double[]{0}, new String[0], "zero"));
        model.addControlComponent(component(46, "GT.b2", new double[0], new String[]{"vhys", "zero"}, "b2gt"));
        model.addControlComponent(component(7, "G.b2", new double[]{4.9}, new String[]{"b2gt"}, "b2span"));
        model.addControlComponent(component(3, "K.low", new double[]{0.1}, new String[0], "low"));
        model.addControlComponent(component(12, "S.b2", new double[0], new String[]{"b2span", "low"}, "b2"));
        model.addCircuitComponent(signalSource(4, "B2", "b2", "b2", "0"));
        model.addControlComponent(volt("P.in", "in", "0", "V(in)"));
        model.addControlComponent(volt("P.o", "out", "0", "V(out)"));
        model.addControlComponent(component(5, "scope", new double[0], new String[]{"V(in)", "V(out)"}));
        return model;
    }

    /** Tof/Test files/Transformer coupling.asc (archive id 438), XFMR half: B1 I=I(V1)*ratio, B2 V=V(1,2)*ratio. */
    static CircuitModel transformer(double dt, double load) {
        double k = 0.995, l1 = 606e-6, l2 = 37.5e-6;
        double lf = l1 * (1 - k * k), lm = l1 * k * k, ratio = 1 / k * Math.sqrt(l2 / l1);
        var model = model(dt, 100e-6);
        var sine = new double[21];
        sine[0] = 402;  // V2 in 0 SINE(0 1 100k)
        sine[20] = 1;
        sine[2] = 100e3;
        model.addCircuitComponent(component(4, "V2", sine, new String[]{"in"}, "0"));
        model.addCircuitComponent(resistor("R2", 10e-3, "in", "n002"));  // IV1 (0 V sense) merged into node in
        model.addCircuitComponent(component(2, "Lf", new double[]{lf, 0}, new String[]{"n002"}, "n003"));
        model.addCircuitComponent(component(2, "Lm", new double[]{lm, 0}, new String[]{"n003"}, "0"));
        model.addCircuitComponent(resistor("R1", load, "out1", "0"));  // authored 1k; 10 and 1 are derived loop-gain variants
        // X1 = XFMR(1=n003, 2=0, 3=out1, 4=0)
        model.addCircuitComponent(resistor("XR2", 1e6, "n003", "0"));
        model.addCircuitComponent(resistor("XR1", 1e-6, "s", "out1"));  // carries I(V1) of the subcircuit
        model.addControlComponent(volt("P.v12", "n003", "0", "v12"));
        model.addControlComponent(component(7, "G.b2", new double[]{ratio}, new String[]{"v12"}, "b2"));
        model.addCircuitComponent(signalSource(4, "XB2", "b2", "s", "0"));
        model.addControlComponent(amp("P.iv1", "XR1", "iv1"));
        model.addControlComponent(component(7, "G.b1", new double[]{ratio}, new String[]{"iv1"}, "b1"));
        model.addCircuitComponent(signalSource(5, "XB1", "b1", "n003", "0"));
        model.addControlComponent(volt("P.in", "in", "0", "V(in)"));
        model.addControlComponent(volt("P.n003", "n003", "0", "V(n003)"));
        model.addControlComponent(volt("P.out1", "out1", "0", "V(out1)"));
        model.addControlComponent(amp("P.lf", "Lf", "I(Lf)"));
        model.addControlComponent(component(5, "scope", new double[0],
                new String[]{"V(in)", "V(n003)", "V(out1)", "I(Lf)"}));
        return model;
    }

    @Test
    void writeSweeps() throws IOException {
        String out = System.getenv("SPIKE162_OUT");
        assumeTrue(out != null, "set SPIKE162_OUT to run the spike");
        for (double dt : STEPS) {
            write(run(comparator(dt)), Path.of(out, "451-gecko-dt" + nanos(dt) + ".csv"));
            write(run(transformer(dt, 1e3)), Path.of(out, "438-gecko-dt" + nanos(dt) + ".csv"));
            for (double load : new double[]{100, 30, 10, 1}) {
                var result = runAllowingFailure(transformer(dt, load));
                String stem = "438r" + (int) load + "-gecko-dt" + nanos(dt);
                if (result.isSuccess()) write(result, Path.of(out, stem + ".csv"));
                else Files.writeString(Path.of(out, stem + ".failed.txt"), result.getErrorMessage() + "\n");
            }
        }
    }

    private static String nanos(double dt) {
        return String.valueOf(dt * 1e9).replace(".0", "").replace('.', 'p') + "n";
    }

    private static CircuitModel model(double dt, double duration) {
        var model = new CircuitModel();
        model.setSolverType(SolverType.SOLVER_TRZ);
        model.setTimeStep(dt);
        model.setSimulationDuration(duration + dt);  // one extra step so the trace covers the declared stop
        return model;
    }

    private static CircuitModel.ComponentData resistor(String name, double ohms, String a, String b) {
        return component(1, name, new double[]{ohms}, new String[]{a}, b);
    }

    private static CircuitModel.ComponentData capacitor(String name, double farads, String a, String b) {
        return component(3, name, new double[]{farads, 0}, new String[]{a}, b);
    }

    private static CircuitModel.ComponentData dc(String name, double volts, String a, String b) {
        var values = new double[21];
        values[0] = 401;
        values[1] = volts;
        return component(4, name, values, new String[]{a}, b);
    }

    private static CircuitModel.ComponentData pwl(CircuitModel model, String name, double[] t, double[] v, String a, String b) {
        var values = new double[21];
        values[0] = 403;
        var data = component(4, name, values, new String[]{a}, b);
        long owner = 10000L + model.getCircuitComponents().size(), resource = 300000L + model.getResources().size();
        data.setParameter("uniqueObjectIdentifier", owner);
        data.getImportTokens().put("uniqueObjectIdentifier", Long.toString(owner));
        data.getImportTokens().put(PiecewiseLinearWaveform.RESOURCE_ID_TOKEN, Long.toString(resource));
        model.getResources().put(resource, new CircuitResource(resource, "pwl.bin", "pwl.bin",
                new PiecewiseLinearWaveform(t, v).toBytes(), List.of(owner)));
        return data;
    }

    private static CircuitModel.ComponentData signalSource(int type, String name, String signal, String a, String b) {
        var values = new double[21];
        values[0] = 400;
        var source = component(type, name, values, new String[]{a}, b);
        source.setParameterStrings(new String[]{signal});
        return source;
    }

    private static CircuitModel.ComponentData volt(String name, String a, String b, String output) {
        var probe = component(1, name, new double[0], new String[0], output);
        probe.setParameterStrings(new String[]{a, b});
        return probe;
    }

    private static CircuitModel.ComponentData amp(String name, String element, String output) {
        var probe = component(2, name, new double[0], new String[0], output);
        probe.setParameterStrings(new String[]{element});
        return probe;
    }

    private static SimulationResult run(CircuitModel model) {
        var result = runAllowingFailure(model);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        return result;
    }

    private static SimulationResult runAllowingFailure(CircuitModel model) {
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        return new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
    }

    private static void write(SimulationResult result, Path path) throws IOException {
        String[] names = result.getSignalNames();
        double[] time = result.getTimeArray();
        var text = new StringBuilder("time");
        for (String name : names) text.append(',').append(name);
        text.append('\n');
        for (int i = 0; i < time.length; i++) {
            text.append(time[i]);
            for (int s = 0; s < names.length; s++) text.append(',').append(result.getSignalData(s)[i]);
            text.append('\n');
        }
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
    }
}
