package gecko.core.ac;

import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.SpiceImporter;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import java.io.ByteArrayInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** The LTspice attributes Rser, Rpar and ac of a capacitor and a resistor. The values are from LTspice 26.1.1 at 1 kHz. */
class PassiveAttributesAcTest {
    private static final String PROBE = """
            V1 in 0 2 AC 1
            R1 in a 1k
            C1 a 0 100n Rser=70
            R2 in b 1k
            C2 b 0 100n Rpar=2k
            R3 in c 1k
            C3 c 0 100n rpar={2*r} Rser=70
            R4 in d 9k ac 1k
            R5 d 0 1k
            R6 in e 9k ac=2k
            R7 e 0 1k
            B1 z 0 V=V(d)*V(b)
            R8 z 0 1k
            R9 in f 1k
            C4 f 0 {100n-c}
            .param r=1k c=200n
            .ac dec 1 1k 10k
            """;
    private static final SpiceImporter IMPORTER = new SpiceImporter(ImportChoices.of(OptInLaw.BEHAVIOURAL_SOURCES));

    @Test
    void matchesTheLtspiceProbe() throws Exception {
        var imported = IMPORTER.convert(PROBE, "attributes.cir");
        assertTrue(imported.getImportIssues().isEmpty(), imported.getImportIssues().toString());
        var model = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(imported)), "attributes.ipes");
        var preparation = new CircuitPreparation();
        var prepared = preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
        var result = assertInstanceOf(PreparationResult.Ready.class, prepared, prepared.report().toString()).execution().acPlan().execute();
        assertVoltage(result, "C1", 0.7090754530480088, -0.4327297169549493);
        assertVoltage(result, "C2", 0.5671540285165735, -0.23756892392553644);
        assertVoltage(result, "C3", 0.5602172005292911, -0.22998134016185456);
        assertVoltage(result, "R5", 0.5, 0);
        assertVoltage(result, "R7", 1.0 / 3, 0);
        // The product needs the bias of both nodes: 0.2 V with the DC resistance, and 4/3 V with Rpar.
        assertVoltage(result, "R8", 0.7800974723699814, -0.04751378478510726);
        // A negative capacitance: 1 / (1 - 2j*pi*0.1).
        assertVoltage(result, "C4", 0.7169568003248977, 0.4504772433683886);
        var current = result.currents().stream().filter(trace -> trace.instance().equals("C2")).findFirst().orElseThrow().currentA().getFirst();
        assertEquals(0, current.subtract(new Complex(0.0004328459714834263, 0.00023756892392553646)).abs(), 1e-9);
    }

    @ParameterizedTest
    @ValueSource(strings = {"C1 a 0 100n Rser=70 Lser=1n", "C1 a 0 100n Rser=1 Rser=2", "C1 a 0 100n Rpar=0", "C1 a 0 100n Rser=-1",
        "C1 a 0 0", "R9 a 0 1k ac", "R9 a 0 1k ac=0", "R9 a 0 1k tc=1"})
    void refusesAnotherAttribute(String element) {
        var model = IMPORTER.convert("V1 a 0 1 AC 1\nR1 a 0 1k\n" + element + "\n.ac dec 1 1k 10k\n", "attributes.cir");
        assertEquals(1, model.getImportIssues().size(), model.getImportIssues().toString());
    }

    private static void assertVoltage(AcResult result, String instance, double real, double imaginary) {
        var voltage = result.groups().stream().filter(group -> group.members().contains(new AcResult.Member(instance, 1)))
                .findFirst().orElseThrow().voltageV().getFirst();
        assertEquals(0, voltage.subtract(new Complex(real, imaginary)).abs(), 1e-7, instance + " " + voltage);
    }
}
