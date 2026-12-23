package gecko.core.io.importer;

import gecko.core.io.importer.ImportChoices.OptInLaw;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ImportChoicesTest {
    private static final String TRANSIENT_RC = "V1 a 0 1\nR1 a b 1k\nC1 b 0 1u\n.tran 1u 1m\n";
    private static final String EMPTY_SHEET = "Version 4\nSHEET 1 880 680\n";

    @TempDir
    Path directory;

    @Test
    void refusesACombinationThatNoImportCanUse() throws Exception {
        var cards = Files.writeString(directory.resolve("cards.lib"), ".model local NPN(Is=1e-14)\n");
        var library = Files.writeString(directory.resolve("library.dio"), ".model local D(Is=1e-14)\n");

        assertRefused("Select one diode model library with the exponential diode option.",
                () -> new ImportChoices(Set.of(), null, library));
        String both = "Select both the bipolar transistor option and a local model file for ASC input.";
        assertRefused(both, () -> new LtspiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS)));
        assertRefused(both, () -> new LtspiceImporter(new ImportChoices(Set.of(), cards, null)));
        assertRefused("Use the Level 1 MOSFET option with flat transient SPICE input.",
                () -> new LtspiceImporter(ImportChoices.of(OptInLaw.LEVEL_ONE_MOSFETS)));
        String file = "Use a model file only with an LTspice schematic.";
        assertRefused(file, () -> new SpiceImporter(new ImportChoices(Set.of(OptInLaw.BIPOLAR_TRANSISTORS), cards, null)));
        assertRefused(file, () -> new SpiceImporter(new ImportChoices(Set.of(OptInLaw.EXPONENTIAL_DIODES), null, library)));
    }

    @Test
    void refusesALawThatCannotApplyToTheConvertedCircuit() throws Exception {
        String diodes = "Require an AC analysis or a transient exponential diode.";
        String bipolar = "Use the bipolar transistor option with SPICE AC input.";
        assertRefused(diodes, () -> new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES))
                .convert(TRANSIENT_RC, "rc.cir"));
        assertRefused(bipolar, () -> new SpiceImporter(ImportChoices.of(OptInLaw.BIPOLAR_TRANSISTORS))
                .convert(TRANSIENT_RC, "rc.cir"));
        var schematic = new LtspiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES));
        assertRefused(diodes, () -> schematic.convert(EMPTY_SHEET, "empty.asc"));
        var input = Files.writeString(directory.resolve("empty.asc"), EMPTY_SHEET);
        assertRefused(diodes, () -> schematic.convert(input, directory));
    }

    @Test
    void theCommandLineRefusesALawThatPlecsInputCannotUse() throws Exception {
        var input = Files.writeString(directory.resolve("model.plecs"), "Plecs { }\n");
        for (OptInLaw law : Set.of(OptInLaw.BIPOLAR_TRANSISTORS, OptInLaw.LEVEL_ONE_MOSFETS, OptInLaw.EXPONENTIAL_DIODES)) {
            var output = directory.resolve(law + ".ipes");
            assertEquals(1, Main.run(new String[]{input.toString(), output.toString(), law.flag()}, System.out, System.err));
            assertFalse(Files.exists(output));
        }
    }

    @Test
    void theCommandLineRefusesTransistorsForAnUnknownExtension() throws Exception {
        var input = Files.writeString(directory.resolve("amplifier.net"),
                "V1 a 0 0 AC 1\nR1 a b 1k\nC1 b 0 1u\n.ac dec 1 1 10\n");
        var accepted = directory.resolve("accepted.ipes");
        assertEquals(0, Main.run(new String[]{input.toString(), accepted.toString()}, System.out, System.err));
        for (OptInLaw law : Set.of(OptInLaw.BIPOLAR_TRANSISTORS, OptInLaw.LEVEL_ONE_MOSFETS)) {
            var output = directory.resolve(law + ".ipes");
            assertEquals(1, Main.run(new String[]{input.toString(), output.toString(), law.flag()}, System.out, System.err));
            assertFalse(Files.exists(output));
        }
    }

    private static void assertRefused(String message, Executable action) {
        assertEquals(message, assertThrows(IllegalArgumentException.class, action).getMessage());
    }
}
