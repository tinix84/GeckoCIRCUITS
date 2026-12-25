package gecko.core.ac;

import gecko.core.circuit.circuitcomponents.CircuitTypCore;
import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.CircuitModel;
import gecko.core.io.importer.LtspiceImporter;
import gecko.core.io.importer.SpiceImporter;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class InductorCouplingAcTest {
    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.NEVER) Path directory;

    /** LTspice 26.1.1 gives V(b) = 0.58020 + j0.63980 at 10 kHz for 0.9 without Rser. */
    @ParameterizedTest
    @CsvSource({"0.9, omitted", "-0.9, omitted", "0.9, 5m"})
    void solvesTwoCoupledWindingsAfterReopen(double k, String series) throws Exception {
        var imported = coupled("K1 L1 L2 {kc}", k, series);
        assertTrue(imported.getConversionIssues().isEmpty(), imported.getConversionIssues().toString());
        var model = new CircuitFileParser().parse(
                new ByteArrayInputStream(new CircuitFileWriter().write(imported)), "synthetic.ipes");
        double ohms = series.equals("omitted") ? 0 : 0.005;
        var law = (AcComponent.Inductance) component(model, "L1").getAcComponent().law();
        assertEquals(ohms, law.evaluate(java.util.Map.of()).ohms());

        var result = solve(model);
        // V1 = (R1 + Rser + sL1) I1 + sM I2 and 0 = sM I1 + (Rser + sL2 + R2) I2, with V(b) = -R2 I2.
        var s = new Complex(0, 2 * Math.PI * 10_000);
        var mutual = s.scale(k * 20e-6);
        var first = s.scale(10e-6).add(new Complex(1 + ohms, 0));
        var second = s.scale(40e-6).add(new Complex(10 + ohms, 0));
        var expected = mutual.scale(10).divide(first.multiply(second).subtract(mutual.multiply(mutual)));
        var actual = voltage(result, "R2");
        assertEquals(0, expected.subtract(actual).abs(), 1e-12);
        if (ohms == 0) assertEquals(0, new Complex(0.58020, 0.63980).scale(Math.signum(k)).subtract(actual).abs(), 2e-5);
    }

    /** The parameter expression stays with the block, so an edited parameter changes the coefficient. */
    @Test
    void keepsTheCoefficientExpression() throws Exception {
        var model = coupled("K1 L1 L2 {kc}", 0.9, "omitted");
        var settings = model.getAcSettings();
        model.setAcSettings(new AcDocumentSettings(settings.sweep(), List.of(new ParameterDefinition("kc", "0")), settings.analysisId()));
        assertEquals(0, voltage(solve(model), "R2").abs(), 1e-15);
    }

    @ParameterizedTest
    @CsvSource({"K1 L1 L2 1.2, coefficient from -1 to 1", "K1 L1 L9 0.9, Missing coupled inductor L9",
            "K1 L1 L1 0.9, two different inductors", "K1 L1 L2 L3 0.9, two inductors and one coupling coefficient",
            "K1 L1 L2 {nope}, Unknown scalar parameter: nope"})
    void refusesAnInvalidCoupling(String statement, String reason) {
        var error = assertThrows(IllegalArgumentException.class, () -> coupled(statement, 0.9, "omitted"));
        assertTrue(error.getMessage().contains(reason), error.getMessage());
    }

    @Test
    void convertsACouplingToWindingsInATransientAnalysis() {
        var model = new SpiceImporter().convert("""
                coupled windings
                V1 a 0 1
                L1 a 0 1m
                L2 b 0 1m
                R2 b 0 1
                K1 L1 L2 0.9
                .tran 1u 1m
                """, "synthetic.cir");
        assertEquals(List.of(), model.getConversionIssues());
        assertEquals(2, model.getCircuitComponents().stream()
                .filter(part -> part.getType() == CircuitTypCore.LK_LKOP2.getTypeNumber()).count());
    }

    private CircuitModel coupled(String statement, double k, String series) throws Exception {
        for (String symbol : List.of("voltage", "res", "ind")) {
            try (var input = getClass().getResourceAsStream("/ltspice-hierarchy/" + symbol + ".asy")) {
                Files.copy(java.util.Objects.requireNonNull(input), directory.resolve(symbol + ".asy"));
            }
        }
        // The stock ind2 is ind with a phase dot.
        Files.copy(directory.resolve("ind.asy"), directory.resolve("ind2.asy"));
        String rser = series.equals("omitted") ? "" : "SYMATTR SpiceLine Rser=" + series;
        Path path = Files.writeString(directory.resolve("coupled.asc"), """
                Version 4
                SHEET 1 880 680
                WIRE 0 16 160 16
                WIRE 160 96 160 48
                WIRE 160 48 320 48
                WIRE 320 48 320 16
                WIRE 480 16 640 16
                FLAG 0 96 0
                FLAG 320 96 0
                FLAG 480 96 0
                FLAG 640 96 0
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value AC 1
                SYMBOL res 144 0 R0
                SYMATTR InstName R1
                SYMATTR Value 1
                SYMBOL ind 304 0 R0
                SYMATTR InstName L1
                SYMATTR Value 10u
                SYMATTR Type ind
                %s
                SYMBOL ind2 464 0 R0
                SYMATTR InstName L2
                SYMATTR Value 40u
                %s
                SYMBOL res 624 0 R0
                SYMATTR InstName R2
                SYMATTR Value 10
                TEXT 32 180 Left 2 !%s
                TEXT 32 220 Left 2 !.param kc=%s
                TEXT 32 260 Left 2 !.ac dec 1 10k 10k
                """.formatted(rser, rser, statement, k));
        return new LtspiceImporter().convertWithReceipt(path, directory, List.of(),
                AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C).model();
    }

    private static CircuitModel.ComponentData component(CircuitModel model, String name) {
        return model.getCircuitComponents().stream().filter(data -> data.getName().equals(name)).findFirst().orElseThrow();
    }

    private static AcResult solve(CircuitModel model) {
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        return assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString())
                .execution().acPlan().execute();
    }

    private static Complex voltage(AcResult result, String instance) {
        return result.groups().stream().filter(group -> group.members().contains(new AcResult.Member(instance, 1)))
                .findFirst().orElseThrow().voltageV().getFirst();
    }
}
