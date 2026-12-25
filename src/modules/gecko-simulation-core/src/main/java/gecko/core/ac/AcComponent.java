package gecko.core.ac;

import gecko.core.allg.TechFormat;
import gecko.core.io.AcMetadataCodec;
import gecko.core.io.SpicePorts;
import gecko.core.io.importer.SpiceValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;

/** Source identity and active constitutive law owned by one component. */
public record AcComponent(String instance, List<Integer> spiceOrders, List<String> aliases, boolean mirrored, Law law) {
    public AcComponent {
        if (instance.isBlank() || law == null) throw new IllegalArgumentException("Require an instance and its law.");
        spiceOrders = List.copyOf(spiceOrders);
        var expectedOrders = terminalOrders(law);
        if (!spiceOrders.equals(expectedOrders)) throw new IllegalArgumentException("Invalid source terminal order.");
        aliases = List.copyOf(aliases);
    }

    public AcComponent(String instance, List<String> aliases, boolean mirrored, Law law) {
        this(instance, terminalOrders(law), aliases, mirrored, law);
    }

    private static List<Integer> terminalOrders(Law law) {
        return IntStream.rangeClosed(1, law.terminalCount()).boxed().toList();
    }

    /** One way to execute a circuit. A law admits a mode or the mode refuses its component. */
    public enum RunMode { AC, CORE_TRANSIENT, LEGACY }

    /** One device law. It states every fact that its callers need, so a new law does not compile without them (ADR-0034). */
    public sealed interface Law permits Passive, LossyCapacitor, AcResistance, Inductance, Voltage, Current, Controlled, Transconductance, TransmissionLine, IdealDiode, ExponentialDiode, Bipolar, Mosfet, Behavioural, Charge {
        /** The name of the law in a message to the user. */
        String displayName();

        int terminalCount();

        /** The saved tag and then the saved fields. Circuit files keep both, so a saved tag never changes its meaning. */
        List<String> savedFields();

        /** Refuses a law whose expressions are not valid with these parameters. */
        void validate(Map<String, String> parameters);

        /** The indices of the native block parameters that this law sets. */
        List<Integer> nativeSlots();

        /** One value for each native slot. */
        default double[] nativeValues(Map<String, String> parameters, String instance) { return new double[0]; }

        /** The run modes that can execute this law. */
        Set<RunMode> runModes();

        /** The lines that a schematic shows beside a component of this type. An invalid expression is refused. */
        List<String> labels(Map<String, String> parameters, SpicePorts type);

        /** The message for a component whose law does not admit the run mode. */
        default String refusal(RunMode mode, String component) {
            String remedy = mode == RunMode.AC ? "Use transient analysis"
                    : mode == RunMode.LEGACY && runModes().contains(RunMode.CORE_TRANSIENT) ? "Use the Core backend"
                    : "Use AC analysis";
            return remedy + " for " + displayName() + " " + component + ".";
        }
    }

    /** The native parameters of an open semiconductor. The device iteration owns the whole law of such an element. */
    public static double[] openDeviceParameters() {
        return new double[]{1e12, 0, 1e-6, 1e12, 0, 0, 0, 0, 0, 0, 0, 0, 1};
    }

    private static String engineering(double value) { return new TechFormat().formatENG(value, 4); }

    private static String engineering(String expression, Map<String, String> parameters) {
        return engineering(SpiceValue.evaluate(expression, parameters));
    }

    private static void validateSource(String dc, String magnitude, String phaseDegrees, Map<String, String> parameters) {
        SpiceValue.evaluate(dc, parameters);
        SpiceValue.evaluate(phaseDegrees, parameters);
        if (SpiceValue.evaluate(magnitude, parameters) < 0) throw new IllegalArgumentException("Require a nonnegative AC magnitude.");
    }

    /**
     * Reads the fields after one saved tag. {@code aliasPerTerminal} means that exactly one alias for each terminal
     * must follow the fields.
     */
    public record SavedForm(int fieldCount, boolean aliasPerTerminal, Function<List<String>, Law> reader) {
        private SavedForm(int fieldCount, Function<List<String>, Law> reader) {
            this(fieldCount, false, reader);
        }
    }

