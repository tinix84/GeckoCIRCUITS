package gecko.geckocircuits.control;

import gecko.core.catalog.ComponentCatalog;
import gecko.core.catalog.ComponentCatalog.Component;
import gecko.core.catalog.ComponentCatalog.ComponentTerminal;
import gecko.core.catalog.ComponentCatalog.Group;
import gecko.core.catalog.ComponentCatalog.Parameter;
import gecko.core.catalog.ComponentCatalog.Shape;
import gecko.core.catalog.ComponentCatalog.Text;
import gecko.core.catalog.ComponentCatalog.ValueKind;
import gecko.geckocircuits.circuit.AbstractBlockInterface;
import gecko.geckocircuits.circuit.AbstractCircuitSheetComponent;
import gecko.geckocircuits.circuit.AbstractTerminal;
import gecko.geckocircuits.circuit.SpecialTyp;
import gecko.geckocircuits.circuit.TerminalFixedPosition;
import gecko.geckocircuits.circuit.TerminalHiddenSubcircuit;
import gecko.geckocircuits.circuit.circuitcomponents.CircuitTyp;
import gecko.i18n.LangInit;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.geom.AffineTransform;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Point2D;
import java.awt.image.ImageObserver;
import java.awt.image.RenderedImage;
import java.awt.image.renderable.RenderableImage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.AttributedCharacterIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.batik.ext.awt.g2d.AbstractGraphics2D;
import org.apache.batik.ext.awt.g2d.GraphicContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

/**
 * Compares the Component catalog of the core with the desktop, for each component type.
 *
 * <p>After an intended change to a desktop component, write the catalog again on a machine with a display:
 * {@code mvn -f pom-reactor.xml test -pl . -am -Dtest=ComponentCatalogParityTest
 * -Dsurefire.failIfNoSpecifiedTests=false -Dcatalog.write=true}
 */
class ComponentCatalogParityTest {
    private static final Path RESOURCE = Path.of(
            "src/modules/gecko-simulation-core/src/main/resources/gecko/core/catalog/components.txt");
    private static final boolean WRITE = Boolean.getBoolean("catalog.write");
    /** The constructors of these blocks open a window. */
    private static final Set<ControlTyp> NEED_DISPLAY =
            Set.of(ControlTyp.C_SCOPE, ControlTyp.C_SPACE_VECTOR, ControlTyp.C_U_ZI);
    /** The default grid distance of the desktop, in pixels. */
    private static final int GRID = 16;
    private static int savedGrid;

    record DesktopType(Group group, int number, Enum<?> name) {
        @Override public String toString() { return name.name(); }

        AbstractBlockInterface build() {
            return switch (name) {
                case CircuitTyp type -> type.getTypeInfo().fabric();
                case ControlTyp type -> type.getTypeInfo().fabric();
                case SpecialTyp type -> type.getTypeInfo().fabric();
                default -> throw new IllegalArgumentException(name.name());
            };
        }
    }

    static List<DesktopType> types() {
        return Stream.of(
                Stream.of(CircuitTyp.values()).map(type -> new DesktopType(Group.CIRCUIT, type.getTypeNumber(), type)),
                Stream.of(ControlTyp.values()).map(type -> new DesktopType(Group.CONTROL, type.getTypeNumber(), type)),
                Stream.of(SpecialTyp.values()).map(type -> new DesktopType(Group.SPECIAL, type.getTypeNumber(), type)))
                .flatMap(types -> types).toList();
    }

    @BeforeAll
    static void prepareDesktop() throws Exception {
        savedGrid = AbstractCircuitSheetComponent.dpix;
        AbstractCircuitSheetComponent.dpix = GRID;
        LangInit.initEnglish();
        if (WRITE) write();
    }

    @AfterAll
    static void restoreGrid() { AbstractCircuitSheetComponent.dpix = savedGrid; }

    @ParameterizedTest
    @MethodSource("types")
    void catalogDescribesTheDesktopComponent(DesktopType type) throws Exception {
        assumeFalse(WRITE, "This run writes the catalog.");
        assumeFalse(GraphicsEnvironment.isHeadless() && NEED_DISPLAY.contains(type.name()), "The block opens a window.");
        var desktop = describe(type);
        var catalog = ComponentCatalog.all().stream()
                .filter(entry -> entry.group() == desktop.group() && entry.prefix().equals(desktop.prefix())).toList();
        assertEquals(1, catalog.size(), "The catalog must describe " + desktop.prefix() + " one time.");
        assertEquals(format(desktop), format(catalog.getFirst()));
    }

