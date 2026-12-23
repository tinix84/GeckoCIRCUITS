package gecko.core.preparation;

import gecko.core.allg.SolverType;
import gecko.core.io.CircuitFileParser;
import gecko.core.io.CircuitFileWriter;
import gecko.core.io.CircuitModel;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import static gecko.core.preparation.SourcePreparationTest.element;
import static org.junit.jupiter.api.Assertions.*;

/** The eight run settings of a Circuit file, through the public parser and writer. */
class RunSettingsContractTest {
    private record Setting(String key, String value, Object expected, Object missing,
                           Function<CircuitModel, Object> read) { }

    private static final List<Setting> SETTINGS = List.of(
            new Setting("tDURATION", "0.25", 0.25, 0.0, CircuitModel::getSimulationDuration),
            new Setting("tOUTPUT_START", "0.125", 0.125, 0.0, CircuitModel::getOutputStartTime),
            new Setting("transientUic", "1", true, false, CircuitModel::isTransientUic),
            new Setting("dt", "0.0625", 0.0625, 0.0, CircuitModel::getTimeStep),
            new Setting("tPAUSE", "0.5", 0.5, -1.0, CircuitModel::getPauseTime),
            new Setting("T_pre", "0.75", 0.75, -1.0, CircuitModel::getPreSimulationTime),
            new Setting("dt_pre", "0.03125", 0.03125, 0.0625, CircuitModel::getPreSimulationTimeStep),
            new Setting("solverType", "2", SolverType.SOLVER_GS, SolverType.SOLVER_BE, CircuitModel::getSolverType));

    static Stream<Setting> settings() {
        return SETTINGS.stream();
    }

    /** All settings with their normal value, except the replaced line. */
    private static String lines(String key, String replacement) {
        return SETTINGS.stream().map(setting -> setting.key().equals(key) ? replacement
                : setting.key() + " " + setting.value() + "\n").collect(Collectors.joining());
    }

    private static CircuitModel parse(String settings) throws Exception {
        return new CircuitFileParser().parse(new BufferedReader(new StringReader(settings
                + element("LK", 4, "source", "401 6", "/1", "/0", "")
                + element("LK", 1, "R", "10", "/1", "/0", ""))), "run-settings.ipes");
    }

    private static PreparationResult prepare(CircuitModel model) {
        var preparation = new CircuitPreparation();
        return preparation.prepare(preparation.capture(model), PreparationRequest.defaults());
    }

    private static CircuitModel saveAndOpen(CircuitModel model) throws Exception {
        return new CircuitFileParser().parse(
                new ByteArrayInputStream(new CircuitFileWriter().write(model)), "saved.ipes");
    }

    @ParameterizedTest
    @MethodSource("settings")
    void aNormalValueSurvivesSaveAndOpen(Setting setting) throws Exception {
        var opened = parse(lines("", ""));
        assertEquals(setting.expected(), setting.read().apply(opened));
        assertTrue(opened.getImportIssues().isEmpty());
        assertEquals(setting.expected(), setting.read().apply(saveAndOpen(opened)));
        assertEquals(setting.expected(), setting.read().apply(new CircuitPreparation().capture(opened).toModel()));
    }

    @ParameterizedTest
    @MethodSource("settings")
    void aMissingLineGivesTheDefaultWithoutAFinding(Setting setting) throws Exception {
        var opened = parse(lines(setting.key(), ""));
        assertEquals(setting.missing(), setting.read().apply(opened));
        assertTrue(opened.getImportIssues().isEmpty());
    }

    static Stream<Arguments> badLines() {
        return Stream.of(
                Arguments.of("tDURATION", "tDURATION 1s", "duration"),
                Arguments.of("tOUTPUT_START", "tOUTPUT_START NaN", "outputStartTime"),
                Arguments.of("tOUTPUT_START", "tOUTPUT_START -1", "outputStartTime"),
                Arguments.of("transientUic", "transientUic 2", "transientUic"),
                Arguments.of("transientUic", "transientUic", "transientUic"),
                Arguments.of("transientUic", "transientUic 1 0", "transientUic"),
                Arguments.of("transientUic", "transientUic 1\ntransientUic 0", "transientUic"),
                Arguments.of("dt", "dt 0,1", "timeStep"),
                Arguments.of("tPAUSE", "tPAUSE later", "pauseTime"),
                Arguments.of("tPAUSE", "tPAUSE", "pauseTime"),
                Arguments.of("T_pre", "T_pre Infinity", "preSimulationTime"),
                Arguments.of("dt_pre", "dt_pre broken", "preSimulationTimeStep"),
                Arguments.of("solverType", "solverType 3", "solver"));
    }

    @ParameterizedTest
    @MethodSource("badLines")
    void aBadValueOpensWithOneFindingThatBlocksTheTransientRun(String key, String bad, String path) throws Exception {
        String text = lines(key, bad + "\n");
        var opened = parse(text);
        var issues = opened.getImportIssues();
        assertEquals(1, issues.size(), issues.toString());
        assertEquals("INVALID_SETTING", issues.getFirst().code());
        assertEquals(path, issues.getFirst().parameterPath());
        int line = (int) (text.substring(0, text.indexOf(bad)) + bad).lines().count();
        assertEquals("run-settings.ipes: line " + line + " " + key, issues.getFirst().sourceLocation());
        String runnable = "tDURATION 0.25\ndt 0.0625\n";
        assertInstanceOf(PreparationResult.Ready.class, prepare(parse(runnable)));
        var result = prepare(parse(runnable.replaceAll("(?m)^" + key + " .*\n", "") + bad + "\n"));
        assertFalse(result instanceof PreparationResult.Ready);
        assertTrue(result.report().diagnostics().stream().anyMatch(item ->
                item.code().equals("INVALID_SETTING") && path.equals(item.parameterPath())), result.report().toString());
        for (var other : SETTINGS) {
            if (!other.key().equals(key)) assertEquals(other.expected(), other.read().apply(opened), other.key());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"scripterCode", "sourceCode"})
    void aSettingNameInScriptTextIsNotASetting(String tag) throws Exception {
        var opened = parse("<" + tag + ">\ndt = 1\ntransientUic 0\ntPAUSE = 3;\n<\\" + tag + ">\n" + lines("", ""));
        for (var setting : SETTINGS) assertEquals(setting.expected(), setting.read().apply(opened), setting.key());
        assertTrue(opened.getImportIssues().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"0", "-1"})
    void aPreCalculationStepThatIsNotPositiveUsesTheTimeStep(double value) throws Exception {
        assertEquals(0.0625, parse(lines("dt_pre", "dt_pre " + value + "\n")).getPreSimulationTimeStep());
    }

    @Test
    void anOutputStartAfterTheStopTimeIsNotABadValueInTheFile() throws Exception {
        var opened = parse(lines("tOUTPUT_START", "tOUTPUT_START 9\n"));
        assertEquals(9, opened.getOutputStartTime());
        assertTrue(opened.getImportIssues().isEmpty());
    }
}
