package gecko.core.simulation;

import gecko.core.datacontainer.DataContainerSimple;
import gecko.core.io.CircuitFileParser;
import gecko.core.preparation.CircuitPreparation;
import gecko.core.preparation.ExecutionOptions;
import gecko.core.preparation.PreparationRequest;
import gecko.core.preparation.PreparationResult;
import gecko.core.preparation.SolverOverrides;
import gecko.core.signal.CharacteristicsCalculator;
import java.io.ByteArrayInputStream;
import java.util.Map;
import org.teavm.jso.JSExport;

/**
 * SPIKE ONLY. The one entry of the browser path: parse, prepare, run, observe.
 * The class is in this package because scopeChannels() and recording() are package-private.
 * The JVM harness and the WASM build call the same method, so the two results are comparable.
 */
public final class WasmSpike {
    private WasmSpike() { }

    public static void main(String[] args) { }

    /**
     * Returns the bit patterns of expm1 and fma results, and the time of an fma loop.
     * The 21 education circuits do not call expm1, so this probe compares the two runtimes directly.
     */
    @JSExport
    public static String mathProbe() {
        var out = new StringBuilder();
        for (double x : new double[] {1e-300, 1e-17, 1e-10, 1e-5, 1e-3, 0.025, 0.5, 1, 20, 700, -1e-10, -0.5, -40}) {
            out.append("expm1 ").append(x).append(' ').append(Long.toHexString(Double.doubleToLongBits(Math.expm1(x)))).append('\n');
        }
        double tiny = 1 + Math.scalb(1.0, -30);
        double[][] cases = {{0.1, 10, -1}, {tiny, tiny, -(1 + Math.scalb(1.0, -29))}, {1e308, 10, Double.NEGATIVE_INFINITY},
            {3, 1.0 / 3, -1}, {1e-200, 1e-200, 1e-320}};
        for (double[] c : cases) {
            out.append("fma ").append(c[0]).append(' ').append(c[1]).append(' ').append(c[2]).append(' ')
                    .append(Long.toHexString(Double.doubleToLongBits(Math.fma(c[0], c[1], c[2])))).append('\n');
        }
        for (int round = 0; round < 3; round++) {
            long t0 = System.nanoTime();
            double fused = 0;
            for (int i = 0; i < 5_000_000; i++) fused = Math.fma(1.0000001, fused, i);
            long t1 = System.nanoTime();
            double plain = 0;
            for (int i = 0; i < 5_000_000; i++) plain = 1.0000001 * plain + i;
            long t2 = System.nanoTime();
            out.append("loop5e6 fmaMs=").append((t1 - t0) / 1e6).append(" plainMs=").append((t2 - t1) / 1e6)
                    .append(" fmaBits=").append(Long.toHexString(Double.doubleToLongBits(fused)))
                    .append(" plainBits=").append(Long.toHexString(Double.doubleToLongBits(plain))).append('\n');
        }
        return out.toString();
    }

    /**
     * Runs one circuit and returns text lines.
     * T = times in ms and counts. H = hash of all observed samples. C = one scope channel. E = error.
     * Each characteristic is the hexadecimal bit pattern of the double, so the text is exact.
     */
    @JSExport
    public static String run(byte[] ipes, String name, double tEnd, double dt) {
        var out = new StringBuilder();
        try {
            long t0 = System.nanoTime();
            var model = new CircuitFileParser().parse(new ByteArrayInputStream(ipes), name);
            long t1 = System.nanoTime();
            var preparation = new CircuitPreparation();
            var result = preparation.prepare(preparation.capture(model),
                    new PreparationRequest(new SolverOverrides(null, dt, tEnd), Map.of()));
            if (!(result instanceof PreparationResult.Ready ready)) {
                return "E not ready: " + result.report().diagnostics() + "\n";
            }
            long t2 = System.nanoTime();
            try (var session = SimulationSession.open(ready.execution(), ExecutionOptions.defaults())) {
                long t3 = System.nanoTime();
                var status = session.run();
                long t4 = System.nanoTime();

                // FNV-1a hash of each recorded time and value, read through the public observe().
                long hash = 0xcbf29ce484222325L;
                int samples = 0;
                double lastTime = Double.NaN;
                // The desktop labels sample k with the time (k + 1) * dt. The core labels it with k * dt.
                // The Golden references come from the desktop, so this copy uses the desktop clock.
                int signals = session.signalNames().length;
                var desktopClock = DataContainerSimple.fabricArrayTimeSeries(signals, status.committedSteps() + 1);
                float[] column = new float[signals];
                while (true) {
                    var window = session.observe(samples, 10000);
                    // times() and values() return a copy on each call, so read them one time for each window.
                    double[] times = window.times();
                    float[][] values = window.values();
                    if (times.length == 0) break;
                    for (int i = 0; i < times.length; i++) {
                        hash = (hash ^ Double.doubleToLongBits(times[i])) * 0x100000001b3L;
                        for (int row = 0; row < signals; row++) {
                            column[row] = values[row][i];
                            hash = (hash ^ Float.floatToIntBits(column[row])) * 0x100000001b3L;
                        }
                        desktopClock.insertValuesAtEnd(column, times[i] + dt);
                    }
                    samples += times.length;
                    lastTime = times[times.length - 1];
                }
                long t5 = System.nanoTime();

                // The same window as RegressionTest: the last 20 % of the run.
                var channels = session.scopeChannels();
                int[] rows = new int[channels.size()];
                // ScopeChannel.row() counts inside one scope. The recording row comes from the signal name.
                var names = java.util.Arrays.asList(session.signalNames());
                for (int i = 0; i < rows.length; i++) rows[i] = names.indexOf(channels.get(i).signalName());
                var lines = new StringBuilder();
                // C = desktop clock (compared with the Golden references). D = core clock (for information).
                for (String tag : new String[] {"C ", "D "}) {
                    var calculator = CharacteristicsCalculator.calculateFabric(
                            tag.equals("C ") ? desktopClock : session.recording(), 0.8 * tEnd, tEnd);
                    for (int i = 0; i < rows.length; i++) {
                        lines.append(tag).append(channels.get(i).scopeName()).append(',').append(channels.get(i).channelIndex());
                        // All rows are computed: the calculator fails if a row list is longer than the container.
                        for (double value : calculator.getChannelCharacteristics(rows[i])) {
                            lines.append(',').append(Long.toHexString(Double.doubleToLongBits(value)));
                        }
                        lines.append('\n');
                    }
                }
                long t6 = System.nanoTime();

                out.append("T parseMs=").append((t1 - t0) / 1e6).append(" prepareMs=").append((t2 - t1) / 1e6)
                        .append(" openMs=").append((t3 - t2) / 1e6).append(" runMs=").append((t4 - t3) / 1e6)
                        .append(" observeMs=").append((t5 - t4) / 1e6).append(" analysisMs=").append((t6 - t5) / 1e6)
                        .append(" state=").append(status.state()).append(" steps=").append(status.committedSteps())
                        .append(" samples=").append(samples).append(" signals=").append(signals)
                        .append(" lastTime=").append(lastTime).append('\n');
                out.append("H ").append(Long.toHexString(hash)).append('\n').append(lines);
            }
        } catch (Throwable error) {
            out.append("E ").append(error);
            StackTraceElement[] trace = error.getStackTrace();
            for (int i = 0; i < Math.min(6, trace.length); i++) out.append(" | ").append(trace[i]);
            out.append('\n');
        }
        return out.toString();
    }
}
