package gecko.core.io.importer;

import gecko.core.io.CircuitModel;
import gecko.core.io.CircuitModel.ComponentData;
import gecko.core.io.CircuitModel.ConnectionData;
import gecko.core.io.CircuitTopology;
import gecko.core.io.CircuitTopology.Side;
import gecko.core.io.CircuitHierarchy;
import gecko.core.io.HierarchyMetadataCodec;
import gecko.core.io.SavedCircuitBlock;
import gecko.core.io.ImportIssue;
import gecko.core.io.ArtifactDigest;
import gecko.core.io.BuildIdentity;
import gecko.core.ac.AcInputOrigin;
import gecko.core.io.AcOriginMembership;
import gecko.core.io.AcProvenance;
import gecko.core.io.HierarchyIndex;
import gecko.core.io.SpicePorts;
import gecko.core.ac.AcComponent;
import gecko.core.ac.InductorCoupling;
import gecko.core.ac.ParameterDefinition;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import gecko.core.io.importer.SpiceImporter.Line;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Imports standard LTspice symbols and preserves the source wire geometry. */
public final class LtspiceImporter {
    private final ImportChoices choices;
    private final SpiceImporter spiceImporter;
    private final List<Line> modelCards;
    private final String modelCardDigest;
    private final String diodeLibraryDigest;
    private final String bipolarLibraryDigest;

    /** Imports without an opt-in law. */
    public LtspiceImporter() {
        choices = ImportChoices.NONE;
        spiceImporter = new SpiceImporter();
        modelCards = List.of();
        modelCardDigest = null;
        diodeLibraryDigest = null;
        bipolarLibraryDigest = null;
    }

    /**
     * Reads the selected model files.
     * @param choices the opt-in laws, the bipolar model cards and the diode model library, such as LTspice's standard.dio
     * @throws IOException if a model file cannot be read or decoded
     */
    public LtspiceImporter(ImportChoices choices) throws IOException {
        choices.requireSchematic();
        this.choices = choices;
        byte[] cards = choices.modelCards() == null ? null : Files.readAllBytes(choices.modelCards());
        modelCards = cards == null ? List.of() : List.copyOf(SpiceImporter.lines(decode(cards)));
        if (cards != null && (modelCards.isEmpty() || modelCards.stream()
                .anyMatch(line -> !line.text().matches("(?i)^\\.model\\s+.+")))) {
            throw new IllegalArgumentException("Require only local .model cards in the semiconductor model file.");
        }
        modelCardDigest = cards == null ? null : ArtifactDigest.sha256(cards);
        byte[] library = choices.diodeLibrary() == null ? null : Files.readAllBytes(choices.diodeLibrary());
        diodeLibraryDigest = library == null ? null : ArtifactDigest.sha256(library);
        byte[] transistors = choices.bipolarLibrary() == null ? null : Files.readAllBytes(choices.bipolarLibrary());
        bipolarLibraryDigest = transistors == null ? null : ArtifactDigest.sha256(transistors);
        spiceImporter = new SpiceImporter(choices, library == null ? Map.of() : modelLibrary(library, "diode"),
                transistors == null ? Map.of() : modelLibrary(transistors, "bipolar"));
    }

    private static Map<String, String> modelLibrary(byte[] library, String kind) throws IOException {
        var definitions = new HashMap<String, String>();
        for (Line line : SpiceImporter.lines(decode(library))) {
            String[] fields = line.text().split("\\s+", 3);
            if (fields.length != 3 || !fields[0].equalsIgnoreCase(".model")) {
                throw new IllegalArgumentException("Require only .model cards in the " + kind + " model library.");
            }
            definitions.putIfAbsent(fields[1].toLowerCase(Locale.ROOT), fields[2]);
        }
        return definitions;
    }

    private record Point(int x, int y) {
        int[] coordinates() { return new int[]{x, y}; }
    }

    private record Wire(Point start, Point end) {
        boolean contains(Point point) {
            if (point.x < Math.min(start.x, end.x) || point.x > Math.max(start.x, end.x)
                    || point.y < Math.min(start.y, end.y) || point.y > Math.max(start.y, end.y)) return false;
            if (start.x == end.x || start.y == end.y) return true;
            long dx = (long) end.x - start.x, dy = (long) end.y - start.y;
            return BigInteger.valueOf(dx).multiply(BigInteger.valueOf((long) point.y - start.y))
                    .equals(BigInteger.valueOf(dy).multiply(BigInteger.valueOf((long) point.x - start.x)));
        }

        List<Point> vertices(Set<Point> points) {
            var order = start.x == end.x ? Comparator.comparingInt(Point::y) : Comparator.comparingInt(Point::x);
            if (order.compare(start, end) > 0) order = order.reversed();
            return points.stream().filter(this::contains).sorted(order).toList();
        }
    }

    private record Flag(Point point, String label) { }

    /** The net name of a sheet pin with the name GND. The native name GND is ground. */
    private static final String GROUND_PORT = "_GND";
    /** The name GND as a node argument, as in V(GND) or V(a,GND). */
    private static final Pattern GROUND_NODE = Pattern.compile("(?i)(?<=[(,])\\s*gnd\\s*(?=[,)])");

    private enum Orientation {
        R0, R90, R180, R270, M0, M90, M180, M270;

        Point place(Point origin, Point pin) {
            // LTspice rotates clockwise, then mirrors the rotated x coordinate.
            int quarterTurns = ordinal() % 4;
            int x = switch (quarterTurns) {
                case 0 -> pin.x;
                case 1 -> -pin.y;
                case 2 -> -pin.x;
                default -> pin.y;
            };
            int y = switch (quarterTurns) {
                case 0 -> pin.y;
                case 1 -> pin.x;
                case 2 -> -pin.y;
                default -> -pin.x;
            };
            if (ordinal() >= 4) x = -x;
            return new Point(Math.addExact(origin.x, x), Math.addExact(origin.y, y));
        }
    }

    private record Symbol(int line, String kind, Point origin, String rotation, Map<String, String> attributes,
                          Map<String, Integer> attributeLines) {
        String name() { return attributes.getOrDefault("instname", kind); }
    }

    /** @param detached true for a generated part. Labels connect it, because the sheet has no two-terminal symbol to replace. */
    private record PlacedSymbol(Symbol symbol, SpicePorts type, List<Point> pins, boolean detached) {
        PlacedSymbol(Symbol symbol, SpicePorts type, List<Point> pins) { this(symbol, type, pins, false); }

        static PlacedSymbol part(Symbol source, String name, String value, SpicePorts type, Point first, Point second) {
            var attributes = new HashMap<String, String>();
            attributes.put("instname", name);
            attributes.put("value", value);
            return new PlacedSymbol(new Symbol(source.line, source.kind, source.origin, "R0", attributes, source.attributeLines),
                    type, List.of(first, second), true);
        }

        Point center(Grid grid) {
            Point first = grid.position(pins.getFirst()), second = grid.position(pins.get(1));
            return new Point(first.x + (second.x - first.x) / 2, first.y + (second.y - first.y) / 2);
        }

        ComponentData component(Grid grid) {
            if (detached) return new ComponentData(type.type(), symbol.name(), 0, 0, 503);
            Point first = pins.getFirst(), second = pins.get(1);
            int orientation = first.x < second.x ? 502 : first.x > second.x ? 504
                    : first.y < second.y ? 503 : 501;
            Point center = center(grid);
            return new ComponentData(type.type(), symbol.name(), center.x, center.y, orientation);
        }

        boolean mirrored() { return symbol.rotation.toUpperCase(Locale.ROOT).startsWith("M"); }
    }

    private record Grid(int minX, int minY, int divisor, int multiplier) {
        static Grid fit(Set<Point> points) {
            int minX = points.stream().mapToInt(Point::x).min().orElse(0);
            int minY = points.stream().mapToInt(Point::y).min().orElse(0);
            // Keep every junction on the grid. Refine it for off-grid inputs.
            int divisor = 8;
            for (Point point : points) {
                while (((long) point.x - minX) % divisor != 0 || ((long) point.y - minY) % divisor != 0) divisor /= 2;
            }
            return new Grid(minX, minY, divisor, 1);
        }

        Grid refine() {
            return divisor > 1 ? new Grid(minX, minY, divisor / 2, multiplier)
                    : new Grid(minX, minY, divisor, multiplier * 2);
        }

        Point position(Point point) {
            return new Point(Math.toIntExact(((long) point.x - minX) / divisor * multiplier + 6),
                    Math.toIntExact(((long) point.y - minY) / divisor * multiplier + 6));
        }
    }

    private record Layout(Grid grid, Map<ComponentData, Point> centers, List<ConnectionData> connections, String conflict) { }
    private record Pin(String name, int order, Point position) { }
    /** A call of a child sheet, or of a library subcircuit if that is not null. The path is then the library. */
    private record Call(Symbol symbol, Path schematic, List<Pin> pins, SubcircuitSheet subcircuit) { }
    private record SheetImport(CircuitModel model, Grid grid, List<Call> calls, List<Flag> flags,
                               List<Wire> wires, List<PlacedSymbol> primitives,
                               List<ParameterDefinition> parameters, Map<String, String> scope,
                               List<CircuitHierarchy.RequiredInput> requiredInputs, String gmin) { }

    public record ImportResult(CircuitModel model, LtspiceImportReceipt receipt) { }

    private static final Set<String> DRAWING_RECORDS = Set.of(
            "VERSION", "SHEET", "WINDOW", "LINE", "RECTANGLE", "CIRCLE", "ARC", "IOPIN", "DATAFLAG");
    private static final Set<String> TRANSIENT_OPTIONS = Set.of(
            "uic", "startup", "steady", "nodiscard", "step", "loadstate", "savestate", "savestatetime");

    /**
     * Imports a schematic file with its saved encoding.
     * @param path the LTspice schematic path
     * @return the converted circuit and its import issues
     * @throws IOException if the input cannot be read or decoded
     */
    public CircuitModel convert(Path path) throws IOException {
        return convert(decode(Files.readAllBytes(path)), path.toString());
    }

    /** Verifies the stock symbol definitions used by the schematic. */
    public CircuitModel convert(Path path, Path symbols) throws IOException {
        return convert(path, symbols, List.of());
    }

    /** Imports an ASC hierarchy using explicit search roots for its source dependencies. */
    public CircuitModel convert(Path path, Path symbols, List<Path> sourceRoots) throws IOException {
        return convert(path, symbols, sourceRoots, AcInputOrigin.UNSELECTED_ASC);
    }

    /** Imports an ASC using an explicitly selected source profile. */
    public CircuitModel convert(Path path, Path symbols, List<Path> sourceRoots, AcInputOrigin origin) throws IOException {
        return convertWithReceipt(path, symbols, sourceRoots, origin).model();
    }

