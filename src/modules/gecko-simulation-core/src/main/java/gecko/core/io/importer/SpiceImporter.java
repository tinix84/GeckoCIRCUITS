package gecko.core.io.importer;

import gecko.core.ac.AcComponent;
import gecko.core.ac.AcInputOrigin;
import gecko.core.ac.AcDocumentSettings;
import gecko.core.ac.AcSweep;
import gecko.core.ac.InductorCoupling;
import gecko.core.ac.ParameterDefinition;
import gecko.core.circuit.circuitcomponents.CircuitTypCore;
import gecko.core.circuit.SourceType;
import gecko.core.circuit.waveform.PiecewiseLinearWaveform;
import gecko.core.io.CircuitHierarchy;
import gecko.core.io.CircuitModel;
import gecko.core.io.CircuitModel.ComponentData;
import gecko.core.io.CircuitModel.ConnectionData;
import gecko.core.io.CircuitResource;
import gecko.core.io.ImportIssue;
import gecko.core.io.SpicePorts;
import gecko.core.io.importer.ImportChoices.OptInLaw;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.TreeMap;
import java.util.function.DoubleUnaryOperator;
import java.util.regex.Pattern;

/** Imports the documented SPICE element subset and retains unsupported source evidence. */
public final class SpiceImporter {
    private final ImportChoices choices;
    private final Map<String, String> diodeLibrary;
    private final Map<String, String> bipolarLibrary;

    /** Imports without an opt-in law. */
    public SpiceImporter() {
        this(ImportChoices.NONE);
    }

    public SpiceImporter(ImportChoices choices) {
        this(choices, Map.of(), Map.of());
        choices.requireNetlist();
    }

    /** A diode or a transistor takes a model that no local card defines from its library, keyed by lower-case name. */
    SpiceImporter(ImportChoices choices, Map<String, String> diodeLibrary, Map<String, String> bipolarLibrary) {
        this.choices = choices;
        this.diodeLibrary = Map.copyOf(diodeLibrary);
        this.bipolarLibrary = Map.copyOf(bipolarLibrary);
    }

    record Line(int number, String text) { }
    /** Options that change the accuracy, the integration method or the output of LTspice. {@link #gmin} reads one of them. */
    private static final Pattern IGNORED_OPTIONS = Pattern.compile("(?i)\\.options(\\s+(logparams"
            + "|(abstol|vntol|reltol|gmin|method|plotwinsize|numdgt|meascplxfmt)\\s*=\\s*[^\\s=]+))+");
    private static final Pattern GMIN_OPTION = Pattern.compile("(?i)\\sgmin\\s*=\\s*([^\\s=]+)");
    // ponytail: braces nest at most three deep here; use a scanner like arguments() if a source nests deeper.
    private static final String BRACES = "\\{(?:[^{}]++|\\{(?:[^{}]++|\\{[^{}]*+})*+})*+}";
    private static final String PARENTHESES = BRACES.replace("\\{", "\\(").replace("{}", "()").replace("}", "\\)");
    /** A name and its value. The parentheses of an unbraced value can contain spaces, commas and comparisons. */
    private static final Pattern ASSIGNMENT = Pattern.compile("([a-zA-Z_][a-zA-Z_0-9]*)\\s*=\\s*(" + BRACES
            + "|(?:[^\\s,=(){}]|" + PARENTHESES + ")++(?![^\\s,])|[^\\s,=]+)");

    public CircuitModel convert(String source, String sourceName) {
        CircuitModel model = convert(sourceName, source.hashCode(), lines(source), new LinkedHashMap<>(), Map.of(),
                AcInputOrigin.PORTABLE_CIR, null, List.of(), Set.of()).model();
        choices.requireUse(model);
        if (model.getCircuitComponents().isEmpty() && model.getConversionIssues().isEmpty()) {
            issue(model, new Line(1, ""), "EMPTY_NETLIST", null, "The SPICE netlist has no circuit components.");
        }
        return model;
    }

    record SheetResult(CircuitModel model, List<ParameterDefinition> parameters, Map<String, String> scope,
                       List<CircuitHierarchy.RequiredInput> requiredInputs, String gmin) { }
    /** @param gmin the Gmin option of the caller. It applies to a child sheet without its own option. */
    record ChildContext(boolean ac, String gmin,
                        BiFunction<List<ParameterDefinition>, List<CircuitHierarchy.RequiredInput>,
                                Map<String, String>> bindParameters) { }

