package gecko.geckocircuits.circuit.circuitcomponents;

import gecko.core.io.SpicePorts;
import gecko.geckocircuits.circuit.AbstractTypeInfo;
import gecko.geckocircuits.circuit.CircuitTypeInfo;
import gecko.i18n.resources.I18nKeys;
import java.awt.Graphics2D;

/** Native lossless transmission line for AC analysis. The import creates it (ADR-0042). */
public final class AcTransmissionLine extends AcControlledSource {
    static final AbstractTypeInfo TYPE_INFO = new CircuitTypeInfo(AcTransmissionLine.class, "TLINE",
            I18nKeys.AC_TRANSMISSION_LINE);

    public AcTransmissionLine() {
        super(SpicePorts.TLINE);
    }

    @Override
    void drawConnectorLines(Graphics2D graphics) {
        for (int y : new int[]{-dpix, dpix}) {
            graphics.drawLine(-2 * dpix, y, -dpix, y);
            graphics.drawLine(dpix, y, 2 * dpix, y);
        }
    }

    @Override
    protected void drawBackground(Graphics2D graphics) {
        graphics.fillRect(-dpix, -dpix, 2 * dpix, 2 * dpix);
    }

    @Override
    void drawForeground(Graphics2D graphics) {
        graphics.drawRect(-dpix, -dpix, 2 * dpix, 2 * dpix);
        graphics.drawString("T", -dpix / 4, dpix / 4);
    }
}
