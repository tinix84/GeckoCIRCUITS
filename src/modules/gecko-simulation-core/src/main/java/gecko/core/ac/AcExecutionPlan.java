package gecko.core.ac;

import gecko.core.io.AcOriginMembership;
import gecko.core.io.CircuitModel;
import gecko.core.io.CircuitTopology;
import gecko.core.io.HierarchyIndex;
import gecko.core.io.SpicePorts;
import gecko.core.io.importer.SpiceValue;
import gecko.core.math.DampedNewton;
import gecko.core.math.LUDecomposition;
import gecko.core.math.Matrix;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/** Prepared linear AC network. Each execution stamps and solves its own equations. */
public final class AcExecutionPlan {
    private record Node(CircuitTopology.Group group, int row, List<AcResult.Member> members, TreeSet<String> aliases) { }
    /** The immittance is the admittance of a branch without a current row and the series impedance of a branch with one. */
    private record Branch(String instance, int positive, int negative, int sensePositive, int senseNegative,
                          int currentRow, SpiceValue.Transfer immittance, double capacitance,
                          SpiceValue.Transfer gain, Complex excitation, double dc, CurrentSense sense) {
        Branch(String instance, int positive, int negative, int sensePositive, int senseNegative, int currentRow,
               SpiceValue.Transfer immittance, double capacitance, SpiceValue.Transfer gain, Complex excitation, double dc) {
            this(instance, positive, negative, sensePositive, senseNegative, currentRow,
                    immittance, capacitance, gain, excitation, dc, null);
        }

        Branch withExcitation(double value) {
            return new Branch(instance, positive, negative, sensePositive, senseNegative, currentRow,
                    immittance, capacitance, gain, new Complex(value, 0), dc, sense);
        }

        Branch withConductance(double value) {
            return withAdmittance(ignored -> new Complex(value, 0));
        }

        /** @return the source that replaces a capacitor with {@code IC=} in the DC bias, as LTspice does (ADR-0041) */
        Branch heldAt(double volts) {
            return new Branch(instance, positive, negative, sensePositive, senseNegative, currentRow,
                    s -> new Complex(HOLD_RESISTANCE, 0), 0, null, Complex.ZERO, volts);
        }

        /** @return the source that replaces a frequency-dependent source in the DC bias. As in LTspice, a gain that is not finite at DC is zero. */
        Branch atDc() {
            return new Branch(instance, positive, negative, sensePositive, senseNegative, currentRow, immittance, capacitance,
                    constantAtDc(gain), excitation, dc, sense == null ? null : new CurrentSense(sense.row, constantAtDc(sense.impedance)));
        }

        private static SpiceValue.Transfer constantAtDc(SpiceValue.Transfer transfer) {
            Complex value;
            try {
                value = transfer.evaluate(Complex.ZERO);
            } catch (IllegalArgumentException | ArithmeticException notFinite) {
                value = Complex.ZERO;
            }
            var constant = value;
            return ignored -> constant;
        }

        Branch withAdmittance(SpiceValue.Transfer value) {
            return new Branch(instance, positive, negative, sensePositive, senseNegative, currentRow,
                    value, capacitance, gain, excitation, dc, sense);
        }
    }

    /** A voltage in the row of a branch, in proportion to the current of a different row. */
    private record CurrentSense(int row, SpiceValue.Transfer impedance) { }

    /** An inductor that a coupling names, with its solved branch current. */
    private record Winding(int currentRow, double henries) { }

    /** The mutual inductance of two windings. The first SPICE terminal of each winding is its dotted end (ADR-0038). */
    private record Mutual(int first, int second, double henries) {
        void stamp(Complex[][] matrix, Complex s) {
            Complex impedance = s.scale(-henries);
            add(matrix, first, second, impedance);
            add(matrix, second, first, impedance);
        }
    }

    private record BipolarDevice(String instance, int[] external, int[] intrinsic, double[] resistance, BipolarJunction model,
                                 List<AcResult.SourceMember> terminals) {
        BipolarJunction.Point at(Complex[] bias) {
            return model.at(voltage(bias, 2), voltage(bias, 0));
        }

        double voltage(Complex[] bias, int terminal) {
            return AcExecutionPlan.at(bias, intrinsic[1]).real() - AcExecutionPlan.at(bias, intrinsic[terminal]).real();
        }

        void stampSeries(Complex[][] matrix) {
            for (int terminal = 0; terminal < 3; terminal++) {
                if (resistance[terminal] == 0) continue;
                int p = external[terminal], n = intrinsic[terminal];
                var y = new Complex(1 / resistance[terminal], 0);
                add(matrix, p, p, y);
                add(matrix, p, n, y.scale(-1));
                add(matrix, n, p, y.scale(-1));
                add(matrix, n, n, y);
            }
        }

        void stampJunction(Complex[][] matrix, BipolarJunction.Point point, Complex frequency) {
            int collector = intrinsic[0], base = intrinsic[1], emitter = intrinsic[2];
            for (int i = 0; i < 3; i++) {
                int row = intrinsic[i];
                var slopes = slopes(point, frequency, i);
                var be = slopes.be();
                var bc = slopes.bc();
                add(matrix, row, base, be.add(bc));
                add(matrix, row, emitter, be.scale(-1));
                add(matrix, row, collector, bc.scale(-1));
            }
        }

        private record Slopes(Complex be, Complex bc) { }

        private static Slopes slopes(BipolarJunction.Point point, Complex frequency, int i) {
            var be = new Complex(point.dBe()[i], 0);
            var bc = new Complex(point.dBc()[i], 0);
            if (i == 0) bc = bc.subtract(frequency.scale(point.cBc()));
            if (i == 1) {
                be = be.add(frequency.scale(point.cBe()));
                bc = bc.add(frequency.scale(point.cBc() + point.cBeBc()));
            }
            if (i == 2) {
                be = be.subtract(frequency.scale(point.cBe()));
                bc = bc.subtract(frequency.scale(point.cBeBc()));
            }
            return new Slopes(be, bc);
        }

        Complex terminalCurrent(BipolarJunction.Point point, Complex frequency, Complex[] solved, int terminal) {
            if (resistance[terminal] > 0) {
                return AcExecutionPlan.at(solved, external[terminal]).subtract(AcExecutionPlan.at(solved, intrinsic[terminal]))
                        .scale(1 / resistance[terminal]);
            }
            var base = AcExecutionPlan.at(solved, intrinsic[1]);
            var be = base.subtract(AcExecutionPlan.at(solved, intrinsic[2]));
            var bc = base.subtract(AcExecutionPlan.at(solved, intrinsic[0]));
            var slope = slopes(point, frequency, terminal);
            return slope.be().multiply(be).add(slope.bc().multiply(bc));
        }

        void stampBias(Complex[][] matrix, Complex[] rhs, Complex[] bias) {
            var point = at(bias);
            stampJunction(matrix, point, Complex.ZERO);
            double be = voltage(bias, 2), bc = voltage(bias, 0);
            for (int i = 0; i < 3; i++) {
                double offset = point.current()[i] - point.dBe()[i] * be - point.dBc()[i] * bc;
                stampCurrent(rhs, intrinsic[i], -1, new Complex(offset, 0));
            }
        }
    }

    private record LinearBipolar(BipolarDevice device, BipolarJunction.Point point) {
        void stamp(Complex[][] matrix, Complex frequency) {
            device.stampSeries(matrix);
            device.stampJunction(matrix, point, frequency);
        }
    }

    /** ponytail: AC has no phase for a delay. Add exp(-s*t) to the gradient if an AC case needs it. */
    private static SpiceValue.Behaviour steady(SpiceValue.Behaviour law) {
        if (law.transientOnly()) {
            throw new IllegalArgumentException("Use time, delay() and schmitt() only in a transient analysis.");
        }
        return law;
    }

    /** A behavioural source before its probes resolve, which needs every branch current row. */
    private record PendingSource(int branch, SpiceValue.Behaviour law, long sheet, List<String> path) {
        BehaviouralDevice resolve(List<Branch> branches, CircuitTopology topology, Map<Integer, Node> groupNodes) {
            return new BehaviouralDevice(branch, law, BehaviouralProbes.resolve(branches.get(branch).instance, law.probes(),
                    new BehaviouralProbes.Rows() {
                        @Override public int ground() { return BehaviouralProbes.NONE; }

                        @Override public OptionalInt node(String label) {
                            var group = topology.spiceLabelGroup("LK", sheet, label);
                            Node node = group == null ? null : groupNodes.get(group.id());
                            return node == null ? OptionalInt.empty() : OptionalInt.of(node.row);
                        }

                        @Override public OptionalInt current(String source) {
                            String instance = path.isEmpty() ? source : String.join(":", path) + ":" + source;
                            return branches.stream().filter(candidate -> candidate.instance.equalsIgnoreCase(instance)
                                    && candidate.currentRow >= 0).mapToInt(Branch::currentRow).findFirst();
                        }
                    }));
        }
    }