    /** Every saved tag. {@code EXPONENTIAL_DIODE_V1} is only read. */
    private static final Map<String, SavedForm> SAVED_FORMS = Map.ofEntries(
            Map.entry("PASSIVE", new SavedForm(1, f -> new Passive(f.get(0)))),
            Map.entry("HELD_CAPACITOR_V1", new SavedForm(2, f -> new Passive(f.get(0), f.get(1)))),
            Map.entry("LOSSY_CAPACITOR_V1", new SavedForm(3, f -> new LossyCapacitor(f.get(0), f.get(1), f.get(2)))),
            Map.entry("AC_RESISTANCE_V1", new SavedForm(2, f -> new AcResistance(f.get(0), f.get(1)))),
            Map.entry("INDUCTANCE", new SavedForm(2, f -> new Inductance(f.get(0), f.get(1)))),
            Map.entry("INDUCTANCE_ORIGIN_V1", new SavedForm(6, true, Inductance::readWithOrigin)),
            Map.entry("VOLTAGE", new SavedForm(4, f -> new Voltage(f.get(0), f.get(1), f.get(2), f.get(3)))),
            Map.entry("CURRENT", new SavedForm(3, f -> new Current(f.get(0), f.get(1), f.get(2)))),
            Map.entry("GAIN", new SavedForm(1, f -> new Controlled(f.get(0), false))),
            Map.entry("LAPLACE", new SavedForm(1, f -> new Controlled(f.get(0), true))),
            Map.entry("VCCS_V1", new SavedForm(1, f -> new Transconductance(f.get(0)))),
            Map.entry("TRANSMISSION_LINE_V1", new SavedForm(2, f -> new TransmissionLine(f.get(0), f.get(1)))),
            Map.entry("IDEAL_DIODE_V1", new SavedForm(5, f -> new IdealDiode(f.get(0), f.get(1), f.get(2), f.get(3),
                    AcInputOrigin.valueOf(f.get(4))))),
            Map.entry("IDEAL_DIODE_V2", new SavedForm(7, f -> new IdealDiode(f.get(0), f.get(1), f.get(2), f.get(3),
                    f.get(4), f.get(5), AcInputOrigin.valueOf(f.get(6))))),
            Map.entry("EXPONENTIAL_DIODE_V1", new SavedForm(5, f -> new ExponentialDiode(f.get(0), f.get(1), f.get(2),
                    f.get(3), f.get(4)))),
            Map.entry("EXPONENTIAL_DIODE_V2", new SavedForm(8, f -> new ExponentialDiode(f.get(0), f.get(1), f.get(2),
                    f.get(3), f.get(4), f.get(5), f.get(6), f.get(7)))),
            Map.entry("EXPONENTIAL_DIODE_V3", new SavedForm(10, f -> new ExponentialDiode(f.get(0), f.get(1), f.get(2),
                    f.get(3), f.get(4), f.get(5), f.get(6), f.get(7), f.get(8), f.get(9)))),
            Map.entry("EXPONENTIAL_DIODE_V4", new SavedForm(11, f -> new ExponentialDiode(f.get(0), f.get(1), f.get(2),
                    f.get(3), f.get(4), f.get(5), f.get(6), f.get(7), f.get(8), f.get(9)).withGmin(f.get(10)))),
            Map.entry("EXPONENTIAL_DIODE_V5", new SavedForm(14, f -> new ExponentialDiode(f.get(0), f.get(1), f.get(2),
                    f.get(3), f.get(4), f.get(5), f.get(6), f.get(7), f.get(8), f.get(9)).withGmin(f.get(10))
                    .withHighInjection(f.get(11), f.get(12), f.get(13)))),
            Map.entry("EXPONENTIAL_DIODE_TRANSIENT_V1", new SavedForm(5, f -> new ExponentialDiode(f.get(0), f.get(1),
                    f.get(2), f.get(3), f.get(4), true))),
            Map.entry("EXPONENTIAL_DIODE_TRANSIENT_V2", new SavedForm(14, f -> new ExponentialDiode(f.get(0), f.get(1), f.get(2),
                    f.get(3), f.get(4), f.get(5), f.get(6), f.get(7), f.get(8), f.get(9)).withGmin(f.get(10))
                    .withHighInjection(f.get(11), f.get(12), f.get(13)).forTransient())),
            Map.entry("EXPONENTIAL_DIODE_TRANSIENT_V3", new SavedForm(17, f -> new ExponentialDiode(f.get(0), f.get(1), f.get(2),
                    f.get(3), f.get(4), f.get(5), f.get(6), f.get(7), f.get(8), f.get(9)).withGmin(f.get(10))
                    .withHighInjection(f.get(11), f.get(12), f.get(13)).withBreakdown(f.get(14), f.get(15), f.get(16)).forTransient())),
            Map.entry("BIPOLAR_V1", new SavedForm(4, f -> new Bipolar(f.get(0), isFirst(f.get(1), "PNP", "NPN"), f.get(2),
                    AcMetadataCodec.decodeParameters(f.get(3))))),
            Map.entry("MOSFET_TRANSIENT_V1", new SavedForm(5, f -> new Mosfet(f.get(0), isFirst(f.get(1), "PMOS", "NMOS"),
                    f.get(2), f.get(3), AcMetadataCodec.decodeParameters(f.get(4))))),
            Map.entry("BEHAVIOURAL_V1", new SavedForm(2, f -> new Behavioural(f.get(1), isFirst(f.get(0), "I", "V")))),
            Map.entry("CHARGE_V1", new SavedForm(1, f -> new Charge(f.get(0)))));

    /** Finds the reader of a saved tag. */
    public static SavedForm savedForm(String tag) {
        var form = SAVED_FORMS.get(tag);
        if (form == null) throw new IllegalArgumentException("Unsupported IPES component law: " + tag);
        return form;
    }

    private static boolean isFirst(String field, String first, String second) {
        if (!field.equals(first) && !field.equals(second)) {
            throw new IllegalArgumentException("Invalid or unsupported versioned AC field.");
        }
        return field.equals(first);
    }

