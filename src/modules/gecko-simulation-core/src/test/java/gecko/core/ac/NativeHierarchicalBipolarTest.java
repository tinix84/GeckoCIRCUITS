package gecko.core.ac;

import gecko.core.io.ArtifactDigest;
import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.importer.ImportChoices;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.LtspiceImporter;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class NativeHierarchicalBipolarTest {
    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.NEVER) Path directory;

    @Test
    void bipolarChildCurrentsFollowThePhysicalBoundaryAfterReopening() throws Exception {
        Files.writeString(directory.resolve("root.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 collector
                FLAG 0 96 0
                FLAG 128 16 base
                FLAG 128 96 0
                FLAG 256 160 collector
                FLAG 256 208 base
                FLAG 256 256 0
                SYMBOL voltage 0 0 R0
                SYMATTR InstName Vc
                SYMATTR Value 5
                SYMBOL voltage 128 0 R0
                SYMATTR InstName Vb
                SYMATTR Value 0.65 AC 1
                SYMBOL stage 256 160 R0
                SYMATTR InstName X1
                TEXT 0 304 Left 2 !.ac dec 2 10 100k
                """);
        Files.writeString(directory.resolve("stage.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 64 0 C
                FLAG 0 48 B
                FLAG 64 96 E
                SYMBOL npn 0 0 R0
                SYMATTR InstName Q1
                SYMATTR Value local
                SYMATTR Value2 area=3
                """);
        stockSymbols();
        var cards = Files.writeString(directory.resolve("local.models"), ".model local NPN(Is=1e-14 Bf=100)\n");
        var imported = new LtspiceImporter(new ImportChoices(java.util.Set.of(OptInLaw.BIPOLAR_TRANSISTORS), cards, null)).convert(directory.resolve("root.asc"), directory, java.util.List.of(directory));
        assertTrue(imported.getImportIssues().isEmpty(), imported.getImportIssues().toString());
        var model = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(imported)), "hierarchy.ipes");
        assertEquals(ArtifactDigest.sha256(Files.readAllBytes(cards)), model.getAcProvenance().dependencySha256()
                .get("semiconductor-model-cards"));
        var law = model.getCircuitComponents().stream().filter(c -> "Q1".equals(c.getName())).findFirst().orElseThrow()
                .getAcComponent().law();
        assertEquals("3", assertInstanceOf(AcComponent.Bipolar.class, law).area());

        var response = new AcExecutionPlan(model).execute();
        var ports = response.hierarchy().ports().stream().collect(Collectors.toMap(trace -> trace.internal().instance(),
                AcResult.PortTrace::currentIntoChildA));
        var supply = response.currents().stream().filter(trace -> trace.instance().equals("Vc")).findFirst().orElseThrow();
        assertEquals(java.util.Set.of("C", "B", "E"), ports.keySet());
        for (int i = 0; i < response.frequencyHz().size(); i++) {
            assertTrue(ports.get("C").get(i).abs() > 1e-3);
            assertEquals(0, ports.get("C").get(i).add(supply.currentA().get(i)).abs(), 1e-12);
            assertEquals(0, ports.get("C").get(i).add(ports.get("B").get(i)).add(ports.get("E").get(i)).abs(), 1e-12);
        }
    }

    @Test
    void theTestedProfileFindsLocalAndLibraryTransistorsAndTheZenerSymbol() throws Exception {
        stockSymbols();
        Files.writeString(directory.resolve("root.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 supply
                FLAG 0 96 0
                FLAG 128 16 base
                FLAG 128 96 0
                FLAG 256 160 supply
                FLAG 256 208 base
                FLAG 256 256 0
                FLAG 464 0 supply
                FLAG 400 48 base
                FLAG 464 96 0
                FLAG 616 0 0
                FLAG 616 64 supply
                SYMBOL voltage 0 0 R0
                SYMATTR InstName Vc
                SYMATTR Value 5
                SYMBOL voltage 128 0 R0
                SYMATTR InstName Vb
                SYMATTR Value 0.65 AC 1
                SYMBOL stage 256 160 R0
                SYMATTR InstName X1
                SYMBOL npn 400 0 R0
                SYMATTR InstName Q2
                SYMATTR Value 2Nlib
                SYMBOL zener 600 0 R0
                SYMATTR InstName D1
                SYMATTR Value DZen
                TEXT 0 304 Left 2 !.ac dec 2 10 100k
                TEXT 0 336 Left 2 !.model DZen D(Vrev=4 Ron=100)
                """);
        Files.writeString(directory.resolve("stage.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 64 0 C
                FLAG 0 48 B
                FLAG 64 96 E
                SYMBOL npn 0 0 R0
                SYMATTR InstName Q1
                SYMATTR Value local
                TEXT 0 200 Left 2 !.model local npn(Is=1e-14 Bf=100)
                """);
        var library = Files.writeString(directory.resolve("library.bjt"), "* stock\n.model 2Nlib NPN(Is=2e-14 Bf=50\n+ Vceo=40)\n");
        var importer = new LtspiceImporter(new ImportChoices(java.util.Set.of(OptInLaw.BIPOLAR_TRANSISTORS), null, null, library));
        var imported = importer.convert(directory.resolve("root.asc"), directory, java.util.List.of(directory),
                AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C);
        assertTrue(imported.getImportIssues().isEmpty(), imported.getImportIssues().toString());
        var model = new CircuitFileParser().parse(new ByteArrayInputStream(new CircuitFileWriter().write(imported)), "stock.ipes");
        var dependencies = model.getAcProvenance().dependencySha256();
        assertEquals(ArtifactDigest.sha256(Files.readAllBytes(library)), dependencies.get("bipolar-model-library"));
        assertTrue(dependencies.keySet().containsAll(java.util.Set.of("npn.asy", "zener.asy")), dependencies.toString());
        assertFalse(dependencies.containsKey("diode.asy"));

        var plan = new AcExecutionPlan(model);
        // The zener carries (5 V - 4 V) / 100 ohm in reverse breakdown.
        assertEquals(-.01, plan.diodeOperatingPoints().getFirst().currentA(), 1e-9);
        var response = plan.execute();
        double gm = 1e-14 * Math.exp(.65 / .025864925786328215) / .025864925786328215;
        for (var expected : java.util.Map.of("Q2 collector", 2 * gm, "Q2 base", 2 * gm / 50, "Q2 emitter", -2 * gm * 1.02,
                "X1:Q1 collector", gm).entrySet()) {
            var trace = response.currents().stream().filter(current -> current.instance().equals(expected.getKey())).findFirst()
                    .orElseThrow(() -> new AssertionError(response.currents().stream().map(AcResult.CurrentTrace::instance).toList()));
            assertEquals(expected.getValue(), trace.currentA().getFirst().real(), 1e-6 * gm);
        }
    }

    @Test
    void theGminOptionOfTheRootSheetSetsTheLeakageOfAChildDiode() throws Exception {
        stockSymbols();
        Files.writeString(directory.resolve("root.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 supply
                FLAG 0 96 0
                FLAG 256 160 supply
                FLAG 256 208 0
                FLAG 256 256 0
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value 5 AC 1
                SYMBOL stage 256 160 R0
                SYMATTR InstName X1
                TEXT 0 304 Left 2 !.ac dec 2 10 100k
                TEXT 0 336 Left 2 !.options reltol=0.01 gmin=100p
                """);
        Files.writeString(directory.resolve("stage.asc"), """
                Version 4
                SHEET 1 880 680
                WIRE 64 32 64 0
                FLAG 64 0 C
                FLAG 0 48 B
                FLAG 64 96 E
                FLAG 0 112 E
                SYMBOL zener 80 96 R180
                SYMATTR InstName D1
                SYMATTR Value leak
                SYMBOL zener -16 48 R0
                SYMATTR InstName D2
                SYMATTR Value leak
                TEXT 0 200 Left 2 !.model leak D(Vfwd=1)
                """);
        var model = new LtspiceImporter().convert(directory.resolve("root.asc"), directory, java.util.List.of(directory),
                AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C);
        // LTspice gives a blocked ideal diode without Roff the conductance Gmin on each sheet.
        assertEquals(-5 * 100e-12, new AcExecutionPlan(model).diodeOperatingPoints().getFirst().currentA(), 1e-15);
    }

    /** The SpiceModel of a stock symbol is in lib/sub, and its Value2 is the call. */
    @Test
    void aStockSymbolCallsItsLibraryWithATransistorSubstrate() throws Exception {
        stockSymbols();
        Path symbols = Files.createDirectories(directory.resolve("lib/sym/Parts")).getParent();
        Path project = Files.createDirectory(directory.resolve("project"));
        for (String name : java.util.List.of("npn.asy", "voltage.asy")) Files.move(directory.resolve(name), symbols.resolve(name));
        try (var capacitor = getClass().getResourceAsStream("/ltspice-hierarchy/cap.asy")) {
            Files.copy(java.util.Objects.requireNonNull(capacitor), symbols.resolve("cap.asy"));
        }
        Files.writeString(symbols.resolve("Parts/Switch.asy"), """
                Version 4
                SymbolType CELL
                SYMATTR Value Switch
                SYMATTR Prefix X
                SYMATTR SpiceModel Switch.sub
                SYMATTR Value2 Part scale=2
                PIN 0 0 NONE 0
                PINATTR PinName C
                PINATTR SpiceOrder 1
                PIN 0 96 NONE 0
                PINATTR PinName E
                PINATTR SpiceOrder 2
                """);
        Files.createDirectory(directory.resolve("lib/sub"));
        Files.writeString(directory.resolve("lib/sub/Switch.sub"), """
                .subckt Part 1 2
                Vb b 2 {scale*0}
                Q1 1 b 2 [2] NP
                .model NP NPN(Bf=1200 Cjs=7p C2=3e-15)
                .ends Part
                """);
        var source = Files.writeString(project.resolve("root.asc"), """
                Version 4
                SHEET 1 880 680
                FLAG 0 16 c
                FLAG 0 96 0
                FLAG 256 0 c
                FLAG 256 96 0
                SYMBOL voltage 0 0 R0
                SYMATTR InstName V1
                SYMATTR Value 5 AC 1
                SYMBOL Parts\\\\Switch 256 0 R0
                SYMATTR InstName U1
                TEXT 0 304 Left 2 !.ac dec 1 1Meg 1Meg
                """);
        var library = Files.writeString(directory.resolve("standard.bjt"), ".model other NPN(Bf=100)\n");
        var choices = new ImportChoices(java.util.Set.of(OptInLaw.BIPOLAR_TRANSISTORS), null, null, library);
        var model = new LtspiceImporter(choices).convert(source, symbols,
                java.util.List.of(project), AcInputOrigin.LTSPICE_26_1_1_NORMAL_27C);
        assertTrue(model.getImportIssues().isEmpty(), model.getImportIssues().toString());
        assertTrue(model.getAcProvenance().dependencySha256().keySet().containsAll(
                java.util.Set.of("stock/sub/Switch.sub", "stock/sym/Parts/Switch.asy")), model.getAcProvenance().toString());
        var current = new AcExecutionPlan(model).execute().currents().stream()
                .filter(trace -> trace.instance().equals("V1")).findFirst().orElseThrow().currentA().getFirst();
        // LTspice 26.1.1 gives 4.39822972e-05 S for this junction.
        assertEquals(4.39822972e-05, Math.abs(current.imaginary()), 1e-12);
    }

    @Test
    void modelFilesCannotIntroduceSpiceDirectives() throws Exception {
        var cards = Files.writeString(directory.resolve("bad.models"), ".include hidden.lib\n");
        assertThrows(IllegalArgumentException.class, () -> new LtspiceImporter(new ImportChoices(java.util.Set.of(OptInLaw.BIPOLAR_TRANSISTORS), cards, null)));
    }

    private void stockSymbols() throws Exception {
        Files.writeString(directory.resolve("stage.asy"), """
                Version 4
                SymbolType BLOCK
                PIN 0 0 NONE 8
                PINATTR PinName C
                PINATTR SpiceOrder 1
                PIN 0 48 NONE 8
                PINATTR PinName B
                PINATTR SpiceOrder 2
                PIN 0 96 NONE 8
                PINATTR PinName E
                PINATTR SpiceOrder 3
                """);
        Files.writeString(directory.resolve("npn.asy"), """
                Version 4
                SymbolType CELL
                SYMATTR Prefix QN
                SYMATTR Value NPN
                PIN 64 0 NONE 0
                PINATTR PinName C
                PINATTR SpiceOrder 1
                PIN 0 48 NONE 0
                PINATTR PinName B
                PINATTR SpiceOrder 2
                PIN 64 96 NONE 0
                PINATTR PinName E
                PINATTR SpiceOrder 3
                """);
        try (var symbol = getClass().getResourceAsStream("/ltspice-hierarchy/voltage.asy")) {
            Files.copy(java.util.Objects.requireNonNull(symbol), directory.resolve("voltage.asy"));
        }
        Files.writeString(directory.resolve("zener.asy"), """
                Version 4
                SymbolType CELL
                SYMATTR Prefix D
                SYMATTR Value D
                PIN 16 0 NONE 0
                PINATTR PinName +
                PINATTR SpiceOrder 1
                PIN 16 64 NONE 0
                PINATTR PinName -
                PINATTR SpiceOrder 2
                """);
    }
}
