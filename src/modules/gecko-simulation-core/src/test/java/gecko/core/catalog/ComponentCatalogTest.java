package gecko.core.catalog;

import gecko.core.catalog.ComponentCatalog.Component;
import gecko.core.catalog.ComponentCatalog.ComponentTerminal;
import gecko.core.catalog.ComponentCatalog.Group;
import gecko.core.catalog.ComponentCatalog.Parameter;
import gecko.core.catalog.ComponentCatalog.Shape;
import gecko.core.catalog.ComponentCatalog.Text;
import gecko.core.catalog.ComponentCatalog.ValueKind;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Checks the reader. ComponentCatalogParityTest in the desktop module checks the data. */
class ComponentCatalogTest {
    @Test
    void readsEachLineKindAndKeepsTheOrder() {
        var components = ComponentCatalog.parse(List.of("# comment", "",
                "component\tCIRCUIT\t1\tR\tLK\tResistor",
                "terminal\tin\tvisible\t0\t-2\tLK\t",
                "terminal\tout\thidden\t0\t0\tLK\tb",
                "parameter\tresistance\t0\tNUMBER\tohm\t1000.0\tR\tResistor R",
                "line\tforeground\t0.0625\tM0 2L0 -2",
                "area\t#ff0000\tM0 0L1 1Z",
                "text\tcenter\t0\t-0.5\tTHYR\\nCTRL",
                "component\tSPECIAL\t70\tTEXT\tCONTROL\tText Field"));
        assertEquals(List.of(
                new Component(Group.CIRCUIT, 1, "R", "LK", "Resistor",
                        List.of(new ComponentTerminal(false, false, 0, -2, "LK", ""),
                                new ComponentTerminal(true, true, 0, 0, "LK", "b")),
                        List.of(new Parameter("resistance", 0, ValueKind.NUMBER, "ohm", "1000.0", "R", "Resistor R")),
                        List.of(new Shape(false, "foreground", 0.0625, "M0 2L0 -2"), new Shape(true, "#ff0000", 0, "M0 0L1 1Z")),
                        List.of(new Text(true, 0, -0.5, "THYR\nCTRL"))),
                new Component(Group.SPECIAL, 70, "TEXT", "CONTROL", "Text Field",
                        List.of(), List.of(), List.of(), List.of())), components);
    }

    @Test
    void refusesAnUnknownLine() {
        assertThrows(IllegalArgumentException.class, () -> ComponentCatalog.parse(List.of("circle\t1")));
    }

    @Test
    void findsTheSlotOfACircuitParameter() {
        assertEquals(2, ComponentCatalog.circuitSlot(7, "offResistance"));
        assertEquals(3, ComponentCatalog.circuitSlot(6, "offResistance"));
        assertEquals(-1, ComponentCatalog.circuitSlot(6, "uSWnorm"));
        assertThrows(IllegalArgumentException.class, () -> ComponentCatalog.circuitSlot(1, "capacitance"));
        assertThrows(IllegalArgumentException.class, () -> ComponentCatalog.circuitSlot(999, "resistance"));
    }
}