    SheetResult convert(String sourceName, int sourceId, List<Line> statements, Map<String, String> nodes,
                        Map<String, ComponentData> placements, AcInputOrigin origin, ChildContext child,
                        List<CircuitHierarchy.RequiredInput> scalarReads, Set<String> blockNets) {
        var model = new CircuitModel();
        model.setFilePath(sourceName);
        model.setFileVersion(202);
        model.setUniqueFileId(sourceId);
        model.setSimulationDuration(0.01);
        model.setTimeStep(1e-6);
        var parameters = new HashMap<String, String>();
        var orderedParameters = new ArrayList<ParameterDefinition>();
        var definitions = new HashMap<String, String>();
        List<Line> lines = rootLines(statements, model);
        boolean acRequested = lines.stream().anyMatch(line -> keyword(line.text()).equals(".ac"));
        boolean transientParsed = false;
        Line uicDirective = null;
        for (var line : lines) {
            String directive = keyword(line.text());
            if (directive.equals(".param")) {
                if (!assignments(line.text().substring(6), parameters)) {
                    issue(model, line, "MALFORMED_PARAMETER", "", "The parameter assignment is invalid.");
                }
                var assignment = ASSIGNMENT.matcher(line.text().substring(6));
                while (assignment.find()) {
                    orderedParameters.add(new ParameterDefinition(assignment.group(1), assignment.group(2)));
                }
            }
            if (directive.equals(".model")) {
                if (origin.tested() && !admitsAcModel(line.text())) issue(model, line, "UNSUPPORTED_ASC_PROFILE", directive,
                        "The selected ASC profile supports only the bounded semiconductor models.");
                String[] fields = line.text().split("\\s+", 3);
                if (fields.length == 3) {
                    String name = fields[1].toLowerCase(Locale.ROOT);
                    if (definitions.put(name, fields[2]) != null && (acRequested || child != null && child.ac())) {
                        issue(model, line, "MALFORMED_MODEL", name, "Declare each AC model once.");
                    }
                }
                else issue(model, line, "MALFORMED_MODEL", "", "The model definition is incomplete.");
            }
        }
        for (var line : lines) {
            if (keyword(line.text()).equals(".ac")) {
                try {
                    String[] args = arguments(line.text().substring(3));
                    if (model.getAcSettings() != null || args.length != 4 || !args[0].equalsIgnoreCase("dec")) {
                        throw new IllegalArgumentException("Require one .ac dec analysis with density, start, and stop.");
                    }
                    model.setAcSettings(new AcDocumentSettings(
                            new AcSweep(Integer.parseInt(args[1]), value(args[2], parameters), value(args[3], parameters)),
                            orderedParameters, line.text()));
                } catch (IllegalArgumentException error) {
                    issue(model, line, "INVALID_AC", ".ac", error.getMessage());
                }
                continue;
            }
            if (!keyword(line.text()).equals(".tran")) continue;
            if (acRequested) issue(model, line, "MULTIPLE_ANALYSES", ".tran", "Select one analysis.");
            try {
                String[] args = arguments(line.text().substring(5));
                boolean uic = args.length > 0 && args[args.length - 1].equalsIgnoreCase("uic");
                if (uic) args = Arrays.copyOf(args, args.length - 1);
                if (args.length < 2 || args.length > 5) {
                    throw new IllegalArgumentException("The transient directive requires a step and duration.");
                }
                double step = value(args[0], parameters), end = value(args[1], parameters);
                double outputStart = args.length > 2 && !args[2].equalsIgnoreCase("uic")
                        ? value(args[2], parameters) : 0;
                if (!gecko.core.simulation.SimulationTiming.validOutputStart(outputStart, end)) {
                    throw new IllegalArgumentException("Output start time must be finite and between zero and the stop time.");
                }
                if (args.length > 3 && !args[3].equalsIgnoreCase("uic")) step = value(args[3], parameters);
                if (args.length > 4 && !args[4].equalsIgnoreCase("uic")) {
                    issue(model, line, "UNSUPPORTED_TRANSIENT_OPTION", ".tran", "The trailing transient option is unsupported: " + args[4]);
                }
                if (Arrays.stream(args).anyMatch(argument -> argument.equalsIgnoreCase("uic"))
                        || uic && (child != null || acRequested || args.length > 4)) {
                    issue(model, line, "UNSUPPORTED_TRANSIENT_OPTION", ".tran", "The UIC transient option is unsupported.");
                }
                if (step == 0) step = end / 10000;
                if (step <= 0 || end <= step) throw new IllegalArgumentException("Require 0 < time step < duration.");
                model.setTimeStep(step);
                model.setSimulationDuration(end);
                model.setOutputStartTime(outputStart);
                if (uic && child == null && !acRequested && args.length <= 4
                        && Arrays.stream(args).noneMatch(argument -> argument.equalsIgnoreCase("uic"))) {
                    model.setTransientUic(true);
                    uicDirective = line;
                }
                transientParsed = true;
            } catch (IllegalArgumentException | IndexOutOfBoundsException error) {
                issue(model, line, "INVALID_TRANSIENT", "", error.getMessage());
            }
        }
        boolean ac = child == null ? model.getAcSettings() != null : child.ac();
        var requiredInputs = scalarReads.stream()
                .filter(input -> !parameters.containsKey(input.name().toLowerCase(Locale.ROOT))).toList();
        if (child != null) {
            var scope = child.bindParameters().apply(List.copyOf(orderedParameters), requiredInputs);
            parameters.clear();
            parameters.putAll(scope);
        } else if (child == null && !ac) {
            // Scalar lookup uses the last definition of each name in a non-AC document.
            var effective = new LinkedHashMap<String, ParameterDefinition>();
            for (var definition : orderedParameters) {
                effective.put(definition.name().toLowerCase(Locale.ROOT), definition);
            }
            model.setRootParameterDefinitions(List.copyOf(effective.values()));
        }
        nodes.putIfAbsent("0", "0");
        var names = new HashSet<String>();
        var behavioural = new ArrayList<ComponentData>();
        var couplings = new ArrayList<Line>();
        var sheet = new Sheet(model, nodes, parameters, definitions, origin, child, ac,
                transientParsed || child != null && !ac, gmin(lines, child == null ? "" : child.gmin()));
        for (var line : lines) {
            String text = line.text();
            String directive = keyword(text);
            if (List.of(".param", ".model", ".tran", ".ac").contains(directive)) continue;
            if (ac || child == null && transientParsed) {
                if (text.strip().equalsIgnoreCase(".options logparams")) continue;
                if (IGNORED_OPTIONS.matcher(text.strip()).matches()) {
                    model.addConversionIssue(new ImportIssue(ImportIssue.IGNORED_OPTION, "SPICE", directive,
                            "The import ignores \"" + text.strip() + "\". GeckoCIRCUITS uses its own solver and output settings."
                                    + (sheet.gmin().isEmpty() ? "" : " The diodes of this sheet use the Gmin value."),
                            model.getFilePath() + ":" + line.number(), false));
                    continue;
                }
            }
            if (List.of(".four", ".meas", ".measure", ".nodeset").contains(directive)) {
                model.addConversionIssue(new ImportIssue(ImportIssue.IGNORED_DIRECTIVE, "SPICE", directive,
                        "The import ignores \"" + text.strip() + "\". " + (directive.equals(".nodeset")
                                ? "It is a start hint. Check the operating point if the circuit has more than one."
                                : "It evaluates results and does not change the circuit."),
                        model.getFilePath() + ":" + line.number(), false));
                continue;
            }
            if (text.startsWith(".")) {
                issue(model, line, "UNSUPPORTED_DIRECTIVE", directive, "The analysis or directive is unsupported.");
                continue;
            }
            String[] fields = text.split("\\s+", 4);
            ComponentData placement = placements.get(fields[0]);
            if (placement == null && line.number() == 1 && !firstElement(fields, parameters, definitions)) continue;
            if (placement == null && Character.toUpperCase(fields[0].charAt(0)) == 'K') {
                couplings.add(line);
                continue;
            }
            int controlCount = model.getControlComponents().size();
            var resourceIds = new HashSet<>(model.getResources().keySet());
            try {
                String name = fields[0];
                if (name.contains("/") || !names.add(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("Require a unique component name without slashes.");
                String behaviour = choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && fields.length == 4 ? behaviour(name, fields[3]) : null;
                if (behaviour == null && !ac && choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && fields.length == 4) {
                    behaviour = linearSource(name, fields[3]);
                    char letter = Character.toUpperCase(name.charAt(0));
                    // A child sheet has no CONTROL blocks, so its switch is a behavioural conductance.
                    if (child != null && letter == 'S') behaviour = switchLaw(fields[1], fields[2], fields[3], sheet);
                    if (letter == 'D') behaviour = reverseDiodeLaw(fields, sheet);
                    if (placement != null && behaviour != null && (letter == 'S' || letter == 'D')) {
                        placement = retyped(placement, SpicePorts.CURRENT.type());
                    }
                }
                SpicePorts descriptor = behaviour != null && placement == null
                        ? (Character.toUpperCase(behaviour.charAt(0)) == 'I' ? SpicePorts.CURRENT : SpicePorts.VOLTAGE)
                        : placement == null ? SpicePorts.find(Character.toUpperCase(name.charAt(0)))
                        : SpicePorts.find("LK", placement.getType());
                if ((descriptor == SpicePorts.G || descriptor == SpicePorts.TLINE) && !ac) {
                    issue(model, line, "UNSUPPORTED_ELEMENT", name, "Use AC analysis for "
                            + (descriptor == SpicePorts.G ? "voltage-controlled current source " : "transmission line ") + name + ".");
                    continue;
                }
                if (descriptor == null || descriptor == SpicePorts.E && !ac
                        || descriptor == SpicePorts.BJT && (!ac || !choices.has(OptInLaw.BIPOLAR_TRANSISTORS))
                        || descriptor == SpicePorts.MOSFET && (ac || !transientParsed || !choices.has(OptInLaw.LEVEL_ONE_MOSFETS) || child != null)) {
                    issue(model, line, "UNSUPPORTED_ELEMENT", name, "Unsupported SPICE element: " + name);
                    continue;
                }
                char kind = descriptor.designator();
                if (origin.tested() && "RLCVIEGDTQ".indexOf(kind) < 0) {
                    throw new IllegalArgumentException("The selected ASC profile requires a supported linear component.");
                }
                String positive = node(nodes, fields[1]), negative = node(nodes, fields[2]);
                int type = descriptor.type();
                int index = model.getCircuitComponents().size();
                ComponentData data = placement == null
                        ? component(type, name, 8 + index % 6 * 10, 6 + index / 6 * 14, positive, negative) : placement;
                if (placement != null) initializeTerminals(data, positive, negative);
                data.getImportTokens().put("uniqueObjectIdentifier", Long.toString(10000L + index));
                var element = new Element(line, fields, descriptor, positive, negative, data);
                var conversion = behaviour != null ? behaviouralSource(sheet, element, behaviour) : switch (kind) {
                    case 'R', 'L', 'C' -> passive(sheet, element);
                    case 'V', 'I' -> independentSource(sheet, element);
                    case 'E', 'G' -> controlledSource(sheet, element);
                    case 'T' -> transmissionLine(sheet, element);
                    case 'D' -> diode(sheet, element);
                    case 'M' -> mosfet(sheet, element);
                    case 'Q' -> bipolar(sheet, element);
                    case 'S' -> switchElement(sheet, element);
                    default -> throw new IllegalArgumentException("Unsupported element.");
                };
                if (conversion == null) continue;
                AcComponent.Law law = conversion.law();
                List<String> aliases = conversion.aliases();
                if (!conversion.scalarBindings().isEmpty()) data.setScalarBindings(conversion.scalarBindings());
                data.setSourceLocation(model.getFilePath() + ":" + line.number());
                if (law != null) {
                    data.setAcComponent(new AcComponent(name, descriptor.ports().stream()
                            .map(SpicePorts.PortSpec::order).toList(), aliases, false, law));
                    if (law instanceof AcComponent.Behavioural || law instanceof AcComponent.Charge) behavioural.add(data);
                    if (placement != null) {
                        assignPorts(data, descriptor, aliases.stream().map(alias -> "").toList());
                    }
                }
                model.addCircuitComponent(data);
                if (placement == null) {
                    if (law instanceof AcComponent.Mosfet || law instanceof AcComponent.Behavioural || ac && law != null) {
                        acTerminalWires(model, data, descriptor, aliases);
                    } else {
                        terminalWires(model, data);
                    }
                }
            } catch (IllegalArgumentException | IndexOutOfBoundsException error) {
                model.getControlComponents().subList(controlCount, model.getControlComponents().size()).clear();
                model.getResources().keySet().retainAll(resourceIds);
                issue(model, line, "MALFORMED_ELEMENT", fields[0], error.getMessage());
            }
        }
        // A coupling may name an inductor that a later line introduces.
        for (var line : couplings) {
            String name = line.text().split("\\s+", 2)[0];
            try {
                if (child != null) {
                    issue(model, line, "UNSUPPORTED_ELEMENT", name, "Use the root circuit for inductor coupling " + name + ".");
                    continue;
                }
                if (name.contains("/") || !names.add(name.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("Require a unique component name without slashes.");
                }
                model.addCircuitComponent(coupling(sheet, line, name));
            } catch (IllegalArgumentException error) {
                issue(model, line, "MALFORMED_ELEMENT", name, error.getMessage());
            }
        }
        // Probes may name a node that a later line introduces, so they take the imported node labels last.
        for (var data : behavioural) {
            var owned = data.getAcComponent();
            AcComponent.Law law = owned.law() instanceof AcComponent.Behavioural source
                    ? new AcComponent.Behavioural(probeLabels(source.expression(), nodes), source.current())
                    : new AcComponent.Charge(probeLabels(((AcComponent.Charge) owned.law()).expression(), nodes));
            data.setAcComponent(new AcComponent(owned.instance(), owned.spiceOrders(), owned.aliases(), owned.mirrored(), law));
        }
        if (uicDirective != null && lines.stream().filter(line -> keyword(line.text()).equals(".tran")).count() != 1) {
            issue(model, uicDirective, "MULTIPLE_ANALYSES", ".tran", "UIC requires one transient analysis.");
        }
        if (!ac && child == null) addScope(model, nodes, blockNets);
        int circuitRows = (model.getCircuitComponents().size() + 5) / 6;
        for (int index = 0; index < model.getControlComponents().size(); index++) {
            model.getControlComponents().get(index).getPosition()[1] = 5 + circuitRows * 14 + index / 6 * 12;
        }
        return new SheetResult(model, List.copyOf(orderedParameters), Map.copyOf(parameters), requiredInputs, sheet.gmin());
    }

    /** What one element conversion reads from its sheet. */
    private record Sheet(CircuitModel model, Map<String, String> nodes, Map<String, String> parameters,
                         Map<String, String> definitions, AcInputOrigin origin, ChildContext child,
                         boolean ac, boolean transientParsed, String gmin) { }

    private static String gmin(List<Line> lines, String inherited) {
        String gmin = inherited;
        for (var line : lines) {
            if (!IGNORED_OPTIONS.matcher(line.text().strip()).matches()) continue;
            var option = GMIN_OPTION.matcher(line.text());
            while (option.find()) gmin = option.group(1);
        }
        return gmin;
    }

    /** One element statement and the component that it fills. */
    private record Element(Line line, String[] fields, SpicePorts descriptor, String positive, String negative,
                           ComponentData data) {
        String name() { return fields[0]; }
        String spec() { return fields[3]; }
        char kind() { return descriptor.designator(); }

        Conversion twoTerminal(AcComponent.Law law, Map<Integer, String> scalarBindings) {
            return new Conversion(law, List.of(positive, negative), scalarBindings);
        }

        Conversion twoTerminal(AcComponent.Law law) { return twoTerminal(law, Map.of()); }
    }

    /** The device law, or null for a native component, with the terminal aliases in port order. */
    private record Conversion(AcComponent.Law law, List<String> aliases, Map<Integer, String> scalarBindings) { }

    /** Converts R, L and C, with the charge-defined capacitor. */
    private Conversion passive(Sheet sheet, Element element) {
        AcComponent.Law law = null;
        var scalarBindings = new HashMap<Integer, String>();
        String[] args = arguments(element.spec());
        if (element.kind() == 'C' && args[0].regionMatches(true, 0, "q=", 0, 2)) {
            if (!choices.has(OptInLaw.BEHAVIOURAL_SOURCES)) throw new IllegalArgumentException("A charge-defined capacitor (Q=f(x)) is unsupported.");
            if (!sheet.ac()) throw new IllegalArgumentException("A charge-defined capacitor (Q=f(x)) requires AC analysis.");
            args = arguments(element.spec().split(";", 2)[0]);
            if (args.length > 1) throw new IllegalArgumentException("Unsupported passive component attributes.");
            element.data().setNumericParameters(new double[11]);
            // x is the capacitor's own voltage.
            return element.twoTerminal(new AcComponent.Charge(OWN_VOLTAGE.matcher(args[0].substring(2)).replaceAll(
                    java.util.regex.Matcher.quoteReplacement("V(" + element.fields()[1] + "," + element.fields()[2] + ")"))));
        }
        if (sheet.ac() && (args.length > 1 || element.kind() == 'C' && value(args[0], sheet.parameters()) < 0)) {
            law = acAttributes(element.kind(), args);
        }
        if (law != null) {
            law.validate(sheet.parameters());
            double[] values = new double[element.kind() == 'R' ? 3 : 11];
            values[0] = value(args[0], sheet.parameters());
            element.data().setNumericParameters(values);
            return element.twoTerminal(law);
        }
        double v = SpiceValue.requirePositivePassive(value(args[0], sheet.parameters()), element.name());
        double[] values = new double[element.kind() == 'R' ? 3 : element.kind() == 'L' ? 5 : 11];
        values[0] = v;
        if (!sheet.ac()) bindIfScoped(scalarBindings, 0, args[0]);
        if (sheet.ac() && element.kind() == 'L') {
            law = acInductance(element.spec(), args, sheet.origin());
        } else if (args.length > 1) {
            if (args.length > 2 || element.kind() == 'R' || !args[1].toLowerCase(Locale.ROOT).startsWith("ic=")) {
                throw new IllegalArgumentException("Unsupported passive component attributes.");
            }
            values[1] = value(args[1].substring(3), sheet.parameters());
            if (!sheet.ac()) bindIfScoped(scalarBindings, 1, args[1].substring(3));
        }
        element.data().setNumericParameters(values);
        if (sheet.ac() && (element.kind() == 'R' || element.kind() == 'C')) {
            law = args.length > 1 ? new AcComponent.Passive(args[0], args[1].substring(3)) : new AcComponent.Passive(args[0]);
        }
        return element.twoTerminal(law, scalarBindings);
    }

    /** The law of a resistor with {@code ac}, or of a capacitor with {@code Rser}, {@code Rpar} or a negative value. Null for other attributes. */
    private static AcComponent.Law acAttributes(char kind, String[] args) {
        if (kind == 'R') {
            if (args.length == 3 && args[1].equalsIgnoreCase("ac")) return new AcComponent.AcResistance(args[0], args[2]);
            return args.length == 2 && args[1].regionMatches(true, 0, "ac=", 0, 3) && args[1].length() > 3
                    ? new AcComponent.AcResistance(args[0], args[1].substring(3)) : null;
        }
        if (kind != 'C') return null;
        var values = new HashMap<String, String>();
        for (int i = 1; i < args.length; i++) {
            String[] pair = args[i].split("=", 2);
            String key = pair[0].toLowerCase(Locale.ROOT);
            if (pair.length < 2 || pair[1].isEmpty() || !Set.of("rser", "rpar").contains(key) || values.put(key, pair[1]) != null) return null;
        }
        return new AcComponent.LossyCapacitor(args[0], values.getOrDefault("rser", ""), values.getOrDefault("rpar", ""));
    }

    /** Converts K to the native coupling block (ADR-0038). */
    private static ComponentData coupling(Sheet sheet, Line line, String name) {
        String[] fields = line.text().split("\\s+", 4);
        String[] args = fields.length < 4 ? new String[0] : arguments(fields[3]);
        if (args.length != 1) throw new IllegalArgumentException("Require two inductors and one coupling coefficient.");
        var windings = new ArrayList<ComponentData>();
        for (String winding : List.of(fields[1], fields[2])) {
            windings.add(sheet.model().getCircuitComponents().stream()
                    .filter(component -> (component.getType() == SpicePorts.IND.type() || component.getType() == COUPLEABLE) && component.getName().equalsIgnoreCase(winding))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Missing coupled inductor " + winding + ", or its import failed.")));
        }
        String references = windings.get(0).getImportTokens().get("uniqueObjectIdentifier") + " "
                + windings.get(1).getImportTokens().get("uniqueObjectIdentifier");
        if (windings.get(0) == windings.get(1)) throw new IllegalArgumentException("Require two different inductors.");
        int index = sheet.model().getCircuitComponents().size();
        var data = new ComponentData(CircuitTypCore.LK_M.getTypeNumber(), name, 8 + index % 6 * 10, 6 + index / 6 * 14, 503);
        double[] values = new double[7];
        values[0] = InductorCoupling.requireCoefficient(value(args[0], sheet.parameters()), name);
        data.setNumericParameters(values);
        var bindings = new HashMap<Integer, String>();
        bindIfScoped(bindings, 0, args[0]);
        if (!bindings.isEmpty()) data.setScalarBindings(bindings);
        data.setTerminalXLabels(new String[0]);
        data.setTerminalYLabels(new String[0]);
        data.setParameterStrings(new String[]{windings.get(0).getName(), windings.get(1).getName()});
        data.getImportTokens().put("uniqueObjectIdentifier", Long.toString(10000L + index));
        data.getImportTokens().put(InductorCoupling.REFERENCES, references);
        data.setSourceLocation(sheet.model().getFilePath() + ":" + line.number());
        if (!sheet.ac()) windings.forEach(winding -> coupleable(sheet.model(), winding));
        else for (var winding : windings) {
            var owned = winding.getAcComponent();
            var law = (AcComponent.Inductance) owned.law();
            // LTspice gives a coupled inductor without Rser no default series resistance.
            if (law.resistance() instanceof AcComponent.ImportedDefault) {
                winding.setAcComponent(new AcComponent(owned.instance(), owned.spiceOrders(), owned.aliases(), owned.mirrored(),
                        new AcComponent.Inductance(law.expression(), new AcComponent.ExplicitResistance("0"), law.origin())));
            }
        }
        return data;
    }

    private static final int COUPLEABLE = CircuitTypCore.LK_LKOP2.getTypeNumber();

    /** Replaces a transient inductor with the native inductor that has its own current row, which a coupling needs. */
    private static void coupleable(CircuitModel model, ComponentData winding) {
        if (winding.getType() == COUPLEABLE) return;
        var data = retyped(winding, COUPLEABLE);
        model.getCircuitComponents().set(model.getCircuitComponents().indexOf(winding), data);
    }

    /** Copies a component that has two terminals to another type with the same terminals. */
    private static ComponentData retyped(ComponentData source, int type) {
        int[] position = source.getPosition();
        var data = new ComponentData(type, source.getName(), position[0], position[1], source.getOrientation());
        data.setNumericParameters(source.getNumericParameters());
        data.setParameterStrings(source.getParameterStrings());
        data.setTerminalXLabels(source.getTerminalXLabels());
        data.setTerminalYLabels(source.getTerminalYLabels());
        data.setScalarBindings(source.getScalarBindings());
        data.getImportTokens().putAll(source.getImportTokens());
        data.setSourceLocation(source.getSourceLocation());
        return data;
    }

    /** Converts V and I. Returns null for a waveform source that a child sheet cannot hold. */
    private Conversion independentSource(Sheet sheet, Element element) {
        AcComponent.Law law = null;
        var scalarBindings = new HashMap<Integer, String>();
        if (sheet.ac()) {
            var voltage = acVoltage(element.spec());
            source(element.data(), voltage.dc(), sheet.model(), sheet.parameters());
            if (element.kind() == 'I' && !voltage.waveform().isEmpty()) {
                throw new IllegalArgumentException("Unsupported transient AC current source waveform.");
            }
            law = element.kind() == 'V' ? voltage : new AcComponent.Current(voltage.dc(),
                    voltage.magnitude(), voltage.phaseDegrees());
        } else {
            String spec = withoutAc(element.spec());
            String waveform = spec.toUpperCase(Locale.ROOT);
            boolean periodic = waveform.startsWith("PULSE") || waveform.startsWith("SIN");
            if (sheet.child() != null && !choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && (periodic || piecewiseLinear(spec))) {
                issue(sheet.model(), element.line(), "UNSUPPORTED_HIERARCHY_CONTROL", element.name(),
                        "Child waveform CONTROL components and resources are unsupported.");
                return null;
            }
            // A CONTROL source reaches the electrical solver some steps late. A law has its value at the step itself.
            if (choices.has(OptInLaw.BEHAVIOURAL_SOURCES) && (periodic || piecewiseLinear(spec))) {
                source(element.data(), "0", sheet.model(), sheet.parameters());
                return element.twoTerminal(new AcComponent.Behavioural(waveformLaw(spec, sheet), element.kind() == 'I'));
            }
            source(element.data(), spec, sheet.model(), sheet.parameters());
            if (element.data().getNumericParameters()[0] == 401) bindIfScoped(scalarBindings, 1, dcValue(spec));
        }
        return element.twoTerminal(law, scalarBindings);
    }

    /** Removes the AC value of a source, because a transient run does not use it. A source without other values is 0. */
    private static String withoutAc(String spec) {
        var fields = new ArrayList<>(List.of(arguments(spec)));
        boolean removed = fields.removeIf(field -> field.equals("\"\""));
        for (int i = 0; i < fields.size(); i++) {
            if (!fields.get(i).equalsIgnoreCase("AC")) continue;
            fields.remove(i);
            // The magnitude and the phase are optional.
            for (int count = 0; count < 2 && i < fields.size() && !fields.get(i).equalsIgnoreCase("DC")
                    && !waveform(fields.get(i)) && !piecewiseLinear(fields.get(i)); count++) fields.remove(i);
            removed = true;
            break;
        }
        return !removed ? spec.strip() : fields.isEmpty() ? "0" : String.join(" ", fields);
    }

    /** Writes a waveform as a function of the behavioural law, which needs no CONTROL block and no table. */
    private static String waveformLaw(String spec, Sheet sheet) {
        String name = keyword(spec.replace('(', ' '));
        String[] args = arguments(unwrap(spec.substring(name.length())));
        if (name.equals("pwl")) {
            if (Arrays.stream(args).anyMatch(arg -> arg.startsWith("+"))) throw new IllegalArgumentException("Relative PWL times are unsupported.");
            for (int i = 2; i < args.length; i += 2) {
                if (value(args[i], sheet.parameters()) <= value(args[i - 2], sheet.parameters())) {
                    throw new IllegalArgumentException("Use increasing PWL times.");
                }
            }
        } else if (name.equals("pulse")) {
            if (args.length != 7) throw new IllegalArgumentException("Use seven PULSE arguments in this source.");
            for (int i = 2; i < 7; i++) {
                double time = value(args[i], sheet.parameters());
                if (time < 0 || i == 6 && time == 0) throw new IllegalArgumentException("The PULSE timing is invalid.");
                // LTspice replaces a zero edge time with a tenth of the pulse width.
                if (time == 0 && (i == 3 || i == 4)) args[i] = "(" + args[5] + ")/10";
            }
        } else {
            if (args.length < 3 || args.length > 6) throw new IllegalArgumentException("SIN requires three to six arguments.");
            int given = args.length;
            args = Arrays.copyOf(args, 6);
            Arrays.fill(args, given, 6, "0");
            for (int i = 2; i < 5; i++) {
                if (value(args[i], sheet.parameters()) < 0) throw new IllegalArgumentException("The SIN timing is invalid.");
            }
            name = "sine";
        }
        String law = name + "(" + String.join(",", args) + ")";
        SpiceValue.behaviour(law, sheet.parameters()).at(new double[0]);
        return law;
    }

    /** The law of a voltage-controlled switch: a conductance with the LTspice hysteresis. */
    private static String switchLaw(String positive, String negative, String tail, Sheet sheet) {
        String[] args = arguments(tail);
        var model = switchModel(args, sheet.parameters(), sheet.definitions());
        return "I=V(" + positive + "," + negative + ")*if(schmitt(V(" + args[0] + "," + args[1] + "),"
                + (model.threshold - model.hysteresis) + "," + (model.threshold + model.hysteresis) + "),"
                + 1 / model.on + "," + 1 / model.off + ")";
    }

    /** Converts E and G. */
    private static Conversion controlledSource(Sheet sheet, Element element) {
        AcComponent.Law law;
        String[] tail = element.spec().split("\\s+", 3);
        if (tail.length != 3) throw new IllegalArgumentException("Require two sensing nodes and a gain.");
        String sensePositive = node(sheet.nodes(), tail[0]), senseNegative = node(sheet.nodes(), tail[1]);
        var aliases = List.of(element.positive(), element.negative(), sensePositive, senseNegative);
        assignPorts(element.data(), element.descriptor(), aliases);
        String expression = tail[2].strip();
        boolean laplace = expression.matches("(?is)^laplace\\s*=.*");
        if (laplace) expression = expression.substring(expression.indexOf('=') + 1).strip();
        if (element.kind() == 'G') {
            if (laplace) throw new IllegalArgumentException("Require a scalar transconductance.");
            law = new AcComponent.Transconductance(expression);
            element.data().setNumericParameters(new double[]{value(expression, sheet.parameters())});
        } else {
            law = new AcComponent.Controlled(expression, laplace);
            element.data().setNumericParameters(new double[]{0});
        }
        return new Conversion(law, aliases, Map.of());
    }

    /** Converts T, the lossless line with Z0 and Td (ADR-0042). */
    private static Conversion transmissionLine(Sheet sheet, Element element) {
        String[] tail = element.spec().split("\\s+", 3);
        var args = new HashMap<String, String>();
        if (tail.length != 3 || !assignments(tail[2], args) || !args.keySet().equals(Set.of("z0", "td"))) {
            throw new IllegalArgumentException("Require four nodes, Z0 and Td for a transmission line.");
        }
        var aliases = List.of(element.positive(), element.negative(), node(sheet.nodes(), tail[0]), node(sheet.nodes(), tail[1]));
        assignPorts(element.data(), element.descriptor(), aliases);
        var law = new AcComponent.TransmissionLine(args.get("z0"), args.get("td"));
        law.validate(sheet.parameters());
        return new Conversion(law, aliases, Map.of());
    }

    /** Converts D with the exponential, ideal or native piecewise-linear law. */
    private Conversion diode(Sheet sheet, Element element) {
        AcComponent.Law law = null;
        element.data().setNumericParameters(AcComponent.openDeviceParameters());
        String modelName = element.spec().strip();
        String definition = sheet.definitions().get(modelName.toLowerCase(Locale.ROOT));
        if (definition == null && (sheet.ac() || sheet.transientParsed()) && choices.has(OptInLaw.EXPONENTIAL_DIODES)) {
            // LTspice netlists the stock default as `.model D D`; other names come from its library.
            definition = modelName.equalsIgnoreCase("d") ? "D" : diodeLibrary.get(modelName.toLowerCase(Locale.ROOT));
        }
        if ((sheet.ac() || sheet.transientParsed()) && choices.has(OptInLaw.EXPONENTIAL_DIODES) && !isIdealDiodeModel(".model " + modelName + " " + definition)) {
            if (sheet.origin().tested() && !sheet.ac()) {
                throw new IllegalArgumentException("Use the exponential diode with unselected SPICE import.");
            }
            var diode = exponentialDiode(modelName, definition, sheet.ac()).withGmin(sheet.gmin());
            law = sheet.ac() ? diode : diode.forTransient();
            if (!sheet.ac() && assignmentsOf(definition).containsKey("vp")) {
                sheet.model().addConversionIssue(new ImportIssue(ImportIssue.IGNORED_MODEL_PARAMETER, "SPICE", element.name(),
                        "The import ignores the soft recovery parameter Vp of the model " + modelName + ". The diode recovers abruptly.",
                        sheet.model().getFilePath() + ":" + element.line().number(), false));
            }
        } else if (sheet.ac()) {
            var diode = idealDiode(modelName, idealDiodeExpressions(definition), sheet);
            var evaluated = diode.evaluate(sheet.parameters());
            element.data().getNumericParameters()[1] = evaluated.forwardVoltage();
            element.data().getNumericParameters()[2] = evaluated.onResistance();
            element.data().getNumericParameters()[3] = evaluated.offResistance();
            law = diode;
        } else if (definition == null || !modelType(definition).equals("d")) {
            issue(sheet.model(), element.line(), "DIODE_MODEL_APPROXIMATION", element.name(), "The diode uses the native ideal piecewise-linear model.");
        } else {
            var args = new HashMap<String, String>();
            if (isIdealDiodeModel(".model " + modelName + " " + definition)) args.putAll(idealDiodeExpressions(definition));
            else if (!assignments(modelArguments(definition), args)) throw new IllegalArgumentException("The diode model parameters are invalid.");
            // The on-resistance that AcComponent.IdealDiode uses for a card without Ron.
            if (!args.isEmpty()) element.data().getNumericParameters()[2] = 1e-3;
            if (args.containsKey("ron")) element.data().getNumericParameters()[2] = value(args.get("ron"), sheet.parameters());
            if (args.containsKey("roff")) element.data().getNumericParameters()[3] = value(args.get("roff"), sheet.parameters());
            if (args.containsKey("vfwd")) element.data().getNumericParameters()[1] = value(args.get("vfwd"), sheet.parameters());
            if (args.isEmpty() || args.keySet().stream().anyMatch(k -> !List.of("ron", "roff", "vfwd").contains(k))) {
                issue(sheet.model(), element.line(), "DIODE_MODEL_APPROXIMATION", element.name(), "The diode model uses unsupported exponential behavior.");
            }
        }
        return element.twoTerminal(law);
    }

    /** Converts M with the Level 1 law. */
    private static Conversion mosfet(Sheet sheet, Element element) {
        var args = arguments(element.spec());
        if (args.length < 4 || !args[0].equalsIgnoreCase(args[1])) {
            throw new IllegalArgumentException("Require an explicit source-tied MOSFET bulk and W and L.");
        }
        String modelName = args[2];
        String definition = sheet.definitions().get(modelName.toLowerCase(Locale.ROOT));
        if (definition == null || !List.of("nmos", "pmos").contains(modelType(definition))) {
            throw new IllegalArgumentException("Require a local NMOS or PMOS Level 1 model.");
        }
        var dimensions = CircuitHierarchy.parameters(parameterAssignments(
                String.join(" ", Arrays.copyOfRange(args, 3, args.length))));
        if (!dimensions.keySet().equals(java.util.Set.of("w", "l"))) {
            throw new IllegalArgumentException("Require MOSFET instance dimensions W and L.");
        }
        var transistor = new AcComponent.Mosfet(modelName, modelType(definition).equals("pmos"),
                dimensions.get("w"), dimensions.get("l"),
                CircuitHierarchy.parameters(parameterAssignments(modelArguments(definition))));
        transistor.evaluate(sheet.parameters());
        var aliases = List.of(element.positive(), element.negative(), node(sheet.nodes(), args[0]));
        assignPorts(element.data(), element.descriptor(), aliases);
        element.data().setNumericParameters(AcComponent.openDeviceParameters());
        return new Conversion(transistor, aliases, Map.of());
    }

    /** Converts Q with the Gummel-Poon law. */
    private Conversion bipolar(Sheet sheet, Element element) {
        var args = arguments(element.spec());
        if (args.length < 2 || args.length > 4) {
            throw new IllegalArgumentException("Require an emitter node, local model, and optional area.");
        }
        String emitter = node(sheet.nodes(), args[0]);
        int modelIndex = args.length > 2 && args[1].equals("0") ? 2 : 1;
        if (args.length > modelIndex + 2) {
            throw new IllegalArgumentException("Use an implicit or grounded bipolar substrate.");
        }
        String modelName = args[modelIndex];
        String definition = sheet.definitions().get(modelName.toLowerCase(Locale.ROOT));
        if (definition == null) {
            // LTspice writes the stock default as `.model NPN NPN`. Other names come from its library.
            definition = List.of("npn", "pnp").contains(modelName.toLowerCase(Locale.ROOT)) ? modelName
                    : bipolarLibrary.get(modelName.toLowerCase(Locale.ROOT));
        }
        if (definition == null || !List.of("npn", "pnp").contains(modelType(definition))) {
            throw new IllegalArgumentException("Require a local NPN or PNP model.");
        }
        String area = args.length > modelIndex + 1 ? args[modelIndex + 1] : "1";
        if (area.toLowerCase(Locale.ROOT).startsWith("area=")) area = area.substring(5);
        var transistor = new AcComponent.Bipolar(modelName, modelType(definition).equals("pnp"), area,
                CircuitHierarchy.parameters(parameterAssignments(modelArguments(definition))));
        transistor.validate(sheet.parameters());
        var aliases = List.of(element.positive(), element.negative(), emitter);
        assignPorts(element.data(), element.descriptor(), aliases);
        element.data().setNumericParameters(new double[18]);
        return new Conversion(transistor, aliases, Map.of());
    }

    /** Converts S to the native switch and its CONTROL blocks. */
    private static Conversion switchElement(Sheet sheet, Element element) {
        voltageSwitch(element.data(), element.spec(), sheet.model(), sheet.parameters(), sheet.definitions(), sheet.nodes());
        return element.twoTerminal(null);
    }

    /** Converts a source with a V= or I= expression. */
    private static Conversion behaviouralSource(Sheet sheet, Element element, String behaviour) {
        source(element.data(), "0", sheet.model(), sheet.parameters());
        String expression = behaviour.substring(behaviour.indexOf('=') + 1).strip();
        return element.twoTerminal(new AcComponent.Behavioural(expression, element.kind() == 'I'));
    }

    private static AcComponent.Inductance acInductance(String value, String[] args, AcInputOrigin origin) {
        if (origin.tested() && args.length == 1) {
            return new AcComponent.Inductance(args[0], new AcComponent.ImportedDefault(), origin);
        }
        String attributes = value.strip().substring(args[0].length()).strip();
        var match = Pattern.compile("(?is)^rser\\s*=\\s*(.+)$").matcher(attributes);
        if (!match.matches() || arguments(match.group(1)).length != 1 || match.group(1).contains("=")) {
            throw new IllegalArgumentException("Require one explicit Rser expression and no other inductor attributes.");
        }
        return new AcComponent.Inductance(args[0], new AcComponent.ExplicitResistance(match.group(1)), origin);
    }

    private static void assignPorts(ComponentData component, SpicePorts descriptor, List<String> labels) {
        String[] inputs = new String[(int) descriptor.nativePorts().stream()
                .filter(port -> port.side() == gecko.core.io.CircuitTopology.Side.INPUT).count()];
        String[] outputs = new String[descriptor.nativePorts().size() - inputs.length];
        for (var port : descriptor.nativePorts()) {
            var target = port.side() == gecko.core.io.CircuitTopology.Side.INPUT ? inputs : outputs;
            target[port.port()] = labels.get(port.order() - 1);
        }
        component.setTerminalXLabels(inputs);
        component.setTerminalYLabels(outputs);
    }

    private static void acTerminalWires(CircuitModel model, ComponentData component, SpicePorts descriptor, List<String> labels) {
        for (var port : descriptor.nativePorts()) {
            var offset = port.nativeOffset(component.getOrientation(), false);
            int x = component.getPosition()[0] + offset.x(), y = component.getPosition()[1] + offset.y();
            int dx = Integer.signum(offset.x()), dy = dx == 0 ? Integer.signum(offset.y()) : 0;
            model.addConnection(new ConnectionData("LK", new int[][]{{x, y}, {x + dx, y + dy}}, labels.get(port.order() - 1)));
        }
    }

    private static AcComponent.Voltage acVoltage(String spec) {
        String[] fields = arguments(spec);
        if (Arrays.stream(fields).anyMatch(SpiceImporter::piecewiseLinear)) {
            throw new IllegalArgumentException("PWL sources are unsupported in AC analysis.");
        }
        String dc = null, waveform = "", magnitude = null, phase = "0";
        for (int i = 0; i < fields.length; i++) {
            String field = fields[i];
            if (field.equals("\"\"")) continue;
            if (field.equalsIgnoreCase("AC")) {
                if (magnitude != null) throw new IllegalArgumentException("Use one AC source specification.");
                if (++i >= fields.length) throw new IllegalArgumentException("Require an AC magnitude.");
                magnitude = fields[i];
                if (i + 1 < fields.length && !fields[i + 1].equalsIgnoreCase("DC")
                        && !waveform(fields[i + 1])) phase = fields[++i];
            } else if (field.equalsIgnoreCase("DC")) {
                if (dc != null) throw new IllegalArgumentException("Use one DC source specification.");
                if (++i >= fields.length) throw new IllegalArgumentException("Require a DC value.");
                dc = fields[i];
            } else if (waveform(field)) {
                if (!waveform.isEmpty()) throw new IllegalArgumentException("Use one transient source waveform.");
                if (!field.contains("(") && i + 1 < fields.length && fields[i + 1].startsWith("(")) field += fields[++i];
                waveform = field;
            } else {
                if (dc != null) throw new IllegalArgumentException("Use one DC source value.");
                dc = field;
            }
        }
        return new AcComponent.Voltage(dc == null ? "0" : dc, waveform, magnitude == null ? "0" : magnitude, phase);
    }

    static List<ParameterDefinition> parameterAssignments(String text) {
        var assignments = new ArrayList<ParameterDefinition>();
        var matcher = ASSIGNMENT.matcher(text);
        int offset = 0;
        while (matcher.find()) {
            if (!text.substring(offset, matcher.start()).isBlank()) {
                throw new IllegalArgumentException("Require scalar parameter assignments.");
            }
            assignments.add(new ParameterDefinition(matcher.group(1), matcher.group(2)));
            offset = matcher.end();
        }
        if (!text.substring(offset).isBlank()) throw new IllegalArgumentException("Require scalar parameter assignments.");
        return List.copyOf(assignments);
    }

    private static boolean waveform(String token) {
        return token.matches("(?is)^(pulse|sine?)(\\(.*)?");
    }

    private static boolean piecewiseLinear(String token) {
        return token.matches("(?is)^pwl(?=$|[\\s(]).*");
    }

    /** @param blockNets labels of the nets on block pins. A block pin is not a terminal of a component. */
    static void addScope(CircuitModel model, Map<String, String> nodes, Set<String> blockNets) {
        var used = new HashSet<String>(blockNets);
        for (var data : model.getCircuitComponents()) {
            used.addAll(List.of(data.getTerminalXLabels()));
            used.addAll(List.of(data.getTerminalYLabels()));
            if (data.getAcComponent() != null) used.addAll(data.getAcComponent().aliases());
        }
        var signals = new ArrayList<String>();
        for (var entry : nodes.entrySet()) {
            if (entry.getValue().equals("0") || !used.contains(entry.getValue())) continue;
            var probe = control(model, 1, "VOLT." + entry.getValue(), new double[]{0}, new String[0]);
            probe.setParameterStrings(new String[]{entry.getValue(), "0", "0"});
            probe.setTerminalYLabels(new String[]{"V_" + entry.getValue()});
            signals.add(probe.getTerminalYLabels()[0]);
        }
        for (int start = 0; start < signals.size(); start += 8) {
            var ports = signals.subList(start, Math.min(start + 8, signals.size()));
            String name = start == 0 ? "SCOPE.IMPORT" : "SCOPE.IMPORT." + (1 + start / 8);
            var scope = control(model, 5, name, new double[0], ports.toArray(String[]::new));
            scope.setTerminalYLabels(new String[0]);
            scope.getImportTokens().put("tn", Integer.toString(ports.size()));
        }
    }

    static ComponentData component(int type, String name, int x, int y, String positive, String negative) {
        var data = new ComponentData(type, name, x, y, 503);
        initializeTerminals(data, positive, negative);
        return data;
    }

    private static void initializeTerminals(ComponentData data, String positive, String negative) {
        data.setTerminalXLabels(new String[]{positive});
        data.setTerminalYLabels(new String[]{negative});
        data.setParameterStrings(new String[]{"", "", "0"});
    }

    static void terminalWires(CircuitModel model, ComponentData data) {
        int x = data.getPosition()[0], y = data.getPosition()[1];
        model.addConnection(new ConnectionData("LK", new int[][]{{x, y - 2}, {x - 2, y - 2}}, data.getTerminalXLabels()[0]));
        model.addConnection(new ConnectionData("LK", new int[][]{{x, y + 2}, {x + 2, y + 2}}, data.getTerminalYLabels()[0]));
    }

    static void source(ComponentData data, String spec, CircuitModel model, Map<String, String> parameters) {
        String upper = spec.toUpperCase(Locale.ROOT).trim();
        double[] saved = new double[21];
        saved[0] = 401;
        if (piecewiseLinear(spec.strip())) {
            var waveform = piecewiseLinearSamples(spec.strip().substring(3), parameters);
            long resourceId = 300000L + model.getResources().size();
            long ownerId = Long.parseLong(data.getImportTokens().get("uniqueObjectIdentifier"));
            String filename = "pwl-" + resourceId + ".bin";
            data.setParameter("uniqueObjectIdentifier", ownerId);
            data.getImportTokens().put(PiecewiseLinearWaveform.RESOURCE_ID_TOKEN, Long.toString(resourceId));
            model.getResources().put(resourceId,
                    new CircuitResource(resourceId, filename, filename, waveform.toBytes(), List.of(ownerId)));
            saved[0] = SourceType.PWL;
        } else if (upper.startsWith("PULSE")) {
            double[] args = Arrays.stream(arguments(unwrap(spec.substring(5)))).mapToDouble(s -> value(s, parameters)).toArray();
            if (args.length < 2 || args.length > 7) throw new IllegalArgumentException("PULSE requires two to seven arguments.");
            double low = args[0], high = args[1], delay = args.length > 2 ? args[2] : 0;
            double rise = args.length > 3 && args[3] != 0 ? args[3] : model.getTimeStep();
            double fall = args.length > 4 && args[4] != 0 ? args[4] : model.getTimeStep();
            double width = args.length > 5 ? args[5] : model.getSimulationDuration();
            double period = args.length > 6 ? args[6] : model.getSimulationDuration() + delay + rise + width + fall;
            if (delay < 0 || rise <= 0 || fall <= 0 || width < 0 || period <= 0)
                throw new IllegalArgumentException("The PULSE timing is invalid.");
            // LTspice extends a period that is shorter than the pulse.
            period = Math.max(period, rise + width + fall);
            var samples = new TreeMap<Double, Double>();
            samples.put(0.0, low);
            double cycles = Math.ceil(model.getSimulationDuration() / period) + 1;
            if (cycles > 1000000) throw new IllegalArgumentException("The PULSE table exceeds one million cycles.");
            for (int i = 0; i < cycles; i++) {
                double start = delay + i * period;
                samples.put(start, low); samples.put(start + rise, high);
                samples.put(start + rise + width, high); samples.put(start + rise + width + fall, low);
            }
            importedWaveform(model, data, samples);
            saved[0] = 400;
        } else if (upper.startsWith("SIN")) {
            int keywordLength = upper.startsWith("SINE") ? 4 : 3;
            double[] args = Arrays.stream(arguments(unwrap(spec.substring(keywordLength)))).mapToDouble(s -> value(s, parameters)).toArray();
            if (args.length < 3 || args.length > 6) throw new IllegalArgumentException("SIN requires three to six arguments.");
            double delay = args.length > 3 ? args[3] : 0, damping = args.length > 4 ? args[4] : 0;
            double phase = args.length > 5 ? args[5] * Math.PI / 180 : 0;
            if (args[2] < 0 || delay < 0 || damping < 0) throw new IllegalArgumentException("The SIN timing is invalid.");
            importedWaveform(model, data, sampleWaveform(model, time -> {
                double elapsed = Math.max(0, time - delay);
                return args[0] + args[1] * Math.exp(-damping * elapsed) * Math.sin(2 * Math.PI * args[2] * elapsed + phase);
            }));
            saved[0] = 400;
        } else {
            saved[1] = value(dcValue(spec), parameters);
        }
        sourceSettings(data, saved);
    }

    private static String dcValue(String spec) {
        return keyword(spec).equals("dc") ? spec.substring(2).trim() : spec.trim();
    }

    private static void bindIfScoped(Map<Integer, String> bindings, int slot, String expression) {
        try {
            SpiceValue.evaluate(expression, Map.of());
        } catch (IllegalArgumentException error) {
            // The expression has already evaluated in the occurrence scope.
            bindings.put(slot, expression);
        }
    }

    private static PiecewiseLinearWaveform piecewiseLinearSamples(String spec, Map<String, String> parameters) {
        String points = spec.strip();
        if (!points.startsWith("(") || !points.endsWith(")")) {
            throw new IllegalArgumentException("Use one parenthesized PWL list of absolute time and value pairs.");
        }
        String[] args = arguments(unwrap(points));
        if (args.length < 2 || args.length % 2 != 0 || args.length / 2 > PiecewiseLinearWaveform.MAX_POINTS) {
            throw new IllegalArgumentException("Use one to two million PWL time and value pairs.");
        }
        double[] times = new double[args.length / 2];
        double[] values = new double[times.length];
        for (int i = 0; i < args.length; i += 2) {
            if (args[i].startsWith("+")) {
                throw new IllegalArgumentException("Relative PWL times are unsupported.");
            }
            times[i / 2] = value(args[i], parameters);
            values[i / 2] = value(args[i + 1], parameters);
        }
        return new PiecewiseLinearWaveform(times, values);
    }

    static void controlledSource(ComponentData data, String signal) {
        double[] saved = new double[21];
        saved[0] = 400;
        sourceSettings(data, saved);
        data.setParameterStrings(new String[]{signal, "", "0"});
    }

    private static void sourceSettings(ComponentData data, double[] saved) {
        data.setNumericParameters(saved);
        data.getImportTokens().put("sourceType", Integer.toString((int) saved[0]));
        data.getImportTokens().put("amplitude", "0.0");
        data.getImportTokens().put("phaseDegrees", "0.0");
    }

    private static final int MAX_SAMPLES = 2_000_000;

    private static double steps(CircuitModel model) {
        return Math.ceil(model.getSimulationDuration() / model.getTimeStep()) + 2;
    }

    static TreeMap<Double, Double> sampleWaveform(CircuitModel model, DoubleUnaryOperator valueAt) {
        var samples = new TreeMap<Double, Double>();
        double steps = steps(model);
        if (steps > MAX_SAMPLES) throw new IllegalArgumentException("The waveform table exceeds two million samples.");
        for (int i = 0; i < steps; i++) {
            double time = i * model.getTimeStep();
            samples.put(time, valueAt.applyAsDouble(time));
        }
        return samples;
    }

    private static void importedWaveform(CircuitModel model, ComponentData target, TreeMap<Double, Double> samples) {
        var signal = new ComponentData(4, "SIGNAL." + target.getName(),
                8 + model.getControlComponents().size() % 6 * 10, 0, 503);
        addWaveform(model, signal, samples);
        target.setParameterStrings(new String[]{signal.getTerminalYLabels()[0], "", "0"});
    }

    static void addWaveform(CircuitModel model, ComponentData signal, TreeMap<Double, Double> samples) {
        if (samples.entrySet().stream().anyMatch(point -> !Double.isFinite(point.getKey()) || !Double.isFinite(point.getValue()))) {
            throw new IllegalArgumentException("The source waveform contains a nonfinite time or value.");
        }
        var text = new StringBuilder();
        samples.forEach((time, value) -> text.append(time).append(' ').append(value).append('\n'));
        addControl(model, signal, new double[]{406, 0, 0, 0, 0, 0.5, 0, 0}, new String[0]);
        long id = 200000L + model.getControlComponents().size();
        long resource = 300000L + model.getResources().size();
        String filename = "waveform-" + resource + ".txt";
        signal.getImportTokens().put("uniqueObjectIdentifier", Long.toString(id));
        signal.getImportTokens().put("externalDataFileHashValue", Long.toString(resource));
        signal.getImportTokens().put("datnamXY", filename);
        signal.getImportTokens().put("version170", "1");
        model.getResources().put(resource, new CircuitResource(resource, filename, filename,
                text.toString().getBytes(StandardCharsets.UTF_8), List.of(id)));
    }

    /** The law of an ideal diode with reverse conduction. Null for another diode, which has a native component or its own law. */
    private static String reverseDiodeLaw(String[] fields, Sheet sheet) {
        String name = fields[3].strip(), definition = sheet.definitions().get(name.toLowerCase(Locale.ROOT));
        if (definition == null || !isIdealDiodeModel(".model " + name + " " + definition)) return null;
        var expressions = idealDiodeExpressions(definition);
        if (!expressions.containsKey("vrev")) return null;
        var diode = idealDiode(name, expressions, sheet).evaluate(sheet.parameters());
        String voltage = "V(" + fields[1] + "," + fields[2] + ")";
        double off = 1 / diode.offResistance();
        return "I=" + voltage + "*" + off + segment(voltage + "-(" + diode.forwardVoltage() + ")", 1 / diode.onResistance() - off)
                + "-" + segment("-(" + voltage + ")-(" + diode.reverseVoltage() + ")", 1 / diode.reverseResistance() - off).substring(1);
    }

    /** A current that is zero below the start of a conduction segment. */
    private static String segment(String excess, double conductance) {
        return "+if(" + excess + ">0,(" + excess + ")*" + conductance + ",0)";
    }

    private static AcComponent.IdealDiode idealDiode(String name, Map<String, String> expressions, Sheet sheet) {
        String gmin = sheet.gmin().isEmpty() ? sheet.ac() ? "" : "1e-12" : sheet.gmin();
        return new AcComponent.IdealDiode(name, expressions.getOrDefault("vfwd", "0"), expressions.getOrDefault("ron", ""),
                expressions.getOrDefault("roff", gmin.isEmpty() ? "" : "1/(" + gmin + ")"),
                expressions.getOrDefault("vrev", ""), expressions.getOrDefault("rrev", ""), sheet.origin());
    }

    private record SwitchModel(double on, double off, double threshold, double hysteresis) { }

    private static SwitchModel switchModel(String[] args, Map<String, String> parameters, Map<String, String> definitions) {
        if (args.length != 3) throw new IllegalArgumentException("A voltage-controlled switch requires two control nodes and one model.");
        String definition = definitions.get(args[2].toLowerCase(Locale.ROOT));
        if (definition == null || !modelType(definition).equals("sw")) throw new IllegalArgumentException("The switch model is missing.");
        var values = new HashMap<String, String>();
        if (!assignments(modelArguments(definition), values)) throw new IllegalArgumentException("The switch model parameters are invalid.");
        if (values.keySet().stream().anyMatch(k -> !List.of("ron", "roff", "vt", "vh").contains(k))) throw new IllegalArgumentException("The switch model contains unsupported parameters.");
        double ron = value(values.getOrDefault("ron", "1"), parameters), roff = value(values.getOrDefault("roff", "1e12"), parameters);
        double threshold = value(values.getOrDefault("vt", "0"), parameters), hysteresis = value(values.getOrDefault("vh", "0"), parameters);
        if (ron <= 0 || roff <= 0 || hysteresis < 0) throw new IllegalArgumentException("The switch parameters are invalid.");
        return new SwitchModel(ron, roff, threshold, hysteresis);
    }

    private static void voltageSwitch(ComponentData data, String tail, CircuitModel model,
            Map<String, String> parameters, Map<String, String> definitions, Map<String, String> nodes) {
        String[] args = arguments(tail);
        var values = switchModel(args, parameters, definitions);
        double ron = values.on, roff = values.off, threshold = values.threshold, hysteresis = values.hysteresis;
        data.setNumericParameters(new double[]{roff, ron, roff, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});
        var probe = control(model, 1, "VOLT." + data.getName(), new double[]{0}, new String[0]);
        probe.setParameterStrings(new String[]{node(nodes, args[0]), node(nodes, args[1]), "0"});
        var constant = control(model, 3, "THRESHOLD." + data.getName(), new double[]{threshold}, new String[0]);
        var difference = control(model, 13, "ERROR." + data.getName(), new double[0],
                new String[]{probe.getTerminalYLabels()[0], constant.getTerminalYLabels()[0]});
        ComponentData comparator;
        if (hysteresis > 0) comparator = control(model, 11, "COMPARE." + data.getName(), new double[]{hysteresis, 0}, difference.getTerminalYLabels());
        else {
            var zero = control(model, 3, "ZERO." + data.getName(), new double[]{0}, new String[0]);
            comparator = control(model, 46, "COMPARE." + data.getName(), new double[0],
                    new String[]{difference.getTerminalYLabels()[0], zero.getTerminalYLabels()[0]});
        }
        var gate = control(model, 6, "GATE." + data.getName(), new double[]{1}, comparator.getTerminalYLabels());
        gate.setTerminalYLabels(new String[0]);
        gate.setParameterStrings(new String[]{data.getName(), "", "0"});
        data.setParameterStrings(new String[]{gate.getName(), "", "0"});
    }

    static ComponentData control(CircuitModel model, int type, String name, double[] parameters, String[] inputs) {
        int index = model.getControlComponents().size();
        var data = new ComponentData(type, name, 8 + index % 6 * 10, 0, 503);
        addControl(model, data, parameters, inputs);
        return data;
    }

    static void addControl(CircuitModel model, ComponentData data, double[] parameters, String[] inputs) {
        int index = model.getControlComponents().size();
        data.setNumericParameters(parameters);
        data.setTerminalXLabels(inputs);
        data.setTerminalYLabels(new String[]{"control_" + index});
        data.setParameterStrings(new String[]{"", "", "0"});
        model.addControlComponent(data);
    }

    private static boolean firstElement(String[] fields, Map<String, String> parameters, Map<String, String> definitions) {
        if (fields[0].matches("(?i)[a-z][\\w.$:-]*[0-9][\\w.$:-]*")) return true;
        if (fields.length < 4) return false;
        char kind = Character.toUpperCase(fields[0].charAt(0));
        String tail = fields[3].toLowerCase(Locale.ROOT);
        return switch (kind) {
            case 'R', 'L', 'C', 'V', 'I' -> tail.matches("(?s)^(?:[+\\-0-9.{(]|dc\\s|pulse\\s*\\(|sine?\\s*\\().*")
                    || (kind == 'V' || kind == 'I') && piecewiseLinear(tail) || parameters.containsKey(tail);
            case 'D' -> definitions.containsKey(tail);
            case 'S' -> {
                String[] args = tail.trim().split("\\s+");
                yield args.length == 3 && definitions.containsKey(args[2]);
            }
            default -> false;
        };
    }

    private static List<Line> rootLines(List<Line> lines, CircuitModel model) {
        var root = new ArrayList<Line>();
        int depth = 0;
        for (var line : lines) {
            String token = keyword(line.text());
            if (token.equals(".end")) break;
            if (token.equals(".subckt")) {
                if (depth == 0) issue(model, line, "UNSUPPORTED_DIRECTIVE", token, "Subcircuit definitions are unsupported.");
                depth++;
            } else if (token.equals(".ends") && depth > 0) depth--;
            else if (depth == 0) root.add(line);
        }
        return root;
    }

    private static String keyword(String text) {
        return text.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
    }

    static boolean isIdealDiodeModel(String line) {
        String[] fields = line.split("\\s+", 3);
        if (fields.length != 3 || !fields[1].matches("[A-Za-z0-9_.$+-]+")) return false;
        try {
            idealDiodeExpressions(fields[2]);
            return true;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    /** An AC sheet may keep the ideal diode card, and a junction diode or transistor card when its law is selected. */
    boolean admitsAcModel(String line) {
        String[] fields = line.split("\\s+", 3);
        if (fields.length != 3) return false;
        String type = modelType(fields[2]);
        return isIdealDiodeModel(line) || choices.has(OptInLaw.EXPONENTIAL_DIODES) && type.equals("d")
                || choices.has(OptInLaw.BIPOLAR_TRANSISTORS) && List.of("npn", "pnp").contains(type);
    }

    /** Temperature coefficients have no effect at the nominal 27 °C, and the flicker terms only set the noise. Fc has its own check. */
    private static final Set<String> DIODE_PARAMETERS_WITHOUT_EFFECT = Set.of("eg", "xti", "tikf", "trs1", "trs2", "tbv1", "tbv2", "kf", "af", "fc");

    private static final Set<String> IDEAL_DIODE_PARAMETERS = Set.of("vfwd", "ron", "roff", "vrev", "rrev");
    private static final Set<String> EXPONENTIAL_DIODE_PARAMETERS = Set.of("is", "n", "rs", "tt", "cjo", "vj", "m",
            "bv", "ibv", "ikf", "isr", "nr", "nbv", "ibvl", "nbvl", "vp", "iave", "vpk", "mfg", "type");
    private static final Set<String> TRANSIENT_DIODE_PARAMETERS = Set.of("nbv", "ibvl", "nbvl", "vp");

    private static AcComponent.ExponentialDiode exponentialDiode(String name, String definition, boolean ac) {
        if (definition == null || !modelType(definition).equals("d")) {
            throw new IllegalArgumentException("Require a local exponential diode model.");
        }
        var parameters = assignmentsOf(definition);
        var unsupported = parameters.keySet().stream().filter(key -> !EXPONENTIAL_DIODE_PARAMETERS.contains(key)
                && !DIODE_PARAMETERS_WITHOUT_EFFECT.contains(key) || ac && TRANSIENT_DIODE_PARAMETERS.contains(key)).sorted().toList();
        if (!unsupported.isEmpty()) {
            throw new IllegalArgumentException("The exponential diode model has unsupported parameters: "
                    + String.join(", ", unsupported) + ".");
        }
        if (parameters.containsKey("fc") && SpiceValue.evaluate(parameters.get("fc"), Map.of()) != 0.5) {
            throw new IllegalArgumentException("The exponential diode model supports only Fc = 0.5.");
        }
        return new AcComponent.ExponentialDiode(name, parameters.getOrDefault("is", "1e-14"),
                parameters.getOrDefault("n", "1"), parameters.getOrDefault("rs", "0"), parameters.getOrDefault("tt", "0"),
                parameters.getOrDefault("cjo", "0"), parameters.getOrDefault("vj", "1"), parameters.getOrDefault("m", "0.5"),
                parameters.getOrDefault("bv", ""), parameters.getOrDefault("ibv", ""))
                .withHighInjection(parameters.getOrDefault("ikf", ""), parameters.getOrDefault("isr", ""), parameters.getOrDefault("nr", ""))
                .withBreakdown(parameters.getOrDefault("nbv", ""), parameters.getOrDefault("ibvl", ""), parameters.getOrDefault("nbvl", ""));
    }

    private static Map<String, String> assignmentsOf(String definition) {
        return CircuitHierarchy.parameters(parameterAssignments(modelArguments(definition)));
    }

    private static Map<String, String> idealDiodeExpressions(String definition) {
        if (definition == null || !modelType(definition).equals("d")) {
            throw new IllegalArgumentException("Require a local ideal diode model.");
        }
        var parameters = assignmentsOf(definition);
        // LTspice does not use the exponential parameters of a card that has an ideal parameter.
        if (parameters.keySet().stream().anyMatch(IDEAL_DIODE_PARAMETERS::contains)) {
            parameters = new java.util.LinkedHashMap<>(parameters);
            parameters.keySet().removeIf(key -> EXPONENTIAL_DIODE_PARAMETERS.contains(key) || DIODE_PARAMETERS_WITHOUT_EFFECT.contains(key));
        }
        if (parameters.isEmpty() || !IDEAL_DIODE_PARAMETERS.containsAll(parameters.keySet())
                || parameters.containsKey("rrev") && !parameters.containsKey("vrev")) {
            throw new IllegalArgumentException("Require an ideal diode model with only Vfwd, Ron, Roff, Vrev, and Rrev.");
        }
        return parameters;
    }

    private static String modelArguments(String definition) {
        String arguments = definition.replaceFirst("^[^\\s(]+", "").strip();
        // LTspice accepts a card without its closing bracket.
        return arguments.startsWith("(") && !arguments.contains(")") ? arguments.substring(1) : unwrap(arguments);
    }

    private static String modelType(String definition) {
        return definition.split("[\\s(]", 2)[0].toLowerCase(Locale.ROOT);
    }

    private static String unwrap(String text) {
        String trimmed = text.strip();
        if (!trimmed.startsWith("(")) return trimmed;
        if (!trimmed.endsWith(")")) throw new IllegalArgumentException("Close the argument list.");
        return trimmed.substring(1, trimmed.length() - 1);
    }

    static List<Line> lines(String source) {
        var result = new ArrayList<Line>();
        int number = 0;
        for (String raw : source.split("\\R")) {
            number++;
            String line = raw.split(";", 2)[0].strip();
            if (number == 1 && line.startsWith("\uFEFF")) line = line.substring(1).strip();
            if (line.isEmpty() || line.startsWith("*")) continue;
            if (line.startsWith("+") && !result.isEmpty()) {
                var previous = result.removeLast();
                result.add(new Line(previous.number(), previous.text() + " " + line.substring(1)));
            } else result.add(new Line(number, line));
        }
        return result;
    }

    static String[] arguments(String text) {
        var result = new ArrayList<String>();
        int depth = 0, start = 0;
        for (int i = 0; i <= text.length(); i++) {
            char c = i == text.length() ? ' ' : text.charAt(i);
            if (c == '{' || c == '(') depth++;
            if (c == '}' || c == ')') depth--;
            if (depth < 0) throw new IllegalArgumentException("The argument list contains an unmatched closing bracket.");
            if ((Character.isWhitespace(c) || c == ',') && depth == 0) {
                if (start < i) result.add(text.substring(start, i));
                start = i + 1;
            }
        }
        if (depth != 0) throw new IllegalArgumentException("Close each parameter expression.");
        return result.toArray(String[]::new);
    }

    private static double value(String text, Map<String, String> parameters) { return SpiceValue.evaluate(text, parameters); }
    static boolean assignments(String text, Map<String, String> values) {
        var matcher = ASSIGNMENT.matcher(text);
        int end = 0;
        boolean valid = true;
        while (matcher.find()) {
            valid &= text.substring(end, matcher.start()).matches("[\\s,]*");
            values.put(matcher.group(1).toLowerCase(Locale.ROOT), matcher.group(2));
            end = matcher.end();
        }
        return valid && text.substring(end).matches("[\\s,]*");
    }
    private static final Pattern VOLTAGE_PROBE = Pattern.compile("(?i)(?<![A-Za-z0-9_])v\\s*\\(([^()]*)\\)");
    private static final Pattern CURRENT_CONTROL = Pattern.compile("(?i)(v\\S*)\\s+(\\{[^{}]*}|[^\\s{}=]+)");
    private static final Pattern OWN_VOLTAGE = Pattern.compile("(?i)(?<![A-Za-z0-9_.$])x(?![A-Za-z0-9_.$(])");

    /**
     * The law of a B element ({@code V=f} or {@code I=f}), or of a two-terminal E or G element written
     * {@code value=f}, as {@code V=f} or {@code I=f}; null for any other element. A trailing {@code ;} comment is dropped.
     * An H or F element with the arguments {@code Vsense gain} is the law {@code gain*I(Vsense)}.
     */
    private static String behaviour(String name, String tail) {
        String text = tail.split(";", 2)[0].strip();
        char prefix = Character.toUpperCase(name.charAt(0));
        if (prefix == 'B' && text.matches("(?is)^[vi]\\s*=.+")) return text;
        if ((prefix == 'E' || prefix == 'G') && text.matches("(?is)^value\\s*=.+")) {
            return (prefix == 'E' ? "V=" : "I=") + text.substring(text.indexOf('=') + 1).strip();
        }
        var sensed = CURRENT_CONTROL.matcher(text);
        if ((prefix == 'H' || prefix == 'F') && sensed.matches()) {
            return (prefix == 'H' ? "V=(" : "I=(") + sensed.group(2) + ")*I(" + sensed.group(1) + ")";
        }
        return null;
    }

    /**
     * The transient law of an E or G element with two sense nodes and a gain, as {@code V=(gain)*V(p,n)} or
     * {@code I=(gain)*V(p,n)}. Null for any other element, such as one with a Laplace function or a table.
     */
    static String linearSource(String name, String tail) {
        char prefix = Character.toUpperCase(name.charAt(0));
        if (prefix != 'E' && prefix != 'G') return null;
        String[] args = arguments(tail.split(";", 2)[0]);
        if (args.length != 3 || args[2].contains("=") || args[2].matches("(?is)^(?:table|poly|laplace|freq)\\b.*")) return null;
        return (prefix == 'E' ? "V=(" : "I=(") + args[2] + ")*V(" + args[0] + "," + args[1] + ")";
    }

    /** Renames the nodes of each v() probe to their imported labels. A name the netlist does not know stays as written. */
    static String probeLabels(String expression, Map<String, String> nodes) {
        return VOLTAGE_PROBE.matcher(expression).replaceAll(match -> {
            var names = new ArrayList<String>();
            for (String name : match.group(1).split(",", -1)) {
                names.add(nodes.getOrDefault(name.strip().toLowerCase(Locale.ROOT), name.strip()));
            }
            return java.util.regex.Matcher.quoteReplacement("V(" + String.join(",", names) + ")");
        });
    }

    private static String node(Map<String, String> nodes, String name) {
        return nodes.computeIfAbsent(name.toLowerCase(Locale.ROOT), key -> "N" + nodes.size());
    }
    private static void issue(CircuitModel model, Line line, String code, String name, String message) {
        model.addConversionIssue(new ImportIssue(code, "SPICE", name, message == null ? "The input is incomplete." : message,
                model.getFilePath() + ":" + line.number(), true));
    }
}
