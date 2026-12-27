package gecko.core.ac;

import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.CircuitModel;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.LtspiceImporter;
import gecko.core.io.importer.SpiceImporter;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Behavioural sources linearised at the DC operating point (ADR-0033). Each deck carries 0 V and 0 A placeholders
 * that receive the law, as the importer will once it maps B elements.
 */
class BehaviouralAcTest {

    /** Archive id 438 in AC: the XFMR subcircuit, B1 {@code I=I(V1)*ratio} and B2 {@code V=V(1,2)*ratio}. */
    private static final String TRANSFORMER = """
            .ac dec 5 1k 1Meg
            .param k=0.995
            .param ratio={(1/k)*sqrt(37.5u/606u)}
            V2 in 0 AC 1
            VIV1 in n001 0
            R2 n002 n001 10m
            Lf n002 n003 {606u*(1-k**2)} Rser=1m
            Lm n003 0 {606u*k**2} Rser=1m
            IB1 n003 0 0
            VB2 x1n001 0 0
            V1 x1n001 x1n002 0
            RX1 out1 x1n002 1u
            RX2 n003 0 1Meg
            R1 out1 0 1k
            """;

    @Test
    void transformerMatchesTheIdealTransformerAnalytically() throws Exception {
        var model = withLaws(TRANSFORMER, nodes -> Map.of("IB1", new AcComponent.Behavioural("I(V1)*{ratio}", true),
                "VB2", new AcComponent.Behavioural("V(" + nodes.apply("Lm", 0) + ",0)*{ratio}", false)));
        String out1 = node(model, "R1", 0);
        var result = solve(roundTrip(model));
        double k = 0.995, ratio = (1 / k) * Math.sqrt(37.5e-6 / 606e-6), lf = 606e-6 * (1 - k * k), lm = 606e-6 * k * k;
        for (int i = 0; i < result.frequencyHz().size(); i++) {
            var s = new Complex(0, 2 * Math.PI * result.frequencyHz().get(i));
            var reflected = new Complex(ratio * ratio / (1e3 + 1e-6), 0);
            var shunt = Complex.ONE.divide(s.scale(lm).add(new Complex(1e-3, 0))).add(new Complex(1e-6, 0)).add(reflected);
            var series = s.scale(lf).add(new Complex(1e-3 + 10e-3, 0));
            var v3 = Complex.ONE.divide(Complex.ONE.add(series.multiply(shunt)));
            var out1Voltage = v3.scale(ratio * 1e3 / (1e3 + 1e-6));
            assertClose(out1Voltage, voltage(result, out1, i), 1e-9);
            assertClose(v3.multiply(reflected), current(result, "IB1", i), 1e-6);
        }
    }

    @Test
    void productsAndIfLineariseAtTheBias() {
        var model = withLaws("""
                .ac dec 1 1k 1k
                Va a 0 10
                Vd d 0 DC 0.4 AC 1
                Vs a s 0
                Rs s 0 5
                IB1 c 0 0
                Rc c 0 1
                VB2 o 0 0
                Ro o 0 1k
                VB3 e 0 0
                Re e 0 1k
                """, nodes -> {
                    String a = "V(" + nodes.apply("Va", 0) + ")", d = "V(" + nodes.apply("Vd", 0) + ")";
                    return Map.of("IB1", new AcComponent.Behavioural("I(Vs)*" + d, true),
                            "VB2", new AcComponent.Behavioural(a + "*" + d, false),
                            "VB3", new AcComponent.Behavioural("IF(" + d + "/2>0.99,0.99," + d + "/2)", false));
                });
        var result = solve(model);
        // d(I(Vs) V(d)) = 2 A * vd; d(V(a) V(d)) = 10 V * vd; the unclamped branch of IF has slope 1/2.
        assertClose(new Complex(2, 0), current(result, "IB1", 0), 1e-12);
        assertClose(new Complex(-2, 0), voltage(result, node(model, "Rc", 0), 0), 1e-12);
        assertClose(new Complex(10, 0), voltage(result, node(model, "Ro", 0), 0), 1e-12);
        assertClose(new Complex(0.5, 0), voltage(result, node(model, "Re", 0), 0), 1e-12);
    }

