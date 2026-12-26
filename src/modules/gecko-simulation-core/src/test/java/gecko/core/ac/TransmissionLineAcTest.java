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
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** The lossless transmission line (ADR-0042). */
class TransmissionLineAcTest {
    @TempDir Path directory;

    /** The return terminals of the ports are not at ground, so that all terminal signs have an effect. */
    private static final String PROBE = """
            V1 in 0 1 AC 1
            Rs in a 25
            T1 a c b d Td={delay} Z0=50
            Rl b d 100
            Rc c 0 1
            Rd d 0 2
            R9 b 0 1k
            .param delay=1u
            .ac dec 3 10k 1Meg
            """;

    @Test
    void matchesTheLtspiceProbe() throws Exception {
        assertProbe(solve(roundTrip(new SpiceImporter().convert(PROBE, "line.cir"))));
    }

    @ParameterizedTest
    @CsvSource({"R0, -48, 48", "M0, 48, -48"})
    void importsTheStockSymbol(String orientation, int first, int second) throws Exception {
        var sheet = new StringBuilder("Version 4\nSHEET 1 880 680\n");
        flags(sheet, first, -16, "a", first, 16, "c", second, -16, "b", second, 16, "d");
        symbol(sheet, "tline 0 0 " + orientation, "T1", "Td={delay} Z0=50");
        flags(sheet, 200, 16, "in", 200, 96, "0");
        symbol(sheet, "voltage 200 0 R0", "V1", "1 AC 1");
        String[][] resistors = {{"Rs", "in", "a", "25"}, {"Rl", "b", "d", "100"}, {"Rc", "c", "0", "1"}, {"Rd", "d", "0", "2"}, {"R9", "b", "0", "1k"}};
        int x = 304;
        for (String[] resistor : resistors) {
            flags(sheet, x + 16, 16, resistor[1], x + 16, 96, resistor[2]);
            symbol(sheet, "res " + x + " 0 R0", resistor[0], resistor[3]);
            x += 112;
        }
        sheet.append("TEXT 0 300 Left 2 !.param delay=1u\nTEXT 0 340 Left 2 !.ac dec 3 10k 1Meg\n");
        for (String name : List.of("tline.asy", "voltage.asy", "res.asy")) {
            try (var stock = getClass().getResourceAsStream("/ltspice-hierarchy/" + name)) {
                Files.write(directory.resolve(name), Objects.requireNonNull(stock).readAllBytes());
            }
        }
        var source = Files.writeString(directory.resolve("line.asc"), sheet);
        var model = new LtspiceImporter().convert(source, directory, List.of(), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C);
        assertTrue(model.getAcProvenance().dependencySha256().containsKey("tline.asy"));
        assertProbe(solve(roundTrip(model)));
    }

    /** At DC the line connects its ports, so the behavioural load has a bias. A matched source sees no second reflection. */
    @Test
    void carriesTheBiasOfANonlinearLoad() {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES)).convert("""
                V1 in 0 2 AC 1
                Rs in a 50
                T1 a 0 b 0 Td=1u Z0=50
                Rl b 0 50
                B1 b 0 I=V(b)*V(b)*1m
                .ac dec 3 10k 1Meg
                """, "bias.cir");
        var result = solve(model);
        double bias = (Math.sqrt(0.04 * 0.04 + 4 * 0.001 * 0.04) - 0.04) / 0.002;
        for (int i = 0; i < result.frequencyHz().size(); i++) {
            var expected = Complex.polar(0.02 / (0.04 + 0.002 * bias), -2 * Math.PI * result.frequencyHz().get(i) * 1e-6);
            assertClose(expected, voltage(result, "Rl", 1, i));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Z0=50", "Td=1u", "Td=0 Z0=50", "Td=1u Z0=-50", "Z0=50 F=1Meg", "Z0=50 Td=1u IC=1,0,1,0"})
    void refusesAnotherLine(String attributes) {
        var model = new SpiceImporter().convert(PROBE.replace("Td={delay} Z0=50", attributes), "line.cir");
        assertTrue(model.getImportIssues().stream().anyMatch(issue -> issue.component().equals("T1")), attributes);
    }

    @Test
    void refusesTransientAnalysis() {
        var model = new SpiceImporter().convert(PROBE.replace(".ac dec 3 10k 1Meg", ".tran 1u 1m"), "line.cir");
        assertTrue(model.getImportIssues().stream().anyMatch(issue ->
                issue.message().equals("Use AC analysis for transmission line T1.")), model.getImportIssues().toString());
    }

    /** The values are from LTspice 26.1.1 at 100 kHz and 215.443 kHz. */
    private static void assertProbe(AcResult result) {
        assertClose(new Complex(0.7183435466557755, -0.11223766901179504), voltage(result, "Rs", 2, 3));
        assertClose(new Complex(0.7025756845753445, -0.42469190407448315), voltage(result, "Rl", 1, 3));
        assertClose(new Complex(-0.0014051513691506878, 0.0008493838081489666), voltage(result, "Rl", 2, 3));
        assertClose(new Complex(0.23664165413890523, -0.8924835850092454), voltage(result, "Rl", 1, 4));
        assertClose(new Complex(0.01126625813376899, 0.004489506760471801), current(result, "T1 port 1", 3));
        assertClose(new Complex(-0.007742384044020296, 0.004680104782900804), current(result, "T1 port 2", 3));
    }

    private static void flags(StringBuilder sheet, Object... values) {
        for (int i = 0; i < values.length; i += 3) {
            sheet.append("FLAG ").append(values[i]).append(' ').append(values[i + 1]).append(' ').append(values[i + 2]).append('\n');
        }
    }

    private static void symbol(StringBuilder sheet, String placement, String name, String value) {
        sheet.append("SYMBOL ").append(placement).append("\nSYMATTR InstName ").append(name).append("\nSYMATTR Value ").append(value).append('\n');
    }

    private static AcResult solve(CircuitModel model) {
        assertTrue(model.getImportIssues().stream().allMatch(issue -> issue.note()), model.getImportIssues().toString());
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        return assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString()).execution().acPlan().execute();
    }

    private static CircuitModel roundTrip(CircuitModel model) throws Exception {
        return new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(model)), "line.ipes");
    }

    private static Complex voltage(AcResult result, String instance, int order, int index) {
        return result.groups().stream().filter(group -> group.members().contains(new AcResult.Member(instance, order)))
                .findFirst().orElseThrow().voltageV().get(index);
    }

    private static Complex current(AcResult result, String instance, int index) {
        return result.currents().stream().filter(trace -> trace.instance().equals(instance)).findFirst().orElseThrow().currentA().get(index);
    }

    private static void assertClose(Complex expected, Complex actual) {
        assertTrue(expected.subtract(actual).abs() <= 1e-6 * expected.abs(), "expected " + expected + " but was " + actual);
    }
}
