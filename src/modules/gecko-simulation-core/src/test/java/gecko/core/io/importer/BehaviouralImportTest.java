package gecko.core.io.importer;

import gecko.core.allg.AdaptiveStepSettings;
import gecko.core.allg.SolverFeatures;
import gecko.core.ac.AcComponent;
import gecko.core.ac.AcResult;
import gecko.core.ac.Complex;
import gecko.core.allg.SolverType;
import gecko.core.io.CircuitModel;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.ExecutionOptions;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import gecko.core.preparation.SolverOverrides;
import gecko.core.simulation.HeadlessSimulationEngine;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;

/** LTspice B elements and the stock bv and bi symbols import to the opt-in behavioural law (ADR-0033). */
class BehaviouralImportTest {
    /**
     * Archive id 438 (Tof/Test files/Transformer coupling.asc) with its XFMR subcircuit flattened by hand, and the
     * derived 1 ohm load that puts B1 in the loop.
     */
    private static final String TRANSFORMER = """
            * Transformer coupling, X1 = XFMR flattened
            .param k=0.995
            .param L1=606u
            .param L2=37.5u
            .param Lf={L1*(1-k**2)}
            .param Lm={L1*k**2}
            .param N={(1/k)*sqrt(L2/L1)}
            V2 in 0 SINE(0 1 100k)
            VIV1 in N001 0
            R2 N002 N001 10m
            Lf N002 N003 {Lf}
            Lm N003 0 {Lm}
            R1 out1 0 1
            BX1 N003 0 I=I(VX1)*{N}
            BX2 X1N001 0 V=V(N003,0)*{N}
            VX1 X1N001 X1N002 0
            RX1 out1 X1N002 1u
            RX2 N003 0 1Meg
            .tran 0 100u 0 100n
            """;

    @TempDir Path directory;

    @Test
    void bElementsStayUnsupportedWithoutTheOption() {
        var model = new SpiceImporter().convert(TRANSFORMER, "transformer.cir");
        assertEquals(List.of("BX1", "BX2"), model.getConversionIssues().stream()
                .filter(issue -> issue.code().equals("UNSUPPORTED_ELEMENT")).map(issue -> issue.component()).toList());
    }

    @Test
    void flatTransientTransformerKeepsTheSameStepAndTheLoadedAmplitude() throws Exception {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(TRANSFORMER, "transformer.cir");
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var law = (AcComponent.Behavioural) component(model, "BX2").getAcComponent().law();
        String n003 = component(model, "Lm").getTerminalXLabels()[0];
        assertEquals("V(" + n003 + ",0)*{N}", law.expression());
        model.setSolverType(SolverType.SOLVER_TRZ);
        model.setSimulationDuration(model.getSimulationDuration() + model.getTimeStep());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        var names = Arrays.asList(result.getSignalNames());
        float[] out1 = result.getSignalData(names.indexOf("V_" + component(model, "R1").getTerminalXLabels()[0]));
        float[] node = result.getSignalData(names.indexOf("V_" + n003));
        double[] time = result.getTimeArray();
        double ratio = (1 / 0.995) * Math.sqrt(37.5 / 606), peak = 0;
        for (int i = 0; i < time.length; i++) {
            // B2 in the same step: V(out1) = N V(N003) R1 / (R1 + 1u).
            assertEquals(ratio * node[i] / (1 + 1e-6), out1[i], 1e-6 + 1e-5 * Math.abs(out1[i]), "t=" + time[i]);
            if (time[i] >= 80e-6) peak = Math.max(peak, Math.abs(out1[i]));
        }
        // The imported SINE source runs through CONTROL and lags by its own steps, so compare the loaded amplitude.
        List<String> reference;
        try (InputStream stream = getClass().getResourceAsStream("/behavioural/438r1-ltspice.csv")) {
            reference = new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().skip(1).toList();
        }
        double expected = reference.stream().map(line -> line.split(","))
                .filter(fields -> Double.parseDouble(fields[0]) >= 80e-6)
                .mapToDouble(fields -> Math.abs(Double.parseDouble(fields[1]))).max().orElseThrow();
        assertEquals(expected, peak, 0.01 * expected);
    }