    /** Returns the native document and its source geometry mapping before any solve. */
    public ImportResult convertWithReceipt(Path path, Path symbols, List<Path> sourceRoots, AcInputOrigin origin)
            throws IOException {
        if (origin != AcInputOrigin.UNSELECTED_ASC && !origin.tested()
                || origin.tested() && !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".asc")) {
            throw new IllegalArgumentException("Select the LTspice profile only for an ASC file.");
        }
        if (modelCardDigest != null && origin.tested()) {
            throw new IllegalArgumentException("Use local semiconductor models with unselected AC input.");
        }
        var build = BuildIdentity.current();
        byte[] source = Files.readAllBytes(path);
        var dependencies = new LinkedHashMap<String, String>();
        if (modelCardDigest != null) dependencies.put("semiconductor-model-cards", modelCardDigest);
        if (diodeLibraryDigest != null) dependencies.put("diode-model-library", diodeLibraryDigest);
        if (bipolarLibraryDigest != null) dependencies.put("bipolar-model-library", bipolarLibraryDigest);
        String text = decode(source);
        var state = new HierarchyImport(sourceRoots, symbols, dependencies, origin);
        SheetImport rootSheet = sourceRoots.isEmpty()
                ? convertSheet(text, path.toString(), null, null, null, origin, false)
                : state.convert(path, text);
        CircuitModel model = rootSheet.model();
        var names = Map.of(SpicePorts.RES, "res.asy", SpicePorts.CAP, "cap.asy",
                SpicePorts.VOLTAGE, "voltage.asy", SpicePorts.E, "e.asy",
                SpicePorts.IND, "ind.asy", SpicePorts.CURRENT, "current.asy", SpicePorts.G, "g.asy",
                SpicePorts.DIODE, "diode.asy", SpicePorts.TLINE, "tline.asy", SpicePorts.SW, "sw.asy");
        // A controlled source comes from e or e2 (g or g2); check the stock symbols actually placed.
        var placedKinds = new HashSet<>(state.placedKinds);
        rootSheet.primitives().forEach(placed -> placedKinds.add(placed.symbol().kind().toLowerCase(Locale.ROOT)));
        var checkedStock = new HashSet<String>();
        for (var component : model.getCircuitComponents()) {
            var descriptor = SpicePorts.find("LK", component.getType());
            String name = descriptor == null ? null : names.get(descriptor);
            String prefix = descriptor == null ? "" : Character.toString(descriptor.designator());
            if (descriptor == SpicePorts.BJT && component.getAcComponent() != null
                    && component.getAcComponent().law() instanceof AcComponent.Bipolar bipolar) {
                name = bipolar.pnp() ? "pnp.asy" : "npn.asy";
                prefix = bipolar.pnp() ? "QP" : "QN";
            }
            if (name == null) continue;
            String kind = name.substring(0, name.length() - 4);
            // The behavioural law of another symbol, for example a gate, also has the type of a current source.
            var stockNames = descriptor == SpicePorts.CURRENT ? java.util.stream.Stream.of(kind).filter(placedKinds::contains).toList()
                    : Set.of(SpicePorts.E, SpicePorts.G, SpicePorts.IND).contains(descriptor)
                    ? java.util.stream.Stream.of(kind, kind + "2").filter(placedKinds::contains).toList() : List.of(kind);
            if (descriptor == SpicePorts.DIODE) {
                stockNames = java.util.stream.Stream.of("diode", "zener").filter(placedKinds::contains).toList();
            }
            for (String stockKind : stockNames) {
                if (checkedStock.add(stockKind)) checkStockSymbol(symbols, stockKind, descriptor, prefix, dependencies);
            }
        }
        // In a transient circuit, these parts can have the type of a source or of another native part. Check their own symbols here.
        var own = Map.of("sw", SpicePorts.SW, "diode", SpicePorts.DIODE, "zener", SpicePorts.DIODE, "ind", SpicePorts.IND,
                "ind2", SpicePorts.IND, "tline", SpicePorts.TLINE);
        for (var entry : own.entrySet()) {
            if (!origin.tested() && placedKinds.contains(entry.getKey()) && checkedStock.add(entry.getKey())) {
                checkStockSymbol(symbols, entry.getKey(), entry.getValue(), Character.toString(entry.getValue().designator()), dependencies);
            }
        }
        for (var type : List.of(SpicePorts.E, SpicePorts.G)) {
            String prefix = Character.toString(type.designator());
            for (String kind : List.of(prefix.toLowerCase(Locale.ROOT), prefix.toLowerCase(Locale.ROOT) + "2")) {
                if (placedKinds.contains(kind) && checkedStock.add(kind)) checkStockSymbol(symbols, kind, type, prefix, dependencies);
            }
        }
        for (String kind : placedKinds) {
            var gate = DigitalGate.find(kind);
            if (gate == null) continue;
            String name = "Digital/" + gate.name().toLowerCase(Locale.ROOT);
            if (checkedStock.add(name)) checkStockSymbol(symbols, name, gate.pins, gate.name(), "A", dependencies);
        }
        String sourceDigest = ArtifactDigest.sha256(source);
        var blocking = model.getImportIssues().stream().filter(issue -> !issue.note()).findFirst();
        if (origin.tested() && blocking.isPresent()) {
            throw new IllegalArgumentException("The ASC profile requires a complete import. "
                    + blocking.get().sourceLocation() + " " + blocking.get().message());
        }
        if (origin.tested() && model.getAcSettings() == null) {
            throw new IllegalArgumentException("The selected ASC profile requires an AC analysis in " + path);
        }
        var definitionSources = origin.tested() ? state.definitionSources : Map.<String, String>of();
        var members = origin.tested() ? AcOriginMembership.bind(model, new HierarchyIndex(model),
                origin, sourceDigest, definitionSources) : Map.<Long, String>of();
        model.setAcProvenance(new AcProvenance(sourceDigest, build.revision(), build.dirty(),
                build.sourceSnapshotSha256(), build.jarSha256(), dependencies, origin, definitionSources, members));
        choices.requireUse(model);
        return new ImportResult(model, origin.tested() ? receipt(rootSheet, sourceDigest, origin) : null);
    }

    private static LtspiceImportReceipt receipt(SheetImport root, String sourceDigest, AcInputOrigin origin) {
        var byName = new HashMap<String, ComponentData>();
        for (var nativeComponent : root.model().getCircuitComponents()) {
            if (HierarchyIndex.parent(nativeComponent.getSavedBlock()) == 0) {
                byName.put(nativeComponent.getName(), nativeComponent);
            }
        }
        var devices = new ArrayList<LtspiceImportReceipt.Device>();
        for (var placed : root.primitives()) {
            var symbol = placed.symbol();
            var component = byName.get(symbol.name());
            var pins = new ArrayList<LtspiceImportReceipt.Pin>();
            var local = sourcePins(placed.type(), symbol.kind());
            for (var port : placed.type().ports()) {
                Point transformed = placed.pins().get(port.order() - 1);
                Point gridPoint = root.grid().position(transformed);
                var offset = port.nativeOffset(component.getOrientation(), placed.mirrored());
                var position = component.getPosition();
                var symbolPoint = local.get(port.order() - 1);
                pins.add(new LtspiceImportReceipt.Pin(port.order(),
                        new LtspiceImportReceipt.Point(symbolPoint.x(), symbolPoint.y()),
                        receiptPoint(transformed), receiptPoint(gridPoint),
                        new LtspiceImportReceipt.Point(position[0] + offset.x(), position[1] + offset.y()),
                        port.side().name(), port.port()));
            }
            devices.add(new LtspiceImportReceipt.Device(symbol.line(), symbol.name(), placed.type().name(),
                    AcOriginMembership.nativeIdentifier(component), receiptPoint(symbol.origin()), symbol.rotation(), pins));
        }
        var wires = root.wires().stream().map(wire -> new LtspiceImportReceipt.Wire(receiptPoint(wire.start()),
                receiptPoint(wire.end()), receiptPoint(root.grid().position(wire.start())),
                receiptPoint(root.grid().position(wire.end())))).toList();
        var flags = root.flags().stream().map(flag -> new LtspiceImportReceipt.Flag(flag.label(),
                receiptPoint(flag.point()), receiptPoint(root.grid().position(flag.point())))).toList();
        return new LtspiceImportReceipt(sourceDigest, origin.profileId(), origin.configurationSha256(), devices, wires, flags);
    }

    private static String portLabel(String name) {
        return name.equalsIgnoreCase("gnd") ? GROUND_PORT : name;
    }

    private static LtspiceImportReceipt.Point receiptPoint(Point point) {
        return new LtspiceImportReceipt.Point(point.x(), point.y());
    }

    private static void checkStockSymbol(Path symbols, String kind, SpicePorts type, String prefix,
                                         Map<String, String> dependencies) throws IOException {
        var pins = new HashMap<Integer, SpicePorts.Point>();
        sourcePins(type, kind).forEach(pin -> pins.put(pins.size() + 1, pin));
        checkStockSymbol(symbols, kind, pins, type.name(), prefix, dependencies);
    }

    private static void checkStockSymbol(Path symbols, String kind, Map<Integer, SpicePorts.Point> pins, String type,
                                         String prefix, Map<String, String> dependencies) throws IOException {
        String name = kind + ".asy";
        Path path = symbols.resolve(name);
        byte[] symbol = Files.readAllBytes(path);
        checkSymbol(decode(symbol), pins, type, path, prefix);
        String digest = ArtifactDigest.sha256(symbol);
        String previous = dependencies.putIfAbsent(name, digest);
        if (previous != null && !previous.equals(digest)) {
            throw new IllegalArgumentException("Conflicting stock symbol source " + name);
        }
    }

    private static void checkSymbol(String text, Map<Integer, SpicePorts.Point> pins, String type, Path path, String prefix) {
        var order = new HashMap<Integer, SpicePorts.Point>();
        SpicePorts.Point pin = null;
        int lineNumber = 0;
        for (String line : text.split("\\R")) {
            lineNumber++;
            checkSymbolAttribute(line, path, lineNumber, prefix, true);
            String[] fields = line.strip().split("\\s+");
            if (fields.length >= 3 && fields[0].equals("PIN")) {
                pin = new SpicePorts.Point(Integer.parseInt(fields[1]), Integer.parseInt(fields[2]));
            } else if (fields.length == 3 && fields[0].equals("PINATTR") && fields[1].equals("SpiceOrder")) {
                int number = Integer.parseInt(fields[2]);
                if (pin == null || order.putIfAbsent(number, pin) != null) {
                    throw new IllegalArgumentException("Invalid stock symbol pin order.");
                }
                pin = null;
            }
        }
        if (!order.equals(pins)) {
            throw new IllegalArgumentException("The stock symbol pins differ from " + type + ".");
        }
    }

    /**
     * Imports a decoded schematic.
     * @param source the LTspice schematic text
     * @param sourceName the path or name used in diagnostics
     * @return the converted circuit and its import issues
     */
    public CircuitModel convert(String source, String sourceName) {
        if (modelCardDigest != null || bipolarLibraryDigest != null) {
            throw new IllegalArgumentException("Require stock symbols for local semiconductor models.");
        }
        var model = convertSheet(source, sourceName, null, null, null, AcInputOrigin.UNSELECTED_ASC, false).model();
        choices.requireUse(model);
        return model;
    }

    private SheetImport convertSheet(String source, String sourceName, Path path, HierarchyImport hierarchy,
                                     SpiceImporter.ChildContext childContext, AcInputOrigin origin, boolean groundPort) {
        if (source.isBlank() || source.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Require a nonempty LTspice schematic.");
        }
        var issues = new ArrayList<ImportIssue>();
        var symbols = new ArrayList<Symbol>();
        var wires = new ArrayList<Wire>();
        var flags = new ArrayList<Flag>();
        var directives = new ArrayList<Line>();
        parse(source, sourceName, symbols, wires, flags, directives, issues, origin);
        boolean child = childContext != null;
        if (groundPort) {
            // LTspice reads the name of a pin as a net of the sheet, also if the name is GND.
            flags.replaceAll(flag -> new Flag(flag.point(), portLabel(flag.label())));
            symbols.forEach(symbol -> symbol.attributes().replaceAll((key, text) -> GROUND_NODE.matcher(text).replaceAll(GROUND_PORT)));
        }
        var scalarReads = child ? HierarchyImport.scalarReads(symbols, directives, path.toString())
                : List.<CircuitHierarchy.RequiredInput>of();
        List<Call> calls = hierarchy == null ? List.of() : hierarchy.resolveCalls(path, symbols, directives, sourceName, issues);
        if (hierarchy != null && (child || !calls.isEmpty())) {
            var namesAtPoint = new HashMap<Point, String>();
            for (Flag flag : flags) {
                String name = flag.label().toLowerCase(Locale.ROOT);
                if (name.startsWith("$g_")) {
                    throw new IllegalArgumentException("Unsupported non-ground global " + flag.label() + " in " + sourceName);
                }
                String existing = namesAtPoint.putIfAbsent(flag.point(), name);
                if (existing != null && !existing.equals(name)) {
                    throw new IllegalArgumentException("Conflicting FLAG labels at " + flag.point() + " in " + sourceName);
                }
            }
        }
        boolean ac = childContext != null ? childContext.ac()
                : directives.stream().anyMatch(line -> line.text().toLowerCase(Locale.ROOT).matches("^\\.ac\\s+.*"));
        List<PlacedSymbol> placed = placeSymbols(symbols, sourceName, issues, origin, ac);
        List<Gate> gates = placeGates(symbols, placed, calls, wires, flags, sourceName, issues);
        var markers = new LinkedHashMap<Point, ComponentData>();
        var topologyInput = new CircuitModel();
        var aliases = new LinkedHashMap<String, String>();
        for (Flag flag : flags) {
            markerAt(markers, topologyInput, flag.point);
            String label = flag.label.toLowerCase(Locale.ROOT);
            String alias = label.equals("0") || label.equals("gnd") ? "0" : "flag:" + label;
            aliases.putIfAbsent(alias, flag.label);
            addMarker(topologyInput, flag.point, alias);
        }
        for (PlacedSymbol symbol : placed) {
            for (Point pin : symbol.pins) markerAt(markers, topologyInput, pin);
        }
        var anchors = new ArrayList<>(calls.stream().flatMap(call -> call.pins().stream()).map(Pin::position).toList());
        if (hierarchy != null && (child || !calls.isEmpty())) flags.forEach(flag -> anchors.add(flag.point()));
        gates.forEach(gate -> anchors.addAll(gate.pins.values()));
        anchors.forEach(anchor -> markerAt(markers, topologyInput, anchor));
        for (Wire wire : wires) {
            markerAt(markers, topologyInput, wire.start);
            markerAt(markers, topologyInput, wire.end);
        }
        var wireVertices = new ArrayList<List<Point>>();
        for (Wire wire : wires) {
            List<Point> vertices = wire.vertices(markers.keySet());
            wireVertices.add(vertices);
            topologyInput.addConnection(connection(vertices, ""));
        }
        var topology = CircuitTopology.resolve(topologyInput);
        Map<Point, String> nodeKeys = new LinkedHashMap<>();
        Map<String, String> nodeLabels = nodeLabels(markers, topology, aliases, nodeKeys);
        Grid grid = Grid.fit(markers.keySet());
        for (Gate gate : gates) {
            // The laws read these nets by name, so each net needs its name in the drawing.
            gate.pins.values().forEach(pin -> flags.add(new Flag(pin, nodeLabels.get(nodeKeys.get(pin)))));
            try {
                placed.addAll(gate.outputs(nodeKeys));
            } catch (IllegalArgumentException error) {
                issue(issues, "INVALID_ASC_SYMBOL", gate.symbol.name(), error.getMessage(), sourceName, gate.symbol.line);
            }
        }
        if (!ac) placed = splitParts(placed, flags, nodeKeys, nodeLabels, sourceName, issues);
        var statements = new ArrayList<>(modelCards);
        if (child) statements.addAll(hierarchy.rootModels);
        else if (hierarchy != null) {
            directives.stream().filter(line -> line.text().matches("(?is)^\\.model\\s.*") && !ac).forEach(hierarchy.rootModels::add);
        }
        var placements = new HashMap<String, ComponentData>();
        var symbolByName = new HashMap<String, PlacedSymbol>();
        for (PlacedSymbol symbol : placed) {
            String name = symbol.symbol.name();
            placements.put(name, symbol.component(grid));
            symbolByName.put(name, symbol);
            String nodes = String.join(" ", symbol.pins.stream().map(nodeKeys::get).toList());
            statements.add(new Line(symbol.symbol.line, name + " " + nodes + " " + value(symbol.symbol)));
        }
        for (Line directive : directives) {
            String name = directive.text().split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            boolean admittedModel = name.equals(".model") && (!ac || spiceImporter.admitsAcModel(directive.text()));
            if (hierarchy != null && !admittedModel && (name.equals(".model") || child && !name.equals(".param"))) {
                issue(issues, "UNSUPPORTED_HIERARCHY_DIRECTIVE", name,
                        "This directive is unsupported in an ASC hierarchy.", sourceName, directive.number());
            } else {
                statements.add(normalizeDirective(directive, sourceName, issues));
            }
        }
        var converted = spiceImporter.convert(sourceName, source.hashCode(), statements, nodeLabels,
                placements, origin, childContext, scalarReads,
                calls.stream().flatMap(call -> call.pins().stream()).map(pin -> nodeLabels.get(nodeKeys.get(pin.position())))
                        .collect(java.util.stream.Collectors.toSet()));
        var model = converted.model();
        issues.forEach(model::addConversionIssue);
        for (var component : model.getCircuitComponents()) {
            if (component.getAcComponent() != null && component.getAcComponent().law() instanceof AcComponent.Bipolar bipolar) {
                Symbol symbol = symbolByName.get(component.getName()).symbol();
                if (!symbol.kind().equalsIgnoreCase(bipolar.pnp() ? "pnp" : "npn")) {
                    model.addConversionIssue(new ImportIssue("BIPOLAR_POLARITY_MISMATCH", "LTSPICE", component.getName(),
                            "The stock bipolar symbol and its model have different polarity.", component.getSourceLocation(), true));
                }
            }
        }
        boolean useFlagGeometry = model.getAcSettings() != null || child || !calls.isEmpty() || placed.stream().anyMatch(PlacedSymbol::detached)
                || model.getCircuitComponents().stream().anyMatch(component -> component.getAcComponent() != null
                        && component.getAcComponent().law() instanceof AcComponent.Behavioural);
        if (!ac && useFlagGeometry) flags.addAll(unnamedNets(model, flags, nodeKeys, nodeLabels));
        Layout layout = planLayout(grid, model, symbolByName, wireVertices, nodeKeys, nodeLabels,
                useFlagGeometry ? flags : null, anchors);
        layout.centers.forEach((component, center) -> {
            component.getPosition()[0] = center.x;
            component.getPosition()[1] = center.y;
        });
        layout.connections.forEach(model::addConnection);
        if (!ac && !child && calls.isEmpty()) {
            // On a flat sheet, a probe finds a net only through the terminal labels of a part.
            for (var component : model.getCircuitComponents()) {
                if (component.getAcComponent() == null
                        || !(component.getAcComponent().law() instanceof AcComponent.Behavioural)) continue;
                component.setTerminalXLabels(new String[]{component.getAcComponent().aliases().get(0)});
                component.setTerminalYLabels(new String[]{component.getAcComponent().aliases().get(1)});
            }
        }
        if (layout.conflict != null) {
            model.addConversionIssue(new ImportIssue("UNSUPPORTED_LAYOUT", "LTSPICE", null, layout.conflict, sourceName, true));
        }
        int bottom = markers.keySet().stream().map(layout.grid::position).mapToInt(Point::y).max().orElse(6);
        for (var data : model.getCircuitComponents()) {
            if (InductorCoupling.is(data)) data.getPosition()[1] = Math.addExact(bottom, 6);
        }
        for (int i = 0; i < model.getControlComponents().size(); i++) {
            model.getControlComponents().get(i).getPosition()[1] = Math.addExact(bottom, 12 + i / 6 * 12);
        }
        return new SheetImport(model, layout.grid(), calls, flags, wires, placed, converted.parameters(),
                converted.scope(), converted.requiredInputs(), converted.gmin());
    }

    /**
     * Names the nets that a law or a probe reads and that neither a flag nor a native part names. Such a net connects
     * only behavioural parts and block pins.
     */
    private static List<Flag> unnamedNets(CircuitModel model, List<Flag> flags, Map<Point, String> nodeKeys,
                                          Map<String, String> nodeLabels) {
        var named = new HashSet<String>();
        flags.forEach(flag -> named.add(flag.label.toLowerCase(Locale.ROOT)));
        var read = new HashSet<String>();
        for (var component : model.getCircuitComponents()) {
            for (String label : component.getTerminalXLabels()) named.add(label.toLowerCase(Locale.ROOT));
            for (String label : component.getTerminalYLabels()) named.add(label.toLowerCase(Locale.ROOT));
            if (component.getAcComponent() != null && component.getAcComponent().law() instanceof AcComponent.Behavioural law) {
                component.getAcComponent().aliases().forEach(label -> read.add(label.toLowerCase(Locale.ROOT)));
                PROBE_NODES.matcher(law.expression()).results().flatMap(probe -> Arrays.stream(probe.group(1).split(",")))
                        .forEach(label -> read.add(label.strip().toLowerCase(Locale.ROOT)));
            }
        }
        for (var probe : model.getControlComponents()) {
            if (probe.getType() == 1) for (String label : probe.getParameterStrings()) read.add(label.toLowerCase(Locale.ROOT));
        }
        named.add("0");
        var added = new ArrayList<Flag>();
        nodeKeys.forEach((point, key) -> {
            String label = nodeLabels.get(key), name = label.toLowerCase(Locale.ROOT);
            if (read.contains(name) && named.add(name)) added.add(new Flag(point, label));
        });
        return added;
    }

    private static final Pattern PROBE_NODES = Pattern.compile("(?i)(?<![A-Za-z0-9_])v\\s*\\(([^()]*)\\)");

    private static Layout planLayout(Grid grid, CircuitModel model, Map<String, PlacedSymbol> symbols,
                                     List<List<Point>> wireVertices, Map<Point, String> nodeKeys, Map<String, String> nodeLabels,
                                     List<Flag> flags, List<Point> anchors) {
        Layout original = flags == null ? layout(grid, model, symbols, wireVertices, nodeKeys, nodeLabels)
                : flagLayout(grid, model, symbols, wireVertices, nodeKeys, nodeLabels, flags, anchors);
        Layout candidate = original;
        // At this scale, a native terminal cannot reach a distinct source point
        // or a terminal from a distinct center.
        while (candidate.conflict != null && candidate.grid.multiplier < 8) {
            try {
                Grid finer = candidate.grid.refine();
                candidate = flags == null ? layout(finer, model, symbols, wireVertices, nodeKeys, nodeLabels)
                        : flagLayout(finer, model, symbols, wireVertices, nodeKeys, nodeLabels, flags, anchors);
            } catch (ArithmeticException error) {
                break;
            }
        }
        return candidate.conflict == null ? candidate : original;
    }

    private record Witness(ComponentData marker, String sourceGroup) { }

    private static Layout flagLayout(Grid grid, CircuitModel model, Map<String, PlacedSymbol> symbols,
                                   List<List<Point>> wireVertices, Map<Point, String> nodeKeys, Map<String, String> nodeLabels,
                                   List<Flag> flags, List<Point> anchors) {
        var drawing = new CircuitModel();
        var centers = new LinkedHashMap<ComponentData, Point>();
        var witnesses = new ArrayList<Witness>();
        for (var anchor : anchors) {
            witnesses.add(new Witness(addMarker(drawing, grid.position(anchor), ""), nodeKeys.get(anchor)));
        }
        var flagLabels = new LinkedHashMap<Point, String>();
        var flagSpelling = new HashMap<String, String>();
        for (var flag : flags) {
            String label = flag.label.toLowerCase(Locale.ROOT);
            flagLabels.put(grid.position(flag.point), label.equals("gnd") || label.equals("0") ? "0"
                    : flagSpelling.computeIfAbsent(label, key -> flag.label));
        }
        for (var vertices : wireVertices) {
            for (int i = 1; i < vertices.size(); i++) {
                Point a = grid.position(vertices.get(i - 1)), b = grid.position(vertices.get(i));
                flagWire(drawing, flagLabels, a, b);
            }
        }
        // The generated parts are in a column to the right of the drawing.
        int right = nodeKeys.keySet().stream().map(grid::position).mapToInt(Point::x).max().orElse(0) + 8;
        int top = nodeKeys.keySet().stream().map(grid::position).mapToInt(Point::y).min().orElse(0);
        int parts = 0;
        for (ComponentData data : model.getCircuitComponents()) {
            if (InductorCoupling.is(data)) continue;
            var symbol = symbols.get(data.getName());
            if (symbol.detached) {
                Point center = new Point(right, top + 8 * parts++);
                centers.put(data, center);
                for (var port : symbol.type.nativePorts()) {
                    var offset = port.nativeOffset(503, false);
                    Point pin = new Point(center.x + offset.x(), center.y + offset.y());
                    String key = nodeKeys.get(symbol.pins.get(port.order() - 1));
                    witnesses.add(new Witness(addMarker(drawing, pin, ""), key));
                    drawing.addConnection(connection(List.of(pin, new Point(pin.x, pin.y + Integer.signum(offset.y()))),
                            nodeLabels.get(key)));
                }
                continue;
            }
            Point center = symbol.center(grid);
            centers.put(data, center);
            var owned = data.getAcComponent();
            if (owned != null) {
                data.setAcComponent(new AcComponent(owned.instance(), owned.spiceOrders(), owned.aliases(),
                        symbol.mirrored(), owned.law()));
            }
            for (var port : symbol.type.nativePorts()) {
                Point sourcePin = symbol.pins.get(port.order() - 1);
                Point pin = grid.position(sourcePin);
                var offset = port.nativeOffset(data.getOrientation(), owned != null && symbol.mirrored());
                Point nativePin = new Point(center.x + offset.x(), center.y + offset.y());
                witnesses.add(new Witness(addMarker(drawing, nativePin, ""), nodeKeys.get(sourcePin)));
                if (nativePin.equals(pin)) continue;
                // Extend a sense lead out of the component before changing its row.
                boolean vertical = data.getOrientation() == 501 || data.getOrientation() == 503;
                Point elbow = vertical == (port.order() >= 3)
                        ? new Point(pin.x, nativePin.y) : new Point(nativePin.x, pin.y);
                if (!nativePin.equals(elbow) && !elbow.equals(pin)) {
                    String label = flagLabels.remove(pin);
                    drawing.addConnection(label == null ? connection(List.of(nativePin, elbow, pin), "")
                            : connection(List.of(pin, elbow, nativePin), label));
                } else {
                    flagWire(drawing, flagLabels, nativePin, pin);
                }
            }
        }
        // A flag at a bare pin can remain visible on a short local wire.
        flagLabels.forEach((point, label) -> drawing.addConnection(connection(
                List.of(point, new Point(point.x, point.y - 1)), label)));
        var resolved = CircuitTopology.resolve(drawing);
        var forward = new HashMap<String, Integer>();
        var reverse = new HashMap<Integer, String>();
        for (var witness : witnesses) {
            int id = resolved.group(witness.marker, Side.INPUT, 0).id();
            Integer previousId = forward.putIfAbsent(witness.sourceGroup, id);
            String previousGroup = reverse.putIfAbsent(id, witness.sourceGroup);
            if (previousId != null && previousId != id || previousGroup != null && !previousGroup.equals(witness.sourceGroup)) {
                return new Layout(grid, centers, drawing.getConnections(), "The native layout changes the source terminal partition.");
            }
        }
        return new Layout(grid, centers, drawing.getConnections(), null);
    }

    private static void flagWire(CircuitModel drawing, Map<Point, String> flags, Point a, Point b) {
        String label = flags.remove(a);
        if (label != null) {
            drawing.addConnection(connection(List.of(a, b), label));
        } else {
            label = flags.remove(b);
            drawing.addConnection(label == null ? connection(List.of(a, b), "") : connection(List.of(b, a), label));
        }
    }

    private static Layout layout(Grid grid, CircuitModel model, Map<String, PlacedSymbol> symbols,
                                 List<List<Point>> wireVertices, Map<Point, String> nodeKeys, Map<String, String> nodeLabels) {
        var drawing = new CircuitModel();
        var centers = new LinkedHashMap<ComponentData, Point>();
        var nets = new LinkedHashMap<String, ComponentData>();
        for (List<Point> vertices : wireVertices) {
            String label = nodeLabels.get(nodeKeys.get(vertices.getFirst()));
            drawing.addConnection(connection(vertices.stream().map(grid::position).toList(), label));
            nets.computeIfAbsent(label, key -> addMarker(drawing, key));
        }
        for (ComponentData data : model.getCircuitComponents()) {
            PlacedSymbol symbol = symbols.get(data.getName());
            Point center = symbol.center(grid);
            centers.put(data, center);
            for (var port : symbol.type.nativePorts()) {
                var labels = port.side() == Side.INPUT ? data.getTerminalXLabels() : data.getTerminalYLabels();
                addLead(drawing, nets, center, grid.position(symbol.pins.get(port.order() - 1)), labels[port.port()]);
            }
        }
        // Output labels encode source nets. A rendered group must contain only one source net.
        var resolved = CircuitTopology.resolve(drawing);
        var labels = new HashMap<Integer, String>();
        for (var net : nets.entrySet()) {
            int group = resolved.group(net.getValue(), Side.INPUT, 0).id();
            String previous = labels.putIfAbsent(group, net.getKey());
            if (previous != null) {
                return new Layout(grid, centers, drawing.getConnections(),
                        "The native layout joins independent nets " + previous + " and " + net.getKey() + ".");
            }
        }
        return new Layout(grid, centers, drawing.getConnections(), null);
    }

    private static void parse(String source, String sourceName, List<Symbol> symbols, List<Wire> wires,
                              List<Flag> flags, List<Line> directives, List<ImportIssue> issues, AcInputOrigin origin) {
        Symbol active = null;
        int line = 0;
        for (String raw : source.split("\\R")) {
            line++;
            String text = raw.strip();
            if (line == 1 && text.startsWith("\uFEFF")) text = text.substring(1).strip();
            if (text.isEmpty()) continue;
            String[] fields = text.split("\\s+");
            String record = fields[0].toUpperCase(Locale.ROOT);
            if (!record.equals("WINDOW") && !record.equals("SYMATTR")) active = null;
            try {
                switch (record) {
                    case "SYMBOL" -> {
                        requireLength(fields, 5);
                        active = new Symbol(line, fields[1], point(fields, 2), fields[4], new HashMap<>(), new HashMap<>());
                        symbols.add(active);
                    }
                    case "SYMATTR" -> {
                        String[] attribute = text.split("\\s+", 3);
                        requireLength(attribute, 3);
                        if (active == null) throw new IllegalArgumentException("Place the attribute after a symbol.");
                        String key = attribute[1].toLowerCase(Locale.ROOT);
                        if (origin.tested() && active.kind().toLowerCase(Locale.ROOT).matches("ind2?")
                                && active.attributes.containsKey(key)) {
                            throw new IllegalArgumentException("Use each inductor attribute once.");
                        }
                        active.attributes.put(key, attribute[2]);
                        active.attributeLines.put(key, line);
                    }
                    case "WIRE" -> {
                        requireLength(fields, 5);
                        Point start = point(fields, 1), end = point(fields, 3);
                        if (start.equals(end)) throw new IllegalArgumentException("Use two different wire endpoints.");
                        wires.add(new Wire(start, end));
                    }
                    case "FLAG" -> {
                        requireLength(fields, 4);
                        flags.add(new Flag(point(fields, 1), fields[3]));
                    }
                    case "TEXT" -> addDirectives(text, line, sourceName, directives, issues);
                    default -> {
                        if (!DRAWING_RECORDS.contains(record)) {
                            issue(issues, "UNSUPPORTED_ASC_RECORD", record, "The schematic record is unsupported.", sourceName, line);
                        }
                    }
                }
            } catch (IllegalArgumentException error) {
                issue(issues, "INVALID_ASC_RECORD", record, error.getMessage(), sourceName, line);
            }
        }
    }

    private static final java.util.regex.Pattern COUPLING =
            java.util.regex.Pattern.compile("(?i)K\\S*\\s+L\\S*\\s+L\\S*\\s+\\S.*");

    private static void addDirectives(String text, int line, String sourceName, List<Line> directives,
                                      List<ImportIssue> issues) {
        String[] fields = text.split("\\s+", 6);
        requireLength(fields, 6);
        if (!fields[5].startsWith("!")) return;
        for (String part : fields[5].substring(1).split("\\\\n")) {
            String directive = part.split(";", 2)[0].strip().replace('μ', 'µ');
            if (directive.isEmpty() || directive.startsWith("*")) continue;
            if (directive.startsWith("+") && !directives.isEmpty()) {
                Line preceding = directives.removeLast();
                directives.add(new Line(preceding.number(), preceding.text() + " " + directive.substring(1)));
            } else if (!directive.startsWith(".") && !COUPLING.matcher(directive).matches()) {
                issue(issues, "UNSUPPORTED_TEXT_DIRECTIVE", "TEXT", "Use a dot directive or an inductor coupling in schematic text.", sourceName, line);
            } else {
                directives.add(new Line(line, directive));
            }
        }
    }

    private static Line normalizeDirective(Line directive, String sourceName, List<ImportIssue> issues) {
        if (!directive.text().split("\\s+", 2)[0].equalsIgnoreCase(".tran")) return directive;
        String[] arguments;
        try {
            arguments = SpiceImporter.arguments(directive.text().substring(5));
        } catch (IllegalArgumentException error) {
            return directive; // The SPICE importer records the malformed argument list.
        }
        boolean uic = arguments.length > 0 && arguments[arguments.length - 1].equalsIgnoreCase("uic");
        if (uic) arguments = java.util.Arrays.copyOf(arguments, arguments.length - 1);
        var times = new ArrayList<String>();
        boolean hasOptions = false;
        for (String argument : arguments) {
            String option = argument.split("=", 2)[0].toLowerCase(Locale.ROOT);
            if (hasOptions || TRANSIENT_OPTIONS.contains(option) || argument.contains("=") || times.size() == 4) {
                hasOptions = true;
                issue(issues, "UNSUPPORTED_TRANSIENT_OPTION", ".tran", "The transient option is unsupported: " + argument,
                        sourceName, directive.number());
            } else times.add(argument);
        }
        if (times.size() == 1) times.addFirst("0");
        return new Line(directive.number(), ".tran " + String.join(" ", times) + (uic ? " uic" : ""));
    }

    private List<PlacedSymbol> placeSymbols(List<Symbol> symbols, String sourceName,
                                                   List<ImportIssue> issues, AcInputOrigin origin, boolean ac) {
        var result = new ArrayList<PlacedSymbol>();
        var names = new HashSet<String>();
        for (Symbol symbol : symbols) {
            if (digitalGate(symbol) != null) continue;
            SpicePorts type;
            try {
                type = symbolType(symbol);
            } catch (IllegalArgumentException error) {
                issue(issues, "UNSUPPORTED_SYMBOL", symbol.name(), "Unsupported LTspice symbol: " + symbol.kind,
                        sourceName, symbol.line);
                continue;
            }
            String name = symbol.attributes.get("instname");
            try {
                if (name == null || !name.matches("[A-Za-z0-9_$][A-Za-z0-9_.$:+#-]*")) {
                    throw new IllegalArgumentException("Require an instance name without spaces or special characters.");
                }
                Orientation orientation = Orientation.valueOf(symbol.rotation.toUpperCase(Locale.ROOT));
                List<Point> pins = sourcePins(type, symbol.kind).stream()
                        .map(pin -> orientation.place(symbol.origin, new Point(pin.x(), pin.y()))).toList();
                if (!names.add(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("Require a unique instance name.");
                String prefix = type == SpicePorts.BJT ? (symbol.kind.equalsIgnoreCase("pnp") ? "QP" : "QN")
                        : Character.toString(type.designator());
                if (symbol.attributes.containsKey("modelfile")
                        || symbol.attributes.containsKey("spicemodel") && !currentControlled(symbol)
                        || !prefix.equalsIgnoreCase(symbol.attributes.getOrDefault("prefix", prefix))) {
                    issue(issues, "UNSUPPORTED_SYMBOL_ATTRIBUTE", name, "The symbol overrides its standard model or prefix.",
                            sourceName, symbol.line);
                    continue;
                }
                // LTspice writes the same netlist with and without "Type ind".
                if (origin.tested() && type == SpicePorts.IND && (!symbol.attributes.getOrDefault("type", "ind").equalsIgnoreCase("ind")
                        || !Set.of("instname", "value", "value2", "spiceline", "spiceline2", "prefix", "type")
                        .containsAll(symbol.attributes.keySet()))) {
                    throw new IllegalArgumentException("Unsupported ASC inductor attribute.");
                }
                // A transient E or G with a gain is a behavioural source between its first two pins (ADR-0033).
                if (!ac && (type == SpicePorts.E || type == SpicePorts.G) && choices.has(OptInLaw.BEHAVIOURAL_SOURCES)
                        && SpiceImporter.linearSource(prefix, "p n " + value(symbol)) != null) {
                    type = type == SpicePorts.E ? SpicePorts.VOLTAGE : SpicePorts.CURRENT;
                }
                result.add(new PlacedSymbol(symbol, type, pins));
            } catch (IllegalArgumentException | ArithmeticException error) {
                issue(issues, "INVALID_ASC_SYMBOL", symbol.name(), error.getMessage(), sourceName, symbol.line);
            }
        }
        return result;
    }

    private DigitalGate digitalGate(Symbol symbol) {
        return choices.has(OptInLaw.BEHAVIOURAL_SOURCES) ? DigitalGate.find(symbol.kind()) : null;
    }

    /** A gate with the sheet position of each connected pin. The common pin always has one. */
    private record Gate(Symbol symbol, DigitalGate type, Map<Integer, Point> pins) {
        List<PlacedSymbol> outputs(Map<Point, String> nodeKeys) {
            Point common = pins.get(DigitalGate.COMMON);
            // LTspice does not use a pin that is on the net of the common pin.
            var used = new LinkedHashMap<Integer, String>();
            pins.forEach((order, pin) -> used.put(order, nodeKeys.get(pin)));
            used.values().removeIf(nodeKeys.get(common)::equals);
            var inputs = used.entrySet().stream().filter(pin -> pin.getKey() < DigitalGate.INVERTED).map(Map.Entry::getValue).toList();
            var result = new ArrayList<PlacedSymbol>();
            for (int order : new int[]{DigitalGate.OUTPUT, DigitalGate.INVERTED}) {
                if (!used.containsKey(order)) continue;
                boolean inverted = order == DigitalGate.INVERTED;
                result.add(PlacedSymbol.part(symbol, "B" + symbol.name() + (inverted ? "_NQ" : "_Q"),
                        type.law(LtspiceImporter.value(symbol), inputs, used.get(order), nodeKeys.get(common), inverted),
                        SpicePorts.CURRENT, pins.get(order), common));
            }
            return result;
        }
    }

    private static final java.util.regex.Pattern SERIES_RESISTANCE =
            java.util.regex.Pattern.compile("(?i)(?<![\\w.])Rser\\s*=\\s*(\\{[^{}]*}|\\S+)");

    /** Writes the series resistance of an inductor or capacitor, and a transmission line, as parts of a transient circuit (ADR-0044). */
    private List<PlacedSymbol> splitParts(List<PlacedSymbol> placed, List<Flag> flags, Map<Point, String> nodeKeys,
                                          Map<String, String> nodeLabels, String sourceName, List<ImportIssue> issues) {
        var result = new ArrayList<PlacedSymbol>();
        for (var part : placed) {
            var symbol = part.symbol;
            var parts = new ArrayList<PlacedSymbol>();
            var resistance = SERIES_RESISTANCE.matcher(value(symbol));
            if ((part.type == SpicePorts.IND || part.type == SpicePorts.CAP) && resistance.find()) {
                Point first = part.pins.getFirst(), second = part.pins.getLast();
                String value = resistance.replaceFirst("").strip();
                if (resistance.group(1).matches("0+(\\.0*)?")) {
                    parts.add(PlacedSymbol.part(symbol, symbol.name(), value, part.type, first, second));
                } else {
                    // Schematic points are multiples of 8, so no other pin uses this point.
                    var inner = new Point(first.x + 1, first.y + 1);
                    String label = symbol.name() + "_rser";
                    while (nodeLabels.values().stream().anyMatch(label::equalsIgnoreCase)) label += "_";
                    nodeKeys.put(inner, "rser:" + symbol.name());
                    nodeLabels.put("rser:" + symbol.name(), label);
                    parts.add(PlacedSymbol.part(symbol, symbol.name(), value, part.type, first, inner));
                    parts.add(PlacedSymbol.part(symbol, "R" + symbol.name() + "_rser", resistance.group(1), SpicePorts.RES, inner, second));
                }
            } else if (part.type == SpicePorts.TLINE && choices.has(OptInLaw.BEHAVIOURAL_SOURCES)) {
                var line = new HashMap<String, String>();
                if (!SpiceImporter.assignments(value(symbol), line) || !line.keySet().equals(Set.of("z0", "td"))) {
                    issue(issues, "INVALID_ASC_SYMBOL", symbol.name(), "Require Z0 and Td for a transmission line.", sourceName, symbol.line);
                    continue;
                }
                for (int port = 0; port < 2; port++) {
                    Point plus = part.pins.get(2 * port), minus = part.pins.get(2 * port + 1);
                    int far = 2 - 2 * port;
                    String name = "B" + symbol.name() + "_";
                    // Each port sees Z0 in series with the wave that left the other port Td before.
                    parts.add(PlacedSymbol.part(symbol, name + (port + 1), "V=(" + line.get("z0") + ")*I(" + name + (port + 1)
                            + ")+delay(V(" + nodeKeys.get(part.pins.get(far)) + "," + nodeKeys.get(part.pins.get(far + 1)) + ")+("
                            + line.get("z0") + ")*I(" + name + (2 - port) + ")," + line.get("td") + ")", SpicePorts.VOLTAGE, plus, minus));
                }
            }
            if (parts.isEmpty()) result.add(part);
            else {
                result.addAll(parts);
                part.pins.forEach(pin -> flags.add(new Flag(pin, nodeLabels.get(nodeKeys.get(pin)))));
            }
        }
        return result;
    }

    /** Finds the connected pins of each gate, and connects an open common pin to ground as LTspice does. */
    private List<Gate> placeGates(List<Symbol> symbols, List<PlacedSymbol> placed, List<Call> calls, List<Wire> wires,
                                  List<Flag> flags, String sourceName, List<ImportIssue> issues) {
        var gates = new ArrayList<Gate>();
        for (Symbol symbol : symbols) {
            var type = digitalGate(symbol);
            if (type == null) continue;
            try {
                if (!symbol.name().matches("[A-Za-z0-9_$][A-Za-z0-9_.$:+#-]*") || symbol.attributes.containsKey("modelfile")
                        || !type.name().equalsIgnoreCase(symbol.attributes.getOrDefault("spicemodel", type.name()))
                        || !symbol.attributes.getOrDefault("prefix", "A").equalsIgnoreCase("A")) {
                    throw new IllegalArgumentException("Use the stock model and prefix of the gate.");
                }
                var orientation = Orientation.valueOf(symbol.rotation.toUpperCase(Locale.ROOT));
                var pins = new LinkedHashMap<Integer, Point>();
                type.pins.forEach((order, pin) -> pins.put(order, orientation.place(symbol.origin, new Point(pin.x(), pin.y()))));
                gates.add(new Gate(symbol, type, pins));
            } catch (IllegalArgumentException | ArithmeticException error) {
                issue(issues, "INVALID_ASC_SYMBOL", symbol.name(), error.getMessage(), sourceName, symbol.line);
            }
        }
        var ends = new ArrayList<Point>();
        placed.forEach(symbol -> ends.addAll(symbol.pins));
        calls.forEach(call -> call.pins().forEach(pin -> ends.add(pin.position())));
        gates.forEach(gate -> ends.addAll(gate.pins.values()));
        flags.forEach(flag -> ends.add(flag.point));
        for (Gate gate : gates) {
            gate.pins.entrySet().removeIf(pin -> pin.getKey() != DigitalGate.COMMON && !connected(pin.getValue(), ends, wires));
            Point common = gate.pins.get(DigitalGate.COMMON);
            if (!connected(common, ends, wires)) flags.add(new Flag(common, "0"));
        }
        return gates;
    }

    private static boolean connected(Point pin, List<Point> ends, List<Wire> wires) {
        return Collections.frequency(ends, pin) > 1 || wires.stream().anyMatch(wire -> wire.contains(pin));
    }

    private SpicePorts symbolType(Symbol symbol) {
        // The caller writes a gate as current sources.
        if (digitalGate(symbol) != null) return SpicePorts.CURRENT;
        if (choices.has(OptInLaw.BIPOLAR_TRANSISTORS) && (symbol.kind().equalsIgnoreCase("npn") || symbol.kind().equalsIgnoreCase("pnp"))) {
            return SpicePorts.BJT;
        }
        // The stock bv and bi symbols have the pins of the voltage and current symbols.
        if (choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && symbol.kind().equalsIgnoreCase("bv")) return SpicePorts.VOLTAGE;
        if (choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && symbol.kind().equalsIgnoreCase("bi")) return SpicePorts.CURRENT;
        // The stock h and f symbols have the same pins, and their law is a gain times the current of a voltage source.
        if (choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && symbol.kind().equalsIgnoreCase("h")) return SpicePorts.VOLTAGE;
        if (choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && symbol.kind().equalsIgnoreCase("f")) return SpicePorts.CURRENT;
        // The stock Misc\\Epoly and Misc\\Gpoly with Value={f} netlist as E or G value={f} (ADR-0033).
        if (choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && polySource(symbol.kind(), 'e')) return SpicePorts.VOLTAGE;
        if (choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && polySource(symbol.kind(), 'g')) return SpicePorts.CURRENT;
        // The stock zener has the pins and the prefix of the diode.
        if (symbol.kind().equalsIgnoreCase("zener")) return SpicePorts.DIODE;
        if (symbol.kind().equalsIgnoreCase("e2")) return SpicePorts.E;
        if (symbol.kind().equalsIgnoreCase("g2")) return SpicePorts.G;
        // The stock ind2 is ind with a phase dot.
        if (symbol.kind().equalsIgnoreCase("ind2")) return SpicePorts.IND;
        var type = SpicePorts.valueOf(symbol.kind().toUpperCase(Locale.ROOT));
        if (type == SpicePorts.BJT) throw new IllegalArgumentException("Select a stock NPN or PNP symbol.");
        return type;
    }

    private static boolean polySource(String kind, char prefix) {
        return kind.toLowerCase(Locale.ROOT).matches("misc\\\\+" + prefix + "poly");
    }

    /**
     * Symbol-local pins in SPICE order. The stock e2 and g2 draw the sense pins of e and g in swapped places;
     * Misc\\Gpoly has the output pins of g.
     */
    static List<SpicePorts.Point> sourcePins(SpicePorts type, String kind) {
        if (polySource(kind, 'g')) return sourcePins(SpicePorts.G, "g").subList(0, 2);
        var pins = new ArrayList<>(type.ports().stream().map(SpicePorts.PortSpec::sourceLocalPoint).toList());
        if (kind.equalsIgnoreCase("e2") || kind.equalsIgnoreCase("g2")) Collections.swap(pins, 2, 3);
        return pins;
    }

    private static boolean currentControlled(Symbol symbol) {
        return symbol.kind().equalsIgnoreCase("f") || symbol.kind().equalsIgnoreCase("h");
    }

    private static String value(Symbol symbol) {
        // A stock diode without a Value keeps its symbol's default, D.
        String value = symbol.attributes.getOrDefault("value", symbol.kind().equalsIgnoreCase("diode") ? "D" : "");
        // LTspice writes the SpiceModel of an f or h symbol before its Value. It is the sense source.
        String sense = currentControlled(symbol) ? symbol.attributes.getOrDefault("spicemodel", "") : "";
        return String.join(" ", List.of(sense, value,
                symbol.attributes.getOrDefault("value2", ""), symbol.attributes.getOrDefault("spiceline", ""),
                symbol.attributes.getOrDefault("spiceline2", ""))).strip().replace('μ', 'µ');
    }

    private static Map<String, String> nodeLabels(Map<Point, ComponentData> markers, CircuitTopology topology,
                                                   Map<String, String> aliases, Map<Point, String> keys) {
        var labels = new LinkedHashMap<String, String>();
        var reserved = new HashSet<String>();
        aliases.values().forEach(label -> reserved.add(label.toLowerCase(Locale.ROOT)));
        labels.put("0", "0");
        for (var entry : markers.entrySet()) {
            var group = topology.group(entry.getValue(), Side.INPUT, 0);
            String key = group.canonicalLabel().equals("0") ? "0" : "asc" + group.id();
            keys.put(entry.getKey(), key);
            if (labels.containsKey(key)) continue;
            String label = aliases.get(group.canonicalLabel());
            if (label == null || !label.matches("[A-Za-z0-9_.$:+#-]+")
                    || label.equalsIgnoreCase("gnd") || label.equals("NIX_NIX_NIX")) {
                label = "N" + group.id();
                while (!reserved.add(label.toLowerCase(Locale.ROOT))) label = "_" + label;
            }
            labels.put(key, label);
        }
        return labels;
    }

    private static void markerAt(Map<Point, ComponentData> markers, CircuitModel model, Point point) {
        markers.computeIfAbsent(point, key -> addMarker(model, key, ""));
    }

    private static ComponentData addMarker(CircuitModel model, Point point, String label) {
        var marker = addMarker(model, label);
        marker.getTerminalData().add(new CircuitModel.TerminalData("LK", 0, Side.INPUT, 0, point.x, point.y, true));
        return marker;
    }

    private static ComponentData addMarker(CircuitModel model, String label) {
        var marker = new ComponentData(0, "");
        marker.setTerminalXLabels(new String[]{label});
        model.addCircuitComponent(marker);
        return marker;
    }

    private static void addLead(CircuitModel drawing, Map<String, ComponentData> nets, Point center, Point pin, String label) {
        int dx = Integer.compare(pin.x, center.x), dy = Integer.compare(pin.y, center.y);
        Point nativePin = new Point(center.x + dx * 2, center.y + dy * 2);
        var terminal = addMarker(drawing, nativePin, label);
        nets.putIfAbsent(label, terminal);
        if (!nativePin.equals(pin)) drawing.addConnection(connection(List.of(nativePin, pin), label));
    }

    private static ConnectionData connection(List<Point> points, String label) {
        return new ConnectionData("LK", points.stream().map(Point::coordinates).toArray(int[][]::new), label);
    }

    private static Point point(String[] fields, int start) {
        return new Point(Integer.parseInt(fields[start]), Integer.parseInt(fields[start + 1]));
    }

    private final class HierarchyImport {
        private static final java.util.regex.Pattern PROBE =
                java.util.regex.Pattern.compile("(?i)(?<![\\w.])[vi]\\s*\\([^()]*\\)");
        private static final java.util.regex.Pattern NUMBER =
                java.util.regex.Pattern.compile("(?i)(?<![\\w.])\\.?\\d[\\d.]*(?:e[+-]?\\d+)?[a-zµ]*");
        private static final java.util.regex.Pattern NAME =
                java.util.regex.Pattern.compile("(?<![\\w.])([A-Za-z_]\\w*+)(?!\\s*\\()");

        /**
         * Collects the names a child sheet reads: each {expression} in a symbol value, of every symbol including
         * nested calls and symbols the import later rejects, and each .param body (#204). A caller may set them.
         */
        private static List<CircuitHierarchy.RequiredInput> scalarReads(List<Symbol> symbols, List<Line> directives,
                                                                         String source) {
            var spellings = new LinkedHashMap<String, String>();
            var uses = new LinkedHashMap<String, List<CircuitHierarchy.ScalarUse>>();
            java.util.function.BiConsumer<String, CircuitHierarchy.ScalarUse> read = (expression, use) -> {
                String bare = NUMBER.matcher(PROBE.matcher(expression).replaceAll(" ")).replaceAll(" ");
                NAME.matcher(bare).results().map(match -> match.group(1)).distinct()
                        .filter(name -> !name.equalsIgnoreCase("pi")).forEach(name -> {
                            String key = name.toLowerCase(Locale.ROOT);
                            spellings.putIfAbsent(key, name);
                            uses.computeIfAbsent(key, ignored -> new ArrayList<>()).add(use);
                        });
            };
            for (var symbol : symbols) {
                for (String attribute : List.of("Value", "Value2", "SpiceLine", "SpiceLine2")) {
                    String key = attribute.toLowerCase(Locale.ROOT);
                    String text = symbol.attributes().get(key);
                    if (text != null) read.accept(braced(text), new CircuitHierarchy.ScalarUse(
                            source, symbol.name(), attribute, symbol.attributeLines().get(key)));
                }
            }
            for (var directive : directives) {
                String[] fields = directive.text().split("\\s+", 2);
                if (fields[0].equalsIgnoreCase(".param") && fields.length == 2) read.accept(fields[1],
                        new CircuitHierarchy.ScalarUse(source, ".param", "directive", directive.number()));
            }
            return uses.entrySet().stream().map(entry ->
                    new CircuitHierarchy.RequiredInput(spellings.get(entry.getKey()), entry.getValue())).toList();
        }

        /** Keeps the text inside braces, at any depth, and blanks the rest. */
        private static String braced(String text) {
            var inside = new StringBuilder();
            int depth = 0;
            for (char c : text.toCharArray()) {
                if (c == '{') depth++;
                else if (c == '}') depth = Math.max(0, depth - 1);
                inside.append(depth > 0 && c != '{' && c != '}' ? c : ' ');
            }
            return inside.toString();
        }

        private final List<Path> sourceRoots;
        private final Path stockSymbols;
        private final Map<String, String> dependencies;
        private final Map<String, String> definitionSources = new LinkedHashMap<>();
        private final AcInputOrigin origin;
        private final Map<Path, String> dependencyKeys = new HashMap<>();
        private final Map<String, CircuitHierarchy.Definition> definitions = new LinkedHashMap<>();
        private final Set<Path> active = new HashSet<>();
        private final Set<String> placedKinds = new HashSet<>();
        /** The model cards of a transient root sheet, which are also valid in its child sheets. */
        private final List<Line> rootModels = new ArrayList<>();
        private long nextIdentifier = 1_000_000;

        HierarchyImport(List<Path> sourceRoots, Path stockSymbols, Map<String, String> dependencies, AcInputOrigin origin) {
            this.stockSymbols = stockSymbols;
            this.origin = origin;
            this.sourceRoots = List.copyOf(sourceRoots);
            this.dependencies = dependencies;
        }

        SheetImport convert(Path path, String source) throws IOException {
            Path root = path.toRealPath();
            active.add(root);
            var sheet = convertSheet(source, path.toString(), root, this, null, origin, false);
            CircuitModel document = sheet.model();
            var rootScope = document.rootParameterMap();
            for (var call : sheet.calls()) appendCall(document, sheet, call, 0, List.of(), rootScope);
            if (!definitions.isEmpty()) document.setHierarchy(new CircuitHierarchy(List.copyOf(definitions.values())));
            document.materializeScalarBindings();
            return sheet;
        }

        List<Call> resolveCalls(Path path, List<Symbol> symbols, List<Line> directives, String sourceName, List<ImportIssue> issues) {
            var calls = new ArrayList<Call>();
            var libraries = subcircuitLibraries(path, directives, sourceName, issues);
            var names = new HashSet<String>();
            for (var symbol : List.copyOf(symbols)) {
                boolean primitive;
                try {
                    symbolType(symbol);
                    primitive = true;
                } catch (IllegalArgumentException error) {
                    primitive = false;
                }
                if (!names.add(symbol.name().toLowerCase(Locale.ROOT))) {
                    issue(issues, "DUPLICATE_INSTANCE", symbol.name(), "Require a unique instance name.", sourceName, symbol.line());
                }
                if (primitive) continue;
                symbols.remove(symbol);
                try {
                    if (!symbol.attributes().containsKey("instname")
                            || symbol.attributes().containsKey("modelfile")
                            || !symbol.attributes().getOrDefault("prefix", "X").matches("(?i)X.*")) {
                        throw new IllegalArgumentException("Require a native ASC block call.");
                    }
                    Path asy = resolveDependency(path, symbol.kind(), ".asy");
                    byte[] raw = Files.readAllBytes(asy);
                    recordDependency(asy, symbol.kind() + ".asy", raw);
                    var orientation = Orientation.valueOf(symbol.rotation().toUpperCase(Locale.ROOT));
                    var defaults = new HashMap<String, String>();
                    var pins = readPins(decode(raw), asy, defaults).stream().map(pin -> new Pin(pin.name(), pin.order(),
                            orientation.place(symbol.origin(), pin.position()))).toList();
                    // An attribute the placement leaves unset netlists from the block symbol.
                    defaults.forEach(symbol.attributes()::putIfAbsent);
                    // SpiceModel is a library file. LTspice then shows Value, and writes Value2 as the call.
                    String modelFile = symbol.attributes().remove("spicemodel");
                    if (modelFile != null) symbol.attributes().put("value", symbol.attributes().getOrDefault("value2", ""));
                    if (modelFile != null) symbol.attributes().remove("value2");
                    String called = symbol.attributes().getOrDefault("value", "").split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
                    Path library = modelFile == null ? libraries.get(called) : stockLibrary(modelFile);
                    Path asc = library != null ? library : resolveDependency(path, symbol.kind(), ".asc");
                    if (library == null && !asy.getParent().equals(asc.getParent())) {
                        throw new IllegalArgumentException("Require the child ASC and ASY in the same directory.");
                    }
                    if (library == null) {
                        calls.add(new Call(symbol, asc, pins, null));
                        continue;
                    }
                    var subcircuit = SubcircuitSheet.read(decode(Files.readAllBytes(library)), called);
                    if (subcircuit.formals().size() != pins.size()) {
                        throw new IllegalArgumentException("The symbol and the subcircuit " + called + " have different pin counts.");
                    }
                    symbol.attributes().put("value", symbol.attributes().get("value").substring(called.length()).strip());
                    // A subcircuit call connects its nodes by position. The pin names of the symbol have no effect.
                    calls.add(new Call(symbol, library, pins.stream().map(pin -> new Pin(subcircuit.formals().get(pin.order() - 1),
                            pin.order(), pin.position())).toList(), subcircuit));
                } catch (IOException | IllegalArgumentException | ArithmeticException error) {
                    issue(issues, "INVALID_HIERARCHY_CALL", symbol.name(), error.getMessage(), sourceName, symbol.line());
                }
            }
            return calls;
        }

        /** Finds the subcircuits of the library directives, and removes the directives that it resolves. */
        private Map<String, Path> subcircuitLibraries(Path path, List<Line> directives, String sourceName, List<ImportIssue> issues) {
            var libraries = new HashMap<String, Path>();
            directives.removeIf(directive -> {
                String[] fields = directive.text().split("\\s+", 2);
                if (fields.length < 2 || !Set.of(".lib", ".inc", ".include").contains(fields[0].toLowerCase(Locale.ROOT))) return false;
                try {
                    Path library = resolveLibrary(path, fields[1].replace("\"", ""));
                    SubcircuitSheet.names(decode(Files.readAllBytes(library))).forEach(name -> libraries.putIfAbsent(name, library));
                } catch (IOException | IllegalArgumentException error) {
                    issue(issues, "UNSUPPORTED_LIBRARY", fields[0], error.getMessage(), sourceName, directive.number());
                }
                return true;
            });
            return libraries;
        }

        /** Resolves a path relative to the schematic. The file must be in a source root. */
        private Path resolveLibrary(Path caller, String literal) throws IOException {
            Path cursor = caller.toRealPath().getParent();
            for (String segment : literal.strip().replaceAll("[\\\\/]+", "/").split("/")) {
                if (segment.equals("..")) cursor = cursor.getParent();
                else if (!segment.equals(".")) cursor = child(cursor, segment);
                if (cursor == null) throw new IllegalArgumentException("Missing library " + literal);
            }
            Path library = cursor.toRealPath();
            for (var root : sourceRoots) {
                if (Files.isRegularFile(library) && library.startsWith(root.toRealPath())) return library;
            }
            throw new IllegalArgumentException("Require a library file in a source root: " + literal);
        }

        /** Resolves the SpiceModel file of a stock symbol. LTspice keeps it in the folder sub, next to the folder sym. */
        private Path stockLibrary(String name) throws IOException {
            Path folder = child(stockSymbols.toRealPath().getParent(), "sub");
            Path library = folder == null || name.matches(".*[\\\\/:].*") ? null : child(folder, name);
            if (library == null || !Files.isRegularFile(library)) {
                throw new IllegalArgumentException("Require the file " + name + " in the LTspice folder lib/sub.");
            }
            return library.toRealPath();
        }

        /** Finds an entry of a folder, without regard to case. */
        private static Path child(Path folder, String name) throws IOException {
            if (!Files.isDirectory(folder)) return null;
            try (var entries = Files.list(folder)) {
                var named = entries.filter(entry -> entry.getFileName().toString().equalsIgnoreCase(name)).toList();
                if (named.size() > 1) throw new IllegalArgumentException("Ambiguous source path segment: " + name);
                return named.isEmpty() ? null : named.getFirst();
            }
        }

        private Path resolveDependency(Path caller, String literal, String extension) throws IOException {
            String normalized = literal.replace((char) 92, '/');
            String[] segments = (normalized + extension).split("/+");
            if (normalized.startsWith("/") || Arrays.stream(segments)
                    .anyMatch(segment -> segment.equals(".") || segment.equals("..") || segment.contains(":"))) {
                throw new IllegalArgumentException("Require a relative ASC symbol path: " + literal);
            }
            var matches = new java.util.LinkedHashSet<Path>();
            var roots = new ArrayList<>(sourceRoots);
            roots.add(caller.getParent());
            // The project has priority over the stock symbols.
            for (var root : java.util.stream.Stream.concat(roots.stream(), java.util.stream.Stream.of(stockSymbols)).toList()) {
                if (root.equals(stockSymbols) && !matches.isEmpty()) break;
                Path cursor = root;
                for (String segment : segments) {
                    cursor = child(cursor, segment);
                    if (cursor == null) break;
                }
                if (cursor != null && Files.isRegularFile(cursor)) matches.add(cursor.toRealPath());
            }
            if (matches.size() != 1) throw new IllegalArgumentException("Require one source match for " + literal + extension);
            return matches.getFirst();
        }

        private void appendCall(CircuitModel document, SheetImport parent, Call call, long parentId,
                                List<String> parentPath, Map<String, String> callerParameters) throws IOException {
            var path = new ArrayList<>(parentPath);
            path.add(call.symbol().name());
            String context = call.schematic() + " " + path;
            if (!active.add(call.schematic())) {
                throw new IllegalArgumentException("Recursive ASC definition at " + context
                        + " called from " + parent.model().getFilePath() + ":" + call.symbol().line());
            }
            try {
                byte[] childSource = Files.readAllBytes(call.schematic());
                var subcircuit = call.subcircuit();
                recordDependency(call.schematic(), subcircuit == null ? call.symbol().kind() + ".asc"
                        : call.schematic().getFileName().toString(), childSource);
                String definitionId = call.schematic() + (subcircuit == null ? "" : "#" + subcircuit.name());
                definitionSources.putIfAbsent(definitionId, ArtifactDigest.sha256(childSource));
                var formals = call.pins().stream().map(pin -> new CircuitHierarchy.Formal(pin.order(), pin.name(),
                        "formal:" + pin.name().toLowerCase(Locale.ROOT))).toList();
                var written = new CircuitHierarchy.Occurrence(definitionId, call.symbol().name(),
                        SpiceImporter.parameterAssignments(value(call.symbol())));
                boolean ac = document.getAcSettings() != null;
                var childContext = new SpiceImporter.ChildContext(ac, parent.gmin(), (parameters, requiredInputs) -> {
                    try {
                        var called = new CircuitHierarchy.Definition(definitionId, definitionId, formals, parameters, requiredInputs);
                        return called.bind(document.rootParameterMap(), callerParameters, withoutUnused(called, written));
                    } catch (IllegalArgumentException error) {
                        throw new IllegalArgumentException(context + " " + error.getMessage(), error);
                    }
                });
                boolean groundPort = formals.stream().anyMatch(formal -> formal.name().equalsIgnoreCase("gnd"));
                var child = convertSheet(subcircuit == null ? decode(childSource) : subcircuit.schematic(), context, call.schematic(), this, childContext, origin, groundPort);
                var definition = new CircuitHierarchy.Definition(definitionId, definitionId, formals,
                        child.parameters(), child.requiredInputs());
                var occurrence = withoutUnused(definition, written);
                for (var unused : definition.unusedOverrides(written)) {
                    document.addConversionIssue(new ImportIssue(ImportIssue.UNUSED_OVERRIDE, "LTSPICE", written.instance(),
                            "The child sheet does not read the parameter " + unused.name() + "=" + unused.expression()
                                    + ". The import ignores it.", parent.model().getFilePath() + ":" + call.symbol().line(), false));
                }
                child.model().getConversionIssues().forEach(document::addConversionIssue);
                child.primitives().forEach(placed -> placedKinds.add(placed.symbol().kind().toLowerCase(Locale.ROOT)));
                if (!child.model().getControlComponents().isEmpty() || !child.model().getResources().isEmpty()) {
                    document.addConversionIssue(new ImportIssue("UNSUPPORTED_HIERARCHY_CONTROL", "LTSPICE",
                            occurrence.instance(), "Child CONTROL components or resources are unsupported.", context, true));
                }
                var existing = definitions.putIfAbsent(definitionId, definition);
                if (existing != null && !existing.equals(definition)) {
                    throw new IllegalArgumentException("Conflicting ASC interfaces in " + context);
                }
                long id = nextIdentifier++;
                var placedPins = call.pins().stream().map(Pin::position).map(parent.grid()::position).toList();
                int minX = placedPins.stream().mapToInt(Point::x).min().orElseThrow();
                int maxX = placedPins.stream().mapToInt(Point::x).max().orElseThrow();
                int minY = placedPins.stream().mapToInt(Point::y).min().orElseThrow();
                int maxY = placedPins.stream().mapToInt(Point::y).max().orElseThrow();
                int x = minX + 1, y = minY - 1;
                var block = new ComponentData(27, occurrence.instance(), x, y, 503);
                var blockTokens = new LinkedHashMap<String, String>();
                blockTokens.put(HierarchyMetadataCodec.OCCURRENCE, HierarchyMetadataCodec.encode(occurrence));
                blockTokens.put("blockSizeX", Integer.toString(Math.max(2, maxX - minX - 1)));
                blockTokens.put("blockSizeY", Integer.toString(Math.max(2, maxY - minY + 1)));
                blockTokens.put("worksheetSizeX", Integer.toString(sheetExtent(child, 0)));
                blockTokens.put("worksheetSizeY", Integer.toString(sheetExtent(child, 1)));
                if (parentId != 0) member(blockTokens, "call:" + occurrence.instance().toLowerCase(Locale.ROOT));
                block.setSavedBlock(saved("ElementSPECIAL", id, parentId, blockTokens));
                document.getSpecialComponents().add(block);

                for (var component : child.model().getCircuitComponents()) {
                    component.getImportTokens().remove("uniqueObjectIdentifier");
                    var tokens = new LinkedHashMap<String, String>();
                    member(tokens, "component:" + component.getName().toLowerCase(Locale.ROOT));
                    component.setSavedBlock(saved("ElementLK", nextIdentifier++, id, tokens));
                    document.addCircuitComponent(component);
                }
                int wireNumber = 0;
                for (var wire : child.model().getConnections()) {
                    var tokens = new LinkedHashMap<String, String>();
                    member(tokens, "wire:" + ++wireNumber);
                    wire.setSavedBlock(saved("Verbindung", nextIdentifier++, id, tokens));
                    document.addConnection(wire);
                }
                for (int i = 0; i < formals.size(); i++) {
                    var formal = formals.get(i);
                    var flag = child.flags().stream().filter(item -> item.label().equalsIgnoreCase(portLabel(formal.name())))
                            .findFirst().orElseThrow(() -> new IllegalArgumentException(
                                    "Missing named FLAG " + formal.name() + " in " + context));
                    if (child.flags().stream().anyMatch(item -> item.point().equals(flag.point())
                            && !item.label().equalsIgnoreCase(flag.label()))) {
                        throw new IllegalArgumentException("Conflicting FLAG labels at formal " + formal.name() + " in " + context);
                    }
                    var childPin = child.grid().position(flag.point());
                    var parentPin = placedPins.get(i);
                    var terminal = new ComponentData(29, formal.name(), childPin.x(), childPin.y(), 503);
                    terminal.setTerminalXLabels(new String[]{""});
                    terminal.setTerminalYLabels(new String[]{""});
                    var tokens = new LinkedHashMap<String, String>();
                    member(tokens, formal.boundaryMemberKey());
                    tokens.put(HierarchyMetadataCodec.BOUNDARY_LOCATION,
                            HierarchyMetadataCodec.encodeBoundaryLocation(parentPin.x() - x, parentPin.y() - y));
                    tokens.put("terminalLocation", Integer.toString(parentPin.x() == minX ? 1 : parentPin.x() == maxX
                            ? 2 : parentPin.y() == minY ? 0 : 3));
                    terminal.setSavedBlock(saved("ElementLK", nextIdentifier++, id, tokens));
                    document.addCircuitComponent(terminal);
                }
                for (var nested : child.calls()) appendCall(document, child, nested, id, path, child.scope());
            } finally {
                active.remove(call.schematic());
            }
        }

        private static CircuitHierarchy.Occurrence withoutUnused(CircuitHierarchy.Definition definition,
                                                                 CircuitHierarchy.Occurrence written) {
            var used = new ArrayList<>(written.overrides());
            used.removeAll(definition.unusedOverrides(written));
            return new CircuitHierarchy.Occurrence(written.definitionId(), written.instance(), used);
        }

        private void recordDependency(Path resolved, String literal, byte[] content) throws IOException {
            String key = resolved.toString();
            for (int i = 0; i < sourceRoots.size(); i++) {
                Path root = sourceRoots.get(i).toRealPath();
                if (!resolved.startsWith(root)) continue;
                String relative = root.relativize(resolved).toString().replace((char) 92, '/');
                String spelled = literal.replace((char) 92, '/').replaceAll("/+", "/");
                if (relative.equalsIgnoreCase(spelled)) relative = literal;
                key = (sourceRoots.size() > 1 ? "source-root-" + (i + 1) + "/" : "") + relative;
                break;
            }
            Path stock = stockSymbols.toRealPath().getParent();
            if (key.equals(resolved.toString()) && resolved.startsWith(stock)) {
                key = "stock/" + stock.relativize(resolved).toString().replace((char) 92, '/');
            }
            String existing = dependencyKeys.putIfAbsent(resolved, key);
            if (existing != null) key = existing;
            String hash = ArtifactDigest.sha256(content);
            String previous = dependencies.putIfAbsent(key, hash);
            if (previous != null && !previous.equals(hash)) {
                throw new IllegalArgumentException("Conflicting source dependency " + key);
            }
        }

        private int sheetExtent(SheetImport child, int axis) {
            var points = new ArrayList<int[]>();
            child.model().getCircuitComponents().forEach(component -> points.add(component.getPosition()));
            child.model().getConnections().forEach(wire -> points.addAll(Arrays.asList(wire.getPoints())));
            child.flags().forEach(flag -> points.add(child.grid().position(flag.point()).coordinates()));
            child.calls().forEach(call -> call.pins().forEach(pin -> points.add(child.grid().position(pin.position()).coordinates())));
            return points.stream().mapToInt(point -> point[axis]).max().orElse(40) + 16;
        }

        private SavedCircuitBlock saved(String tag, long id, long parent, Map<String, String> tokens) {
            tokens.put("uniqueObjectIdentifier", Long.toString(id));
            tokens.put("parentSheetIdentifier", Long.toString(parent));
            return SavedCircuitBlock.parse(tag, tokens.entrySet().stream()
                    .map(entry -> entry.getKey() + " " + entry.getValue()).toArray(String[]::new));
        }

        private void member(Map<String, String> tokens, String key) {
            tokens.put(HierarchyMetadataCodec.MEMBER, HierarchyMetadataCodec.encode(new CircuitHierarchy.Member(key)));
        }
    }

    /** Reads the formal pins, and puts the block's default Value, Value2, SpiceLine and SpiceLine2 into defaults. */
    private static List<Pin> readPins(String source, Path path, Map<String, String> defaults) {
        var pins = new ArrayList<Pin>();
        Point point = null;
        String name = null;
        Integer order = null;
        boolean block = false;
        int lineNo = 0;
        try {
            for (String line : source.split("\\R")) {
                lineNo++;
                String[] fields = line.strip().split("\\s+", 3);
                if (fields[0].equalsIgnoreCase("SYMATTR") && fields.length == 3 && List.of("value", "value2",
                        "spiceline", "spiceline2", "spicemodel").contains(fields[1].toLowerCase(Locale.ROOT))) {
                    defaults.put(fields[1].toLowerCase(Locale.ROOT), fields[2]);
                    continue;
                }
                checkSymbolAttribute(line, path, lineNo, "X", false);
                if (fields[0].equalsIgnoreCase("SymbolType") && fields.length == 2) {
                    block = fields[1].equalsIgnoreCase("BLOCK") || fields[1].equalsIgnoreCase("CELL");
                } else if (fields[0].equalsIgnoreCase("PIN")) {
                    if (point != null) pins.add(requirePin(point, name, order));
                    point = point(line.strip().split("\\s+"), 1);
                    order = null;
                    name = null;
                } else if (fields[0].equalsIgnoreCase("PINATTR") && fields.length == 3) {
                    if (fields[1].equalsIgnoreCase("PinName")) {
                        if (name != null || point == null) throw new IllegalArgumentException("Duplicate or misplaced PinName.");
                        name = fields[2];
                    }
                    if (fields[1].equalsIgnoreCase("SpiceOrder")) {
                        if (order != null || point == null) throw new IllegalArgumentException("Duplicate or misplaced SpiceOrder.");
                        order = Integer.parseInt(fields[2]);
                    }
                }
            }
            if (point != null) pins.add(requirePin(point, name, order));
            pins.sort(Comparator.comparingInt(Pin::order));
            var names = new HashSet<String>();
            var positions = new HashSet<Point>();
            for (int i = 0; i < pins.size(); i++) {
                var pin = pins.get(i);
                if (pin.order() != i + 1 || !names.add(pin.name().toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("Require unique contiguous SpiceOrder and unique PinName.");
                }
                if (!positions.add(pin.position())) throw new IllegalArgumentException("Duplicate ASY pin position.");
            }
            if (!block || pins.isEmpty()) throw new IllegalArgumentException("Require an ASY block with formal pins.");
            return List.copyOf(pins);
        } catch (IllegalArgumentException | IndexOutOfBoundsException error) {
            throw new IllegalArgumentException(path + ":" + lineNo + " " + error.getMessage(), error);
        }
    }

    private static Pin requirePin(Point point, String name, Integer order) {
        if (name == null || order == null) throw new IllegalArgumentException("Require PinName and SpiceOrder on each pin.");
        return new Pin(name, order, point);
    }

    private static void checkSymbolAttribute(String line, Path path, int lineNumber, String prefix, boolean stock) {
        String[] fields = line.strip().split("\\s+", 3);
        if (!fields[0].equalsIgnoreCase("SYMATTR")) return;
        if (fields.length == 3 && (fields[1].equalsIgnoreCase("Description")
                || fields[1].equalsIgnoreCase("Prefix") && fields[2].equalsIgnoreCase(prefix)
                || stock && prefix.equals("A") && fields[1].equalsIgnoreCase("SpiceModel")
                || stock && fields[1].equalsIgnoreCase("Value") && fields[2].equalsIgnoreCase(switch (prefix) {
                    case "QN" -> "NPN";
                    case "QP" -> "PNP";
                    case "S" -> "SW";
                    case "T" -> "Td=50n Z0=50";
                    default -> prefix;
                }))) return;
        throw new IllegalArgumentException(path + ":" + lineNumber + " Unsupported ASY electrical attribute " + line.strip());
    }

    private static void requireLength(String[] fields, int expected) {
        if (fields.length != expected) throw new IllegalArgumentException("The schematic record has an incorrect field count.");
    }

    private static void issue(List<ImportIssue> issues, String code, String component, String message, String sourceName, int line) {
        issues.add(new ImportIssue(code, "LTSPICE", component, message, sourceName + ":" + line, true));
    }

    private static String decode(byte[] bytes) throws CharacterCodingException {
        if (bytes.length >= 2 && (bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe
                || bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff)) {
            return StandardCharsets.UTF_16.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
        int evenZeros = 0, oddZeros = 0;
        for (int i = 0; i < Math.min(32, bytes.length); i++) {
            if (bytes[i] == 0) {
                if (i % 2 == 0) evenZeros++;
                else oddZeros++;
            }
        }
        if (evenZeros >= 4 && oddZeros == 0) {
            return StandardCharsets.UTF_16BE.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
        if (oddZeros >= 4 && evenZeros == 0) {
            return StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            return Charset.forName("windows-1252").newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
    }
}
