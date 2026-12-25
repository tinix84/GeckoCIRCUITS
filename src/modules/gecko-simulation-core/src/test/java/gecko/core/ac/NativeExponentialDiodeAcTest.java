package gecko.core.ac;

import gecko.core.io.AcMetadataCodec;
import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.LtspiceImporter;
import gecko.core.io.importer.Main;
import gecko.core.io.importer.SpiceImporter;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class NativeExponentialDiodeAcTest {
    private static final String DECK = """
            * Active diffusion-charge witness at 27 °C
            I1 0 a DC 100u AC 1m
            D1 a 0 DOTA
            .model DOTA D(tt=100n Rs=10m N=100m)
            .ac dec 30 10k 10meg
            .end
            """;

    @Test
    void exponentialModelRequiresOptInAndCannotFallBackToATransientDiode() {
        assertTrue(new SpiceImporter().convert(DECK, "diode.cir").getImportIssues().stream()
                .anyMatch(issue -> issue.component().equals("D1")));
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(DECK, "diode.cir");
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        model.setAcSettings(null);
        var prep = new CircuitPreparation();
        assertFalse(prep.prepare(prep.capture(model), PreparationRequest.defaults()).report().readyForHeadless());
    }

    @Test
    void persistedLawFindsForwardBiasAndStampsDiffusionChargeAndSeriesResistance() throws Exception {
        var source = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(DECK, "diode.cir");
        assertTrue(source.getImportIssues().isEmpty(), source.getImportIssues().toString());
        var model = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(source)), "diode.ipes");
        var prep = new CircuitPreparation();
        var result = prep.prepare(prep.capture(model), PreparationRequest.defaults());
        var ready = assertInstanceOf(PreparationResult.Ready.class, result, result.report().toString());
        var plan = ready.execution().acPlan();
        var point = plan.diodeOperatingPoints().getFirst();
        assertEquals(1e-4, point.currentA(), 1e-12);
        assertEquals(0.0595571925, point.voltageV(), 1e-8);
        var sweep = plan.execute();
        var output = sweep.groups().stream().filter(group -> group.members().contains(new AcResult.Member("D1", 1))).findFirst().orElseThrow();
        var current = sweep.currents().stream().filter(trace -> trace.instance().equals("D1")).findFirst().orElseThrow();
        double gd = (1e-4 + 1e-14) / (0.1 * 1.380649e-23 * 300.15 / 1.602176634e-19);
        for (int sample = 0; sample < sweep.frequencyHz().size(); sample++) {
            double omega = 2 * Math.PI * sweep.frequencyHz().get(sample);
            var expected = new Complex(0.01, 0).add(Complex.ONE.divide(new Complex(gd, omega * 100e-9 * gd)))
                    .scale(1e-3);
            assertTrue(expected.subtract(output.voltageV().get(sample)).abs() < 1e-9);
            assertTrue(new Complex(1e-3, 0).subtract(current.currentA().get(sample)).abs() < 1e-12);
        }
    }

    @Test
    void gminOptionSetsTheLeakageOfAReverseBiasedDiode() throws Exception {
        String deck = DECK.replace("DC 100u AC 1m", "DC -1n AC 1p").replace("D(tt=100n Rs=10m N=100m)", "D(Is=1f)")
                .replace(".end", ".options reltol=0.01 gmin=100p\n.end");
        var source = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(deck, "gmin.cir");
        assertEquals(List.of("IGNORED_OPTION"), source.getImportIssues().stream().map(issue -> issue.code()).toList());
        var model = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(source)), "gmin.ipes");
        // (1 nA - Is) / 100 pS. The default of 1 pS gives -1 kV.
        assertEquals(-9.99999, new AcExecutionPlan(model).diodeOperatingPoints().getFirst().voltageV(), 1e-6);
        // An ideal diode without Roff has an off resistance of 1 / Gmin.
        var ideal = new SpiceImporter().convert(deck.replace("D(Is=1f)", "D(Vfwd=1)"), "ideal.cir");
        assertEquals(-10, new AcExecutionPlan(ideal).diodeOperatingPoints().getFirst().voltageV(), 1e-6);
    }

    /** LTspice 26.1.1, gmin = 1f, 100 kHz: terminal voltage, current, and the parts of the admittance. */
    @ParameterizedTest
    @CsvSource({
        "Is=1e-9 N=1.5 Ikf=1m, 0.65, 0.004234582185745239, 0.0573179050326382, 0",
        "Is=1e-14 N=1 Isr=1n Vj=.7 M=.4, -3, -1.946524719187437e-09, 2.103970433899062e-10, 0",
        "Is=1e-14 N=1 Isr=1n Nr=2 Vj=.7 M=.4, 0.5, 1.2150975635449868e-05, 0.0002647381187343418, 0",
        "Is=1e-9 N=1.5 Ikf=1m Isr=1u Nr=2.5 Vj=.7 M=.4 Cjo=100p TT=1u Rs=.1 Eg=1.3 Xti=2 Trs1=1m Tikf=2m Kf=1e-10 Af=1.2 Fc=.5, -0.2, -1.0572202882030979e-06, 1.2447480890465101e-06, 5.760460631331583e-05",
        "Is=1e-9 N=1.5 Ikf=1m Isr=1u Nr=2.5 Vj=.7 M=.4 Cjo=100p TT=1u Rs=.1, 0.65, 0.013277005404233932, 0.15901629211193313, 0.09783046299065513"})
    void highInjectionAndRecombinationMatchTheLtspiceProbe(String card, double voltage, double current, double real, double imaginary) throws Exception {
        var source = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(
                "V1 a 0 " + voltage + " AC 1\nD1 a 0 MD\n.model MD D(" + card + ")\n.options gmin=1f\n.ac dec 1 100k 1meg\n.end\n", "vendor.cir");
        assertEquals(List.of("IGNORED_OPTION"), source.getImportIssues().stream().map(issue -> issue.code()).toList());
        var model = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(source)), "vendor.ipes");
        var plan = new AcExecutionPlan(model);
        assertEquals(1, plan.diodeOperatingPoints().getFirst().currentA() / current, 1e-4);
        var admittance = plan.execute().currents().stream().filter(trace -> trace.instance().equals("D1")).findFirst().orElseThrow().currentA().getFirst();
        var expected = new Complex(real, imaginary);
        assertEquals(0, admittance.subtract(expected).abs() / expected.abs(), 1e-4, admittance.toString());
    }

    @Test
    void anotherForwardCapacitanceCoefficientOrTemperatureIsRefused() {
        var importer = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES));
        for (String deck : List.of(DECK.replace("N=100m", "N=100m Fc=.9"), DECK.replace(".end", ".temp 50\n.end"),
                DECK.replace(".end", ".options temp=50\n.end"), DECK.replace(".end", ".options tnom=50\n.end"))) {
            var issues = importer.convert(deck, "refused.cir").getImportIssues();
            assertTrue(issues.stream().anyMatch(issue -> !issue.code().equals("IGNORED_OPTION")), deck + issues);
        }
    }

    @Test
    void subPicoampBiasMustConvergeInVoltageAsWellAsCurrent() {
        String deck = DECK.replace("100u AC 1m", "0.5p AC 1p").replace("D(tt=100n Rs=10m N=100m)", "D(Is=10f)");
        var plan = new AcExecutionPlan(new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(deck, "small-bias.cir"));
        var point = plan.diodeOperatingPoints().getFirst();
        assertTrue(point.voltageV() > 0.07);
        assertEquals(0.5e-12, point.currentA(), 1e-19);
    }

    @Test
    void biasConvergesWhenAMilliohmBranchAtHighVoltageSetsTheResidualRoundingFloor() {
        // Archive cases 104 and 109: a 1 mOhm inductor resistance at 400 V puts 4e5 A terms in a KCL row.
        String deck = """
                * Reverse-biased clamp beside a high-voltage milliohm branch
                V1 a 0 400
                R1 a b 1m
                R2 b c 1.59meg
                R3 c 0 10k
                D1 0 c DOTA
                I1 0 c DC 0 AC 1m
                .model DOTA D(tt=100n Rs=10m N=100m)
                .ac dec 10 10 1k
                .end
                """;
        var point = new AcExecutionPlan(new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(deck, "rounding-floor.cir"))
                .diodeOperatingPoints().getFirst();
        assertEquals(-400 * 10e3 / (1.59e6 + 10e3 + 1e-3), point.voltageV(), 1e-6);
    }

    @Test
    void rejectsModelEffectsOutsideTheSupportedLaw() {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(DECK.replace("tt=100n", "Nbv=2"), "diode.cir");
        assertTrue(model.getImportIssues().stream().anyMatch(issue -> issue.component().equals("D1")
                && issue.message().contains("nbv")), model.getImportIssues().toString());
    }

    @Test
    void savedBreakdownVoltageAdmitsAReverseBiasBelowBreakdownAndRejectsOneThatReachesIt() throws Exception {
        String deck = """
                * Reverse-biased clamp with breakdown
                V1 a 0 -3
                R1 a b 1k
                D1 b 0 DBV
                I1 0 b DC 0 AC 1m
                .model DBV D(tt=100n Rs=10m N=100m BV=5 Ibv=1u)
                .ac dec 10 10 1k
                .end
                """;
        var source = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(deck, "breakdown.cir");
        assertTrue(source.getImportIssues().isEmpty(), source.getImportIssues().toString());
        var model = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(source)), "breakdown.ipes");
        assertEquals(-3, new AcExecutionPlan(model).diodeOperatingPoints().getFirst().voltageV(), 1e-6);

        var error = assertThrows(IllegalArgumentException.class, () -> new AcExecutionPlan(
                new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(deck.replace("V1 a 0 -3", "V1 a 0 -6"), "breakdown.cir")));
        assertTrue(error.getMessage().contains("D1") && error.getMessage().contains("reverse breakdown"), error.getMessage());
    }

    @Test
    void breakdownUsesANewLawTagSoDocumentsWithoutItKeepTheirEncoding() {
        // EXPONENTIAL_DIODE_V2, as written before breakdown was carried.
        String saved = "1.RDE.MA.MSwy.RVhQT05FTlRJQUxfRElPREVfVjI.ZA.MWUtMTQ.MQ.MA.MA.MA.MQ.MC41";
        var plain = new AcComponent("D1", List.of(), false, new AcComponent.ExponentialDiode("d", "1e-14", "1", "0", "0"));
        assertEquals(saved, AcMetadataCodec.encode(plain));
        assertEquals(plain, AcMetadataCodec.decodeComponent(saved));
        var breakdown = new AcComponent("D1", List.of(), false, new AcComponent.ExponentialDiode("d", "1e-14", "1", "0",
                "0", "0", "1", "0.5", "5", "1u"));
        assertEquals(breakdown, AcMetadataCodec.decodeComponent(AcMetadataCodec.encode(breakdown)));
    }

    @Test
    void profiledHierarchyBiasesAChildDiodeFromItsOwnModelCard(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("root.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 0 0
                FLAG 0 80 a
                FLAG 128 0 a
                SYMBOL current 0 0 R0
                SYMATTR InstName I1
                SYMATTR Value 100u AC 1m
                SYMBOL clamp 128 0 R0
                SYMATTR InstName X1
                TEXT 0 160 Left 2 !.ac dec 30 10k 10meg
                """);
        Files.writeString(directory.resolve("clamp.asy"), """
                Version 4
                SymbolType BLOCK
                PIN 0 0 NONE 8
                PINATTR PinName A
                PINATTR SpiceOrder 1
                """);
        Files.writeString(directory.resolve("clamp.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 16 0 A
                FLAG 16 64 0
                SYMBOL diode 0 0 R0
                SYMATTR InstName D1
                SYMATTR Value DOTA
                TEXT 0 120 Left 2 !.model DOTA D(tt=100n Rs=10m N=100m)
                """);
        writeSymbols(directory);
        Path output = directory.resolve("clamp.ipes");
        var log = new ByteArrayOutputStream();
        try (var stream = new PrintStream(log)) {
            assertEquals(0, Main.run(new String[]{directory.resolve("root.asc").toString(), output.toString(),
                    "--symbols", directory.toString(), "--source-root", directory.toString(),
                    "--profile", AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C.profileId(), "--exponential-diodes"},
                    stream, stream), log.toString());
        }
        var model = new CircuitFileParser().parse(output.toString());
        assertTrue(model.getAcProvenance().origin().tested());
        var point = new AcExecutionPlan(model).diodeOperatingPoints().getFirst();
        assertEquals(1e-4, point.currentA(), 1e-12);
        assertEquals(0.0595571925, point.voltageV(), 1e-8);

        Files.writeString(directory.resolve("clamp.asc"), Files.readString(directory.resolve("clamp.asc"))
                .replace("N=100m)", "N=100m Nbv=2)"));
        var error = assertThrows(IllegalArgumentException.class, () -> new LtspiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert(
                directory.resolve("root.asc"), directory, List.of(directory), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C));
        assertTrue(error.getMessage().contains("unsupported parameters: nbv"), error.getMessage());
    }

    @Test
    void diodeWithoutAModelCardUsesTheLtspiceDefaultAndAnUndefinedNameStaysAnError(@TempDir Path directory)
            throws Exception {
        writeSymbols(directory);
        // LTspice 26.1.1 netlists a stock diode with the symbol's Value D as `.model D D`. Measured there at 1 mA:
        // V = 0.655118823 V and an AC conductance of 3.866256120e-2 S (Is=1e-14, N=1, Rs=0, Cjo=0, Tt=0, Gmin=1e-12).
        for (String value : new String[]{"", "SYMATTR Value D"}) {
            var log = new ByteArrayOutputStream();
            int status = importFlatDiode(directory, value, "", log);
            assertEquals(0, status, log.toString());
            var plan = new AcExecutionPlan(new CircuitFileParser().parse(directory.resolve("flat.ipes").toString()));
            assertEquals(0.655118823, plan.diodeOperatingPoints().getFirst().voltageV(), 1e-6);
            var sweep = plan.execute();
            var node = sweep.groups().stream().filter(group -> group.members().contains(new AcResult.Member("D1", 1)))
                    .findFirst().orElseThrow();
            assertEquals(3.866256120e-2, Complex.ONE.divide(node.voltageV().getFirst()).real(), 3.866256120e-2 * 1e-5);
        }
        var log = new ByteArrayOutputStream();
        assertEquals(1, importFlatDiode(directory, "SYMATTR Value NOSUCHDIODE", "", log));
        assertTrue(log.toString().contains("Require a local exponential diode model."), log.toString());
    }

    @Test
    void libraryResolvesADiodeNameNoSheetDefinesAndALocalCardWins(@TempDir Path directory) throws Exception {
        writeSymbols(directory);
        String card = "LIBD D(Is=2n Rs=.5 N=1.8 Cjo=4p M=.4 tt=20n Iave=200m Vpk=75 mfg=Test type=silicon)";
        Path library = directory.resolve("library.dio");
        Files.writeString(library, "* Test diode library\n.model " + card + "\n.model LIBK D(Is=200u N=1.7 Nbv=2)\n");
        String value = "SYMATTR Value LIBD";
        var log = new ByteArrayOutputStream();

        assertEquals(1, importFlatDiode(directory, value, "", log));
        assertTrue(log.toString().contains("Require a local exponential diode model."), log.toString());

        log.reset();
        assertEquals(0, importFlatDiode(directory, value + "\nTEXT 0 200 Left 2 !.model " + card, "", log), log.toString());
        double local = flatDiodeVoltage(directory);
        log.reset();
        assertEquals(0, importFlatDiode(directory, value, library.toString(), log), log.toString());
        assertEquals(local, flatDiodeVoltage(directory), 1e-12);
        assertTrue(new CircuitFileParser().parse(directory.resolve("flat.ipes").toString()).getAcProvenance()
                .dependencySha256().containsKey("diode-model-library"));

        log.reset();
        assertEquals(0, importFlatDiode(directory, value + "\nTEXT 0 200 Left 2 !.model LIBD D(Is=1e-14)",
                library.toString(), log), log.toString());
        assertEquals(0.655118823, flatDiodeVoltage(directory), 1e-6);

        log.reset();
        assertEquals(1, importFlatDiode(directory, "SYMATTR Value LIBK", library.toString(), log));
        assertTrue(log.toString().contains("unsupported parameters: nbv"), log.toString());

        Files.writeString(library, ".model " + card + "\n.lib other.lib\n");
        log.reset();
        assertEquals(1, importFlatDiode(directory, value, library.toString(), log));
        assertTrue(log.toString().contains("Require only .model cards in the diode model library."), log.toString());
        log.reset();
        try (var stream = new PrintStream(log)) {
            assertEquals(1, Main.run(new String[]{directory.resolve("flat.asc").toString(), directory.resolve("flat.ipes").toString(),
                    "--symbols", directory.toString(), "--diode-library", library.toString()}, stream, stream));
        }
        assertTrue(log.toString().contains("with the exponential diode option"), log.toString());
    }

    private static double flatDiodeVoltage(Path directory) throws Exception {
        return new AcExecutionPlan(new CircuitFileParser().parse(directory.resolve("flat.ipes").toString()))
                .diodeOperatingPoints().getFirst().voltageV();
    }

    /** A 1 mA DC source forward biases D1; its AC current is 1 A, so V(a) is the diode impedance. */
    private static int importFlatDiode(Path directory, String diodeAttributes, String library, ByteArrayOutputStream log)
            throws Exception {
        Files.writeString(directory.resolve("flat.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 0 0
                FLAG 0 80 a
                FLAG 16 0 a
                FLAG 16 64 0
                SYMBOL current 0 0 R0
                SYMATTR InstName I1
                SYMATTR Value 1m AC 1
                SYMBOL diode 0 0 R0
                SYMATTR InstName D1
                %s
                TEXT 0 160 Left 2 !.ac dec 1 1k 10k
                """.formatted(diodeAttributes));
        Files.deleteIfExists(directory.resolve("flat.ipes"));
        var args = new java.util.ArrayList<>(List.of(directory.resolve("flat.asc").toString(),
                directory.resolve("flat.ipes").toString(), "--symbols", directory.toString(),
                "--source-root", directory.toString(), "--profile", AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C.profileId()));
        if (!library.isEmpty()) args.addAll(List.of("--diode-library", library));
        args.add("--exponential-diodes");
        try (var stream = new PrintStream(log)) {
            return Main.run(args.toArray(String[]::new), stream, stream);
        }
    }

    private void writeSymbols(Path directory) throws Exception {
        Files.writeString(directory.resolve("diode.asy"), """
                Version 4
                SymbolType CELL
                SYMATTR Value D
                SYMATTR Prefix D
                SYMATTR Description Diode
                PIN 16 0 NONE 0
                PINATTR PinName +
                PINATTR SpiceOrder 1
                PIN 16 64 NONE 0
                PINATTR PinName -
                PINATTR SpiceOrder 2
                """);
        try (var symbol = getClass().getResourceAsStream("/ltspice-hierarchy/current.asy")) {
            Files.copy(Objects.requireNonNull(symbol), directory.resolve("current.asy"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Test
    void transientLawMatchesTheStaticLawAndItsChargeSlope() {
        String card = "D(Is=1e-12 N=1.3 Rs=20m Tt=12n Cjo=50p Vj=.7 M=%s Bv=8 Ibv=1u Ikf=.5 Isr=1n Nr=2.1)";
        for (String grading : new String[]{".4", "1"}) {
            var law = assertInstanceOf(AcComponent.ExponentialDiode.class, new SpiceImporter(
                    ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert("* diode\nV1 a 0 .6\nD1 a 0 dtest\n.model dtest "
                    + card.formatted(grading) + "\n.tran 10n 1u\n", "diode.cir").getCircuitComponents().get(1).getAcComponent().law());
            assertTrue(law.transientLaw());
            assertEquals(law, AcComponent.savedForm(law.savedFields().get(0)).reader().apply(law.savedFields().subList(1, 15)));
            var diode = law.evaluate(Map.of());
            for (double voltage = -6; voltage < 1; voltage += .07) {
                var bias = diode.at(voltage);
                var point = diode.transientAt(voltage, 0, 0, 0);
                assertEquals(bias.current(), point.current(), 1e-9 * Math.abs(bias.current()) + 1e-18);
                assertEquals(bias.conductance(), point.conductance(), 1e-8 * bias.conductance());
                double delta = 1e-5;
                var up = diode.transientAt(voltage + delta, 0, 0, 0);
                var down = diode.transientAt(voltage - delta, 0, 0, 0);
                double slope = (up.charge() - down.charge()) / (up.junctionVoltage() - down.junctionVoltage());
                assertEquals(1, slope / bias.chargeSlope(), 1e-4, "at " + voltage);
            }
        }
    }

    /** The two reverse currents at 27 degrees, as measured in LTspice 26.1.1: Ibv with Nbv plus Ibvl with Nbvl. */
    @Test
    void transientLawAddsTheTwoBreakdownTermsAndSavesThem() {
        var model = new SpiceImporter(ImportChoices.of(OptInLaw.EXPONENTIAL_DIODES)).convert("""
                * zener
                V1 a 0 1
                D1 a 0 dz
                .model dz D(Is=1e-15 Bv=5 Ibv=1m Nbv=2 Ibvl=1u Nbvl=20 Tbv1=1m Vp=.4)
                .tran 10n 1u
                """, "zener.cir");
        assertEquals(List.of("IGNORED_MODEL_PARAMETER"), model.getConversionIssues().stream().map(issue -> issue.code()).toList());
        assertTrue(model.getConversionIssues().getFirst().note());
        var law = assertInstanceOf(AcComponent.ExponentialDiode.class,
                model.getCircuitComponents().get(1).getAcComponent().law());
        assertEquals("EXPONENTIAL_DIODE_TRANSIENT_V3", law.savedFields().getFirst());
        assertEquals(law, AcComponent.savedForm(law.savedFields().getFirst()).reader().apply(law.savedFields().subList(1, 18)));
        double thermal = 1.380649e-23 * 300.15 / 1.602176634e-19;
        for (double excess : new double[]{-.3, 0, .1}) {
            double expected = 1e-3 * Math.exp(excess / (2 * thermal)) + 1e-6 * Math.exp(excess / (20 * thermal));
            var diode = law.evaluate(Map.of());
            var point = diode.transientAt(-5 - excess, 0, 0, 0);
            assertEquals(-expected, point.current(), 1e-9 * expected + 1e-11);
            double slope = (diode.transientAt(-5 - excess + 1e-6, 0, 0, 0).current()
                    - diode.transientAt(-5 - excess - 1e-6, 0, 0, 0).current()) / 2e-6;
            assertEquals(1, point.conductance() / slope, 1e-4);
        }
    }
}
