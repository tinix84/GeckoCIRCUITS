package gecko.core.ac;

import gecko.core.io.importer.SpiceValue.Probe;
import java.util.List;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BehaviouralProbesTest {
    /** Nodes a and b in rows 0 and 1, ground in row 2, and the current of V1 in row 3. */
    private static final BehaviouralProbes.Rows ROWS = new BehaviouralProbes.Rows() {
        @Override public int ground() { return 2; }

        @Override public OptionalInt node(String label) {
            return switch (label) {
                case "a" -> OptionalInt.of(0);
                case "b" -> OptionalInt.of(1);
                default -> OptionalInt.empty();
            };
        }

        @Override public OptionalInt current(String name) {
            return name.equals("V1") ? OptionalInt.of(3) : OptionalInt.empty();
        }
    };
    /** The potential of ground is not zero here, as in a solver that uses a different reference node. */
    private static final double[] SOLUTION = {7, 4, 2, 0.5};

    @Test
    void readsNodesAgainstGroundAndCurrentsAsTheyAre() {
        assertArrayEquals(new double[]{5, 3, 0.5, 0, -5, 2}, read(new Probe(false, "a", null),
                new Probe(false, "a", "b"), new Probe(true, "V1", null), new Probe(false, "0", null),
                new Probe(false, "GND", "a"), new Probe(false, "b", "gnd")));
    }

    @Test
    void readsZeroForGroundWithoutARow() {
        var rows = new BehaviouralProbes.Rows() {
            @Override public int ground() { return BehaviouralProbes.NONE; }
            @Override public OptionalInt node(String label) { return ROWS.node(label); }
            @Override public OptionalInt current(String name) { return ROWS.current(name); }
        };
        var probes = BehaviouralProbes.resolve("B1", List.of(new Probe(false, "a", null), new Probe(false, "0", "b")), rows);
        assertArrayEquals(new double[]{7, -4}, probes.values(row -> SOLUTION[row]));
    }

    @Test
    void namesTheSourceAndTheUnknownNodeOrCurrent() {
        assertEquals("The behavioural source B1 references the unknown node c.",
                assertThrows(IllegalArgumentException.class, () -> read(new Probe(false, "a", "c"))).getMessage());
        assertEquals("The behavioural source B1 reads the current of R1, which has no branch current.",
                assertThrows(IllegalArgumentException.class, () -> read(new Probe(true, "R1", null))).getMessage());
    }

    private static double[] read(Probe... probes) {
        return BehaviouralProbes.resolve("B1", List.of(probes), ROWS).values(row -> SOLUTION[row]);
    }
}
