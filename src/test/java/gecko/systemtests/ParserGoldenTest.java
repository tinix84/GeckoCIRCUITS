package gecko.systemtests;

import gecko.core.io.CircuitFileParser;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.ExecutionOptions;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import gecko.core.preparation.SolverOverrides;
import gecko.core.simulation.SessionHost;
import gecko.geckocircuits.datacontainer.DataContainerCompressable;
import gecko.geckocircuits.newscope.CharacteristicsCalculator;
import gecko.geckocircuits.newscope.TimeSeriesConstantDt;
import gecko.systemtests.GoldenReferenceHelper.GoldenEntry;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.DoubleStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares the direct parser path, which the REST API uses, with the v2.02 golden references.
 * RegressionTest reads the same circuits through the desktop editor, which supplies the terminal positions itself.
 */
@Tag("regression")
class ParserGoldenTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("gecko.systemtests.RegressionTest#circuitFiles")
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void parsedCircuitMatchesTheGoldenReference(String circuit) throws Exception {
        Path golden = Path.of("src/test/resources/golden", circuit + ".golden.csv");
        double[] parameters = GoldenReferenceHelper.readSimulationParams(golden);
        double tEnd = parameters[0];
        var preparation = new CircuitPreparation();
        var model = new CircuitFileParser().parse(
                Path.of("src/test/resources/ipes/education", circuit + ".ipes").toString());
        var ready = assertInstanceOf(PreparationResult.Ready.class, preparation.prepare(preparation.capture(model),
                new PreparationRequest(new SolverOverrides(null, parameters[1], tEnd), Map.of())));

        List<String> mismatches = new ArrayList<>();
        try (var session = SessionHost.open(ready.execution(), ExecutionOptions.defaults())) {
            session.run().get();
            // Use the desktop recording and calculation, because the golden references come from them.
            String[] signals = session.signalNames();
            var recording = new DataContainerCompressable(signals.length, new TimeSeriesConstantDt(), signals, "t");
            session.drainSamples(sample -> recording.insertValuesAtEnd(sample.values(), sample.time()));
            var calculator = CharacteristicsCalculator.calculateFabric(recording, 0.8 * tEnd, tEnd);
            for (GoldenEntry entry : GoldenReferenceHelper.readGoldenCsv(golden)) {
                var channel = session.scopeChannels().stream().filter(candidate ->
                        candidate.scopeName().equals(entry.scopeName) && candidate.channelIndex() == entry.port).findFirst();
                if (channel.isEmpty()) {
                    // The desktop also reports an unconnected SCOPE port, with zero in each value.
                    if (DoubleStream.of(entry.characteristics).anyMatch(value -> value != 0)) {
                        mismatches.add(entry.scopeName + " port " + entry.port + ": no recorded channel");
                    }
                    continue;
                }
                double[] actual = calculator.getChannelCharacteristics(channel.get().row());
                for (int i = 0; i < GoldenEntry.CHARACTERISTIC_NAMES.length; i++) {
                    if (!GoldenReferenceHelper.withinTolerance(entry.characteristics[i], actual[i], 0.01, 1e-10)) {
                        mismatches.add(GoldenReferenceHelper.formatMismatch(entry.scopeName, entry.port,
                                GoldenEntry.CHARACTERISTIC_NAMES[i], entry.characteristics[i], actual[i], 0.01));
                    }
                }
            }
        }
        assertTrue(mismatches.isEmpty(), () -> circuit + ":\n" + String.join("\n", mismatches));
    }
}