    /**
     * A behavioural source (ADR-0033).
     *
     * @param follow the part of the distance from {@code held} to the value of the law that the output moves. It is 1
     *               except in the pseudo-transient of the bias.
     */
    private record BehaviouralDevice(int branch, SpiceValue.Behaviour law, BehaviouralProbes probes, double follow, double held) {
        BehaviouralDevice(int branch, SpiceValue.Behaviour law, BehaviouralProbes probes) { this(branch, law, probes, 1, 0); }

        BehaviouralDevice following(double part, double from) { return new BehaviouralDevice(branch, law, probes, part, from); }

        SpiceValue.Behaviour.Point at(Complex[] bias) {
            if (follow == 1) return law.at(values(bias));
            SpiceValue.Behaviour.Point point;
            try {
                point = law.at(values(bias));
            } catch (IllegalArgumentException nonfinite) {
                // The path can cross a pole of the law, such as 1/v(period) at 0 V. The last solve does not accept one.
                return new SpiceValue.Behaviour.Point(held, new double[law.probes().size()], -1);
            }
            double[] gradient = Arrays.stream(point.gradient()).map(slope -> follow * slope).toArray();
            return new SpiceValue.Behaviour.Point(Math.fma(follow, point.value() - held, held), gradient, point.branches());
        }

        boolean finiteAt(Complex[] bias) {
            try {
                at(bias);
                return true;
            } catch (IllegalArgumentException nonfinite) {
                return false;
            }
        }

        double[] values(Complex[] bias) { return probes.values(row -> bias[row].real()); }

        /** Stamps the tangent at the bias: the gradient and the constant of {@code f(u) ~ J u + c}. */
        void stampBias(Complex[][] matrix, Complex[] rhs, Branch source, Complex[] bias) {
            var point = at(bias);
            stampSlopes(matrix, source, probes, point.gradient());
            double constant = point.value();
            double[] values = values(bias);
            for (int k = 0; k < values.length; k++) constant -= point.gradient()[k] * values[k];
            if (source.currentRow >= 0) rhs[source.currentRow] = rhs[source.currentRow].add(new Complex(constant, 0));
            else stampCurrent(rhs, source.positive, source.negative, new Complex(constant, 0));
        }

        /**
         * The small-signal capacitance dQ/dx of a charge law at the bias, where x is the probe of the capacitor's own
         * voltage. As measured in LTspice, other probes hold their bias values: no transcapacitance.
         */
        double capacitance(Branch capacitor, Complex[] bias) {
            double[] gradient = at(bias).gradient();
            int[] plus = probes.plus(), minus = probes.minus();
            double capacitance = 0;
            boolean own = false;
            for (int k = 0; k < gradient.length; k++) {
                boolean x = plus[k] == capacitor.positive && minus[k] == capacitor.negative;
                // LTspice weighs other reads of the terminal voltages by rules this law does not reproduce.
                if (own && x || !x && (terminal(plus[k], capacitor) || terminal(minus[k], capacitor))) {
                    throw new IllegalArgumentException("The charge of " + capacitor.instance
                            + " reads its own terminal voltages other than through x.");
                }
                if (x) capacitance += gradient[k];
                own |= x;
            }
            return capacitance;
        }

        private static boolean terminal(int row, Branch capacitor) {
            return row >= 0 && (row == capacitor.positive || row == capacitor.negative);
        }
    }

    private static void stampSlopes(Complex[][] matrix, Branch source, BehaviouralProbes probes, double[] slopes) {
        for (int k = 0; k < slopes.length; k++) {
            for (int side = 0; side < 2; side++) {
                int column = side == 0 ? probes.plus()[k] : probes.minus()[k];
                var slope = new Complex(side == 0 ? slopes[k] : -slopes[k], 0);
                if (source.currentRow >= 0) {
                    add(matrix, source.currentRow, column, slope.scale(-1));
                } else {
                    add(matrix, source.positive, column, slope);
                    add(matrix, source.negative, column, slope.scale(-1));
                }
            }
        }
    }

    /** A behavioural source linearised at the AC bias: real controlled-source coefficients. */
    private record LinearBehavioural(BehaviouralDevice device, Branch source, double[] slopes) {
        void stamp(Complex[][] matrix) { stampSlopes(matrix, source, device.probes, slopes); }

        Complex current(Complex[] x) {
            Complex value = Complex.ZERO;
            for (int k = 0; k < slopes.length; k++) {
                value = value.add(at(x, device.probes.plus()[k]).subtract(at(x, device.probes.minus()[k])).scale(slopes[k]));
            }
            return value;
        }
    }

    public record DiodeOperatingPoint(String instance, boolean forward, double voltageV,
                                      double currentA, double conductanceS) { }

    private final double[] frequencies;
    private final List<Node> nodes;
    private final List<Branch> branches;
    private final int size;
    private final List<Mutual> mutuals;
    private final List<LinearBipolar> bipolarStamps;
    private final List<LinearBehavioural> behaviouralStamps;
    private final AcHierarchyTraces traceBindings;
    private final boolean hierarchical;
    private final List<DiodeOperatingPoint> diodeOperatingPoints;

