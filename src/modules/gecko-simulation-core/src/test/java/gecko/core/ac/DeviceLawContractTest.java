package gecko.core.ac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import gecko.core.ac.AcComponent.RunMode;
import gecko.core.io.AcMetadataCodec;
import gecko.core.io.SpicePorts;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Pins the facts that every device law states about itself (ADR-0034). */
class DeviceLawContractTest {
    private static final Set<RunMode> ALL = Set.of(RunMode.values());
    private static final Set<RunMode> AC_ONLY = Set.of(RunMode.AC);
    private static final Set<RunMode> CORE = Set.of(RunMode.CORE_TRANSIENT);
    private static final Set<RunMode> AC_AND_CORE = Set.of(RunMode.AC, RunMode.CORE_TRANSIENT);

    /** One example of a law and its expected facts. A law with two forms has one row for each form. */
    record Row(AcComponent.Law law, String name, int terminals, String saved, Set<RunMode> modes, String labels, Integer... slots) {
        @Override public String toString() { return name + " " + law; }
    }

    static List<Row> rows() {
        return List.of(
                new Row(new AcComponent.Passive("{x}"), "passive element", 2, "PASSIVE|{x}", ALL, "C = 2 F", 0),
                new Row(new AcComponent.Passive("{x}", "3"), "passive element", 2, "HELD_CAPACITOR_V1|{x}|3", ALL, "C = 2 F|IC = 3 V", 0, 1),
                new Row(new AcComponent.LossyCapacitor("{x}", "3", ""), "capacitor with resistances", 2, "LOSSY_CAPACITOR_V1|{x}|3|", AC_ONLY, "C = 2 F|Rser = 3 Ω", 0),
                new Row(new AcComponent.AcResistance("{x}", "3"), "resistor with an AC value", 2, "AC_RESISTANCE_V1|{x}|3", AC_ONLY, "R = 2 Ω|AC R = 3 Ω", 0),
                new Row(new AcComponent.Inductance("{x}", "10m"), "AC inductor", 2, "INDUCTANCE|{x}|10m", AC_ONLY, "L = 2 H|Rser = 10e-3 Ω (Explicit positive)", 0),
                new Row(new AcComponent.Inductance("{x}", new AcComponent.ImportedDefault(), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C),
                        "AC inductor", 2, "INDUCTANCE_ORIGIN_V1|{x}|LTSPICE_26_1_1_NORMAL_27C|ltspice-26.1.1-normal-27c-v1|d2f3ea31ea87e8473bf41c06175a9c288fe4e356c64e7485ceeac3eb6c4956bf|DEFAULT|", AC_ONLY, "L = 2 H|Rser = 1e-3 Ω (Imported default)", 0),
                new Row(new AcComponent.Inductance("{x}", new AcComponent.ExplicitResistance("10m"), AcInputOrigin.PORTABLE_CIR),
                        "AC inductor", 2, "INDUCTANCE_ORIGIN_V1|{x}|PORTABLE_CIR|||EXPLICIT|10m", AC_ONLY, "L = 2 H|Rser = 10e-3 Ω (Explicit positive)", 0),
                new Row(new AcComponent.Voltage("{x}", "", "1", "90"), "voltage source", 2, "VOLTAGE|{x}||1|90", ALL, "AC 1 V ∠ 90°", 1),
                new Row(new AcComponent.Current("{x}", "1", "90"), "current source", 2, "CURRENT|{x}|1|90", ALL, "AC 1 A ∠ 90°", 1),
                new Row(new AcComponent.Controlled("{x}", false), "voltage-controlled voltage source", 4, "GAIN|{x}", AC_ONLY, "Gain = 2", 0),
                new Row(new AcComponent.Controlled("{x}/(1+s)", true), "voltage-controlled voltage source", 4, "LAPLACE|{x}/(1+s)", AC_ONLY, ""),
                new Row(new AcComponent.Transconductance("{x}"), "voltage-controlled current source", 4, "VCCS_V1|{x}", AC_ONLY, "gm = 2 S", 0),
                new Row(new AcComponent.TransmissionLine("50", "{x}"), "transmission line", 4, "TRANSMISSION_LINE_V1|50|{x}", AC_ONLY, "Z0 = 50 Ω|Td = 2 s"),
                new Row(new AcComponent.IdealDiode("d", "{x}", "1m", "1Meg", "5", "", AcInputOrigin.LEGACY), "ideal diode", 2,
                        "IDEAL_DIODE_V2|d|{x}|1m|1Meg|5||LEGACY", AC_ONLY, "d Vfwd = 2 V", 1, 2, 3),
                new Row(new AcComponent.IdealDiode("d", "{x}", "1m", "1Meg", AcInputOrigin.LEGACY), "ideal diode", 2, "IDEAL_DIODE_V1|d|{x}|1m|1Meg|LEGACY", AC_ONLY, "d Vfwd = 2 V", 1, 2, 3),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0.1", "1n"), "exponential diode", 2, "EXPONENTIAL_DIODE_V2|d|{x}|1|0.1|1n|0|1|0.5", AC_ONLY, "d (exponential AC)"),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0.1", "1n", "2p", "0.8", "0.5", "100", "1m"),
                        "exponential diode", 2, "EXPONENTIAL_DIODE_V3|d|{x}|1|0.1|1n|2p|0.8|0.5|100|1m", AC_ONLY, "d (exponential AC)"),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0.1", "1n").withGmin("100p"),
                        "exponential diode", 2, "EXPONENTIAL_DIODE_V4|d|{x}|1|0.1|1n|0|1|0.5|||100p", AC_ONLY, "d (exponential AC)"),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0.1", "1n").withHighInjection("1m", "", "3"),
                        "exponential diode", 2, "EXPONENTIAL_DIODE_V5|d|{x}|1|0.1|1n|0|1|0.5||||1m||3", AC_ONLY, "d (exponential AC)"),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0.1", "1n", true),
                        "exponential diode", 2, "EXPONENTIAL_DIODE_TRANSIENT_V1|d|{x}|1|0.1|1n", CORE, "d (exponential transient)"),
                new Row(new AcComponent.Bipolar("q", true, "{x}", Map.of("bf", "100")), "bipolar transistor", 3, "BIPOLAR_V1|q|PNP|{x}|1.YmY.MTAw", AC_ONLY, "q (AC bipolar)", 6),
                new Row(new AcComponent.Mosfet("m", true, "{x}", "1u", Map.of("kp", "20u", "vto", "-1")), "Level 1 MOSFET", 3, "MOSFET_TRANSIENT_V1|m|PMOS|{x}|1u|1.a3A.MjB1.dnRv.LTE", CORE, "m (PMOS)"),
                new Row(new AcComponent.Behavioural("V(a)*{x}", true), "behavioural source", 2, "BEHAVIOURAL_V1|I|V(a)*{x}", AC_AND_CORE, "I = V(a)*{x}"),
                new Row(new AcComponent.Charge("{x}*x"), "charge-defined capacitor", 2, "CHARGE_V1|{x}*x", AC_ONLY, "Q = {x}*x"));
    }

    @Test
    void everyPermittedLawHasARow() {
        assertEquals(Set.of(AcComponent.Law.class.getPermittedSubclasses()),
                rows().stream().map(row -> row.law().getClass()).collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @MethodSource("rows")
    void statesItsNameAndTerminals(Row row) {
        assertEquals(row.name(), row.law().displayName());
        assertEquals(row.terminals(), row.law().terminalCount());
        assertEquals(row.terminals(), new AcComponent("X1", List.of(), false, row.law()).spiceOrders().size());
    }

    @ParameterizedTest
    @MethodSource("rows")
    void keepsItsSavedForm(Row row) {
        var aliases = IntStream.range(0, row.terminals()).mapToObj(i -> "n" + i).toList();
        var component = new AcComponent("X1", aliases, true, row.law());
        assertEquals(row.saved(), String.join("|", row.law().savedFields()));
        assertEquals(component, AcMetadataCodec.decodeComponent(AcMetadataCodec.encode(component)));
    }

    @ParameterizedTest
    @MethodSource("rows")
    void validatesItsParametersAndSetsItsNativeSlots(Row row) {
        var law = row.law();
        var valid = Map.of("x", "2");
        law.validate(valid);
        // These laws bind a parameter on first use, so their validation checks the syntax only.
        if (!Set.of("LAPLACE", "BEHAVIOURAL_V1", "CHARGE_V1").contains(row.law().savedFields().getFirst())) {
            assertThrows(IllegalArgumentException.class, () -> law.validate(Map.of()));
        }
        assertEquals(List.of(row.slots()), law.nativeSlots());

        double[] saved = {10, 11, 12, 13, 14, 15, 16};
        double[] values = AcMetadataCodec.compatibilityValues(new AcComponent("X1", List.of(), false, law), saved, valid);
        assertEquals(row.slots().length, law.nativeValues(valid, "X1").length);
        for (int i = 0; i < saved.length; i++) {
            assertEquals(!law.nativeSlots().contains(i), values[i] == saved[i], "slot " + i);
        }
    }

    @ParameterizedTest
    @MethodSource("rows")
    void statesItsRunModesAndRefusesTheOthers(Row row) {
        assertEquals(row.modes(), row.law().runModes());
        String subject = " for " + row.name() + " X1.";
        assertEquals("Use transient analysis" + subject, row.law().refusal(RunMode.AC, "X1"));
        assertEquals("Use AC analysis" + subject, row.law().refusal(RunMode.CORE_TRANSIENT, "X1"));
        assertEquals((row.modes().contains(RunMode.CORE_TRANSIENT) ? "Use the Core backend" : "Use AC analysis") + subject,
                row.law().refusal(RunMode.LEGACY, "X1"));
    }

    @ParameterizedTest
    @MethodSource("rows")
    void labelsItsComponent(Row row) {
        var type = row.law() instanceof AcComponent.Passive ? SpicePorts.CAP : null;
        assertEquals(row.labels(), String.join("|", row.law().labels(Map.of("x", "2"), type)));
    }

    @Test
    void labelsAResistorAndADcSource() {
        assertEquals(List.of("R = 1.5e3 Ω"), new AcComponent.Passive("1.5k").labels(Map.of(), SpicePorts.RES));
        assertEquals(List.of("DC 5 V"), new AcComponent.Voltage("5", "", "0", "0").labels(Map.of(), SpicePorts.VOLTAGE));
    }

    @Test
    void refusesMalformedExpressionsThatBindLate() {
        for (var law : List.of(new AcComponent.Controlled("(", true), new AcComponent.Behavioural("(", false),
                new AcComponent.Charge("("))) {
            assertThrows(IllegalArgumentException.class, () -> law.validate(Map.of()));
        }
    }

    @Test
    void readsTheFirstExponentialDiodeForm() {
        assertEquals(new AcComponent.ExponentialDiode("d", "1", "2", "3", "4"),
                AcComponent.savedForm("EXPONENTIAL_DIODE_V1").reader().apply(List.of("d", "1", "2", "3", "4")));
    }
}
