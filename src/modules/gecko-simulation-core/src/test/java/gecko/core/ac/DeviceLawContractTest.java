package gecko.core.ac;

import static org.junit.jupiter.api.Assertions.assertEquals;

import gecko.core.io.AcMetadataCodec;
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
    /** One example of a law and its expected facts. A law with two forms has one row for each form. */
    record Row(AcComponent.Law law, String name, int terminals, String tag) {
        @Override public String toString() { return name + " " + law; }
    }

    static List<Row> rows() {
        return List.of(
                new Row(new AcComponent.Passive("{x}"), "passive element", 2, "PASSIVE"),
                new Row(new AcComponent.Inductance("{x}", "10m"), "AC inductor", 2, "INDUCTANCE"),
                new Row(new AcComponent.Inductance("{x}", new AcComponent.ImportedDefault(), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C),
                        "AC inductor", 2, "INDUCTANCE_ORIGIN_V1"),
                new Row(new AcComponent.Inductance("{x}", new AcComponent.ExplicitResistance("10m"), AcInputOrigin.PORTABLE_CIR),
                        "AC inductor", 2, "INDUCTANCE_ORIGIN_V1"),
                new Row(new AcComponent.Voltage("{x}", "", "1", "90"), "voltage source", 2, "VOLTAGE"),
                new Row(new AcComponent.Current("{x}", "1", "90"), "current source", 2, "CURRENT"),
                new Row(new AcComponent.Controlled("{x}", false), "voltage-controlled voltage source", 4, "GAIN"),
                new Row(new AcComponent.Controlled("{x}/(1+s)", true), "voltage-controlled voltage source", 4, "LAPLACE"),
                new Row(new AcComponent.Transconductance("{x}"), "voltage-controlled current source", 4, "VCCS_V1"),
                new Row(new AcComponent.IdealDiode("d", "{x}", "1m", "1Meg", AcInputOrigin.LEGACY), "ideal diode", 2, "IDEAL_DIODE_V1"),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0", "0"), "exponential diode", 2, "EXPONENTIAL_DIODE_V2"),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0", "0", "0", "1", "0.5", "100", "1n"),
                        "exponential diode", 2, "EXPONENTIAL_DIODE_V3"),
                new Row(new AcComponent.ExponentialDiode("d", "{x}", "1", "0", "0", true),
                        "exponential diode", 2, "EXPONENTIAL_DIODE_TRANSIENT_V1"),
                new Row(new AcComponent.Bipolar("q", true, "{x}", Map.of("bf", "100")), "bipolar transistor", 3, "BIPOLAR_V1"),
                new Row(new AcComponent.Mosfet("m", true, "{x}", "1u", Map.of("kp", "20u")), "Level 1 MOSFET", 3, "MOSFET_TRANSIENT_V1"),
                new Row(new AcComponent.Behavioural("V(a)*{x}", true), "behavioural source", 2, "BEHAVIOURAL_V1"),
                new Row(new AcComponent.Charge("{x}*x"), "charge-defined capacitor", 2, "CHARGE_V1"));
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
        assertEquals(row.tag(), row.law().savedFields().getFirst());
        assertEquals(component, AcMetadataCodec.decodeComponent(AcMetadataCodec.encode(component)));
    }

    @Test
    void readsTheFirstExponentialDiodeForm() {
        assertEquals(new AcComponent.ExponentialDiode("d", "1", "2", "3", "4"),
                AcComponent.savedForm("EXPONENTIAL_DIODE_V1").reader().apply(List.of("d", "1", "2", "3", "4")));
    }
}