    public AcExecutionPlan(CircuitModel model) {
        var settings = model.getAcSettings();
        hierarchical = model.getHierarchy() != null;
        frequencies = settings.sweep().frequencies(hierarchical);
        Map<String, String> rootParameters = settings.parameterMap();
        rootParameters.values().forEach(expression -> SpiceValue.evaluate(expression, rootParameters));
        var topology = CircuitTopology.resolve(model);
        var hierarchy = new HierarchyIndex(model);
        AcOriginMembership.validate(model, hierarchy);
        var scopes = hierarchy.parameterScopes(rootParameters);
        traceBindings = new AcHierarchyTraces(topology, hierarchy);
        topology.validatePhysicalConnections();
        var active = new HashSet<>(topology.activeComponents());
        if (active.stream().anyMatch(identity -> !identity.domain().equals("LK"))) {
            throw new IllegalArgumentException("AC supports electrical components only.");
        }
        var groupNodes = new LinkedHashMap<Integer, Node>();
        int voltageRows = 0;
        for (var group : topology.groups().values().stream().sorted(Comparator.comparingInt(CircuitTopology.Group::id)).toList()) {
            if (!group.domain().equals("LK") || group.terminals().stream().noneMatch(terminal -> active.contains(terminal.component()))) continue;
            int row = group.canonicalLabel().equals("0") ? -1 : voltageRows++;
            var aliases = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
            // Anonymous canonical labels generated by topology are display identifiers.
            if (!group.canonicalLabel().isEmpty()) aliases.add(group.canonicalLabel());
            groupNodes.put(group.id(), new Node(group, row, new ArrayList<>(), aliases));
        }
        if (groupNodes.values().stream().noneMatch(node -> node.row == -1)) {
            throw new IllegalArgumentException("Connect the AC circuit to ground.");
        }
        var seen = new HashSet<List<String>>();
        var prepared = new ArrayList<Branch>();
        var held = new HashMap<Integer, Double>();
        var diodes = new LinkedHashMap<Integer, AcComponent.EvaluatedDiode>();
        var exponentialDiodes = new LinkedHashMap<Integer, ShockleyDiode>();
        var inductors = new HashSet<Integer>();
        var bipolars = new ArrayList<BipolarDevice>();
        var pendingSources = new ArrayList<PendingSource>();
        var pendingCharges = new ArrayList<PendingSource>();
        var couplings = model.getCircuitComponents().stream()
                .filter(component -> InductorCoupling.is(component) && active.contains(topology.identity(component))).toList();
        var coupledIdentifiers = new HashSet<Long>();
        for (var coupling : couplings) coupledIdentifiers.addAll(InductorCoupling.windings(coupling));
        var windings = new LinkedHashMap<Long, Winding>();
        var atDc = new ArrayList<Integer>();
        int nextCurrent = voltageRows;
        for (var component : model.getCircuitComponents()) {
            var componentIdentity = topology.identity(component);
            if (!active.contains(componentIdentity) || InductorCoupling.is(component)) continue;
            long sheet = HierarchyIndex.parent(component.getSavedBlock());
            var path = hierarchy.path(sheet);
            Map<String, String> parameters = scopes.getOrDefault(sheet, rootParameters);
            AcComponent owned = component.getAcComponent();
            if (owned != null && !owned.law().runModes().contains(AcComponent.RunMode.AC)) {
                throw new IllegalArgumentException(owned.law().refusal(AcComponent.RunMode.AC, owned.instance()));
            }
            SpicePorts type = SpicePorts.find("LK", component.getType());
            if (type != SpicePorts.RES && type != SpicePorts.CAP && type != SpicePorts.IND
                    && type != SpicePorts.VOLTAGE && type != SpicePorts.CURRENT && type != SpicePorts.E && type != SpicePorts.G
                    && type != SpicePorts.TLINE && type != SpicePorts.DIODE && type != SpicePorts.BJT) {
                throw new IllegalArgumentException("Unsupported AC component: " + component.getName());
            }
            if (owned == null) owned = legacy(component, type);
            String instance = path.isEmpty() ? owned.instance() : String.join(":", path) + ":" + owned.instance();
            var identityPath = new ArrayList<>(path);
            identityPath.add(owned.instance());
            if (!seen.add(identityPath.stream().map(segment -> segment.toLowerCase(Locale.ROOT)).toList())) {
                throw new IllegalArgumentException("Duplicate AC instance: " + owned.instance());
            }
            int[] ports = new int[type.ports().size()];
            var terminalIds = new CircuitTopology.TerminalIdentity[ports.length];
            String memberKey = HierarchyIndex.key(component.getSavedBlock());
            Long identifier = AcOriginMembership.nativeIdentifier(component);
            if (memberKey == null && identifier != null) memberKey = "native:" + identifier;
            String definitionId = sheet == 0 ? "" : hierarchy.sheet(sheet).definition().id();
            if (ports.length != owned.spiceOrders().size()) throw wrongLaw(owned);
            for (var port : type.ports()) {
                var group = topology.group(component, port.side(), port.port());
                Node node = group == null ? null : groupNodes.get(group.id());
                if (node == null) throw new IllegalArgumentException("Missing AC terminal on " + owned.instance());
                int order = port.order();
                ports[order - 1] = node.row;
                node.members.add(new AcResult.Member(instance, owned.spiceOrders().get(order - 1)));
                var terminal = new CircuitTopology.TerminalIdentity(componentIdentity, port.side(), port.port());
                terminalIds[order - 1] = terminal;
                traceBindings.addPrimitive(terminal, new AcResult.SourceMember(path, memberKey, owned.instance(),
                        owned.spiceOrders().get(order - 1), AcResult.TerminalKind.PRIMITIVE,
                        identifier, definitionId, type.name()));
                if (owned.aliases().size() >= order && !owned.aliases().get(order - 1).isEmpty()) {
                    node.aliases.add(owned.aliases().get(order - 1));
                }
            }
            switch (owned.law()) {
                case AcComponent.Passive law -> {
                    if (type != SpicePorts.RES && type != SpicePorts.CAP) throw wrongLaw(owned);
                    double value = SpiceValue.requirePositivePassive(
                            SpiceValue.evaluate(law.expression(), parameters), owned.instance());
                    if (type == SpicePorts.CAP) {
                        if (!law.initial().isEmpty()) held.put(prepared.size(), SpiceValue.evaluate(law.initial(), parameters));
                        prepared.add(new Branch(instance, ports[0], ports[1], -1, -1,
                                nextCurrent++, null, value, null, Complex.ZERO, 0));
                    } else {
                        prepared.add(new Branch(instance, ports[0], ports[1], -1, -1,
                                -1, s -> new Complex(1 / value, 0), 0, null, Complex.ZERO, 0));
                    }
                }
                case AcComponent.LossyCapacitor law -> {
                    if (type != SpicePorts.CAP) throw wrongLaw(owned);
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1, -1, law.admittance(parameters), 0, null, Complex.ZERO, 0));
                }
                case AcComponent.AcResistance law -> {
                    if (type != SpicePorts.RES) throw wrongLaw(owned);
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1, -1, law.admittance(parameters), 0, null, Complex.ZERO, 0));
                }
                case AcComponent.Voltage law -> {
                    if (type != SpicePorts.VOLTAGE) throw wrongLaw(owned);
                    double dc = SpiceValue.evaluate(law.dc(), parameters);
                    double magnitude = SpiceValue.evaluate(law.magnitude(), parameters);
                    double phase = SpiceValue.evaluate(law.phaseDegrees(), parameters);
                    if (magnitude < 0) throw new IllegalArgumentException("Require a nonnegative AC source magnitude.");
                    Complex excitation = Complex.polar(magnitude, Math.toRadians(phase));
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1,
                            nextCurrent++, null, 0, null, excitation, dc));
                }
                case AcComponent.Inductance law -> {
                    if (type != SpicePorts.IND) throw wrongLaw(owned);
                    var value = law.evaluate(parameters);
                    if (coupledIdentifiers.contains(identifier)) {
                        windings.put(identifier, new Winding(nextCurrent, value.henries()));
                        prepared.add(new Branch(instance, ports[0], ports[1], -1, -1, nextCurrent++,
                                s -> s.scale(value.henries()).add(new Complex(value.ohms(), 0)), 0, null, Complex.ZERO, 0));
                        break;
                    }
                    SpiceValue.Transfer admittance = s -> Complex.ONE.divide(
                            s.scale(value.henries()).add(new Complex(value.ohms(), 0)));
                    if (value.ohms() == 0) inductors.add(prepared.size());
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1, -1, admittance, 0, null, Complex.ZERO, 0));
                }
                case AcComponent.Current law -> {
                    if (type != SpicePorts.CURRENT) throw wrongLaw(owned);
                    double dc = SpiceValue.evaluate(law.dc(), parameters);
                    double magnitude = SpiceValue.evaluate(law.magnitude(), parameters);
                    double phase = SpiceValue.evaluate(law.phaseDegrees(), parameters);
                    if (magnitude < 0) throw new IllegalArgumentException("Require a nonnegative AC source magnitude.");
                    Complex excitation = Complex.polar(magnitude, Math.toRadians(phase));
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1, -1, null, 0, null, excitation, dc));
                }
                case AcComponent.Transconductance law -> {
                    if (type != SpicePorts.G) throw wrongLaw(owned);
                    var transconductance = new Complex(SpiceValue.evaluate(law.expression(), parameters), 0);
                    prepared.add(new Branch(instance, ports[0], ports[1], ports[2], ports[3],
                            -1, null, 0, ignored -> transconductance, Complex.ZERO, 0));
                }
                case AcComponent.TransmissionLine law -> {
                    if (type != SpicePorts.TLINE) throw wrongLaw(owned);
                    double ohms = law.ohms(parameters), delay = law.seconds(parameters);
                    // V1 = Z0 I1 + exp(-s Td) (V2 + Z0 I2), and the same with the ports exchanged (ADR-0042).
                    for (int port = 0; port < 2; port++) {
                        int near = 2 * port, far = 2 - near, row = nextCurrent + port, farRow = nextCurrent + 1 - port;
                        atDc.add(prepared.size());
                        prepared.add(new Branch(instance + " port " + (port + 1), ports[near], ports[near + 1], ports[far], ports[far + 1],
                                row, s -> new Complex(ohms, 0), 0, s -> s.scale(-delay).exponential(), Complex.ZERO, 0,
                                new CurrentSense(farRow, s -> s.scale(-delay).exponential().scale(ohms))));
                        traceBindings.addBranch(terminalIds[near], terminalIds[near + 1]);
                    }
                    nextCurrent += 2;
                    continue;
                }
                case AcComponent.IdealDiode law -> {
                    if (type != SpicePorts.DIODE) throw wrongLaw(owned);
                    if (law.offResistance().isBlank() && (model.getAcProvenance() == null
                            || model.getAcProvenance().origin() != law.origin())) {
                        throw new IllegalArgumentException("Require the selected LTspice Gmin for " + instance + ".");
                    }
                    diodes.put(prepared.size(), law.evaluate(parameters));
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1,
                            -1, null, 0, null, Complex.ZERO, 0));
                }
                case AcComponent.ExponentialDiode law -> {
                    if (type != SpicePorts.DIODE) throw wrongLaw(owned);
                    exponentialDiodes.put(prepared.size(), law.evaluate(parameters));
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1,
                            -1, null, 0, null, Complex.ZERO, 0));
                }
                case AcComponent.Mosfet law -> throw wrongLaw(owned);
                case AcComponent.Behavioural law -> {
                    if (type != (law.current() ? SpicePorts.CURRENT : SpicePorts.VOLTAGE)) throw wrongLaw(owned);
                    pendingSources.add(new PendingSource(prepared.size(), steady(law.compile(parameters)), sheet, path));
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1, law.current() ? -1 : nextCurrent++,
                            null, 0, null, Complex.ZERO, 0));
                }
                case AcComponent.Charge law -> {
                    if (type != SpicePorts.CAP) throw wrongLaw(owned);
                    pendingCharges.add(new PendingSource(prepared.size(), steady(law.compile(parameters)), sheet, path));
                    // Open at DC. After the bias solve the branch takes the admittance of its capacitance.
                    prepared.add(new Branch(instance, ports[0], ports[1], -1, -1, -1, null, 0, null, Complex.ZERO, 0));
                }
                case AcComponent.Bipolar law -> {
                    if (type != SpicePorts.BJT) throw wrongLaw(owned);
                    var device = BipolarJunction.from(law, parameters);
                    double[] resistance = device.seriesResistance();
                    int[] internal = ports.clone();
                    for (int i = 0; i < internal.length; i++) {
                        if (resistance[i] > 0) internal[i] = nextCurrent++;
                    }
                    var members = traceBindings.sourceMembers(Arrays.asList(terminalIds));
                    bipolars.add(new BipolarDevice(instance, ports, internal, resistance, device, members));
                    continue;
                }
                case AcComponent.Controlled law -> {
                    if (type != SpicePorts.E) throw wrongLaw(owned);
                    SpiceValue.Transfer gain;
                    if (law.laplace()) {
                        atDc.add(prepared.size());
                        gain = SpiceValue.transfer(law.expression(), parameters);
                        gain.evaluate(new Complex(0, 2 * Math.PI * frequencies[0]));
                    } else {
                        double value = SpiceValue.evaluate(law.expression(), parameters);
                        gain = s -> new Complex(value, 0);
                    }
                    prepared.add(new Branch(instance, ports[0], ports[1], ports[2], ports[3],
                            nextCurrent++, null, 0, gain, Complex.ZERO, 0));
                }
            }
            traceBindings.addBranch(terminalIds[0], terminalIds[1]);
        }
        var preparedMutuals = new ArrayList<Mutual>();
        var coupledPairs = new HashSet<java.util.Set<Long>>();
        for (var coupling : couplings) {
            var pair = InductorCoupling.windings(coupling);
            Winding first = windings.get(pair.get(0)), second = windings.get(pair.get(1));
            if (first == null || second == null || first == second || !coupledPairs.add(new HashSet<>(pair))) {
                throw new IllegalArgumentException("Require one coupling between two different AC inductors on " + coupling.getName() + ".");
            }
            double coefficient = InductorCoupling.coefficient(coupling,
                    scopes.getOrDefault(HierarchyIndex.parent(coupling.getSavedBlock()), rootParameters));
            preparedMutuals.add(new Mutual(first.currentRow, second.currentRow,
                    coefficient * Math.sqrt(first.henries) * Math.sqrt(second.henries)));
        }
        mutuals = List.copyOf(preparedMutuals);
        if (hierarchical) traceBindings.resolve();
        if (prepared.isEmpty() && bipolars.isEmpty()) throw new IllegalArgumentException("Add an AC circuit component.");
        var sources = new ArrayList<BehaviouralDevice>();
        for (var pending : pendingSources) sources.add(pending.resolve(prepared, topology, groupNodes));
        var charges = new ArrayList<BehaviouralDevice>();
        for (var pending : pendingCharges) charges.add(pending.resolve(prepared, topology, groupNodes));
        if ((!diodes.isEmpty() || !exponentialDiodes.isEmpty() || !bipolars.isEmpty() || !sources.isEmpty() || !charges.isEmpty())
                && !inductors.isEmpty()) {
            throw new IllegalArgumentException("Nonlinear DC bias requires nonzero inductor series resistance.");
        }
        var biasDiodes = new TreeMap<Integer, BiasDiode>(diodes);
        biasDiodes.putAll(exponentialDiodes);
        // One or two ideal diodes alone have a direct solution for each combination of segments.
        boolean enumerate = exponentialDiodes.isEmpty() && diodes.size() <= 2
                && diodes.values().stream().allMatch(diode -> diode.reverseVoltage() == Double.POSITIVE_INFINITY);
        var replaced = new HashMap<Integer, Branch>();
        atDc.forEach(index -> replaced.put(index, prepared.set(index, prepared.get(index).atDc())));
        held.forEach((index, volts) -> replaced.put(index, prepared.set(index, prepared.get(index).heldAt(volts))));
        Complex[] bias = null;
        if (bipolars.isEmpty()) {
            bipolarStamps = List.of();
            if (sources.isEmpty() && charges.isEmpty()) {
                diodeOperatingPoints = enumerate
                        ? (diodes.isEmpty() ? List.of() : linearizeDiodes(prepared, diodes, nextCurrent))
                        : commitDiodeBias(prepared, biasDiodes,
                                solveNewtonBias(prepared, biasDiodes, sources, nextCurrent));
            } else {
                try {
                    bias = solveNewtonBias(prepared, biasDiodes, sources, nextCurrent);
                } catch (IllegalArgumentException direct) {
                    // Like LTspice, step the sources when direct Newton fails.
                    try {
                        bias = solveBipolarBias(prepared, biasDiodes, List.of(), sources, nextCurrent);
                    } catch (IllegalArgumentException stepped) {
                        direct.addSuppressed(stepped);
                        try {
                            bias = continueBias(prepared, biasDiodes, sources, nextCurrent, (stepSources, fixed, start, slack, descend) ->
                                    solveNewtonBias(prepared, biasDiodes, stepSources, fixed, start, slack, descend));
                        } catch (IllegalArgumentException unsettled) {
                            direct.addSuppressed(unsettled);
                            throw direct;
                        }
                    }
                }
                diodeOperatingPoints = commitDiodeBias(prepared, biasDiodes, bias);
            }
        } else {
            Complex[] solved = steppedOrSettledBias(prepared, biasDiodes, bipolars, sources, nextCurrent);
            bias = solved;
            bipolarStamps = bipolars.stream().map(device -> new LinearBipolar(device, device.at(solved))).toList();
            diodeOperatingPoints = commitDiodeBias(prepared, biasDiodes, bias);
        }
        replaced.forEach(prepared::set);
        var linearSources = new ArrayList<LinearBehavioural>();
        for (var source : sources) linearSources.add(new LinearBehavioural(source, prepared.get(source.branch), source.at(bias).gradient()));
        behaviouralStamps = List.copyOf(linearSources);
        for (var charge : charges) {
            double capacitance = charge.capacitance(prepared.get(charge.branch), bias);
            prepared.set(charge.branch, prepared.get(charge.branch).withAdmittance(s -> s.scale(capacitance)));
        }
        // A feedback VCCS can constrain a node without a galvanic path. Use matrix rank for this circuit.
        if (bipolars.isEmpty() && sources.isEmpty() && prepared.stream().noneMatch(branch -> branch.currentRow < 0 && branch.gain != null)) {
            validateGroundPaths(groupNodes.values().stream().toList(), prepared, voltageRows);
        }
        nodes = List.copyOf(groupNodes.values());
        branches = List.copyOf(prepared);
        size = nextCurrent;
    }

    public List<DiodeOperatingPoint> diodeOperatingPoints() { return diodeOperatingPoints; }

    private static List<DiodeOperatingPoint> linearizeDiodes(List<Branch> branches,
            Map<Integer, AcComponent.EvaluatedDiode> diodes, int size) {
        var indices = List.copyOf(diodes.keySet());
        List<DiodeOperatingPoint> accepted = null;
        boolean closeToThreshold = false;
        for (int mode = 0; mode < 1 << indices.size(); mode++) {
            Complex[][] matrix = new Complex[size][size];
            for (var row : matrix) Arrays.fill(row, Complex.ZERO);
            Complex[] rhs = new Complex[size];
            Arrays.fill(rhs, Complex.ZERO);
            for (int i = 0; i < branches.size(); i++) {
                var branch = branches.get(i);
                var diode = diodes.get(i);
                if (diode != null) {
                    boolean forward = (mode & 1 << indices.indexOf(i)) != 0;
                    double conductance = diode.conductance(forward);
                    double offset = forward
                            ? (diode.conductance(false) - conductance) * diode.forwardVoltage() : 0;
                    stamp(matrix, rhs, branch.withConductance(conductance), Complex.ZERO, 0);
                    stampCurrent(rhs, branch.positive, branch.negative, new Complex(offset, 0));
                } else if (branch.capacitance > 0) {
                    // A capacitor is open at DC. Its retained current row enforces I = 0.
                    add(matrix, branch.currentRow, branch.currentRow, Complex.ONE);
                } else {
                    stamp(matrix, rhs, branch.withExcitation(branch.dc), Complex.ZERO, 0);
                }
            }
            var bias = solve(matrix, rhs);
            if (residual(matrix, rhs, bias) > 1e-12) {
                throw new IllegalArgumentException("The DC diode bias backward residual exceeds 1e-12.");
            }
            var defect = rhs.clone();
            for (int row = 0; row < size; row++) {
                for (int col = 0; col < size; col++) {
                    defect[row] = defect[row].subtract(matrix[row][col].multiply(bias[col]));
                }
            }
            var correction = solve(matrix, defect);
            var candidate = new ArrayList<DiodeOperatingPoint>();
            boolean consistent = true, near = false;
            for (int bit = 0; bit < indices.size(); bit++) {
                int i = indices.get(bit);
                var branch = branches.get(i);
                var diode = diodes.get(i);
                boolean forward = (mode & 1 << bit) != 0;
                double va = at(bias, branch.positive).real(), vk = at(bias, branch.negative).real();
                double voltage = va - vk;
                double threshold = diode.forwardVoltage();
                double uncertainty = voltageUncertainty(va, vk, threshold)
                        + 8 * (at(correction, branch.positive).abs() + at(correction, branch.negative).abs());
                double distance = forward ? voltage - threshold : threshold - voltage;
                consistent &= distance >= -uncertainty;
                near |= Math.abs(distance) <= uncertainty;
                double slope = diode.conductance(forward);
                double current = forward ? Math.fma(slope, voltage - threshold, diode.conductance(false) * threshold)
                        : slope * voltage;
                checkFinite(new Complex(current, 0));
                candidate.add(new DiodeOperatingPoint(branch.instance, forward, voltage, current, slope));
            }
            if (!consistent) continue;
            if (near) {
                closeToThreshold = true;
                continue;
            }
            verifyBiasLaws(branches, indices, candidate, bias, correction);
            if (accepted != null) throw new IllegalArgumentException("The DC diode operating point is ambiguous.");
            accepted = List.copyOf(candidate);
        }
        if (closeToThreshold) throw new IllegalArgumentException("The DC diode bias is at a nonsmooth threshold.");
        if (accepted == null) throw new IllegalArgumentException("No consistent DC diode operating point.");
        for (int i = 0; i < indices.size(); i++) {
            int index = indices.get(i);
            branches.set(index, branches.get(index).withConductance(accepted.get(i).conductanceS));
        }
        return accepted;
    }

    private record BiasEquations(Complex[][] matrix, Complex[] rhs) {
        /** The rounding of the terms of each row. */
        double[] rounding(Complex[] bias) {
            var result = new double[rhs.length];
            for (int row = 0; row < result.length; row++) {
                double terms = rhs[row].abs();
                for (int column = 0; column < bias.length; column++) terms += matrix[row][column].abs() * bias[column].abs();
                result[row] = 8 * Math.ulp(terms);
            }
            return result;
        }

        /** The rounding here includes the tangents of the laws. It is correct only near a solution. */
        boolean withinRounding(Complex[] bias) {
            double[] rounding = rounding(bias);
            for (int row = 0; row < rhs.length; row++) {
                Complex error = rhs[row];
                for (int column = 0; column < bias.length; column++) error = error.subtract(matrix[row][column].multiply(bias[column]));
                if (error.abs() > rounding[row]) return false;
            }
            return true;
        }

        double residualAt(Complex[] bias, BiasEquations fixed) {
            // Rounding of the linear terms bounds the reachable residual: 1 mOhm at 400 V gives 4e5 A terms.
            // Use fixed source magnitudes and linear terms. A large trial tangent must not make a bad trial look better.
            double[] rounding = fixed.rounding(bias);
            double maximum = 0;
            for (int row = 0; row < rhs.length; row++) {
                Complex error = rhs[row];
                for (int column = 0; column < bias.length; column++) {
                    error = error.subtract(matrix[row][column].multiply(bias[column]));
                }
                double excess = Math.max(0, error.abs() - rounding[row]);
                maximum = Math.max(maximum, excess / Math.max(1, fixed.rhs[row].abs()));
            }
            return maximum;
        }
    }

    /** Newton bias of diodes and behavioural sources (ADR-0033, ADR-0039). */
    private static Complex[] solveNewtonBias(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, int size) {
        return solveNewtonBias(branches, diodes, sources, linearBiasEquations(branches, diodes, size), new double[size], 1, false);
    }

    private static Complex[] solveNewtonBias(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, BiasEquations fixed, double[] start, double slack, boolean descend) {
        var problem = new DampedNewton.Problem<BiasEquations>() {
            @Override public DampedNewton.Trial<BiasEquations> evaluate(double[] solution) {
                Complex[] bias = complex(solution);
                BiasEquations equations = diodeBiasEquations(branches, diodes, sources, fixed, bias);
                long[] outcomes = LongStream.concat(sources.stream().mapToLong(source -> source.at(bias).branches()),
                        diodes.entrySet().stream().mapToLong(diode -> segment(branches, diode, bias))).toArray();
                return new DampedNewton.Trial<>(solution, equations.residualAt(bias, fixed), outcomes, equations);
            }

            @Override public double[] step(DampedNewton.Trial<BiasEquations> trial) {
                return Arrays.stream(solve(trial.state().matrix, trial.state().rhs)).mapToDouble(Complex::real).toArray();
            }

            @Override public boolean converged(DampedNewton.Trial<BiasEquations> trial, double[] next) {
                return (trial.error() <= 1e-12 * slack || trial.state().withinRounding(complex(trial.solution())))
                        && biasConverged(branches, diodes, sources, complex(trial.solution()), complex(next), slack);
            }
        };
        var result = DampedNewton.solve(problem, problem.evaluate(finiteStart(branches, diodes, sources, fixed, start)), 51, descend);
        return switch (result.status()) {
            case CONVERGED -> complex(result.last().solution());
            case STALLED -> throw new IllegalArgumentException("The " + biasName(sources) + " DC bias cannot reduce its residual.");
            case LIMIT -> throw new IllegalArgumentException("The " + biasName(sources) + " DC bias did not converge.");
        };
    }

    /**
     * Moves a start vector at which a law is not finite, such as {@code 1/v(period)} at 0 V. Each such law holds the
     * value 0 for one linear solve. LTspice continues with a limited value from the same start.
     */
    private static double[] finiteStart(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, BiasEquations fixed, double[] start) {
        // One solve gives a value to the nodes that a held law reads. A chain of such laws needs one solve for each.
        for (int solves = 0; solves < sources.size(); solves++) {
            Complex[] bias = complex(start);
            var finite = sources.stream().filter(source -> source.finiteAt(bias)).toList();
            if (finite.size() == sources.size()) break;
            var held = diodeBiasEquations(branches, diodes, finite, fixed, bias);
            start = Arrays.stream(solve(held.matrix, held.rhs)).mapToDouble(Complex::real).toArray();
        }
        return start;
    }

    /** Solves the nonlinear equations of one step of the path. The solve of the transistor bias has its own damping. */
    private interface StepSolver {
        Complex[] solve(List<BehaviouralDevice> sources, BiasEquations fixed, double[] start, double slack, boolean descend);
    }

    private static final double HOLD_RESISTANCE = 1e-3; // Ohm, as measured in LTspice 26.1.1
    private static final double PATH_SLACK = 1e4; // The path only gives a start to the last solve.
    private static final double SOURCE_LAG = 1e-6; // s, less than the time constants of a converter and its control
    private static final double FIRST_STEP = 1e-5; // s, so that the first step can jump across a pole of a law near 0 V

    private static Complex[] continueBias(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, int size, StepSolver solver) {
        IllegalArgumentException unsettled;
        try {
            return settlePseudoTransient(branches, diodes, sources, size, solver, true);
        } catch (IllegalArgumentException failed) {
            unsettled = failed;
        }
        try {
            return stepGmin(branches, diodes, sources, size, solver);
        } catch (IllegalArgumentException failed) {
            unsettled.addSuppressed(failed);
        }
        // A descending step can stop at a local minimum of the error. A full step that flips a comparison can leave it.
        try {
            return settlePseudoTransient(branches, diodes, sources, size, solver, false);
        } catch (IllegalArgumentException failed) {
            unsettled.addSuppressed(failed);
            throw unsettled;
        }
    }

    /**
     * Connects a conductance from each node to ground and decreases it to zero, as LTspice Gmin stepping does. The last
     * solve has no such conductance.
     */
    private static Complex[] stepGmin(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, int size, StepSolver solver) {
        var fixed = linearBiasEquations(branches, diodes, size);
        var node = new boolean[size];
        Arrays.fill(node, true);
        for (var branch : branches) if (branch.currentRow >= 0) node[branch.currentRow] = false;
        double[] state = new double[size];
        double solved = Double.POSITIVE_INFINITY, conductance = 1, ratio = 10;
        // ponytail: a fixed attempt cap. A path with a fold reports nonconvergence.
        for (int attempt = 0; attempt < 500; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("The AC bias solve was stopped.");
            var matrix = Arrays.stream(fixed.matrix).map(Complex[]::clone).toArray(Complex[][]::new);
            for (int row = 0; row < size; row++) if (node[row]) add(matrix, row, row, new Complex(conductance, 0));
            try {
                state = Arrays.stream(solver.solve(sources, new BiasEquations(matrix, fixed.rhs), state, PATH_SLACK, false))
                        .mapToDouble(Complex::real).toArray();
                solved = conductance;
                if (solved <= 1e-13) return solver.solve(sources, fixed, state, 1, false);
                ratio = Math.min(10, ratio * ratio);
            } catch (IllegalArgumentException failed) {
                ratio = Math.sqrt(ratio);
                if (solved == Double.POSITIVE_INFINITY || ratio < 1.0001) throw failed;
            }
            conductance = solved / ratio;
        }
        throw new IllegalArgumentException("The nonlinear DC bias does not converge with Gmin stepping.");
    }

    /**
     * Follows the inductors and capacitors of the circuit from rest with implicit Euler steps that increase. Each
     * behavioural source follows its law with a short lag, because a loop of such sources stores no energy. A state
     * that does not change is a DC solution, for each step size. Thus the path sets only the start of the last solve.
     */
    private static Complex[] settlePseudoTransient(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, int size, StepSolver solver, boolean descend) {
        var fixed = linearBiasEquations(branches, diodes, size);
        double[] state = new double[size], currents = new double[branches.size()];
        double[] outputs = new double[sources.size()];
        double step = FIRST_STEP;
        // ponytail: a fixed attempt cap. A circuit that oscillates at rest reports nonconvergence.
        for (int attempt = 0; attempt < 1000 && step >= 1e-15; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("The AC bias solve was stopped.");
            boolean last = step > 1e6;
            try {
                if (last) return solver.solve(sources, fixed, state, 1, descend);
                double s = 1 / step;
                var lagging = new ArrayList<BehaviouralDevice>();
                for (var source : sources) lagging.add(source.following(step / (step + SOURCE_LAG), outputs[lagging.size()]));
                Complex[] solved = solver.solve(lagging,
                        eulerEquations(branches, diodes, fixed, state, currents, s), state, PATH_SLACK, descend);
                double[] next = Arrays.stream(solved).mapToDouble(Complex::real).toArray();
                for (int i = 0; i < currents.length; i++) {
                    var branch = branches.get(i);
                    if (branch.currentRow >= 0 || branch.gain != null || branch.immittance == null || diodes.containsKey(i)) continue;
                    currents[i] = branch.immittance.evaluate(new Complex(s, 0)).real() * voltage(next, branch)
                            + memoryCurrent(branch, state, currents[i], s);
                }
                outputs = lagging.stream().mapToDouble(source -> source.at(solved).value()).toArray();
                state = next;
                step *= 2;
            } catch (IllegalArgumentException failed) {
                step /= 8;
            }
        }
        throw new IllegalArgumentException("The nonlinear DC bias does not settle from rest.");
    }

    /** The linear bias equations of one Euler step, with {@code s} the reciprocal of the step. */
    private static BiasEquations eulerEquations(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            BiasEquations fixed, double[] state, double[] currents, double s) {
        int size = state.length;
        var matrix = new Complex[size][size];
        for (var row : matrix) Arrays.fill(row, Complex.ZERO);
        var rhs = fixed.rhs.clone();
        for (int i = 0; i < branches.size(); i++) {
            if (diodes.containsKey(i)) continue;
            var branch = branches.get(i);
            int p = branch.positive, n = branch.negative, row = branch.currentRow;
            if (branch.capacitance > 0) {
                double admittance = s * branch.capacitance;
                add(matrix, p, row, Complex.ONE);
                add(matrix, n, row, Complex.ONE.scale(-1));
                add(matrix, row, p, new Complex(-admittance, 0));
                add(matrix, row, n, new Complex(admittance, 0));
                add(matrix, row, row, Complex.ONE);
                rhs[row] = new Complex(-admittance * voltage(state, branch), 0);
            } else {
                stamp(matrix, rhs.clone(), branch, new Complex(s, 0), 0);
                if (branch.immittance == null) continue;
                double memory = branch.immittance.evaluate(new Complex(s, 0)).real()
                        - branch.immittance.evaluate(Complex.ZERO).real();
                if (row >= 0) rhs[row] = rhs[row].subtract(new Complex(memory * state[row], 0));
                else stampCurrent(rhs, p, n, new Complex(memoryCurrent(branch, state, currents[i], s), 0));
            }
        }
        return new BiasEquations(matrix, rhs);
    }

    /** @return the current that an admittance keeps from the last step: an inductor keeps its current, a capacitor its voltage */
    private static double memoryCurrent(Branch branch, double[] state, double current, double s) {
        double now = branch.immittance.evaluate(new Complex(s, 0)).real(), rest = branch.immittance.evaluate(Complex.ZERO).real();
        return now < rest ? (1 - now / rest) * current : (rest - now) * voltage(state, branch);
    }

    private static double voltage(double[] state, Branch branch) {
        return (branch.positive < 0 ? 0 : state[branch.positive]) - (branch.negative < 0 ? 0 : state[branch.negative]);
    }

    /** The segment of an ideal diode. An exponential law is smooth and has one segment. */
    private static long segment(List<Branch> branches, Map.Entry<Integer, BiasDiode> diode, Complex[] bias) {
        return diode.getValue() instanceof AcComponent.EvaluatedDiode ideal
                ? ideal.segment(branchVoltage(bias, branches.get(diode.getKey()))) : 0;
    }

    private static Complex[] complex(double[] values) {
        return Arrays.stream(values).mapToObj(value -> new Complex(value, 0)).toArray(Complex[]::new);
    }

    /** Checks the voltage of each diode and the value of each probe. */
    private static boolean biasConverged(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, Complex[] bias, Complex[] next, double slack) {
        for (int index : diodes.keySet()) {
            var branch = branches.get(index);
            if (!settled(branchVoltage(bias, branch), branchVoltage(next, branch), slack)) return false;
        }
        for (var source : sources) {
            double[] values = source.values(bias), corrected = source.values(next);
            for (int k = 0; k < values.length; k++) {
                if (!settled(values[k], corrected[k], slack)) return false;
            }
        }
        return true;
    }

    static boolean settled(double value, double next) { return settled(value, next, 1); }

    private static boolean settled(double value, double next, double slack) {
        return Math.abs(next - value) <= slack * (1e-10 + 1e-9 * Math.abs(value));
    }

    private static String biasName(List<BehaviouralDevice> sources) {
        return sources.isEmpty() ? "diode" : "nonlinear";
    }

    private static Complex[] solveBipolarBias(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BipolarDevice> bipolars, List<BehaviouralDevice> sources, int size) {
        return BipolarBias.solve(size, bipolarWeights(branches, size), fraction -> bipolarEquations(branches, diodes,
                bipolars, sources, linearBiasEquations(branches, diodes, size, fraction)));
    }

    private static double[] bipolarWeights(List<Branch> branches, int size) {
        double[] weights = new double[size];
        Arrays.fill(weights, 1e3);
        for (var branch : branches) {
            if (branch.currentRow >= 0) weights[branch.currentRow] = 1;
        }
        return weights;
    }

    /** Adds the series resistances of the transistors to the fixed equations. */
    private static java.util.function.Function<Complex[], BipolarBias.Equations> bipolarEquations(List<Branch> branches,
            Map<Integer, BiasDiode> diodes, List<BipolarDevice> bipolars, List<BehaviouralDevice> sources, BiasEquations fixed) {
        bipolars.forEach(device -> device.stampSeries(fixed.matrix));
        return bias -> {
            var equations = diodeBiasEquations(branches, diodes, sources, fixed, bias);
            bipolars.forEach(device -> device.stampBias(equations.matrix, equations.rhs, bias));
            long outcomes = 1;
            for (var source : sources) outcomes = outcomes * 31 + source.at(bias).branches();
            for (var diode : diodes.entrySet()) outcomes = outcomes * 31 + segment(branches, diode, bias);
            return new BipolarBias.Equations(equations.matrix, equations.rhs, outcomes, fixed.rounding(bias));
        };
    }

    private static Complex[] steppedOrSettledBias(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BipolarDevice> bipolars, List<BehaviouralDevice> sources, int size) {
        try {
            return solveBipolarBias(branches, diodes, bipolars, sources, size);
        } catch (IllegalArgumentException stepped) {
            try {
                return settleBipolarBias(branches, diodes, bipolars, sources, size);
            } catch (IllegalArgumentException unsettled) {
                stepped.addSuppressed(unsettled);
                throw stepped;
            }
        }
    }

    private static Complex[] settleBipolarBias(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BipolarDevice> bipolars, List<BehaviouralDevice> sources, int size) {
        double[] weights = bipolarWeights(branches, size);
        return continueBias(branches, diodes, sources, size, (stepSources, fixed, start, slack, descend) -> {
            double[] finite = finiteStart(branches, diodes, stepSources, fixed, start);
            // The last solve uses the equations of the circuit again, thus each solve needs its own copy.
            var own = new BiasEquations(Arrays.stream(fixed.matrix).map(Complex[]::clone).toArray(Complex[][]::new), fixed.rhs);
            return BipolarBias.settle(weights, bipolarEquations(branches, diodes, bipolars, stepSources, own), complex(finite), slack);
        });
    }

    private static List<DiodeOperatingPoint> commitDiodeBias(List<Branch> branches,
            Map<Integer, BiasDiode> diodes, Complex[] bias) {
        var points = new ArrayList<DiodeOperatingPoint>();
        for (var entry : diodes.entrySet()) {
            int index = entry.getKey();
            var branch = branches.get(index);
            double voltage = branchVoltage(bias, branch);
            entry.getValue().checkBias(voltage, branch.instance);
            var diode = entry.getValue().at(voltage);
            points.add(new DiodeOperatingPoint(branch.instance, entry.getValue().forward(voltage), voltage,
                    diode.current(), diode.conductance()));
            branches.set(index, branch.withAdmittance(diode::admittance));
        }
        return List.copyOf(points);
    }

    private static BiasEquations linearBiasEquations(List<Branch> branches, Map<Integer, BiasDiode> diodes, int size) {
        return linearBiasEquations(branches, diodes, size, 1);
    }

    private static BiasEquations linearBiasEquations(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            int size, double sourceScale) {
        Complex[][] matrix = new Complex[size][size];
        for (var row : matrix) Arrays.fill(row, Complex.ZERO);
        Complex[] rhs = new Complex[size];
        Arrays.fill(rhs, Complex.ZERO);
        for (int i = 0; i < branches.size(); i++) {
            if (diodes.containsKey(i)) continue;
            var branch = branches.get(i);
            if (branch.capacitance > 0) {
                add(matrix, branch.currentRow, branch.currentRow, Complex.ONE);
            } else {
                stamp(matrix, rhs, branch.withExcitation(sourceScale * branch.dc), Complex.ZERO, 0);
            }
        }
        return new BiasEquations(matrix, rhs);
    }

    private static BiasEquations diodeBiasEquations(List<Branch> branches, Map<Integer, BiasDiode> diodes,
            List<BehaviouralDevice> sources, BiasEquations fixed, Complex[] bias) {
        var matrix = new Complex[fixed.matrix.length][];
        for (int row = 0; row < matrix.length; row++) matrix[row] = fixed.matrix[row].clone();
        var rhs = fixed.rhs.clone();
        for (var entry : diodes.entrySet()) {
            var branch = branches.get(entry.getKey());
            double voltage = branchVoltage(bias, branch);
            var point = entry.getValue().at(voltage);
            double conductance = point.conductance();
            double offset = Math.fma(-conductance, voltage, point.current());
            stamp(matrix, rhs, branch.withConductance(conductance), Complex.ZERO, 0);
            stampCurrent(rhs, branch.positive, branch.negative, new Complex(offset, 0));
        }
        for (var source : sources) source.stampBias(matrix, rhs, branches.get(source.branch), bias);
        return new BiasEquations(matrix, rhs);
    }

    private static double branchVoltage(Complex[] bias, Branch branch) {
        return at(bias, branch.positive).real() - at(bias, branch.negative).real();
    }

    private static double voltageUncertainty(double a, double b, double reference) {
        return 128 * Math.ulp(Math.max(1, Math.max(Math.abs(reference), Math.max(Math.abs(a), Math.abs(b)))));
    }

    private static void verifyBiasLaws(List<Branch> branches, List<Integer> indices,
            List<DiodeOperatingPoint> diodes, Complex[] bias, Complex[] correction) {
        double[] sums = new double[bias.length], bounds = new double[bias.length];
        for (int i = 0; i < branches.size(); i++) {
            var branch = branches.get(i);
            int diode = indices.indexOf(i);
            double vp = at(bias, branch.positive).real(), vn = at(bias, branch.negative).real();
            double error = voltageUncertainty(vp, vn, branch.dc)
                    + 8 * (at(correction, branch.positive).abs() + at(correction, branch.negative).abs());
            double current;
            if (diode >= 0) {
                var point = diodes.get(diode);
                current = point.currentA;
                error *= point.conductanceS;
            } else if (branch.capacitance > 0) {
                current = at(bias, branch.currentRow).real();
                if (current != 0) throw new IllegalArgumentException("The DC capacitor current is not zero.");
            } else {
                current = branchCurrent(bias, Complex.ZERO, branch.withExcitation(branch.dc)).real();
                if (branch.currentRow >= 0) {
                    double drive = branch.dc;
                    if (branch.immittance != null) {
                        double ohms = branch.immittance.evaluate(Complex.ZERO).real();
                        drive += ohms * current;
                        error += ohms * (128 * Math.ulp(Math.max(1, Math.abs(current))) + 8 * at(correction, branch.currentRow).abs());
                    }
                    if (branch.gain != null) {
                        drive += branch.gain.evaluate(Complex.ZERO).real()
                                * (at(bias, branch.sensePositive).real() - at(bias, branch.senseNegative).real());
                    }
                    if (Math.abs((vp - vn) - drive) > error) {
                        throw new IllegalArgumentException("DC voltage equation failed on " + branch.instance + ".");
                    }
                    error = 128 * Math.ulp(Math.max(1, Math.abs(current))) + 8 * at(correction, branch.currentRow).abs();
                } else if (branch.immittance != null) {
                    error *= branch.immittance.evaluate(Complex.ZERO).abs();
                } else if (branch.gain != null) {
                    double cp = at(bias, branch.sensePositive).real(), cn = at(bias, branch.senseNegative).real();
                    error = branch.gain.evaluate(Complex.ZERO).abs() * (voltageUncertainty(cp, cn, 0)
                            + 8 * (at(correction, branch.sensePositive).abs() + at(correction, branch.senseNegative).abs()));
                }
            }
            checkFinite(new Complex(current, error));
            accumulateBiasCurrent(sums, bounds, branch.positive, current, error);
            accumulateBiasCurrent(sums, bounds, branch.negative, -current, error);
        }
        for (int i = 0; i < sums.length; i++) {
            if (Math.abs(sums[i]) > bounds[i]) {
                throw new IllegalArgumentException("DC diode bias failed current balance.");
            }
        }
    }

    private static void accumulateBiasCurrent(double[] sums, double[] bounds, int row, double current, double error) {
        if (row < 0) return;
        sums[row] += current;
        bounds[row] += error;
    }

    private static void validateGroundPaths(List<Node> nodes, List<Branch> branches, int voltageRows) {
        // Only the two current-carrying terminals connect a branch to ground.
        var neighbors = new ArrayList<List<Integer>>(voltageRows + 1);
        for (int i = 0; i <= voltageRows; i++) neighbors.add(new ArrayList<>());
        for (var branch : branches) {
            if (branch.currentRow < 0 && branch.immittance == null) continue;
            int positive = branch.positive + 1, negative = branch.negative + 1;
            neighbors.get(positive).add(negative);
            neighbors.get(negative).add(positive);
        }
        var pending = new ArrayDeque<Integer>();
        var reachable = new boolean[voltageRows + 1];
        pending.add(0);
        reachable[0] = true;
        while (!pending.isEmpty()) {
            for (int next : neighbors.get(pending.removeFirst())) {
                if (!reachable[next]) {
                    reachable[next] = true;
                    pending.add(next);
                }
            }
        }
        for (var node : nodes) {
            if (!reachable[node.row + 1]) {
                throw new IllegalArgumentException("Connect the floating AC group " + node.group.id() + " to ground.");
            }
        }
    }

    private static IllegalArgumentException wrongLaw(AcComponent component) {
        return new IllegalArgumentException("Invalid AC law for " + component.instance());
    }

    private static AcComponent legacy(CircuitModel.ComponentData component, SpicePorts type) {
        double[] values = component.getNumericParameters();
        AcComponent.Law law;
        if (type == SpicePorts.VOLTAGE && values.length > 1) {
            law = new AcComponent.Voltage(Double.toString(values[1]), "", "0", "0");
        } else if ((type == SpicePorts.RES || type == SpicePorts.CAP) && values.length > 0) {
            law = new AcComponent.Passive(Double.toString(values[0]));
        } else {
            throw new IllegalArgumentException("Missing AC law for " + component.getName());
        }
        return new AcComponent(component.getName(), List.of(), false, law);
    }

    public AcResult execute() {
        return execute(java.util.function.IntUnaryOperator.identity(), java.util.function.IntUnaryOperator.identity());
    }

    // A test can redirect a complete acquired producer while keeping the requested trace label.
    AcResult execute(java.util.function.IntUnaryOperator voltageProducer, java.util.function.IntUnaryOperator currentProducer) {
        checkCancellation();
        var voltage = samples(nodes.size());
        var current = samples(branches.size());
        var terminalCurrent = new LinkedHashMap<AcResult.SourceMember, List<Complex>>();
        for (var bipolar : bipolarStamps) {
            for (var terminal : bipolar.device.terminals) terminalCurrent.put(terminal, new ArrayList<>());
        }
        var residuals = new ArrayList<Double>();
        // Each frequency is an independent solve. A block keeps the first failure and a stop request in frequency order.
        for (int from = 0; from < frequencies.length; from += BLOCK) {
            checkCancellation();
            var points = IntStream.range(from, Math.min(from + BLOCK, frequencies.length)).parallel()
                    .mapToObj(i -> solvePoint(frequencies[i])).toList();
            for (var point : points) {
                if (point.failure != null) throw point.failure;
                residuals.add(point.residual);
                for (int i = 0; i < nodes.size(); i++) voltage.get(i).add(point.voltage[i]);
                for (int i = 0; i < branches.size(); i++) current.get(i).add(point.current[i]);
                int next = 0;
                for (var samples : terminalCurrent.values()) samples.add(point.terminalCurrent[next++]);
            }
        }
        checkCancellation();
        var voltages = new ArrayList<AcResult.VoltageTrace>();
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            if (node.members.isEmpty()) continue;
            var members = node.members.stream().sorted(Comparator.comparing(AcResult.Member::instance)
                    .thenComparingInt(AcResult.Member::spiceOrder)).toList();
            int acquiredIndex = voltageProducer.applyAsInt(i);
            var acquired = nodes.get(acquiredIndex);
            voltages.add(new AcResult.VoltageTrace("runtime-group-" + node.group.id(), node.row == -1, members,
                    List.copyOf(node.aliases), voltage.get(acquiredIndex), traceBindings.sourceMembers(acquired.group.terminals()),
                    acquired.group.canonicalLabel(), "runtime-group-" + acquired.group.id()));
        }
        var currents = new ArrayList<AcResult.CurrentTrace>();
        for (int i = 0; i < branches.size(); i++) {
            int acquiredIndex = currentProducer.applyAsInt(i);
            currents.add(new AcResult.CurrentTrace(branches.get(i).instance, current.get(acquiredIndex),
                    traceBindings.positive(acquiredIndex), traceBindings.negative(acquiredIndex),
                    branches.get(acquiredIndex).instance));
        }
        for (var bipolar : bipolarStamps) {
            for (int terminal = 0; terminal < 3; terminal++) {
                String name = bipolar.device.instance + " " + List.of("collector", "base", "emitter").get(terminal);
                var member = bipolar.device.terminals.get(terminal);
                currents.add(new AcResult.CurrentTrace(name, terminalCurrent.get(member), member, null, name));
            }
        }
        return new AcResult(Arrays.stream(frequencies).boxed().toList(), voltages, currents, residuals, size,
                hierarchical ? traceBindings.result(current, terminalCurrent, frequencies.length) : null);
    }

    private static final int BLOCK = 256; // Frequencies between two checks for a stop request

    private record Point(double residual, Complex[] voltage, Complex[] current, Complex[] terminalCurrent,
                         IllegalArgumentException failure) { }

    private Point solvePoint(double frequency) {
        try {
            var s = new Complex(0, 2 * Math.PI * frequency);
            Complex[][] matrix = new Complex[size][size];
            for (var row : matrix) Arrays.fill(row, Complex.ZERO);
            Complex[] rhs = new Complex[size];
            Arrays.fill(rhs, Complex.ZERO);
            for (var branch : branches) stamp(matrix, rhs, branch, s, frequency);
            for (var mutual : mutuals) mutual.stamp(matrix, s);
            for (var bipolar : bipolarStamps) bipolar.stamp(matrix, s);
            for (var source : behaviouralStamps) source.stamp(matrix);
            Complex[] x = solve(matrix, rhs);
            double eta = residual(matrix, rhs, x);
            if (eta > 1e-12) throw new IllegalArgumentException("The AC backward residual exceeds 1e-12.");
            var voltage = new Complex[nodes.size()];
            for (int i = 0; i < voltage.length; i++) voltage[i] = at(x, nodes.get(i).row);
            var current = new Complex[branches.size()];
            for (int i = 0; i < current.length; i++) {
                Complex value = behaviouralCurrent(i, x);
                current[i] = value == null ? branchCurrent(x, s, branches.get(i)) : value;
                checkFinite(current[i]);
            }
            var terminalCurrent = new Complex[3 * bipolarStamps.size()];
            for (int i = 0; i < terminalCurrent.length; i++) {
                var bipolar = bipolarStamps.get(i / 3);
                terminalCurrent[i] = bipolar.device.terminalCurrent(bipolar.point, s, x, i % 3);
                checkFinite(terminalCurrent[i]);
            }
            return new Point(eta, voltage, current, terminalCurrent, null);
        } catch (IllegalArgumentException error) {
            return new Point(0, null, null, null,
                    new IllegalArgumentException("AC at " + frequency + " Hz: " + error.getMessage(), error));
        }
    }

    /** @return the small-signal current of a behavioural current source, or null for any other branch */
    private Complex behaviouralCurrent(int branch, Complex[] x) {
        for (var source : behaviouralStamps) {
            if (source.device.branch == branch && source.source.currentRow < 0) return source.current(x);
        }
        return null;
    }

    private static void checkCancellation() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("The AC analysis was stopped.");
    }

    private static List<List<Complex>> samples(int size) {
        var samples = new ArrayList<List<Complex>>(size);
        for (int i = 0; i < size; i++) samples.add(new ArrayList<>());
        return samples;
    }

    private static Complex branchCurrent(Complex[] x, Complex s, Branch branch) {
        if (branch.currentRow >= 0) return x[branch.currentRow];
        if (branch.gain != null) return branch.gain.evaluate(s).multiply(
                at(x, branch.sensePositive).subtract(at(x, branch.senseNegative)));
        if (branch.immittance != null) return branch.immittance.evaluate(s).multiply(
                at(x, branch.positive).subtract(at(x, branch.negative)));
        return branch.excitation;
    }

    private static void stamp(Complex[][] a, Complex[] b, Branch branch, Complex s, double frequency) {
        int p = branch.positive, n = branch.negative, i = branch.currentRow;
        if (i < 0 && branch.gain != null) {
            Complex gm = branch.gain.evaluate(s);
            add(a, p, branch.sensePositive, gm);
            add(a, p, branch.senseNegative, gm.scale(-1));
            add(a, n, branch.sensePositive, gm.scale(-1));
            add(a, n, branch.senseNegative, gm);
        } else if (i < 0 && branch.immittance == null) {
            stampCurrent(b, p, n, branch.excitation);
        } else if (i < 0) {
            Complex y = branch.immittance.evaluate(s);
            add(a, p, p, y);
            add(a, n, n, y);
            add(a, p, n, y.scale(-1));
            add(a, n, p, y.scale(-1));
        } else {
            add(a, p, i, Complex.ONE);
            add(a, n, i, Complex.ONE.scale(-1));
            add(a, i, p, Complex.ONE);
            add(a, i, n, Complex.ONE.scale(-1));
            if (branch.capacitance > 0) {
                // Vp - Vn = I / (j * omega * C). Keep I as a solved unknown.
                add(a, i, i, new Complex(0, capacitiveReactance(frequency, branch)));
            }
            if (branch.immittance != null) add(a, i, i, branch.immittance.evaluate(s).scale(-1));
            if (branch.gain != null) {
                Complex h = branch.gain.evaluate(s);
                add(a, i, branch.sensePositive, h.scale(-1));
                add(a, i, branch.senseNegative, h);
            }
            if (branch.sense != null) add(a, i, branch.sense.row, branch.sense.impedance.evaluate(s).scale(-1));
            b[i] = branch.excitation;
        }
    }

    private static void stampCurrent(Complex[] rhs, int positive, int negative, Complex excitation) {
        if (positive >= 0) rhs[positive] = rhs[positive].subtract(excitation);
        if (negative >= 0) rhs[negative] = rhs[negative].add(excitation);
    }

    private static double capacitiveReactance(double frequency, Branch branch) {
        // Scale before multiplication so that even a subnormal reciprocal can be represented.
        int frequencyExponent = Math.getExponent(frequency);
        int capacitanceExponent = Math.getExponent(branch.capacitance);
        double scaledFrequency = Math.scalb(frequency, -frequencyExponent);
        double scaledCapacitance = Math.scalb(branch.capacitance, -capacitanceExponent);
        double reactance = Math.scalb(1 / (2 * Math.PI * scaledFrequency * scaledCapacitance),
                -frequencyExponent - capacitanceExponent);
        if (!Double.isFinite(reactance) || reactance == 0) {
            throw new IllegalArgumentException("The AC capacitor reactance is outside numeric range on " + branch.instance);
        }
        return reactance;
    }

    private static void add(Complex[][] a, int row, int col, Complex value) {
        if (row >= 0 && col >= 0) a[row][col] = a[row][col].add(value);
    }

    private static Complex at(Complex[] vector, int row) { return row < 0 ? Complex.ZERO : vector[row]; }

    private static Complex[] solve(Complex[][] a, Complex[] b) {
        int n = b.length;
        double[][] block = new double[2 * n][2 * n];
        double[] realRhs = new double[2 * n];
        for (int i = 0; i < n; i++) {
            checkFinite(b[i]);
            realRhs[i] = b[i].real();
            realRhs[i + n] = b[i].imaginary();
            for (int j = 0; j < n; j++) {
                checkFinite(a[i][j]);
                block[i][j] = block[i + n][j + n] = a[i][j].real();
                block[i + n][j] = a[i][j].imaginary();
                block[i][j + n] = -a[i][j].imaginary();
            }
        }
        EquilibratedRank.requireFullRank(block);
        checkCancellation();
        var factor = new LUDecomposition(new Matrix(block));
        if (!factor.isNonsingular()) throw new IllegalArgumentException("The AC network is singular.");
        for (var triangular : List.of(factor.getL(), factor.getU())) {
            for (var row : triangular.getArray()) {
                for (double entry : row) {
                    if (!Double.isFinite(entry)) throw new IllegalArgumentException("The AC factorization is nonfinite.");
                }
            }
        }
        double[] solved = factor.solve(new Matrix(realRhs, 2 * n)).getColumnPackedCopy();
        Complex[] x = new Complex[n];
        for (int i = 0; i < n; i++) {
            x[i] = new Complex(solved[i], solved[i + n]);
            checkFinite(x[i]);
        }
        return x;
    }

    static double residual(Complex[][] a, Complex[] b, Complex[] x) {
        double aNorm = 0, bNorm = 0, xNorm = 0, error = 0;
        for (int i = 0; i < b.length; i++) {
            double rowSum = 0;
            Complex value = Complex.ZERO;
            for (int j = 0; j < b.length; j++) {
                rowSum += a[i][j].abs();
                value = value.add(a[i][j].multiply(x[j]));
            }
            aNorm = Math.max(aNorm, rowSum);
            bNorm = Math.max(bNorm, b[i].abs());
            xNorm = Math.max(xNorm, x[i].abs());
            error = Math.max(error, value.subtract(b[i]).abs());
        }
        double denominator = aNorm * xNorm + bNorm;
        if (!Double.isFinite(denominator) || !Double.isFinite(error) || denominator == 0 && error != 0) {
            throw new IllegalArgumentException("The AC residual is invalid.");
        }
        return denominator == 0 ? 0 : error / denominator;
    }

    private static void checkFinite(Complex value) {
        if (!value.finite()) throw new IllegalArgumentException("The AC calculation is nonfinite.");
    }
}
