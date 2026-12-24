package gecko.geckocircuits.newscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import gecko.core.datacontainer.HiLoData;
import gecko.geckocircuits.datacontainer.DataContainerSimple;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DataLoaderTest {
    private static final HiLoData FULL = HiLoData.hiLoDataFabric(0, 99);
    private static final HiLoData DETAIL = HiLoData.hiLoDataFabric(40, 60);
    private final DataContainerSimple data = DataContainerSimple.fabricConstantDtTimeSeries(1, 100);
    private RecordingPainter painter;

    @BeforeEach
    void createPainter() {
        for (int i = 0; i < 100; i++) data.insertValuesAtEnd(new float[]{i}, i);
        var diagram = new DiagramCurve(new GraferV4(new ScopeSettings()));
        diagram._xAxis.setAxisLengthPixel(100);
        painter = new RecordingPainter(diagram.curveFabric());
        show(FULL);
        painter.loadRequiredData(data, false);
        painter.reloads.clear();
    }

    @Test
    void reloadsWhenTheAxisChangesDuringALoadAndThenBack() {
        show(DETAIL);
        painter.duringReload = () -> show(FULL);
        painter.loadRequiredData(data, false);
        painter.duringReload = () -> { };

        show(DETAIL);
        painter.loadRequiredData(data, false);
        assertEquals(List.of(DETAIL, DETAIL), painter.reloads, "The first load used two axis ranges");

        painter.loadRequiredData(data, false);
        assertEquals(2, painter.reloads.size(), "An unchanged axis does not need a new load");
    }

    @Test
    void holdsThePainterLockWhenItAddsPixels() {
        painter.loadRequiredData(data, false);
        assertTrue(painter.rangeLoads > 0, "The data index changed, so the loader must add pixels");
        assertTrue(painter.alwaysLocked, "Another thread can reload the curve while this one adds pixels");
    }

    private void show(HiLoData limits) {
        painter._xAxis._axisMinMax.setGlobalAutoScaleValues(limits);
    }

    private static final class RecordingPainter extends AbstractCurvePainter {
        private final List<HiLoData> reloads = new ArrayList<>();
        private Runnable duringReload = () -> { };
        private int rangeLoads;
        private boolean alwaysLocked = true;

        RecordingPainter(AbstractCurve curve) {
            super(curve);
        }

        @Override
        void reLoadData(int minimumPixel, int maximumPixel) {
            reloads.add(_xAxis._axisMinMax.getLimits());
            duringReload.run();
        }

        @Override
        void loadDataRange(int startPixel, int stopPixel) {
            rangeLoads++;
            alwaysLocked &= Thread.holdsLock(this);
        }

        @Override
        List<Axis> getSensitiveAxis() {
            return List.of(_xAxis);
        }

        @Override
        void paintComponent(Graphics2D g2d) { }
    }
}