    /** An opt-in LTspice charge-defined capacitor, {@code Q = expression} of probes, for AC only (ADR-0033). */
    public record Charge(String expression) implements Law {
        public Charge {
            if (expression.isBlank()) throw new IllegalArgumentException("Enter a capacitor charge expression.");
        }

        public SpiceValue.Behaviour compile(Map<String, String> parameters) {
            return SpiceValue.behaviour(expression, parameters);
        }

        @Override public String displayName() { return "charge-defined capacitor"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 2; }
        @Override public List<String> savedFields() { return List.of("CHARGE_V1", expression); }
        @Override public void validate(Map<String, String> parameters) { compile(parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(); }
        @Override public List<String> labels(Map<String, String> scope, SpicePorts type) { return List.of("Q = " + expression); }
    }

    /** An opt-in LTspice behavioural source: {@code V = expression} or, when {@code current}, {@code I = expression} (ADR-0033). */
    public record Behavioural(String expression, boolean current) implements Law {
        public Behavioural {
            if (expression.isBlank()) throw new IllegalArgumentException("Enter a behavioural source expression.");
        }

        public SpiceValue.Behaviour compile(Map<String, String> parameters) {
            return SpiceValue.behaviour(expression, parameters);
        }

        @Override public String displayName() { return "behavioural source"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC, RunMode.CORE_TRANSIENT); }
        @Override public int terminalCount() { return 2; }
        @Override public List<String> savedFields() { return List.of("BEHAVIOURAL_V1", current ? "I" : "V", expression); }
        @Override public void validate(Map<String, String> parameters) { compile(parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(); }
        @Override public List<String> labels(Map<String, String> scope, SpicePorts type) { return List.of((current ? "I = " : "V = ") + expression); }
    }

    /**
     * A resistor or a capacitor.
     *
     * @param initial the voltage at which LTspice {@code IC=} holds a capacitor in the DC bias (ADR-0041), or empty
     */
    public record Passive(String expression, String initial) implements Law {
        public Passive(String expression) { this(expression, ""); }

        @Override public String displayName() { return "passive element"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.values()); }
        @Override public int terminalCount() { return 2; }
        @Override public List<String> savedFields() { return initial.isEmpty() ? List.of("PASSIVE", expression) : List.of("HELD_CAPACITOR_V1", expression, initial); }

        @Override
        public void validate(Map<String, String> parameters) {
            if (SpiceValue.evaluate(expression, parameters) <= 0) throw new IllegalArgumentException("Require a positive component value.");
            if (!initial.isEmpty()) SpiceValue.evaluate(initial, parameters);
        }

        @Override public List<Integer> nativeSlots() { return initial.isEmpty() ? List.of(0) : List.of(0, 1); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            double value = SpiceValue.requirePositivePassive(SpiceValue.evaluate(expression, parameters), instance);
            return initial.isEmpty() ? new double[]{value} : new double[]{value, SpiceValue.evaluate(initial, parameters)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            String value = engineering(expression, parameters);
            if (!initial.isEmpty()) return List.of("C = " + value + " F", "IC = " + engineering(initial, parameters) + " V");
            return List.of(type == SpicePorts.RES ? "R = " + value + " Ω" : "C = " + value + " F");
        }
    }

    /**
     * A capacitor with the LTspice attributes {@code Rser} and {@code Rpar}. The parallel resistance connects the two
     * terminals, thus it is not in series with {@code Rser}. The current includes the current of both resistances.
     * The capacitance can be negative, as in LTspice, because an AC analysis stays linear with it.
     *
     * @param series the series resistance, or empty for 0 Ω
     * @param parallel the parallel resistance, or empty for no resistance
     */
    public record LossyCapacitor(String expression, String series, String parallel) implements Law {
        public SpiceValue.Transfer admittance(Map<String, String> parameters) {
            double farads = SpiceValue.evaluate(expression, parameters);
            double rser = series.isEmpty() ? 0 : SpiceValue.evaluate(series, parameters);
            double rpar = parallel.isEmpty() ? Double.POSITIVE_INFINITY : SpiceValue.evaluate(parallel, parameters);
            if (farads == 0 || !(rser >= 0) || !(rpar > 0)) {
                throw new IllegalArgumentException("Require a nonzero capacitance, a positive Rpar, and a nonnegative Rser.");
            }
            return s -> s.scale(farads).divide(s.scale(farads * rser).add(Complex.ONE)).add(new Complex(1 / rpar, 0));
        }