    /** A probe without a second node reads ground, although an imported netlist solves against another reference node. */
    @ParameterizedTest
    @CsvSource({
            "V=V(in)*2, 10", "'V=V(in,0)*2', 10", "V=V(in)*2+1, 11", "V=V(in)*V(mid), 12.5", "I=-V(in)*2m, 10"})
    void singleEndedProbesReadGroundInTransient(String law, double expected) {
        for (var solver : List.of(SolverType.SOLVER_BE, SolverType.SOLVER_TRZ)) {
            var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                    * single-ended probes
                    V1 in 0 5
                    R1 in mid 1k
                    R2 mid 0 1k
                    B1 out 0 %s
                    R3 out 0 1k
                    .tran 0 10u 0 1u
                    """.formatted(law), "probe.cir");
            assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
            model.setSolverType(solver);
            var preparation = new CircuitPreparation();
            var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
            var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
            var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
            assertTrue(result.isSuccess(), result.getErrorMessage());
            float[] out = result.getSignalData(Arrays.asList(result.getSignalNames())
                    .indexOf("V_" + component(model, "R3").getTerminalXLabels()[0]));
            assertEquals(expected, out[out.length - 1], 1e-4, law + " " + solver);
        }
    }

    @Test
    void stockBvAndBiSymbolsSolveTheirLawsInAc() throws Exception {
        for (String name : List.of("voltage", "current", "res", "bv", "bi")) {
            try (var resource = getClass().getResourceAsStream("/ltspice-hierarchy/" + name + ".asy")) {
                Files.copy(java.util.Objects.requireNonNull(resource), directory.resolve(name + ".asy"));
            }
        }
        var input = Files.writeString(directory.resolve("behavioural.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 in
                FLAG 0 96 0
                FLAG 160 16 out
                FLAG 160 96 0
                FLAG 256 16 out
                FLAG 256 96 0
                FLAG 400 0 cur
                FLAG 400 80 0
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value AC 1
                SYMBOL bv 160 0 R0
                SYMATTR InstName B1
                SYMATTR Value V=V(IN)*2
                SYMBOL res 240 0 R0
                SYMATTR InstName R1
                SYMATTR Value 1k
                SYMBOL bi 400 0 R0
                SYMATTR InstName B2
                SYMATTR Value I=V(in)*1m
                SYMBOL res 384 -16 R0
                SYMATTR InstName R2
                SYMATTR Value 1k
                TEXT 0 200 Left 2 !.ac dec 1 1k 1k
                """);
        var plain = new LtspiceImporter().convert(input, directory);
        assertTrue(plain.getConversionIssues().stream().anyMatch(issue -> issue.code().equals("UNSUPPORTED_SYMBOL")));
        var model = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(input, directory);
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString());
        var result = ready.execution().acPlan().execute();
        assertEquals(new Complex(2, 0), voltage(result, "out"));
        assertEquals(-1, voltage(result, "cur").real(), 1e-12);
    }

    @Test
    void valueFormsOfEAndGAreBehaviouralOnlyWithTheOption() {
        String netlist = """
                * E and G value forms
                V1 in 0 AC 1
                E1 out 0 value={2*V(in)} ; comment
                R1 out 0 1k
                G1 0 cur value={V(in)*1m}
                R2 cur 0 1k
                C1 cur 0 Q=x*1p
                .ac dec 1 1k 1k
                """;
        var plain = new SpiceImporter().convert(netlist, "value.cir");
        assertEquals(List.of("E1", "G1", "C1"), plain.getConversionIssues().stream()
                .filter(issue -> issue.code().equals("MALFORMED_ELEMENT")).map(issue -> issue.component()).toList());
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(netlist, "value.cir");
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var e1 = (AcComponent.Behavioural) component(model, "E1").getAcComponent().law();
        var g1 = (AcComponent.Behavioural) component(model, "G1").getAcComponent().law();
        assertFalse(e1.current());
        assertTrue(g1.current());
        assertTrue(e1.expression().startsWith("{2*V(") && !e1.expression().contains(";"), e1.expression());
    }

    @Test
    void stockEpolyAndGpolySolveTheirValueLawsInAc() throws Exception {
        for (String name : List.of("voltage", "current", "res")) {
            try (var resource = getClass().getResourceAsStream("/ltspice-hierarchy/" + name + ".asy")) {
                Files.copy(java.util.Objects.requireNonNull(resource), directory.resolve(name + ".asy"));
            }
        }
        // Misc\\Epoly has the pins of voltage; Misc\\Gpoly has + at (0,96) and - at (0,16), like g.
        var input = Files.writeString(directory.resolve("poly.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 in
                FLAG 0 96 0
                FLAG 160 16 out
                FLAG 160 96 0
                FLAG 256 16 out
                FLAG 256 96 0
                FLAG 400 16 cur
                FLAG 400 96 0
                FLAG 512 16 cur
                FLAG 512 96 0
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value AC 1
                SYMBOL Misc\\\\Epoly 160 0 R0
                SYMATTR InstName EC
                SYMATTR Value Value={Limit(2*V(in),-1,1.5)} ; EC
                SYMBOL res 240 0 R0
                SYMATTR InstName R1
                SYMATTR Value 1k
                SYMBOL Misc\\\\Gpoly 400 0 R0
                SYMATTR InstName GA
                SYMATTR Value Value={V(in)*1m}
                SYMBOL res 496 0 R0
                SYMATTR InstName R2
                SYMATTR Value 1k
                TEXT 0 200 Left 2 !.ac dec 1 1k 1k
                """);
        var plain = new LtspiceImporter().convert(input, directory);
        assertFalse(plain.getConversionIssues().isEmpty());
        var model = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(input, directory);
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString());
        var result = ready.execution().acPlan().execute();
        // The input has no DC bias, so the limit selects 2*V(in).
        assertEquals(new Complex(2, 0), voltage(result, "out"));
        // G drives its current from + through the source to -, here into cur.
        assertEquals(1, voltage(result, "cur").real(), 1e-12);
    }

    /** An H or F source is a gain times the current of a voltage source. The values are from LTspice 26.1.1. */
    @Test
    void stockHAndFSourcesReadTheCurrentOfAVoltageSource() throws Exception {
        for (String name : List.of("voltage", "current", "res", "cap")) {
            try (var resource = getClass().getResourceAsStream("/ltspice-hierarchy/" + name + ".asy")) {
                Files.copy(java.util.Objects.requireNonNull(resource), directory.resolve(name + ".asy"));
            }
        }
        var input = Files.writeString(directory.resolve("sensed.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 in
                FLAG 0 96 0
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value 2 AC 1
                FLAG 100 16 in
                FLAG 100 96 a
                SYMBOL res 84 0 R0
                SYMATTR InstName R1
                SYMATTR Value 1k
                FLAG 200 16 a
                FLAG 200 96 b
                SYMBOL voltage 200 0 R0
                SYMATTR InstName VS
                SYMATTR Value 0
                FLAG 300 0 b
                FLAG 300 64 0
                SYMBOL cap 284 0 R0
                SYMATTR InstName C1
                SYMATTR Value 100n
                FLAG 400 16 b
                FLAG 400 96 0
                SYMBOL res 384 0 R0
                SYMATTR InstName R4
                SYMATTR Value 1k
                FLAG 500 16 h
                FLAG 500 96 0
                SYMBOL h 500 0 R0
                SYMATTR InstName H1
                SYMATTR Value VS {g}
                FLAG 600 16 h
                FLAG 600 96 0
                SYMBOL res 584 0 R0
                SYMATTR InstName R2
                SYMATTR Value 1k
                FLAG 700 0 f
                FLAG 700 80 0
                SYMBOL f 700 0 R0
                SYMATTR InstName F1
                SYMATTR Value 3
                SYMATTR SpiceModel VS
                FLAG 800 16 f
                FLAG 800 96 0
                SYMBOL res 784 0 R0
                SYMATTR InstName R3
                SYMATTR Value 100
                TEXT 0 200 Left 2 !.param g=60
                TEXT 0 240 Left 2 !.ac dec 1 1k 10k
                """);
        assertFalse(new LtspiceImporter().convert(input, directory).getConversionIssues().isEmpty());
        var model = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(input, directory);
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString());
        var result = ready.execution().acPlan().execute();
        assertEquals(0, voltage(result, "h").subtract(new Complex(0.03269490487061174, 0.00857814862640566)).abs(), 1e-7);
        assertEquals(0, voltage(result, "f").subtract(new Complex(-0.1634745243530587, -0.042890743132028286)).abs(), 1e-6);
    }

    @Test
    void chargeDefinedCapacitorsUseDqDxAtTheBiasInAc() {
        String netlist = """
                * charge-defined capacitors, measured against LTspice 26.1.1
                V1 in 0 DC 2 AC 1
                R1 in a 1k
                C1 a 0 Q=1u*x*x
                V2 c 0 DC 3 AC 1
                R2 c b 1k
                C2 b 0 Q=If(V(c)>2,1u,1n)*x*V(c) ; no transcapacitance to c
                .ac dec 1 1k 1k
                """;
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(netlist, "charge.cir");
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var owned = component(model, "C1").getAcComponent();
        String a = component(model, "R1").getTerminalYLabels()[0];
        assertEquals(new AcComponent.Charge("1u*V(" + a + ",0)*V(" + a + ",0)"), owned.law());
        assertEquals(owned, gecko.core.io.AcMetadataCodec.decodeComponent(gecko.core.io.AcMetadataCodec.encode(owned)));
        var result = run(model);
        var s = new Complex(0, 2 * Math.PI * 1e3);
        String b = component(model, "R2").getTerminalYLabels()[0];
        // C1 = 2u * 2 V; C2 = 1u * V(c) = 3u, with V(c) held at its bias.
        assertEquals(0, voltage(result, a).subtract(Complex.ONE.divide(Complex.ONE.add(s.scale(1e3 * 4e-6)))).abs(), 1e-12);
        assertEquals(0, voltage(result, b).subtract(Complex.ONE.divide(Complex.ONE.add(s.scale(1e3 * 3e-6)))).abs(), 1e-12);

        var tran = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES))
                .convert(netlist.replace(".ac dec 1 1k 1k", ".tran 1u 1m"), "charge.cir");
        assertTrue(tran.getConversionIssues().stream().anyMatch(issue -> issue.component().equals("C1")
                && issue.message().equals("A charge-defined capacitor (Q=f(x)) requires AC analysis.")));
        var own = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(netlist.replace("Q=1u*x*x", "Q=1u*x+1u*V(a)"), "charge.cir");
        var preparation = new CircuitPreparation();
        var rejected = preparation.prepare(preparation.capture(own), PreparationRequest.defaults());
        assertTrue(rejected.report().toString().contains("The charge of C1 reads its own terminal voltages other than through x."),
                rejected.report().toString());
    }

    private static AcResult run(CircuitModel model) {
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString());
        return ready.execution().acPlan().execute();
    }

    private static Complex voltage(AcResult result, String label) {
        return result.groups().stream().filter(group -> group.aliases().stream().anyMatch(label::equalsIgnoreCase))
                .findFirst().orElseThrow(() -> new AssertionError("no node " + label)).voltageV().getFirst();
    }

    private static CircuitModel.ComponentData component(CircuitModel model, String name) {
        return model.getCircuitComponents().stream().filter(data -> data.getName().equals(name)).findFirst().orElseThrow();
    }

    private static final String GATES = """
            Version 4
            SHEET 1 880 680
            WIRE 96 96 0 96
            WIRE 96 128 0 128
            WIRE 320 112 160 112
            WIRE 160 256 112 256
            WIRE 112 256 112 160
            WIRE 480 144 448 144
            FLAG 0 96 a
            FLAG 0 128 b
            FLAG 0 176 0
            FLAG 0 208 0
            FLAG 160 256 com
            FLAG 160 336 0
            FLAG 480 144 nd
            FLAG 480 224 0
            FLAG 320 192 0
            SYMBOL voltage 0 80 R0
            SYMATTR InstName V1
            SYMATTR Value PWL(0 0 10u 5)
            SYMBOL voltage 0 112 R0
            SYMATTR InstName V2
            SYMATTR Value 4
            SYMBOL voltage 160 240 R0
            SYMATTR InstName V3
            SYMATTR Value 1
            SYMBOL Digital\\\\and 128 64 R0
            SYMATTR InstName A1
            SYMATTR Value Vhigh=5 Vlow=100m
            SYMATTR Value2 Ref=2
            SYMBOL Digital\\\\buf 384 64 R0
            SYMATTR InstName A2
            SYMATTR Value Vhigh=5 Ref=2.5 %s
            WIRE 384 128 320 112
            SYMBOL res 304 96 R0
            SYMATTR InstName R1
            SYMATTR Value 1k
            SYMBOL res 464 128 R0
            SYMATTR InstName R2
            SYMATTR Value 9
            TEXT 0 400 Left 2 !.tran 0 10u 0 10n
            """;

    /** Levels, the 1 Ohm output resistance and the use of the common pin are as measured in LTspice 26.1.1. */
    @ParameterizedTest
    @CsvSource({"'', 6e-6", "Td=1.005u, 7.005e-6"})
    void digitalGatesSwitchAtTheReferenceAndAfterTheDelay(String delay, double fall) throws Exception {
        var model = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert(GATES.formatted(delay), "gates.asc");
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        assertEquals(List.of("BA1_Q", "BA2_NQ"), model.getCircuitComponents().stream().map(data -> data.getName())
                .filter(name -> name.startsWith("B")).toList());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        var names = Arrays.asList(result.getSignalNames());
        float[] and = result.getSignalData(names.indexOf("V_" + component(model, "R1").getTerminalXLabels()[0]));
        float[] inverted = result.getSignalData(names.indexOf("V_nd"));
        double[] time = result.getTimeArray();
        for (int i = 2; i < time.length; i++) {
            // V(a) = 0.5 V/us passes V(com) + Ref = 3 V at 6 us.
            if (Math.abs(time[i] - 6e-6) > 25e-9) assertEquals((time[i] < 6e-6 ? 1.1 : 6) / 1.001, and[i], 1e-3, "t=" + time[i]);
            if (Math.abs(time[i] - fall) > 35e-9) assertEquals(time[i] < fall ? 4.5 : 0, inverted[i], 1e-3, "t=" + time[i]);
        }
    }

    /** The law has no solution at any step width: V(a) above 0.5 V asks for 0 V, and below for 1 V. */
    @ParameterizedTest
    @CsvSource({"DC, 1, does not settle to a DC operating point", "FIXED, 1, did not converge", "ADAPTIVE, 1, did not converge",
            "DC, 1T, does not settle to a DC operating point", "FIXED, 1T, did not converge"})
    void aLawWithoutASolutionStopsTheRun(String start, String high, String message) throws Exception {
        // From 0.5 us, so that the run commits steps before it fails.
        String law = start.equals("DC") ? "if(V(a)>0.5,0,1)" : "if(time<0.5u,0,if(V(a)>0.5,0,1))";
        var none = SolverFeatures.none();
        // A large voltage elsewhere must not make the residual look like a rounding error.
        var result = run("B1 a 0 V=" + law + "\nR1 a 0 1k\nV1 high 0 " + high + "\nR2 high 0 1T\n", switch (start) {
            case "DC" -> none.withDcOperatingPoint(true);
            case "FIXED" -> none;
            default -> none.withAdaptiveStep(new AdaptiveStepSettings(1e-3));
        });
        assertFalse(result.isSuccess());
        assertTrue(result.getErrorMessage().contains(message), result.getErrorMessage());
    }

    /** Like LTspice, the DC start holds an inductor at its initial current: 2 A in 3 Ohm. */
    @Test
    void theDcStartHoldsAnInitialInductorCurrent() throws Exception {
        var result = run("B1 in 0 V=5\nL1 in a 1 IC=2\nR1 a 0 3\n", SolverFeatures.none().withDcOperatingPoint(true));
        assertTrue(result.isSuccess(), result.getErrorMessage());
        double[] start = java.util.stream.IntStream.range(0, 2).mapToDouble(signal -> result.getSignalData(signal)[0]).sorted().toArray();
        assertArrayEquals(new double[]{5, 6}, start, 1e-3);
    }

    private static gecko.core.simulation.SimulationResult run(String parts, SolverFeatures features) throws Exception {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES))
                .convert("* parts\n" + parts + ".tran 100n 1u\n.end\n", "parts.cir");
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var preparation = new CircuitPreparation();
        var request = new PreparationRequest(new SolverOverrides(null, null, null, features),
                PreparationRequest.defaults().parameters());
        var prepared = preparation.prepare(preparation.capture(model), request);
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        return new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
    }

    /** As measured in LTspice 26.1.1: a delayed value is 0 before a start with UIC. */
    @ParameterizedTest
    @CsvSource({"'', 3", "uic, 0"})
    void aDelayStartsFromZeroOnlyWithUic(String uic, double early) throws Exception {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                * delay of a constant
                V1 in 0 3
                B1 a 0 V=delay(V(in),1u)
                R1 a 0 1k
                .tran 0 2u 0 100n %s
                .end
                """.formatted(uic), "delay.cir");
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        float[] delayed = result.getSignalData(Arrays.asList(result.getSignalNames()).indexOf("V_" + component(model, "R1").getTerminalXLabels()[0]));
        assertEquals(early, delayed[5], 1e-6);
        assertEquals(3, delayed[delayed.length - 1], 1e-6);
    }

    /** Each source is its own path to ground, so the solver must not add a reference conductance to its node. */
    @Test
    void sourcesThatConductKeepTheirLevelsWithoutAResistor() throws Exception {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                * two outputs of 1 Ohm
                V1 in 0 5
                B1 a 0 I=V(a)-if(V(in)>=2.5,5,0)
                B2 b 0 I=V(b)-if(V(in)>=2.5,3,0)
                .tran 100n 2u
                .end
                """, "outputs.cir");
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        double[] levels = Arrays.stream(result.getSignalNames()).mapToInt(Arrays.asList(result.getSignalNames())::indexOf)
                .mapToDouble(signal -> result.getSignalData(signal)[10]).sorted().toArray();
        assertArrayEquals(new double[]{3, 5, 5}, levels, 1e-6);
    }

    /** Without R1, only the two gates connect the net between them, and the sheet has no label for it. */
    @Test
    void aGateReadsANetThatOnlyGatesConnect() throws Exception {
        String resistor = """
                SYMBOL res 304 96 R0
                SYMATTR InstName R1
                SYMATTR Value 1k
                """;
        assertTrue(GATES.contains(resistor) && GATES.contains("FLAG 320 192 0\n"));
        var model = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES))
                .convert(GATES.formatted("").replace(resistor, "").replace("FLAG 320 192 0\n", ""), "net.asc");
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        float[] inverted = result.getSignalData(Arrays.asList(result.getSignalNames()).indexOf("V_nd"));
        assertEquals(4.5, inverted[2], 1e-3);
        assertEquals(0, inverted[inverted.length - 1], 1e-3);
    }

    @Test
    void digitalGateRefusesAnUnknownParameterAndADelayInAc() throws Exception {
        var importer = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES));
        assertTrue(importer.convert(GATES.formatted("Trise=1n"), "gates.asc").getConversionIssues().stream()
                .anyMatch(issue -> "A2".equals(issue.component()) && issue.message().contains("Vhigh, Vlow, Ref and Td")));
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                * delay in AC
                V1 in 0 AC 1
                B1 out 0 V=delay(V(in),1u)
                R1 out 0 1k
                .ac dec 1 1k 1k
                """, "delay.cir");
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        assertFalse(prepared instanceof PreparationResult.Ready);
        assertTrue(prepared.report().toString().contains("Use time, delay() and schmitt() only in a transient analysis."), prepared.report().toString());
    }

    /** A delay of 2.5 steps, and a delay that is shorter than one step. */
    @ParameterizedTest
    @CsvSource({"250n", "30n", "0"})
    void delayFollowsARamp(String delay) {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                * ramp
                V1 in 0 PWL(0 0 10u 10)
                R1 in 0 1k
                B1 out 0 V=delay(V(in),%s)
                R2 out 0 1k
                .tran 0 10u 0 100n
                """.formatted(delay), "ramp.cir");
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString());
        var result = new HeadlessSimulationEngine().runSimulation(ready.execution(), ExecutionOptions.defaults(), () -> false);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        var names = Arrays.asList(result.getSignalNames());
        float[] in = result.getSignalData(names.indexOf("V_" + component(model, "R1").getTerminalXLabels()[0]));
        float[] out = result.getSignalData(names.indexOf("V_" + component(model, "R2").getTerminalXLabels()[0]));
        double expected = gecko.core.io.importer.SpiceValue.evaluate(delay, java.util.Map.of()) * 1e6;
        for (int i = 10; i < in.length; i++) assertEquals(in[i] - expected, out[i], 1e-4, "sample " + i);
    }
}
