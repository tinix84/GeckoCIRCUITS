package gecko.core.catalog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The one description of each component type: its simulation domain, terminals, parameters and symbol.
 *
 * <p>The data is in the resource {@code components.txt}. Lengths are in grid units, with y down, for a component
 * in its default orientation with its default parameter values. {@code ComponentCatalogParityTest} in the desktop
 * module writes that resource and compares each type with the desktop.
 */
public final class ComponentCatalog {
    private static final String RESOURCE = "components.txt";
    private static final List<Component> COMPONENTS = load();
    private static final Map<Integer, Component> CIRCUIT_TYPES = COMPONENTS.stream()
            .filter(component -> component.group() == Group.CIRCUIT)
            .collect(Collectors.toMap(Component::type, Function.identity()));

    private ComponentCatalog() { }

    /** The desktop registry that owns the type numbers. */
    public enum Group { CIRCUIT, CONTROL, SPECIAL }

    /** The kind of value that a parameter holds. */
    public enum ValueKind { NUMBER, INTEGER, BOOLEAN, CHOICE, COLOR, TEXT }

    /**
     * One component type. The group and the prefix identify it.
     *
     * @param group the group that owns the type number
     * @param type the saved type number. The CONTROL sources SIGNAL, FILE and RANDOM share one number.
     * @param prefix the start of a new component name, for example {@code R} for {@code R.1}
     * @param domain the simulation domain
     * @param title the English name
     * @param terminals the input terminals, then the output terminals
     * @param parameters the registered parameters
     * @param shapes the lines and areas of the symbol, in paint order
     * @param texts the texts of the symbol, on top of the shapes
     */
    public record Component(Group group, int type, String prefix, String domain, String title,
            List<ComponentTerminal> terminals, List<Parameter> parameters, List<Shape> shapes, List<Text> texts) {
        public Component {
            terminals = List.copyOf(terminals);
            parameters = List.copyOf(parameters);
            shapes = List.copyOf(shapes);
            texts = List.copyOf(texts);
        }
    }

    /**
     * A connection point.
     *
     * @param output true for an output terminal
     * @param hidden true if the user cannot see or connect the terminal. Its position has no meaning.
     * @param x the horizontal position
     * @param y the vertical position
     * @param domain the domain of the connection, which can be different from the domain of the component
     * @param label the text at the terminal, or an empty text
     */
    public record ComponentTerminal(boolean output, boolean hidden, int x, int y, String domain, String label) { }

    /**
     * A parameter of a component type.
     *
     * @param name the name in the circuit file
     * @param slot the position in the saved parameter array, or -1 if the file saves the parameter by name only
     * @param kind the kind of value
     * @param unit the unit, or an empty text
     * @param defaultValue the default value as text
     * @param symbol the short name that the desktop shows
     * @param description the English description
     */
    public record Parameter(String name, int slot, ValueKind kind, String unit, String defaultValue,
            String symbol, String description) { }

    /**
     * A line or an area of a symbol.
     *
     * @param filled true for an area, false for a line
     * @param paint {@code foreground}, {@code background} or a {@code #rrggbb} color
     * @param width the line width, or 0 for an area
     * @param path the geometry as SVG path data
     */
    public record Shape(boolean filled, String paint, double width, String path) { }

    /** A text of a symbol. The point is its center, or the left end of its baseline. */
    public record Text(boolean centered, double x, double y, String content) { }

    /** @return every component type */
    public static List<Component> all() { return COMPONENTS; }

    /**
     * Gets the position of an electrical or thermal parameter in the saved array.
     *
     * @param type the saved type number
     * @param name the name in the circuit file
     * @return the position, or -1 if the file saves the parameter by name only
     * @throws IllegalArgumentException if the type does not have this parameter
     */
    public static int circuitSlot(int type, String name) {
        var component = CIRCUIT_TYPES.get(type);
        if (component != null) {
            for (var parameter : component.parameters()) {
                if (parameter.name().equals(name)) return parameter.slot();
            }
        }
        throw new IllegalArgumentException("Circuit component type " + type + " has no parameter " + name + ".");
    }

    private static List<Component> load() {
        try (var input = ComponentCatalog.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IllegalStateException("The resource " + RESOURCE + " is missing.");
            return parse(new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).lines().toList());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** Reads tab-separated lines. A {@code component} line starts a type, and the other lines add to it. */
    static List<Component> parse(List<String> lines) {
        var components = new ArrayList<Component>();
        var terminals = new ArrayList<ComponentTerminal>();
        var parameters = new ArrayList<Parameter>();
        var shapes = new ArrayList<Shape>();
        var texts = new ArrayList<Text>();
        // The lines of a type follow its header. Thus, read from the end and complete the type at its header.
        for (String line : lines.reversed()) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.split("\t", -1);
            for (int i = 0; i < f.length; i++) f[i] = f[i].translateEscapes();
            switch (f[0]) {
                case "terminal" -> terminals.addFirst(new ComponentTerminal(f[1].equals("out"), f[2].equals("hidden"),
                        Integer.parseInt(f[3]), Integer.parseInt(f[4]), f[5], f[6]));
                case "parameter" -> parameters.addFirst(new Parameter(f[1], Integer.parseInt(f[2]),
                        ValueKind.valueOf(f[3]), f[4], f[5], f[6], f[7]));
                case "line" -> shapes.addFirst(new Shape(false, f[1], Double.parseDouble(f[2]), f[3]));
                case "area" -> shapes.addFirst(new Shape(true, f[1], 0, f[2]));
                case "text" -> texts.addFirst(new Text(f[1].equals("center"),
                        Double.parseDouble(f[2]), Double.parseDouble(f[3]), f[4]));
                case "component" -> {
                    components.addFirst(new Component(Group.valueOf(f[1]), Integer.parseInt(f[2]), f[3], f[4], f[5],
                            terminals, parameters, shapes, texts));
                    List.of(terminals, parameters, shapes, texts).forEach(List::clear);
                }
                default -> throw new IllegalArgumentException("Unknown catalog line: " + line);
            }
        }
        return List.copyOf(components);
    }
}