    @Test
    void rejectsAnUnknownNodeAndAMissingBranchCurrent() {
        for (String expression : new String[]{"V(nowhere)", "I(Rs)"}) {
            var model = withLaws("""
                    .ac dec 1 1k 1k
                    Va a 0 AC 1
                    Rs a 0 5
                    VB2 o 0 0
                    Ro o 0 1k
                    """, nodes -> Map.of("VB2", new AcComponent.Behavioural(expression, false)));
            var error = assertThrows(IllegalArgumentException.class, () -> new AcExecutionPlan(model));
            assertTrue(error.getMessage().toLowerCase().contains(expression.substring(2, expression.length() - 1).toLowerCase()),
                    error.getMessage());
        }
    }

    /** The averaged buck-boost of archive id 078 in a slow voltage loop. LTspice needs source stepping (issue #230). */
    @Test
    void settlesAnAveragedConverterInAClosedLoop() {
        assertClosedLoopGain(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES), "");
        // A transistor on the input selects the bias solver for transistors.
        assertClosedLoopGain(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES, OptInLaw.BIPOLAR_TRANSISTORS), """
                Rb a base 100k
                Q1 a base e 0 QN
                Re e 0 1k
                .model QN NPN(Is=1e-14 Bf=100)
                """);
    }

    private static void assertClosedLoopGain(ImportChoices choices, String load) {
        var model = new SpiceImporter(choices).convert("""
                .ac dec 1 1 10
                Vin a 0 40
                L1 c xl 250u Rser=1m
                Rl xl 0 50m
                C1 out esr 680u
                Resr esr 0 10m
                R1 out 0 6
                B5 amp 0 V=10k*(12+v(out))
                Lol amp filt 100k Rser=1m
                Rol filt err 100m
                Col err inj 1k
                Vac inj 0 0 AC 1
                B1 d 0 V=limit(v(err)/2,0.05,0.95)
                B2 dp 0 V=limit(2*250u*100k*i(Vs)/(v(d)*v(a,cx)+1u)-v(d),0.05,1-v(d))
                B3 a out I=v(d)/(v(d)+v(dp))*i(Vs)
                B4 cx out V=v(d)/(v(d)+v(dp))*v(a,out)
                Vs cx cz 0
                Rs cz c 1m
                """ + load, "loop.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        String out = node(model, "R1", 0);
        // The volt-second balance with 52 mOhm in series: Vout = -Vin D / ((1 - D) (1 + 52m / (6 (1 - D)^2))).
        DoubleUnaryOperator law = duty ->
                -40 * duty / ((1 - duty) * (1 + 0.052 / (6 * (1 - duty) * (1 - duty))));
        double low = 0.05, high = 0.5;
        while (high - low > 1e-12) {
            double duty = (low + high) / 2;
            if (law.applyAsDouble(duty) > -12) low = duty; else high = duty;
        }
        double slope = (law.applyAsDouble(low + 1e-6) - law.applyAsDouble(low - 1e-6)) / 2e-6;
        assertClose(new Complex(slope / 2, 0), voltage(solve(model), out, 0), 1e-3);
    }

    /** As measured in LTspice 26.1.1, IC= holds a capacitor in the bias through 1 mOhm: V(b) = 3.000004 V (ADR-0041). */
    @Test
    void holdsACapacitorAtItsInitialVoltageInTheBias() throws Exception {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                .ac dec 1 1 10
                .param start=3
                V1 a 0 10
                R1 a b 1k
                R2 b 0 1k
                C1 b 0 1u IC={start}
                V2 in 0 0 AC 1
                B1 out 0 V=v(b)*v(in)
                R3 out 0 1k
                """, "held.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        // The slope of the output is V(b). Without the hold, V(b) is 5 V.
        double held = (3 + 1e-3 * 10 / 1e3) / (1 + 1e-3 * 2 / 1e3);
        assertEquals(3.000004, held, 1e-9);
        assertClose(new Complex(held, 0), voltage(solve(roundTrip(model)), node(model, "R3", 0), 0), 1e-9);
    }

    /** As measured in LTspice 26.1.1, the bias uses H(0) = 3 of the low-pass gain and 0 for the integrator. */
    @Test
    void biasesALaplaceSourceWithItsGainAtDc() throws Exception {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                .ac dec 1 1 10
                V1 a 0 2
                E1 low 0 a 0 Laplace=3/(1+s*1m)
                R1 low 0 1k
                E2 integral 0 a 0 Laplace=1/s
                R2 integral 0 1k
                V2 in 0 0 AC 1
                B1 out 0 V=(v(low)+v(integral))*v(in)
                R3 out 0 1k
                """, "laplace.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        // The slope of the output is V(low) + V(integral).
        assertClose(new Complex(6, 0), voltage(solve(roundTrip(model)), node(model, "R3", 0), 0), 1e-9);
    }

    /** LTspice reads the pin name GND as a net of the sheet. Here the net is at one third of the input. */
    @Test
    void readsASheetPinNamedGndAsALocalNet(@TempDir Path directory) throws Exception {
        for (String name : List.of("res.asy", "voltage.asy", "bv.asy")) {
            try (var stock = getClass().getResourceAsStream("/ltspice-hierarchy/" + name)) {
                Files.write(directory.resolve(name), stock.readAllBytes());
            }
        }
        Files.writeString(directory.resolve("divider.asy"), """
                Version 4
                SymbolType BLOCK
                PIN 0 0 LEFT 8
                PINATTR PinName IN
                PINATTR SpiceOrder 1
                PIN 0 64 LEFT 8
                PINATTR PinName GND
                PINATTR SpiceOrder 2
                """);
        Files.writeString(directory.resolve("divider.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 16 16 IN
                FLAG 16 96 mid
                FLAG 128 16 mid
                FLAG 128 96 GND
                FLAG 240 16 out
                FLAG 240 96 0
                FLAG 352 16 out
                FLAG 352 96 0
                SYMBOL res 0 0 R0
                SYMATTR InstName Ra
                SYMATTR Value 1k
                SYMBOL res 112 0 R0
                SYMATTR InstName Rb
                SYMATTR Value 1k
                SYMBOL bv 240 0 R0
                SYMATTR InstName B1
                SYMATTR Value V=V(mid,GND)
                SYMBOL res 336 0 R0
                SYMATTR InstName Rout
                SYMATTR Value 1k
                """);
        var source = Files.writeString(directory.resolve("root.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 in
                FLAG 0 96 0
                FLAG 128 16 g
                FLAG 128 96 0
                FLAG 304 0 in
                FLAG 304 64 g
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value 0 AC 1
                SYMBOL res 112 0 R0
                SYMATTR InstName Rg
                SYMATTR Value 1k
                SYMBOL divider 304 0 R0
                SYMATTR InstName X1
                TEXT 0 200 Left 2 !.ac dec 1 10 100
                """);
        var model = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES))
                .convert(source, directory, List.of(directory), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C);
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        var result = solve(model);
        assertClose(new Complex(1.0 / 3, 0), voltage(result, node(model, "Rg", 0), 0), 1e-9);
        var out = result.groups().stream().filter(group -> group.members().contains(new AcResult.Member("X1:Rout", 1)))
                .findFirst().orElseThrow().voltageV().getFirst();
        assertClose(new Complex(1.0 / 3, 0), out, 1e-9);
    }

    /** The symbol calls a subcircuit of a library. The path is relative to the schematic, and it has other letter cases. */
    @Test
    void importsASubcircuitOfALibraryInTheProject(@TempDir Path project) throws Exception {
        for (String name : List.of("res.asy", "voltage.asy", "bv.asy")) {
            try (var stock = getClass().getResourceAsStream("/ltspice-hierarchy/" + name)) {
                Files.write(project.resolve(name), stock.readAllBytes());
            }
        }
        Files.writeString(project.resolve("half.asy"), """
                Version 4
                SymbolType BLOCK
                PIN 0 0 LEFT 8
                PINATTR PinName output
                PINATTR SpiceOrder 1
                PIN 0 64 LEFT 8
                PINATTR PinName input
                PINATTR SpiceOrder 2
                """);
        Files.createDirectory(project.resolve("Models"));
        Files.writeString(project.resolve("Models/Half.lib"), """
                * a source of half the input with a series resistance
                .subckt HALF 1 CTRL
                R1 1 1x
                + {Series} ; ohm
                B1 1x 0 V= V(CTRL)/2
                .ENDS
                """);
        String sheet = """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 in
                FLAG 0 96 0
                FLAG 128 16 out
                FLAG 128 96 0
                FLAG 304 0 out
                FLAG 304 64 in
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value 0 AC 1
                SYMBOL res 112 0 R0
                SYMATTR InstName Rl
                SYMATTR Value 1k
                SYMBOL half 304 0 R0
                SYMATTR InstName U1
                SYMATTR Prefix X1
                SYMATTR Value HALF
                SYMATTR Value2 series=1k
                TEXT 0 200 Left 2 !.ac dec 1 10 100
                TEXT 0 240 Left 2 !.LIB ..\\models\\half.lib
                """;
        Files.createDirectory(project.resolve("Circuits"));
        var source = Files.writeString(project.resolve("Circuits/root.asc"), sheet);
        var importer = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES));
        var model = importer.convert(source, project, List.of(project), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C);
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        assertTrue(model.getAcProvenance().dependencySha256().containsKey("Models/Half.lib"),
                model.getAcProvenance().dependencySha256().toString());
        assertClose(new Complex(0.25, 0), voltage(solve(model), node(model, "Rl", 0), 0), 1e-9);

        // The library is not in a source root here.
        Files.writeString(project.resolve("Circuits/half.asy"), Files.readString(project.resolve("half.asy")));
        var error = assertThrows(IllegalArgumentException.class, () -> importer.convert(source, project,
                List.of(project.resolve("Circuits")), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C));
        assertTrue(error.getMessage().contains("Require a library file in a source root"), error.getMessage());
    }

    /** An integrator with a gain of 1e15 drives a limiter, as in archive id 090. LTspice needs Gmin stepping (issue #230). */
    @Test
    void settlesALimiterBehindAnIntegrator() {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                .ac dec 1 1 10
                V1 ref 0 2.5 AC 1
                Vin in 0 10
                B1 d 0 V=if(V(z)>10,10,if(V(z)<100m,100m,V(z)))
                E2 z 0 e 0 Laplace=1000/(s+1p)
                E1 e 0 ref fb 1k
                B2 out 0 V=V(in)*V(d)/(1+V(d))
                R1 out fb 10k
                R2 fb 0 10k
                """, "integrator.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        // The integrator holds fb at ref, thus the gain from ref to out is 2.
        assertClose(new Complex(2, 0), voltage(solve(model), node(model, "R1", 0), 0), 1e-4);
    }

    /**
     * A limited duty cycle, an op amp and a current limiter in one loop. Only Gmin stepping gets to the state with the
     * duty cycle at its limit. LTspice 26.1.1 gives the same state: V(d) = 0.99 V.
     */
    @Test
    void stepsAConductanceToGroundWhenTheCircuitDoesNotSettle() {
        var choices = new ImportChoices(Set.of(OptInLaw.BEHAVIOURAL_SOURCES, OptInLaw.EXPONENTIAL_DIODES), null, null, null);
        var model = new SpiceImporter(choices).convert("""
                .ac dec 1 100m 1
                B1 0 out I=-I(VIC)*V(d)
                VIC n1 n2 0
                Vref ref 0 5
                R2 out 0 200
                V7 c1 0 100m
                RS1 m sn 6.6k
                B7 sn 0 V=-I(VIC)*.05
                B5 doff 0 V=V(cs)*2/V(ctrl)
                E7 cs2 0 q 0 1
                B2 n1 out V=-V(out)*V(d)
                .model DO D(Is=1e-14 N=100m Rs=10m)
                RS2 cs m 2.2k
                RL fb 0 20k
                G7 0 q 0 m 100u
                B6 0 err I=if(I(VS)>28u,28u,if(I(VS)<-28u,-28u,I(VS)))
                B4 d 0 V=if(1-V(doff)>.99,.99,1-V(doff))
                VS e 0 0
                RQ2 cs cs2 10
                L1 rect n2 600u Rser=1m
                D7 c1 err DO
                Vin rect 0 10 AC 1
                G1 0 e ref fb 2000u
                RU out fb 1.59Meg
                V1 ctrl err 0
                C1 out 0 1360u
                """, "gmin.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        // The gain of the input at a constant duty cycle: 1 / (1 - 0.99).
        assertClose(new Complex(100, 0), voltage(solve(model), node(model, "R2", 0), 0), 1e-3);
    }

    /** The start vector is 0 V, thus the first solve must hold 1/v(period). LTspice limits 1/0 and continues. */
    @Test
    void startsALawThatIsNotFiniteAtZero() {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                .ac dec 1 1k 10k
                V1 ton 0 2 AC 1
                B1 period 0 V=v(ton)+3
                B2 rate 0 V=1/v(period)
                R1 rate 0 1k
                """, "rate.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        assertClose(new Complex(-1.0 / 25, 0), voltage(solve(model), node(model, "R1", 0), 0), 1e-9);
    }

    /** Selects the laws. The importer names nodes N1, N2, ..., so laws read node names from the imported terminals. */
    private static CircuitModel withLaws(String deck,
            Function<BiFunction<String, Integer, String>, Map<String, AcComponent.Behavioural>> select) {
        var model = new SpiceImporter().convert(deck, "behavioural.cir");
        var laws = select.apply((instance, port) -> node(model, instance, port));
        int replaced = 0;
        for (var component : model.getCircuitComponents()) {
            var owned = component.getAcComponent();
            var law = owned == null ? null : laws.get(owned.instance());
            if (law == null) continue;
            component.setAcComponent(new AcComponent(owned.instance(), owned.spiceOrders(), owned.aliases(), owned.mirrored(), law));
            replaced++;
        }
        assertEquals(laws.size(), replaced);
        return model;
    }

    private static String node(CircuitModel model, String instance, int port) {
        return model.getCircuitComponents().stream().map(CircuitModel.ComponentData::getAcComponent)
                .filter(owned -> owned != null && owned.instance().equals(instance)).findFirst().orElseThrow().aliases().get(port);
    }

    private static AcResult solve(CircuitModel model) {
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString());
        return ready.execution().acPlan().execute();
    }

    private static CircuitModel roundTrip(CircuitModel model) throws Exception {
        return new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(model)), "behavioural.ipes");
    }

    private static Complex voltage(AcResult result, String label, int index) {
        return result.groups().stream().filter(group -> group.aliases().stream().anyMatch(label::equalsIgnoreCase))
                .findFirst().orElseThrow(() -> new AssertionError("no node " + label)).voltageV().get(index);
    }

    private static Complex current(AcResult result, String instance, int index) {
        return result.currents().stream().filter(trace -> trace.instance().equalsIgnoreCase(instance))
                .findFirst().orElseThrow(() -> new AssertionError("no current " + instance)).currentA().get(index);
    }

    private static void assertClose(Complex expected, Complex actual, double relative) {
        double error = expected.subtract(actual).abs();
        assertTrue(error <= relative * Math.max(1e-12, expected.abs()), "expected " + expected + " but was " + actual);
    }
}
