package gecko.core.simulation;

import gecko.core.io.importer.SpiceValue;
import java.util.ArrayList;

/** The time, and the committed values of the {@code delay()} and {@code schmitt()} calls, of one behavioural source (ADR-0044). */
final class DelayHistory implements SpiceValue.Past {
    private final double[] delays;
    private final double longest;
    /** One row for each committed step: the time, then one value for each call. */
    private final ArrayList<double[]> rows = new ArrayList<>();
    private double time;

    /** @param fromRest whether each value is 0 before the start, as in LTspice with UIC. Otherwise the first value holds. */
    DelayHistory(double[] delays, boolean fromRest) {
        this.delays = delays.clone();
        if (fromRest) rows.add(new double[delays.length + 1]);
        double maximum = 0;
        for (double delay : delays) maximum = Math.max(maximum, delay);
        longest = maximum;
    }

    /** Selects the end time of the step that the solver tries. */
    void solveAt(double time) { this.time = time; }

    void commit(double time, double[] arguments) {
        double[] row = new double[arguments.length + 1];
        row[0] = time;
        System.arraycopy(arguments, 0, row, 1, arguments.length);
        rows.add(row);
        int old = after(time - longest) - 1;
        if (old > 1024 && old > rows.size() / 2) rows.subList(0, old).clear();
    }

    @Override public double time() { return time; }

    @Override public double last(int call) { return rows.isEmpty() ? 0 : rows.getLast()[call + 1]; }

    /** The part of the current trial value in the delayed value. It is not 0 if the delay is shorter than the step. */
    @Override public double follow(int call) {
        if (rows.isEmpty() || delays[call] == 0) return 1;
        double last = rows.getLast()[0];
        return Math.max(0, (time - delays[call] - last) / (time - last));
    }

    /** The part of the committed values in the delayed value. The first row holds before the start. */
    @Override public double held(int call) {
        if (rows.isEmpty() || delays[call] == 0) return 0;
        double target = time - delays[call];
        int next = after(target);
        if (next == 0) return rows.getFirst()[call + 1];
        double[] before = rows.get(next - 1);
        if (next == rows.size()) return before[call + 1] * (1 - follow(call));
        double[] end = rows.get(next);
        double weight = (target - before[0]) / (end[0] - before[0]);
        return before[call + 1] + weight * (end[call + 1] - before[call + 1]);
    }

    /** The index of the first row after a time. */
    private int after(double target) {
        int low = 0, high = rows.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (rows.get(middle)[0] <= target) low = middle + 1;
            else high = middle;
        }
        return low;
    }
}