    @Test
    void catalogHasNoOtherType() {
        assumeFalse(WRITE, "This run writes the catalog.");
        assertEquals(types().size(), ComponentCatalog.all().size());
    }

    private static void write() throws Exception {
        var content = new StringBuilder("# Component catalog. ComponentCatalogParityTest writes this file. Do not edit it.\n");
        for (var type : types()) content.append('\n').append(format(describe(type)));
        Files.createDirectories(RESOURCE.getParent());
        Files.writeString(RESOURCE, content);
    }

    private static Component describe(DesktopType type) throws Exception {
        var block = type.build();
        assertNotNull(block, "The desktop cannot build " + type);
        var symbol = new SymbolRecorder(block);
        var terminals = new ArrayList<ComponentTerminal>();
        for (var side : List.of(block.XIN, block.YOUT)) {
            for (AbstractTerminal terminal : side) {
                symbol.paintLead(terminal);
                // A fixed position is the zero-temperature node, which is not on the sheet.
                boolean hidden = terminal instanceof TerminalFixedPosition || terminal instanceof TerminalHiddenSubcircuit;
                terminals.add(new ComponentTerminal(side == block.YOUT, hidden, hidden ? 0 : terminal.getPosition().x,
                        hidden ? 0 : terminal.getPosition().y, terminal.getCategory().name(), symbol.label(terminal)));
            }
        }
        var parameters = new ArrayList<Parameter>();
        for (var parameter : block.getRegisteredParameters()) {
            Object value = parameter.getValue();
            parameters.add(new Parameter(parameter.getSaveIdentifier(), parameter.getParameterIndex(), kind(value),
                    parameter.getUnit(), text(value), parameter.getShortName(), parameter.getLongName()));
        }
        symbol.paintBody();
        return new Component(type.group(), type.number(), block.getFixedIDString(), block.getSimulationDomain().name(),
                block.getTypeDescription().getEnglishString(), terminals, parameters, symbol.shapes, symbol.texts);
    }

    private static ValueKind kind(Object value) {
        return switch (value) {
            case Double number -> ValueKind.NUMBER;
            case Integer number -> ValueKind.INTEGER;
            case Boolean flag -> ValueKind.BOOLEAN;
            case Enum<?> choice -> ValueKind.CHOICE;
            case Color color -> ValueKind.COLOR;
            case String text -> ValueKind.TEXT;
            default -> throw new IllegalArgumentException("Unknown parameter class " + value.getClass());
        };
    }

    private static String text(Object value) {
        return switch (value) {
            case Enum<?> choice -> choice.name();
            case Color color -> hex(color);
            default -> value.toString();
        };
    }

    private static String hex(Color color) { return String.format("#%06x", color.getRGB() & 0xffffff); }

    private static double units(double pixels) {
        // Adding zero changes a negative zero to zero.
        return BigDecimal.valueOf(pixels / GRID).setScale(4, RoundingMode.HALF_EVEN).doubleValue() + 0.0;
    }

