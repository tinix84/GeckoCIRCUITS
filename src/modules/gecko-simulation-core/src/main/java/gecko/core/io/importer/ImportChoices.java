package gecko.core.io.importer;

import gecko.core.ac.AcComponent;
import gecko.core.io.CircuitModel;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/**
 * The opt-in choices of one circuit import and the rules for valid combinations.
 * @param laws the device laws that the import may use
 * @param modelCards the bipolar model card file for an LTspice schematic, or null
 * @param diodeLibrary the diode model library for an LTspice schematic, or null
 * @param bipolarLibrary the bipolar model library for an LTspice schematic, or null
 */
public record ImportChoices(Set<OptInLaw> laws, Path modelCards, Path diodeLibrary, Path bipolarLibrary) {
    /** An import with no opt-in law. */
    public static final ImportChoices NONE = of();

    /** A device law that an import uses only when the caller selects it. */
    public enum OptInLaw {
        /** Shockley diodes (ADR-0029). */
        EXPONENTIAL_DIODES("--exponential-diodes"),
        /** Gummel-Poon transistors for AC analysis (ADR-0030). */
        BIPOLAR_TRANSISTORS("--bipolar-transistors"),
        /** Level 1 MOSFETs for a flat transient netlist (ADR-0030). */
        LEVEL_ONE_MOSFETS("--level-one-mosfets"),
        /** Behavioural sources and charge-defined capacitors (ADR-0033). */
        BEHAVIOURAL_SOURCES("--behavioural-sources");

        private final String flag;

        OptInLaw(String flag) { this.flag = flag; }

        /** Returns the command line flag that selects this law. */
        public String flag() { return flag; }

        static Optional<OptInLaw> find(String flag) {
            return Arrays.stream(values()).filter(law -> law.flag.equals(flag)).findFirst();
        }
    }

    public ImportChoices {
        laws = Set.copyOf(laws);
        if (diodeLibrary != null && !laws.contains(OptInLaw.EXPONENTIAL_DIODES)) {
            throw new IllegalArgumentException("Select one diode model library with the exponential diode option.");
        }
    }

    /** Selects laws without a bipolar model library. */
    public ImportChoices(Set<OptInLaw> laws, Path modelCards, Path diodeLibrary) { this(laws, modelCards, diodeLibrary, null); }

    /** Selects laws that need no model file. */
    public static ImportChoices of(OptInLaw... laws) {
        return new ImportChoices(Set.of(laws), null, null);
    }

    boolean has(OptInLaw law) { return laws.contains(law); }

    void requireNetlist() {
        if (modelCards != null || diodeLibrary != null || bipolarLibrary != null) {
            throw new IllegalArgumentException("Use a model file only with an LTspice schematic.");
        }
    }

    void requireSchematic() {
        refuseMosfets();
        if (has(OptInLaw.BIPOLAR_TRANSISTORS) != (modelCards != null || bipolarLibrary != null)) {
            throw new IllegalArgumentException("Select both the bipolar transistor option and a local model file for ASC input.");
        }
    }

    /** Refuses the transistor laws for command line input that is not a .cir netlist or an LTspice schematic. */
    void refuseTransistors() {
        refuseMosfets();
        if (has(OptInLaw.BIPOLAR_TRANSISTORS)) throw bipolarWithoutAc();
    }

    /** Refuses a choice that cannot apply to the converted circuit. */
    void requireUse(CircuitModel model) {
        if (model.getAcSettings() != null) return;
        if (has(OptInLaw.BIPOLAR_TRANSISTORS)) throw bipolarWithoutAc();
        // A model library applies to the diodes that a schematic has, if it has any.
        if (has(OptInLaw.EXPONENTIAL_DIODES) && diodeLibrary == null && model.getCircuitComponents().stream().noneMatch(
                component -> component.getAcComponent() != null && component.getAcComponent().law()
                        instanceof AcComponent.ExponentialDiode diode && diode.transientLaw())) {
            throw new IllegalArgumentException("Require an AC analysis or a transient exponential diode.");
        }
    }

    private void refuseMosfets() {
        if (has(OptInLaw.LEVEL_ONE_MOSFETS)) {
            throw new IllegalArgumentException("Use the Level 1 MOSFET option with flat transient SPICE input.");
        }
    }

    private static IllegalArgumentException bipolarWithoutAc() {
        return new IllegalArgumentException("Use the bipolar transistor option with SPICE AC input.");
    }
}