        @Override public String displayName() { return "capacitor for AC analysis"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 2; }
        @Override public List<String> savedFields() { return List.of("LOSSY_CAPACITOR_V1", expression, series, parallel); }
        @Override public void validate(Map<String, String> parameters) { admittance(parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(0); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return new double[]{SpiceValue.evaluate(expression, parameters)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            var labels = new ArrayList<>(List.of("C = " + engineering(expression, parameters) + " F"));
            if (!series.isEmpty()) labels.add("Rser = " + engineering(series, parameters) + " Ω");
            if (!parallel.isEmpty()) labels.add("Rpar = " + engineering(parallel, parameters) + " Ω");
            return labels;
        }
    }

    /** A resistor with the LTspice attribute {@code ac}: the bias uses the first value and the AC solution the second. */
    public record AcResistance(String expression, String acExpression) implements Law {
        public SpiceValue.Transfer admittance(Map<String, String> parameters) {
            double bias = SpiceValue.evaluate(expression, parameters), ac = SpiceValue.evaluate(acExpression, parameters);
            if (!(bias > 0) || !(ac > 0)) throw new IllegalArgumentException("Require a positive resistance and AC resistance.");
            return s -> new Complex(1 / (s.equals(Complex.ZERO) ? bias : ac), 0);
        }

        @Override public String displayName() { return "resistor with an AC value"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 2; }
        @Override public List<String> savedFields() { return List.of("AC_RESISTANCE_V1", expression, acExpression); }
        @Override public void validate(Map<String, String> parameters) { admittance(parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(0); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return new double[]{SpiceValue.requirePositivePassive(SpiceValue.evaluate(expression, parameters), instance)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            return List.of("R = " + engineering(expression, parameters) + " Ω", "AC R = " + engineering(acExpression, parameters) + " Ω");
        }
    }

    public record Inductance(String expression, Resistance resistance, AcInputOrigin origin) implements Law {
        public Inductance {
            Objects.requireNonNull(resistance);
            Objects.requireNonNull(origin);
            if (expression.isBlank() || resistance instanceof ImportedDefault && !origin.tested()) {
                throw new IllegalArgumentException("Require a valid AC inductor law.");
            }
        }

        public Inductance(String expression, String seriesResistance) {
            this(expression, new ExplicitResistance(seriesResistance), AcInputOrigin.LEGACY);
        }

        public EvaluatedInductance evaluate(Map<String, String> parameters) {
            double inductance = SpiceValue.evaluate(expression, parameters);
            double ohms = resistance instanceof ExplicitResistance explicit
                    ? SpiceValue.evaluate(explicit.expression(), parameters) : origin.defaultSeriesResistance();
            if (!Double.isFinite(inductance) || inductance <= 0 || !Double.isFinite(ohms)
                    || ohms < 0 || ohms == 0 && !origin.tested()) {
                throw new IllegalArgumentException("Inductance or series resistance is outside the AC law domain.");
            }
            ResistanceMode mode = resistance instanceof ImportedDefault ? ResistanceMode.IMPORTED_DEFAULT
                    : ohms == 0 ? ResistanceMode.EXPLICIT_ZERO : ResistanceMode.EXPLICIT_POSITIVE;
            return new EvaluatedInductance(inductance, ohms, mode);
        }

        @Override public String displayName() { return "AC inductor"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 2; }

        @Override
        public List<String> savedFields() {
            String explicit = resistance instanceof ExplicitResistance series ? series.expression() : null;
            if (origin == AcInputOrigin.LEGACY) return List.of("INDUCTANCE", expression, explicit);
            return List.of("INDUCTANCE_ORIGIN_V1", expression, origin.name(), origin.profileId(), origin.configurationSha256(),
                    explicit == null ? "DEFAULT" : "EXPLICIT", explicit == null ? "" : explicit);
        }

        private static Law readWithOrigin(List<String> fields) {
            var origin = AcInputOrigin.decode(fields.get(1), fields.get(2), fields.get(3));
            boolean explicit = isFirst(fields.get(4), "EXPLICIT", "DEFAULT");
            if (origin == AcInputOrigin.LEGACY || !explicit && !fields.get(5).isEmpty()) {
                throw new IllegalArgumentException("Invalid or unsupported versioned AC field.");
            }
            return new Inductance(fields.get(0), explicit ? new ExplicitResistance(fields.get(5)) : new ImportedDefault(), origin);
        }

        @Override public void validate(Map<String, String> parameters) { evaluate(parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(0); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return new double[]{origin.tested() ? evaluate(parameters).henries()
                    : SpiceValue.requirePositivePassive(SpiceValue.evaluate(expression, parameters), instance)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            var value = evaluate(parameters);
            return List.of("L = " + engineering(value.henries()) + " H",
                    "Rser = " + engineering(value.ohms()) + " Ω (" + value.mode().label() + ")");
        }
    }

    public sealed interface Resistance permits ImportedDefault, ExplicitResistance { }
    public record ImportedDefault() implements Resistance { }
    public record ExplicitResistance(String expression) implements Resistance {
        public ExplicitResistance {
            if (expression.isBlank()) throw new IllegalArgumentException("Enter a series resistance expression.");
        }
    }
    public enum ResistanceMode {
        IMPORTED_DEFAULT("Imported default"),
        EXPLICIT_ZERO("Explicit zero"),
        EXPLICIT_POSITIVE("Explicit positive");

        private final String label;
        ResistanceMode(String label) { this.label = label; }
        public String label() { return label; }
    }
    public record EvaluatedInductance(double henries, double ohms, ResistanceMode mode) { }

    public record Voltage(String dc, String waveform, String magnitude, String phaseDegrees) implements Law {
        @Override public String displayName() { return "voltage source"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.values()); }
        @Override public int terminalCount() { return 2; }
        @Override public List<String> savedFields() { return List.of("VOLTAGE", dc, waveform, magnitude, phaseDegrees); }
        @Override public void validate(Map<String, String> parameters) { validateSource(dc, magnitude, phaseDegrees, parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(1); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return new double[]{SpiceValue.evaluate(dc, parameters)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            if (SpiceValue.evaluate(magnitude, parameters) == 0) return List.of("DC " + engineering(dc, parameters) + " V");
            return List.of("AC " + engineering(magnitude, parameters) + " V ∠ " + engineering(phaseDegrees, parameters) + "°");
        }
    }

    public record Current(String dc, String magnitude, String phaseDegrees) implements Law {
        @Override public String displayName() { return "current source"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.values()); }
        @Override public int terminalCount() { return 2; }
        @Override public List<String> savedFields() { return List.of("CURRENT", dc, magnitude, phaseDegrees); }
        @Override public void validate(Map<String, String> parameters) { validateSource(dc, magnitude, phaseDegrees, parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(1); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return new double[]{SpiceValue.evaluate(dc, parameters)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            return List.of("AC " + engineering(magnitude, parameters) + " A ∠ " + engineering(phaseDegrees, parameters) + "°");
        }
    }

    /** A lossless transmission line with the SPICE terminals of port 1 and then of port 2 (ADR-0042). */
    public record TransmissionLine(String impedance, String delay) implements Law {
        public TransmissionLine {
            if (impedance.isBlank() || delay.isBlank()) throw new IllegalArgumentException("Require Z0 and Td for a transmission line.");
        }

        /** @return the characteristic impedance in ohms */
        public double ohms(Map<String, String> parameters) { return positive(impedance, parameters, "Z0"); }

        /** @return the delay in seconds */
        public double seconds(Map<String, String> parameters) { return positive(delay, parameters, "Td"); }

        private static double positive(String expression, Map<String, String> parameters, String name) {
            double value = SpiceValue.evaluate(expression, parameters);
            if (!(value > 0)) throw new IllegalArgumentException("Require a positive " + name + " for a transmission line.");
            return value;
        }

        @Override public String displayName() { return "transmission line"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 4; }
        @Override public List<String> savedFields() { return List.of("TRANSMISSION_LINE_V1", impedance, delay); }
        @Override public List<Integer> nativeSlots() { return List.of(); }

        @Override
        public void validate(Map<String, String> parameters) {
            ohms(parameters);
            seconds(parameters);
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            return List.of("Z0 = " + engineering(ohms(parameters)) + " Ω", "Td = " + engineering(seconds(parameters)) + " s");
        }
    }

    /** A blank reverse voltage means no reverse breakdown. A blank reverse resistance means the on resistance. */
    public record IdealDiode(String modelName, String forwardVoltage, String onResistance, String offResistance,
                             String reverseVoltage, String reverseResistance, AcInputOrigin origin) implements Law {
        public IdealDiode(String modelName, String forwardVoltage, String onResistance, String offResistance, AcInputOrigin origin) {
            this(modelName, forwardVoltage, onResistance, offResistance, "", "", origin);
        }

        public IdealDiode {
            Objects.requireNonNull(origin);
            if (!modelName.matches("[A-Za-z0-9_.$+-]+") || forwardVoltage.isBlank()) {
                throw new IllegalArgumentException("Require an ideal diode model name and forward threshold.");
            }
            modelName = modelName.toLowerCase(Locale.ROOT);
            if (offResistance.isBlank() && !origin.tested()) {
                throw new IllegalArgumentException("Specify Roff or select the LTspice profile with known Gmin.");
            }
        }

        public EvaluatedDiode evaluate(Map<String, String> parameters) {
            double vfwd = SpiceValue.evaluate(forwardVoltage, parameters);
            double ron = onResistance.isBlank() ? 1e-3 : SpiceValue.evaluate(onResistance, parameters);
            double roff = offResistance.isBlank() ? 1e12 : SpiceValue.evaluate(offResistance, parameters);
            double gon = 1 / ron, goff = 1 / roff;
            if (vfwd < 0 || ron <= 0 || roff <= ron || !Double.isFinite(gon)
                    || !(goff > 0) || !Double.isFinite(vfwd * gon)) {
                throw new IllegalArgumentException("Require finite ideal diode coefficients and 0 < Ron < Roff.");
            }
            if (reverseVoltage.isBlank()) {
                if (!reverseResistance.isBlank()) throw new IllegalArgumentException("Require Vrev for the reverse resistance Rrev.");
                return new EvaluatedDiode(vfwd, ron, roff);
            }
            double vrev = SpiceValue.evaluate(reverseVoltage, parameters);
            double rrev = reverseResistance.isBlank() ? ron : SpiceValue.evaluate(reverseResistance, parameters);
            if (vrev < 0 || rrev <= 0 || roff <= rrev || !Double.isFinite(vrev / rrev)) {
                throw new IllegalArgumentException("Require a finite nonnegative Vrev and 0 < Rrev < Roff.");
            }
            return new EvaluatedDiode(vfwd, ron, roff, vrev, rrev);
        }

        @Override public String displayName() { return "ideal diode"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 2; }

        @Override
        public List<String> savedFields() {
            return reverseVoltage.isBlank()
                    ? List.of("IDEAL_DIODE_V1", modelName, forwardVoltage, onResistance, offResistance, origin.name())
                    : List.of("IDEAL_DIODE_V2", modelName, forwardVoltage, onResistance, offResistance, reverseVoltage,
                            reverseResistance, origin.name());
        }

        @Override public void validate(Map<String, String> parameters) { evaluate(parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(1, 2, 3); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            var diode = evaluate(parameters);
            return new double[]{diode.forwardVoltage(), diode.onResistance(), diode.offResistance()};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            return List.of(modelName + " Vfwd = " + engineering(evaluate(parameters).forwardVoltage()) + " V");
        }
    }

    /** Imported Level 1 MOSFET with drain, gate, and source terminals. */
    public record Mosfet(String modelName, boolean pChannel, String width, String length,
                         Map<String, String> parameters) implements Law {
        public Mosfet {
            requireLocalModelName(modelName);
            parameters = Map.copyOf(parameters);
        }

        public MosfetModel evaluate(Map<String, String> scope) {
            return MosfetModel.from(this, scope);
        }

        @Override public String displayName() { return "Level 1 MOSFET"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.CORE_TRANSIENT); }
        @Override public int terminalCount() { return 3; }

        @Override
        public List<String> savedFields() {
            return List.of("MOSFET_TRANSIENT_V1", modelName, pChannel ? "PMOS" : "NMOS", width, length,
                    AcMetadataCodec.encodeParameters(parameters));
        }

        @Override public void validate(Map<String, String> scope) { evaluate(scope); }
        @Override public List<Integer> nativeSlots() { return List.of(); }
        @Override public List<String> labels(Map<String, String> scope, SpicePorts type) { return List.of(modelName + (pChannel ? " (PMOS)" : " (NMOS)")); }
    }

    private static void requireLocalModelName(String modelName) {
        if (!modelName.matches("[A-Za-z0-9_.$+-]+")) {
            throw new IllegalArgumentException("Require a local semiconductor model name.");
        }
    }

    /** Imported nominal-temperature AC bipolar transistor with collector, base, and emitter terminals. */
    public record Bipolar(String modelName, boolean pnp, String area, Map<String, String> parameters) implements Law {
        public Bipolar {
            requireLocalModelName(modelName);
            parameters = Map.copyOf(parameters);
        }

        @Override public String displayName() { return "bipolar transistor"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 3; }

        @Override
        public List<String> savedFields() {
            return List.of("BIPOLAR_V1", modelName, pnp ? "PNP" : "NPN", area, AcMetadataCodec.encodeParameters(parameters));
        }

        @Override public void validate(Map<String, String> scope) { BipolarJunction.from(this, scope); }
        @Override public List<Integer> nativeSlots() { return List.of(6); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return new double[]{pnp ? 0 : 1};
        }
        @Override public List<String> labels(Map<String, String> scope, SpicePorts type) { return List.of(modelName + " (AC bipolar)"); }
    }

    /** An explicitly selected, nominal-temperature AC diode law. */
    public record ExponentialDiode(String modelName, String saturationCurrent, String emissionCoefficient,
                                   String seriesResistance, String transitTime, String junctionCapacitance,
                                   String junctionPotential, String gradingCoefficient, String breakdownVoltage,
                                   String breakdownCurrent, boolean transientLaw, String gmin, String kneeCurrent,
                                   String recombinationCurrent, String recombinationCoefficient, String breakdownCoefficient,
                                   String lowBreakdownCurrent, String lowBreakdownCoefficient) implements Law {
        public ExponentialDiode(String modelName, String saturationCurrent, String emissionCoefficient,
                                String seriesResistance, String transitTime) {
            this(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime, false);
        }

        public ExponentialDiode(String modelName, String saturationCurrent, String emissionCoefficient,
                                String seriesResistance, String transitTime, boolean transientLaw) {
            this(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime, "0", "1", "0.5", "", "",
                    transientLaw, "", "", "", "", "", "", "");
        }

        public ExponentialDiode(String modelName, String saturationCurrent, String emissionCoefficient,
                                String seriesResistance, String transitTime, String junctionCapacitance,
                                String junctionPotential, String gradingCoefficient) {
            this(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime,
                    junctionCapacitance, junctionPotential, gradingCoefficient, "", "");
        }

        /** A blank breakdown voltage means none; a blank breakdown current means the LTspice default of 0.1 nA. */
        public ExponentialDiode(String modelName, String saturationCurrent, String emissionCoefficient,
                                String seriesResistance, String transitTime, String junctionCapacitance,
                                String junctionPotential, String gradingCoefficient, String breakdownVoltage,
                                String breakdownCurrent) {
            this(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime,
                    junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage, breakdownCurrent, false, "", "", "", "",
                    "", "", "");
        }

        public ExponentialDiode {
            if (!modelName.matches("[A-Za-z0-9_.$+-]+")) {
                throw new IllegalArgumentException("Require a local exponential diode model name.");
            }
            modelName = modelName.toLowerCase(Locale.ROOT);
        }

        /** @return this law for a transient run of the Core backend */
        public ExponentialDiode forTransient() {
            return new ExponentialDiode(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime,
                    junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage, breakdownCurrent, true, gmin,
                    kneeCurrent, recombinationCurrent, recombinationCoefficient, breakdownCoefficient, lowBreakdownCurrent,
                    lowBreakdownCoefficient);
        }

        /** @return this law with the junction conductance of {@code .options gmin}. A blank value is the LTspice default of 1 pS. */
        public ExponentialDiode withGmin(String value) {
            return new ExponentialDiode(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime,
                    junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage, breakdownCurrent, transientLaw, value,
                    kneeCurrent, recombinationCurrent, recombinationCoefficient, breakdownCoefficient, lowBreakdownCurrent,
                    lowBreakdownCoefficient);
        }

        /** @return this law with Ikf, Isr and Nr. A blank value is the LTspice default: no knee, no recombination, and 2. */
        public ExponentialDiode withHighInjection(String ikf, String isr, String nr) {
            return new ExponentialDiode(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime,
                    junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage, breakdownCurrent, transientLaw, gmin,
                    ikf, isr, nr, breakdownCoefficient, lowBreakdownCurrent, lowBreakdownCoefficient);
        }

        /** @return this law with Nbv, Ibvl and Nbvl. A blank value is the LTspice default: 1, no low current, and 1. */
        public ExponentialDiode withBreakdown(String nbv, String ibvl, String nbvl) {
            return new ExponentialDiode(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime,
                    junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage, breakdownCurrent, transientLaw, gmin,
                    kneeCurrent, recombinationCurrent, recombinationCoefficient, nbv, ibvl, nbvl);
        }

        public ShockleyDiode evaluate(Map<String, String> parameters) {
            return new ShockleyDiode(SpiceValue.evaluate(saturationCurrent, parameters),
                    SpiceValue.evaluate(emissionCoefficient, parameters), SpiceValue.evaluate(seriesResistance, parameters),
                    SpiceValue.evaluate(transitTime, parameters), SpiceValue.evaluate(junctionCapacitance, parameters),
                    SpiceValue.evaluate(junctionPotential, parameters), SpiceValue.evaluate(gradingCoefficient, parameters),
                    breakdownVoltage.isEmpty() ? Double.POSITIVE_INFINITY : SpiceValue.evaluate(breakdownVoltage, parameters),
                    breakdownCurrent.isEmpty() ? 1e-10 : SpiceValue.evaluate(breakdownCurrent, parameters),
                    gmin.isEmpty() ? ShockleyDiode.GMIN : SpiceValue.evaluate(gmin, parameters),
                    kneeCurrent.isEmpty() ? Double.POSITIVE_INFINITY : SpiceValue.evaluate(kneeCurrent, parameters),
                    recombinationCurrent.isEmpty() ? 0 : SpiceValue.evaluate(recombinationCurrent, parameters),
                    recombinationCoefficient.isEmpty() ? 2 : SpiceValue.evaluate(recombinationCoefficient, parameters),
                    breakdownCoefficient.isEmpty() ? 1 : SpiceValue.evaluate(breakdownCoefficient, parameters),
                    lowBreakdownCurrent.isEmpty() ? 0 : SpiceValue.evaluate(lowBreakdownCurrent, parameters),
                    lowBreakdownCoefficient.isEmpty() ? 1 : SpiceValue.evaluate(lowBreakdownCoefficient, parameters));
        }

        @Override public String displayName() { return "exponential diode"; }
        @Override public Set<RunMode> runModes() { return Set.of(transientLaw ? RunMode.CORE_TRANSIENT : RunMode.AC); }
        @Override public int terminalCount() { return 2; }

        @Override
        public List<String> savedFields() {
            if (transientLaw) {
                if (equals(new ExponentialDiode(modelName, saturationCurrent, emissionCoefficient, seriesResistance, transitTime,
                        true))) {
                    return List.of("EXPONENTIAL_DIODE_TRANSIENT_V1", modelName, saturationCurrent, emissionCoefficient,
                            seriesResistance, transitTime);
                }
                if ((breakdownCoefficient + lowBreakdownCurrent + lowBreakdownCoefficient).isEmpty()) {
                    return List.of("EXPONENTIAL_DIODE_TRANSIENT_V2", modelName, saturationCurrent, emissionCoefficient, seriesResistance,
                            transitTime, junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage,
                            breakdownCurrent, gmin, kneeCurrent, recombinationCurrent, recombinationCoefficient);
                }
                return List.of("EXPONENTIAL_DIODE_TRANSIENT_V3", modelName, saturationCurrent, emissionCoefficient, seriesResistance,
                        transitTime, junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage,
                        breakdownCurrent, gmin, kneeCurrent, recombinationCurrent, recombinationCoefficient,
                        breakdownCoefficient, lowBreakdownCurrent, lowBreakdownCoefficient);
            }
            if (!(breakdownCoefficient + lowBreakdownCurrent + lowBreakdownCoefficient).isEmpty()) {
                throw new IllegalArgumentException("Use Nbv, Ibvl and Nbvl only in a transient analysis.");
            }
            if (!(kneeCurrent + recombinationCurrent + recombinationCoefficient).isEmpty()) {
                return List.of("EXPONENTIAL_DIODE_V5", modelName, saturationCurrent, emissionCoefficient, seriesResistance,
                        transitTime, junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage,
                        breakdownCurrent, gmin, kneeCurrent, recombinationCurrent, recombinationCoefficient);
            }
            if (!gmin.isEmpty()) {
                return List.of("EXPONENTIAL_DIODE_V4", modelName, saturationCurrent, emissionCoefficient, seriesResistance,
                        transitTime, junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage,
                        breakdownCurrent, gmin);
            }
            if (breakdownVoltage.isEmpty() && breakdownCurrent.isEmpty()) {
                return List.of("EXPONENTIAL_DIODE_V2", modelName, saturationCurrent, emissionCoefficient, seriesResistance,
                        transitTime, junctionCapacitance, junctionPotential, gradingCoefficient);
            }
            return List.of("EXPONENTIAL_DIODE_V3", modelName, saturationCurrent, emissionCoefficient, seriesResistance,
                    transitTime, junctionCapacitance, junctionPotential, gradingCoefficient, breakdownVoltage,
                    breakdownCurrent);
        }

        @Override public void validate(Map<String, String> parameters) { evaluate(parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(); }
        @Override public List<String> labels(Map<String, String> scope, SpicePorts type) { return List.of(modelName + (transientLaw ? " (exponential transient)" : " (exponential AC)")); }
    }

    public record EvaluatedDiode(double forwardVoltage, double onResistance, double offResistance,
                                 double reverseVoltage, double reverseResistance) implements BiasDiode {
        EvaluatedDiode(double forwardVoltage, double onResistance, double offResistance) {
            this(forwardVoltage, onResistance, offResistance, Double.POSITIVE_INFINITY, onResistance);
        }

        private record Segment(double current, double conductance) implements BiasDiode.Point {
            @Override public Complex admittance(Complex s) { return new Complex(conductance, 0); }
        }

        double conductance(boolean on) { return 1 / (on ? onResistance : offResistance); }

        @Override public boolean forward(double voltage) { return voltage > forwardVoltage; }

        /** @return 1 in forward conduction, 2 in reverse breakdown, and 0 between them */
        int segment(double voltage) { return forward(voltage) ? 1 : voltage < -reverseVoltage ? 2 : 0; }

        @Override public BiasDiode.Point at(double voltage) {
            if (segment(voltage) == 2) {
                return new Segment(Math.fma(1 / reverseResistance, voltage + reverseVoltage, -conductance(false) * reverseVoltage),
                        1 / reverseResistance);
            }
            boolean on = forward(voltage);
            double slope = conductance(on);
            return new Segment(on ? Math.fma(slope, voltage - forwardVoltage, conductance(false) * forwardVoltage)
                    : slope * voltage, slope);
        }

        @Override public void checkBias(double voltage, String instance) {
            if (AcExecutionPlan.settled(voltage, forwardVoltage) || AcExecutionPlan.settled(voltage, -reverseVoltage)) {
                throw new IllegalArgumentException("The DC diode bias is at a nonsmooth threshold.");
            }
        }
    }

    public record Controlled(String expression, boolean laplace) implements Law {
        @Override public String displayName() { return "voltage-controlled voltage source"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 4; }
        @Override public List<String> savedFields() { return List.of(laplace ? "LAPLACE" : "GAIN", expression); }

        @Override
        public void validate(Map<String, String> parameters) {
            if (laplace) SpiceValue.transfer(expression, parameters);
            else SpiceValue.evaluate(expression, parameters);
        }

        @Override public List<Integer> nativeSlots() { return laplace ? List.of() : List.of(0); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return laplace ? new double[0] : new double[]{SpiceValue.evaluate(expression, parameters)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            return laplace ? List.of() : List.of("Gain = " + engineering(expression, parameters));
        }
    }

    public record Transconductance(String expression) implements Law {
        public Transconductance {
            if (expression.isBlank()) throw new IllegalArgumentException("Enter a transconductance expression.");
        }

        @Override public String displayName() { return "voltage-controlled current source"; }
        @Override public Set<RunMode> runModes() { return Set.of(RunMode.AC); }
        @Override public int terminalCount() { return 4; }
        @Override public List<String> savedFields() { return List.of("VCCS_V1", expression); }
        @Override public void validate(Map<String, String> parameters) { SpiceValue.evaluate(expression, parameters); }
        @Override public List<Integer> nativeSlots() { return List.of(0); }

        @Override
        public double[] nativeValues(Map<String, String> parameters, String instance) {
            return new double[]{SpiceValue.evaluate(expression, parameters)};
        }

        @Override
        public List<String> labels(Map<String, String> parameters, SpicePorts type) {
            return List.of("gm = " + engineering(expression, parameters) + " S");
        }
    }
}
