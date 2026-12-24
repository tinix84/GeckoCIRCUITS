package gecko.core.ac;

import gecko.core.io.importer.SpiceValue;
import java.util.List;
import java.util.OptionalInt;
import java.util.function.IntToDoubleFunction;

/**
 * The solver rows that the probes of a behavioural source read (ADR-0033). Probe k reads row {@code plus[k]} minus
 * row {@code minus[k]}. The row {@link #NONE} reads zero.
 */
public record BehaviouralProbes(int[] plus, int[] minus) {
    public static final int NONE = -1;

    /** The names that one analysis knows. An unknown name gives an empty result. */
    public interface Rows {
        /** @return the row of ground, or {@link #NONE} if the unknowns do not contain ground */
        int ground();

        OptionalInt node(String label);

        OptionalInt current(String name);
    }

    /** @throws IllegalArgumentException if a probe names an unknown node or current */
    public static BehaviouralProbes resolve(String source, List<SpiceValue.Probe> probes, Rows rows) {
        int[] plus = new int[probes.size()], minus = new int[probes.size()];
        for (int k = 0; k < plus.length; k++) {
            var probe = probes.get(k);
            if (probe.current()) {
                plus[k] = rows.current(probe.first()).orElseThrow(() -> new IllegalArgumentException("The behavioural source "
                        + source + " reads the current of " + probe.first() + ", which has no branch current."));
                minus[k] = NONE;
            } else {
                plus[k] = node(source, probe.first(), rows);
                minus[k] = probe.second() == null ? rows.ground() : node(source, probe.second(), rows);
            }
        }
        return new BehaviouralProbes(plus, minus);
    }

    private static int node(String source, String label, Rows rows) {
        if (label.equals("0") || label.equalsIgnoreCase("gnd")) return rows.ground();
        return rows.node(label).orElseThrow(() -> new IllegalArgumentException(
                "The behavioural source " + source + " references the unknown node " + label + "."));
    }

    /** @return the probe values, in the order of the probes, where {@code solution} gives the value of a row */
    public double[] values(IntToDoubleFunction solution) {
        double[] values = new double[plus.length];
        for (int k = 0; k < values.length; k++) values[k] = read(solution, plus[k]) - read(solution, minus[k]);
        return values;
    }

    private static double read(IntToDoubleFunction solution, int row) {
        return row == NONE ? 0 : solution.applyAsDouble(row);
    }
}
