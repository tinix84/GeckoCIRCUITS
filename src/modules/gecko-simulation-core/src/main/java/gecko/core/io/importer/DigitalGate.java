package gecko.core.io.importer;

import gecko.core.io.SpicePorts.Point;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The stock LTspice gates that the import writes as behavioural sources (ADR-0044). Each connected output is a level
 * behind the LTspice output resistance of 1 Ohm, thus one current source between the output and the common pin.
 */
enum DigitalGate {
    AND(-32), OR(-32), XOR(-48), BUF(0);

    static final int INVERTED = 6, OUTPUT = 7, COMMON = 8;
    private static final Set<String> PARAMETERS = Set.of("vhigh", "vlow", "ref", "td");

    /** The symbol-local pins by SPICE order. */
    final Map<Integer, Point> pins = new LinkedHashMap<>();

    DigitalGate(int inputColumn) {
        if (inputColumn == 0) {
            pins.put(1, new Point(0, 64));
            pins.put(INVERTED, new Point(64, 80));
            pins.put(OUTPUT, new Point(64, 48));
            pins.put(COMMON, new Point(0, 96));
        } else {
            for (int input = 1; input <= 5; input++) pins.put(input, new Point(inputColumn, 16 + 16 * input));
            boolean narrow = inputColumn == -48;
            pins.put(INVERTED, new Point(32, 80));
            pins.put(OUTPUT, new Point(narrow ? 16 : 32, 48));
            pins.put(COMMON, new Point(-16, 96));
        }
    }

    /** @return the gate of a symbol such as {@code Digital\\and}, or null */
    static DigitalGate find(String kind) {
        String[] parts = kind.toUpperCase(Locale.ROOT).split("\\\\+|/");
        if (parts.length != 2 || !parts[0].equals("DIGITAL")) return null;
        for (var gate : values()) if (gate.name().equals(parts[1])) return gate;
        return null;
    }

    /**
     * Writes the law of one output.
     * @param attributes the parameters of the symbol
     * @param inputs the nets of the connected inputs
     * @param output the net of this output
     * @param common the net of the common pin
     */
    String law(String attributes, List<String> inputs, String output, String common, boolean inverted) {
        var values = new LinkedHashMap<String, String>();
        if (!SpiceImporter.assignments(attributes, values) || !PARAMETERS.containsAll(values.keySet())) {
            throw new IllegalArgumentException("Use only Vhigh, Vlow, Ref and Td in a digital gate.");
        }
        if (inputs.isEmpty() || this == XOR && inputs.size() != 2) {
            throw new IllegalArgumentException(this == XOR ? "Connect two inputs of the XOR gate." : "Connect an input of the gate.");
        }
        String high = "(" + values.getOrDefault("vhigh", "1") + ")", low = "(" + values.getOrDefault("vlow", "0") + ")";
        String reference = values.containsKey("ref") ? "(" + values.get("ref") + ")" : "((" + high + "+" + low + ")/2)";
        var levels = inputs.stream().map(net -> "V(" + net + "," + common + ")>=" + reference).toList();
        String logic = this == XOR ? "if(" + levels.get(0) + ",if(" + levels.get(1) + ",0,1)," + levels.get(1) + ")"
                : levels.stream().collect(Collectors.joining(this == AND ? "&" : "|"));
        if (values.containsKey("td")) logic = "delay(" + logic + "," + values.get("td") + ")";
        return "I=V(" + output + "," + common + ")-if(" + logic + "," + (inverted ? low + "," + high : high + "," + low) + ")";
    }
}