    private static String number(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static String format(Component component) {
        var lines = new StringBuilder();
        line(lines, "component", component.group(), component.type(), component.prefix(), component.domain(), component.title());
        for (var t : component.terminals()) line(lines, "terminal", t.output() ? "out" : "in", t.hidden() ? "hidden" : "visible", t.x(), t.y(), t.domain(), t.label());
        for (var p : component.parameters()) {
            line(lines, "parameter", p.name(), p.slot(), p.kind(), p.unit(), p.defaultValue(), p.symbol(), p.description());
        }
        for (var s : component.shapes()) {
            if (s.filled()) line(lines, "area", s.paint(), s.path());
            else line(lines, "line", s.paint(), number(s.width()), s.path());
        }
        for (var t : component.texts()) {
            line(lines, "text", t.centered() ? "center" : "start", number(t.x()), number(t.y()), t.content());
        }
        return lines.toString();
    }

    private static void line(StringBuilder lines, Object... fields) {
        for (int i = 0; i < fields.length; i++) {
            String field = fields[i].toString().replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t");
            lines.append(i == 0 ? "" : "\t").append(field);
        }
        lines.append('\n');
    }

    /** Records the shapes and the texts that the desktop paints. */
    private static final class SymbolRecorder extends AbstractGraphics2D {
        private final AbstractBlockInterface block;
        private final List<Shape> shapes = new ArrayList<>();
        private final List<Text> texts = new ArrayList<>();
        private boolean skipDots;

        SymbolRecorder(AbstractBlockInterface block) {
            super(false);
            this.block = block;
            gc = new GraphicContext();
            setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
            setColor(block.getForeGroundColor());
        }

        /** Records the line or the arrow of a terminal, but not the dot that each terminal has. */
        void paintLead(AbstractTerminal terminal) {
            skipDots = true;
            terminal.paintComponent(this);
            skipDots = false;
        }

        String label(AbstractTerminal terminal) {
            int before = texts.size();
            terminal.paintLabelString(this);
            var labels = texts.subList(before, texts.size());
            String label = String.join("", labels.stream().map(Text::content).toList());
            labels.clear();
            return label;
        }

        void paintBody() throws Exception {
            var paint = AbstractBlockInterface.class.getDeclaredMethod("paintIndividualComponent", Graphics2D.class);
            paint.setAccessible(true);
            paint.invoke(block, this);
            if (block instanceof RegelBlock control && !control.getCenteredDrawString().isEmpty()) {
                // RegelBlock.drawCenteredString measures the font of the machine. Record the point that it centers on.
                int[] corners = control.getAussenabmessungenRechteckEckpunkte();
                texts.add(new Text(true, units((corners[0] + corners[2]) / 2.0),
                        units(0.6 * corners[1] + 0.4 * corners[3]), control.getCenteredDrawString()));
            }
        }

        private String paintName() {
            if (getColor().equals(block.getForeGroundColor())) return "foreground";
            return getColor().equals(block.getBackgroundColor()) ? "background" : hex(getColor());
        }

        private String path(java.awt.Shape shape) {
            var path = new StringBuilder();
            double[] c = new double[6];
            for (var i = getTransform().createTransformedShape(shape).getPathIterator(null); !i.isDone(); i.next()) {
                int segment = i.currentSegment(c);
                path.append("MLQCZ".charAt(segment));
                int count = new int[] {2, 2, 4, 6, 0}[segment];
                for (int k = 0; k < count; k++) path.append(k == 0 ? "" : " ").append(number(units(c[k])));
            }
            return path.toString();
        }

        @Override public void draw(java.awt.Shape shape) {
            shapes.add(new Shape(false, paintName(), units(((BasicStroke) getStroke()).getLineWidth()), path(shape)));
        }
        @Override public void fill(java.awt.Shape shape) {
            if (!(skipDots && shape instanceof Ellipse2D)) shapes.add(new Shape(true, paintName(), 0, path(shape)));
        }
        @Override public void drawString(String text, float x, float y) {
            var point = getTransform().transform(new Point2D.Float(x, y), null);
            if (!text.isEmpty()) texts.add(new Text(false, units(point.getX()), units(point.getY()), text));
        }

        /** Gives each character the same width, so the result does not depend on the fonts of the machine. */
        @Override public FontMetrics getFontMetrics(Font font) {
            return new FontMetrics(font) {
                @Override public int getAscent() { return font.getSize(); }
                @Override public int getDescent() { return 0; }
                @Override public int charWidth(char c) { return font.getSize() / 2; }
                @Override public int charWidth(int codePoint) { return font.getSize() / 2; }
                @Override public int stringWidth(String text) { return text.length() * font.getSize() / 2; }
            };
        }

        @Override public Graphics create() { return this; }
        @Override public void dispose() { }
        @Override public GraphicsConfiguration getDeviceConfiguration() { return null; }
        @Override public void setXORMode(Color color) { throw unsupported(); }
        @Override public void copyArea(int x, int y, int w, int h, int dx, int dy) { throw unsupported(); }
        @Override public void drawString(AttributedCharacterIterator text, float x, float y) { throw unsupported(); }
        @Override public void drawRenderableImage(RenderableImage image, AffineTransform transform) { throw unsupported(); }
        @Override public void drawRenderedImage(RenderedImage image, AffineTransform transform) { throw unsupported(); }
        @Override public boolean drawImage(Image image, int x, int y, ImageObserver observer) { throw unsupported(); }
        @Override public boolean drawImage(Image image, int x, int y, int w, int h, ImageObserver observer) {
            throw unsupported();
        }

        private static UnsupportedOperationException unsupported() {
            return new UnsupportedOperationException("The catalog cannot hold this paint operation.");
        }
    }
}
