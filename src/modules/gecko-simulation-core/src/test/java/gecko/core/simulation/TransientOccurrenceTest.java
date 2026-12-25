package gecko.core.simulation;

import gecko.core.allg.SolverType;
import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.CircuitModel;
import gecko.core.io.HierarchyIndex;
import gecko.core.io.SavedCircuitBlock;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.LtspiceImporter;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.SpiceImporter;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.ExecutionOptions;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import gecko.core.preparation.SolverOverrides;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class TransientOccurrenceTest {
    private static final double CAPACITANCE = 10e-9;
    private static final double SHUNT_RESISTANCE = 2000;
    private static final double INITIAL_VOLTAGE = 1;
    private static final double SUPPLY = 5;
    private static final double STEP = 1e-6;
    private static final String R1 = "X1:Xleaf:Rseries";
    private static final String R2 = "X2:Xleaf:Rseries";
    private static final String C1 = "X1:Xleaf:Csh";
    private static final String C2 = "X2:Xleaf:Csh";

    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.NEVER) Path inputs;

    @Test
    void savedNativeAscExecutesEachOccurrenceWithItsOwnParametersAndSignedCurrents() throws Exception {
        var ac = importFixture(Files.createDirectory(inputs.resolve("ac")), false);
        assertReturnConnection(ac);
        var preparation = new CircuitPreparation();
        assertTrue(preparation.configurationFields(preparation.capture(ac)).stream()
                .anyMatch(field -> field.component().equals("Rseries")));
        var model = importTransient();
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var probe = model.getControlComponents().stream().filter(component -> component.getType() == 1)
                .findFirst().orElseThrow();
        // This label appears on a root occurrence pin, with no root electrical stamp.
        probe.setParameterStrings(new String[]{"outA", "0", "0"});
        var writer = new CircuitFileWriter();
        byte[] saved = writer.write(model);
        var reopened = new CircuitFileParser().parse(new ByteArrayInputStream(saved), "nested-rc.ipes");
        assertEquals(2, reopened.getCircuitComponents().stream().filter(c -> c.getName().equals("Rseries")).count());
        assertNotNull(reopened.getHierarchy());
        byte[] reopenedBytes = writer.write(reopened);
        var members = nativeIdentifiers(reopened);
        assertEquals(nativeIdentifiers(model), members);
        assertSlots(reopened, 1000, 4000);

        var baseline = ready(reopened, Map.of());
        var overridden = ready(reopened, Map.of(R1 + ".resistance", 2000.0));
        assertTrue(preparation.configurationFields(baseline.circuit()).stream()
                .anyMatch(field -> field.component().equals(R1)));
        ready(reopened, Map.of("Vdrive.sourceType", 0.0));
        String observedSignal = probe.getTerminalYLabels()[0];
        var reopenedProbe = reopened.getControlComponents().stream().filter(c -> c.getName().equals(probe.getName()))
                .findFirst().orElseThrow();
        assertArrayEquals(new String[]{"outA", "0", "0"}, reopenedProbe.getParameterStrings());
        var topology = gecko.core.io.CircuitTopology.resolve(reopened);
        var electrical = gecko.core.circuit.netlist.NetlistBuilder.buildFromCircuitModel(reopened);
        int capacitor = electrical.getElementIndexByName(C1);
        var rootOut = topology.labelGroup("LK", 0, "outA");
        var rootGround = topology.labelGroup("LK", 0, "0");
        var childOut = topology.group(component(reopened, new HierarchyIndex(reopened), C1),
                gecko.core.io.CircuitTopology.Side.INPUT, 0);
        assertEquals(childOut, rootOut, "Root boundary outA must share the first capacitor node");
        assertEquals(electrical.getNodeX(capacitor), electrical.getHierarchyGroupNode(rootOut));
        assertEquals(0, electrical.getHierarchyGroupNode(rootGround));
        int firstReturn = electrical.getElementIndexByName("Vret1");
        int drive = electrical.getElementIndexByName("Vdrive");
        int resistor = electrical.getElementIndexByName(R1);
        assertEquals(electrical.getNodeX(firstReturn), electrical.getNodeY(capacitor), "Return incidence");
        assertEquals(0, electrical.getNodeY(firstReturn), "Return supply negative terminal");
        assertEquals(electrical.getNodeX(drive), electrical.getNodeX(resistor), "Drive incidence");
        assertEquals(electrical.getNodeY(resistor), electrical.getNodeX(capacitor), "RC junction incidence");
        assertSlots(overridden.circuit().toModel(), 2000, 4000);
        assertSlots(reopened, 1000, 4000);
        assertEquals(members, nativeIdentifiers(overridden.circuit().toModel()));

        var flat = new SpiceImporter().convert("""
                Vdrive in 0 5
                RA in outA 1k
                CA outA 0 10n IC=1
                RSA outA 0 2k
                RB in outB 4k
                CB outB 0 10n IC=1
                RSB outB 0 2k
                .tran 1u 8u
                """, "flat-rc.cir");
        List<double[]> flatTrace = trace(ready(flat, Map.of()), "RA", "RB", "CA", "CB", null);
        List<double[]> hierarchyTrace = trace(baseline, R1, R2, C1, C2, observedSignal);
        List<double[]> overrideTrace = trace(overridden, R1, R2, C1, C2, observedSignal);
        verifyBackwardEuler(hierarchyTrace, 1000, 4000);
        verifyBackwardEuler(overrideTrace, 2000, 4000);
        for (int i = 0; i < hierarchyTrace.size(); i++) {
            assertArrayEquals(flatTrace.get(i), hierarchyTrace.get(i), 1e-10);
            assertEquals(hierarchyTrace.get(i)[3], overrideTrace.get(i)[3], 1e-10);
            assertEquals(hierarchyTrace.get(i)[4], overrideTrace.get(i)[4], 1e-10);
        }

        assertArrayEquals(reopenedBytes, writer.write(reopened));
        var invalid = preparation.prepare(preparation.capture(reopened),
                new PreparationRequest(solver(), Map.of("Rseries.resistance", 2000.0)));
        assertInstanceOf(PreparationResult.Rejected.class, invalid);
        probe.setParameterStrings(new String[]{"IN", "0", "0"});
        var unresolved = preparation.prepare(preparation.capture(model), new PreparationRequest(solver(), Map.of()));
        assertTrue(unresolved.report().diagnostics().stream().anyMatch(d -> d.code().equals("INVALID_PROBE_REFERENCE")),
                unresolved.report().diagnostics().toString());
    }

    enum UnsupportedChange {
        UNCAPTURED_RESOURCE, DISABLED_COMPONENT, DISABLED_OCCURRENCE, CHILD_PROBE, ROOT_LEGACY_CONTAINER
    }

    @ParameterizedTest
    @EnumSource(UnsupportedChange.class)
    void keepsUnsupportedSavedHierarchyConfigurationsOutOfTransientExecution(UnsupportedChange change)
            throws Exception {
        var model = roundTrip(importTransient());
        var hierarchy = new HierarchyIndex(model);
        switch (change) {
            case UNCAPTURED_RESOURCE -> model.getResourceFailures().put(7L,
                    new gecko.core.io.CircuitResourceFailure(7, "waveform.txt", List.of(), "Resource bytes unavailable"));
            case DISABLED_COMPONENT -> replaceSavedToken(component(model, hierarchy, R1), "enabledShorted", "0");
            case DISABLED_OCCURRENCE -> replaceSavedToken(model.getSpecialComponents().getFirst(), "enabledShorted", "0");
            case CHILD_PROBE -> replaceSavedToken(model.getControlComponents().getFirst(), "parentSheetIdentifier",
                    Long.toString(model.getSpecialComponents().getFirst().getSavedBlock().uniqueObjectIdentifier()));
            case ROOT_LEGACY_CONTAINER -> model.getSpecialComponents().add(new CircuitModel.ComponentData(27, "LocalSheet"));
        }
        assertUnsupported(model, Map.of());
    }

    @Test
    void admitsInductorsUicAndAWaveformSourceInAHierarchy() throws Exception {
        var model = roundTrip(importTransient());
        var inductor = new CircuitModel.ComponentData(2, "Lload");
        inductor.setNumericParameters(new double[]{1e-6, 0, 0, 0, 0});
        inductor.setTerminalXLabels(new String[]{"outA"});
        inductor.setTerminalYLabels(new String[]{"0"});
        model.getCircuitComponents().add(inductor);
        model.setTransientUic(true);
        ready(model, Map.of("Vdrive.sourceType", 402.0));
    }

    private static void assertUnsupported(CircuitModel model, Map<String, Double> overrides) {
        var preparation = new CircuitPreparation();
        var result = preparation.prepare(preparation.capture(model), new PreparationRequest(solver(), overrides));
        assertInstanceOf(PreparationResult.Rejected.class, result);
        assertTrue(result.report().diagnostics().stream().anyMatch(d -> d.code().equals("UNSUPPORTED_TRANSIENT_LAW")),
                result.report().diagnostics().toString());
    }

    private static CircuitModel roundTrip(CircuitModel model) throws Exception {
        return new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(model)), "native.ipes");
    }

    private static void replaceSavedToken(CircuitModel.ComponentData component, String field, String value) {
        var block = component.getSavedBlock();
        var rows = new ArrayList<>(block.serializedText().lines().filter(row -> !row.startsWith(field + " ")).toList());
        rows.add(field + " " + value);
        component.setSavedBlock(SavedCircuitBlock.parse(block.tag(), rows.toArray(String[]::new)));
    }

    @Test
    void rejectsAnExecutionAliasCollision() throws Exception {
        var model = importTransient();
        var conflicting = new CircuitModel.ComponentData(1, R1);
        conflicting.setNumericParameters(new double[]{1000, 0, 0});
        conflicting.setTerminalXLabels(new String[]{"outA"});
        conflicting.setTerminalYLabels(new String[]{"0"});
        model.getCircuitComponents().add(conflicting);
        var preparation = new CircuitPreparation();
        var result = preparation.prepare(preparation.capture(model), new PreparationRequest(solver(), Map.of()));
        assertTrue(result.report().diagnostics().stream().anyMatch(d -> d.code().equals("INVALID_TOPOLOGY")
                && d.message().contains("Duplicate component name")), result.report().diagnostics().toString());
    }

    /** A behavioural source, a gain source and a model card two sheets deep run like the same circuit on one sheet. */
    @Test
    void childDeviceLawsMatchTheFlatCircuit() throws Exception {
        for (String kind : List.of("e", "diode")) {
            Files.writeString(inputs.resolve(kind + ".asy"), kind.equals("e")
                    ? symbol("E", "0 16", "0 96", "-48 32", "-48 80") : symbol("D", "16 0", "16 64"));
        }
        importTransient();
        Files.writeString(inputs.resolve("leaf.asc"), Files.readString(inputs.resolve("leaf.asc")) + """
                FLAG 320 160 RET
                SYMBOL bv 320 64 R0
                SYMATTR InstName B1
                SYMATTR Value V=V(IN,out)*{series}/2k
                FLAG 480 80 M
                FLAG 480 160 RET
                FLAG 432 96 IN
                FLAG 432 144 OUT
                SYMBOL e 480 64 R0
                SYMATTR InstName E1
                SYMATTR Value {series/4k}
                FLAG 560 80 M
                FLAG 640 80 OUT
                SYMBOL res 544 96 R270
                SYMATTR InstName Re
                SYMATTR Value 1k
                FLAG 720 80 OUT
                FLAG 720 144 RET
                SYMBOL diode 704 80 R0
                SYMATTR InstName D1
                SYMATTR Value clamp
                TEXT 0 260 Left 2 !.model clamp D(Vfwd=1.5 Ron=10 Roff=1Meg)
                """);
        var importer = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES));
        var model = importer.convert(inputs.resolve("root.asc"), inputs, List.of(inputs));
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var flat = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                Vdrive in 0 5
                RA in outA 1k
                CA outA 0 10n IC=1
                RSA outA 0 2k
                RNA outA nA 1k
                BA nA 0 V=V(in,outA)*1k/2k
                EA mA 0 in outA 0.25
                REA mA outA 1k
                DA outA 0 clamp
                RB in outB 4k
                CB outB 0 10n IC=1
                RSB outB 0 2k
                RNB outB nB 1k
                BB nB 0 V=V(in,outB)*4k/2k
                EB mB 0 in outB 1
                REB mB outB 1k
                DB outB 0 clamp
                .model clamp D(Vfwd=1.5 Ron=10 Roff=1Meg)
                .tran 1u 8u
                """, "flat-laws.cir");
        assertTrue(flat.getConversionIssues().isEmpty(), flat.getConversionIssues().toString());
        var expected = trace(ready(flat, Map.of()), "RA", "RB", "CA", "CB", null);
        var actual = trace(ready(roundTrip(model), Map.of()), R1, R2, C1, C2, null);
        for (int i = 0; i < expected.size(); i++) assertArrayEquals(expected.get(i), actual.get(i), 1e-9);
        assertNotEquals(expected.getLast()[1], expected.getLast()[2]);
    }

    /**
     * A child pulse source, line and hysteresis switch, with the switch card on the root sheet, and a coupled pair with
     * Rser. The expected voltages are from LTspice 26.1.1.
     */
    @Test
    void childSwitchesLinesAndSourcesMatchLtspice() throws Exception {
        importTransient();
        Files.writeString(inputs.resolve("sw.asy"), symbol("S", "0 16", "0 96", "-48 80", "-48 32"));
        Files.writeString(inputs.resolve("ind.asy"), symbol("L", "16 16", "16 96"));
        Files.writeString(inputs.resolve("tline.asy"), symbol("T", "-48 -16", "-48 16", "48 -16", "48 16"));
        Files.writeString(inputs.resolve("cell.asy"), "Version 4\nSymbolType BLOCK\nPIN 0 0 LEFT 8\nPINATTR PinName a\n"
                + "PINATTR SpiceOrder 1\nPIN 0 32 LEFT 8\nPINATTR PinName b\nPINATTR SpiceOrder 2\nPIN 0 64 LEFT 8\n"
                + "PINATTR PinName d\nPINATTR SpiceOrder 3\n");
        Files.writeString(inputs.resolve("cell.asc"), "Version 4\nSHEET 1 880 680\n"
                + place("voltage", "V1", "PULSE(0 1 100n 1n 1n 10u 20u)", 0, 0, "0 16 s", "0 96 0")
                + place("res", "R1", "25", 200, 0, "16 16 s", "16 96 a")
                + place("tline", "T1", "Td=50n Z0=50", 400, 0, "-48 -16 a", "-48 16 0", "48 -16 b", "48 16 0")
                + place("res", "R2", "100", 600, 0, "16 16 b", "16 96 0")
                + place("voltage", "V2", "PWL(0 0 1u 4 2u 0)", 800, 0, "0 16 c", "0 96 0")
                + place("voltage", "V3", "1", 1000, 0, "0 16 e", "0 96 0")
                + place("sw", "S1", "SW1", 1200, 0, "0 16 e", "0 96 d", "-48 80 c", "-48 32 0")
                + place("res", "R3", "1k", 1400, 0, "16 16 d", "16 96 0"));
        Files.writeString(inputs.resolve("bench.asc"), "Version 4\nSHEET 1 880 680\n"
                + place("cell", "X1", null, 0, 0, "0 0 na", "0 32 nb", "0 64 nd")
                + place("voltage", "V4", "SINE(0 1 1Meg)", 400, 0, "0 16 p", "0 96 0")
                + place("ind", "L1", "100u Rser=1", 600, 0, "16 16 p", "16 96 0")
                + place("ind", "L2", "25u Rser=0", 800, 0, "16 16 q", "16 96 0")
                + place("res", "R4", "50", 1000, 0, "16 16 q", "16 96 0")
                // A saved behavioural source on the root sheet has no label tokens.
                + place("bv", "B1", "V=2*V(nb)", 1800, 0, "0 16 twice", "0 96 0")
                + place("res", "R8", "1k", 2000, 0, "16 16 twice", "16 96 0")
                // The result records only the nodes of root parts.
                + place("res", "R5", "1G", 1200, 0, "16 16 na", "16 96 0")
                + place("res", "R6", "1G", 1400, 0, "16 16 nb", "16 96 0")
                + place("res", "R7", "1G", 1600, 0, "16 16 nd", "16 96 0")
                + "TEXT 0 400 Left 2 !K1 L1 L2 0.9\n"
                + "TEXT 0 420 Left 2 !.model SW1 SW(Ron=1 Roff=1Meg Vt=2 Vh=1)\n"
                + "TEXT 0 440 Left 2 !.tran 0 2u 0 1n uic\n");
        var model = new LtspiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES))
                .convert(inputs.resolve("bench.asc"), inputs, List.of(inputs));
        assertTrue(model.getConversionIssues().isEmpty(), model.getConversionIssues().toString());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(roundTrip(model)), PreparationRequest.defaults());
        var execution = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.toString()).execution();
        var result = new HeadlessSimulationEngine().runSimulation(execution, ExecutionOptions.defaults(), () -> false);
        assertTrue(result.isSuccess(), result.getErrorMessage());
        var names = List.of(result.getSignalNames());
        assertTrue(names.containsAll(List.of("V_na", "V_nb", "V_nd", "V_q")), names.toString());
        double[][] expected = {
            // time, V(a), V(b), V(d), V(q)
            {90e-9, 0, 0, 0.000999, 0.087335}, {140e-9, 0.66667, 0, 0.000999, 0.17476},
            {175e-9, 0.66667, 0.88889, 0.000999, 0.23683}, {240e-9, 0.81481, 0.88889, 0.000999, 0.3336},
            {290e-9, 0.81481, 0.79012, 0.000999, 0.37847}, {740e-9, 0.8, 0.8, 0.000999, -0.3191},
            {760e-9, 0.8, 0.8, 0.999, -0.34378}, {1740e-9, 0.8, 0.8, 0.999, -0.31931}, {1760e-9, 0.8, 0.8, 0.000999, -0.34394}};
        double[] time = result.getTimeArray();
        for (double[] row : expected) {
            int index = java.util.stream.IntStream.range(0, time.length).filter(i -> time[i] >= row[0] - 1e-13).findFirst().orElseThrow();
            var labels = List.of("na", "nb", "nd", "q");
            for (int i = 0; i < 4; i++) {
                if (i == 1) assertEquals(2 * row[2], result.getSignalData(names.indexOf("V_twice"))[index], 8e-3);
                assertEquals(row[i + 1], result.getSignalData(names.indexOf("V_" + labels.get(i)))[index], 4e-3,
                        labels.get(i) + " at " + row[0]);
            }
        }
    }

    /** A symbol, and one net label at each pin. */
    private static String place(String symbol, String name, String value, int x, int y, String... pins) {
        var text = new StringBuilder("SYMBOL " + symbol + " " + x + " " + y + " R0\nSYMATTR InstName " + name + "\n");
        if (value != null) text.append("SYMATTR Value ").append(value).append('\n');
        for (String pin : pins) {
            String[] fields = pin.split(" ");
            text.append("FLAG ").append(x + Integer.parseInt(fields[0])).append(' ').append(y + Integer.parseInt(fields[1]))
                    .append(' ').append(fields[2]).append('\n');
        }
        return text.toString();
    }

    private static String symbol(String prefix, String... pins) {
        var text = new StringBuilder("Version 4\nSymbolType CELL\nSYMATTR Prefix " + prefix + "\n");
        for (int i = 0; i < pins.length; i++) {
            text.append("PIN ").append(pins[i]).append(" NONE 0\nPINATTR PinName p").append(i + 1)
                    .append("\nPINATTR SpiceOrder ").append(i + 1).append('\n');
        }
        return text.toString();
    }

    private static PreparationResult.Ready ready(CircuitModel model, Map<String, Double> overrides) {
        var preparation = new CircuitPreparation();
        var result = preparation.prepare(preparation.capture(model), new PreparationRequest(solver(), overrides));
        return assertInstanceOf(PreparationResult.Ready.class, result, result.report().diagnostics().toString());
    }

    private static SolverOverrides solver() {
        return new SolverOverrides(SolverType.SOLVER_BE, STEP, 8 * STEP);
    }

    private static List<Long> nativeIdentifiers(CircuitModel model) {
        return java.util.stream.Stream.concat(model.getCircuitComponents().stream(), model.getSpecialComponents().stream())
                .map(component -> component.getSavedBlock() == null
                        ? Long.parseLong(component.getImportTokens().get("uniqueObjectIdentifier"))
                        : component.getSavedBlock().uniqueObjectIdentifier()).toList();
    }

    private static void assertSlots(CircuitModel model, double firstResistance, double secondResistance) {
        var hierarchy = new HierarchyIndex(model);
        assertEquals(firstResistance, component(model, hierarchy, R1).getNumericParameters()[0]);
        assertEquals(secondResistance, component(model, hierarchy, R2).getNumericParameters()[0]);
        assertEquals(INITIAL_VOLTAGE, component(model, hierarchy, C1).getNumericParameters()[1]);
        assertEquals(INITIAL_VOLTAGE, component(model, hierarchy, C2).getNumericParameters()[1]);
        assertEquals(Map.of(0, "{series}"), component(model, hierarchy, R1).getScalarBindings());
    }

    private static CircuitModel.ComponentData component(CircuitModel model, HierarchyIndex hierarchy, String name) {
        return model.getCircuitComponents().stream().filter(component -> name.equals(hierarchy.executionName(component)))
                .findFirst().orElseThrow();
    }

    private static List<double[]> trace(PreparationResult.Ready ready, String rA, String rB, String cA, String cB,
            String observedSignal) {
        var trace = new ArrayList<double[]>();
        try (var session = SimulationSession.open(ready.execution(), ExecutionOptions.defaults())) {
            int observedRow = observedSignal == null ? -1 : session.scopeChannels().stream()
                    .filter(channel -> channel.signalName().equals(observedSignal)).findFirst().orElseThrow().row();
            for (int sample = 0; sample < 4; sample++) {
                var circuitState = new StringBuilder();
                var data = session.step((time, voltages, currents, netlist) -> {
                    int firstR = netlist.getElementIndexByName(rA);
                    int secondR = netlist.getElementIndexByName(rB);
                    int firstC = netlist.getElementIndexByName(cA);
                    int secondC = netlist.getElementIndexByName(cB);
                    assertTrue(firstR >= 0 && secondR >= 0 && firstC >= 0 && secondC >= 0);
                    assertNotEquals(firstR, secondR);
                    assertNotEquals(firstC, secondC);
                    assertEquals(-1, netlist.getElementIndexByName("Rseries"));
                    trace.add(new double[]{time,
                            voltages[netlist.getNodeX(firstC)] - voltages[netlist.getNodeY(firstC)], currents[firstR],
                            voltages[netlist.getNodeX(secondC)] - voltages[netlist.getNodeY(secondC)], currents[secondR],
                            currents[firstC], currents[secondC]});
                    if (observedRow >= 0) {
                        int returnSource = netlist.getElementIndexByName("Vret1");
                        circuitState.append(" t=").append(time)
                                .append(" capX=").append(netlist.getNodeX(firstC)).append(':').append(voltages[netlist.getNodeX(firstC)])
                                .append(" capY=").append(netlist.getNodeY(firstC)).append(':').append(voltages[netlist.getNodeY(firstC)])
                                .append(" ground=").append(voltages[0])
                                .append(" returnCurrent=").append(currents[returnSource])
                                .append(" publicVoltages=").append(java.util.Arrays.toString(voltages))
                                .append(" numericalOrder=").append(java.util.Arrays.toString(netlist.getNumericalNodeOrder()))
                                .append(" channels=").append(session.scopeChannels());
                    }
                });
                if (observedRow >= 0) {
                    assertEquals(trace.getLast()[1], data.values()[observedRow], 1e-6,
                            () -> "Root pin probe must see the first occurrence voltage." + circuitState);
                }
            }
        }
        assertEquals(4, trace.size());
        return trace;
    }

    private static void verifyBackwardEuler(List<double[]> trace, double rA, double rB) {
        double a = INITIAL_VOLTAGE;
        double b = INITIAL_VOLTAGE;
        for (int index = 0; index < trace.size(); index++) {
            var actual = trace.get(index);
            a = next(a, rA);
            b = next(b, rB);
            // The non-UIC transient publishes its first advanced sample at t = 0.
            double seriesA = (SUPPLY - a) / rA;
            double seriesB = (SUPPLY - b) / rB;
            assertArrayEquals(new double[]{index * STEP, a, seriesA, b, seriesB,
                    seriesA - a / SHUNT_RESISTANCE, seriesB - b / SHUNT_RESISTANCE}, actual, 1e-10);
        }
    }

    private static double next(double previous, double resistance) {
        double conductance = 1 / resistance + 1 / SHUNT_RESISTANCE;
        double equivalentVoltage = SUPPLY / resistance / conductance;
        double ratio = STEP * conductance / CAPACITANCE;
        return (previous + ratio * equivalentVoltage) / (1 + ratio);
    }

    private CircuitModel importTransient() throws Exception {
        return importFixture(inputs, true);
    }

    private static void assertReturnConnection(CircuitModel model) {
        var topology = gecko.core.io.CircuitTopology.resolve(model);
        var hierarchy = new HierarchyIndex(model);
        var cap = component(model, hierarchy, C1);
        var source = component(model, hierarchy, "Vret1");
        assertEquals(topology.group(source, gecko.core.io.CircuitTopology.Side.INPUT, 0),
                topology.group(cap, gecko.core.io.CircuitTopology.Side.OUTPUT, 0),
                "The original AC fixture connects its native return and capacitor");
    }

    private CircuitModel importFixture(Path target, boolean transientAnalysis) throws Exception {
        for (String file : List.of("root.asc", "leaf.asc", "leaf.asy", "wrapper.asc", "wrapper.asy",
                "res.asy", "cap.asy", "voltage.asy")) {
            String text;
            try (var resource = getClass().getResourceAsStream("/ltspice-hierarchy/" + file)) {
                assertNotNull(resource, file);
                text = new String(resource.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            }
            if (transientAnalysis && file.equals("root.asc")) {
                text = text.replace("FLAG 192 228 0", "FLAG 288 100 outA\nFLAG 528 100 outB\nFLAG 192 228 0")
                        .replace("SYMATTR Value AC 1", "SYMATTR Value 5")
                        .replace(".ac dec 2 10 100k", ".tran 0 8u 0 1u");
            } else if (transientAnalysis && file.equals("leaf.asc")) {
                text = text.replace("SYMATTR Value 10n", "SYMATTR Value 10n IC=1");
            }
            Files.writeString(target.resolve(file), text);
        }
        return new LtspiceImporter().convert(target.resolve("root.asc"), target, List.of(target));
    }
}
