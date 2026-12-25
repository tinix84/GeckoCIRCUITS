package gecko.core.math;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleUnaryOperator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DampedNewtonTest {
    /** Solves f(x) = 0 in one unknown and records each evaluated trial. */
    private static class Scalar implements DampedNewton.Problem<Void> {
        final List<Double> trials = new ArrayList<>();
        final DoubleUnaryOperator function;
        final DoubleUnaryOperator slope;

        Scalar(DoubleUnaryOperator function, DoubleUnaryOperator slope) {
            this.function = function;
            this.slope = slope;
        }

        @Override public DampedNewton.Trial<Void> evaluate(double[] solution) {
            trials.add(solution[0]);
            double value = function.applyAsDouble(solution[0]);
            if (!Double.isFinite(value)) throw new IllegalArgumentException("out of range");
            return new DampedNewton.Trial<>(solution, Math.abs(value), outcomes(solution[0]), null);
        }

        long[] outcomes(double x) { return new long[0]; }

        @Override public double[] step(DampedNewton.Trial<Void> trial) {
            double x = trial.solution()[0];
            return new double[]{x - function.applyAsDouble(x) / slope.applyAsDouble(x)};
        }

        @Override public boolean converged(DampedNewton.Trial<Void> trial, double[] next) {
            return trial.error() <= 1e-12 && Math.abs(next[0] - trial.solution()[0]) <= 1e-9;
        }

        DampedNewton.Result<Void> solve(double start, int limit) {
            return DampedNewton.solve(this, evaluate(new double[]{start}), limit);
        }
    }

    @Test
    void solvesACoupledLinearSystemInOneStep() {
        // 2x + y = 5 and x + 3y = 10 have the solution x = 1, y = 3.
        var result = DampedNewton.solve(new DampedNewton.Problem<Void>() {
            @Override public DampedNewton.Trial<Void> evaluate(double[] u) {
                double error = Math.max(Math.abs(2 * u[0] + u[1] - 5), Math.abs(u[0] + 3 * u[1] - 10));
                return new DampedNewton.Trial<>(u, error, new long[0], null);
            }

            @Override public double[] step(DampedNewton.Trial<Void> trial) { return new double[]{1, 3}; }

            @Override public boolean converged(DampedNewton.Trial<Void> trial, double[] next) { return trial.error() <= 1e-12; }
        }, new DampedNewton.Trial<>(new double[2], 10, new long[0], null), 2);
        assertEquals(DampedNewton.Status.CONVERGED, result.status());
        assertArrayEquals(new double[]{1, 3}, result.last().solution());
    }

    /** Only the full step leaves the start, and rounding keeps the error of the solution above 1e-12. */
    @Test
    void aLaterMethodDoesNotDiscardASolutionAtTheRoundingLimit() {
        var problem = new Scalar(x -> x == 0 ? 1 : x < 1 ? 3 : 1e-11, x -> 1) {
            @Override public double[] step(DampedNewton.Trial<Void> trial) { return new double[]{1}; }
        };
        var start = problem.evaluate(new double[]{0});
        var result = DampedNewton.solveInTurn(problem, start, trial -> trial.error() <= 1e-10);
        assertEquals(DampedNewton.Status.CONVERGED, result.status());
        assertEquals(1, result.last().solution()[0]);
        assertNotEquals(DampedNewton.Status.CONVERGED, DampedNewton.solveInTurn(problem, start, trial -> false).status());
    }

    @Test
    void halvesAStepThatDoesNotReduceTheError() {
        // The full Newton step for atan(x) from 2 goes to -3.54, where the error is larger. Half the step goes to -0.77.
        var problem = new Scalar(Math::atan, x -> 1 / (1 + x * x));
        var result = problem.solve(2, 50);
        assertEquals(DampedNewton.Status.CONVERGED, result.status());
        assertEquals(0, result.last().solution()[0], 1e-12);
        assertEquals(-3.54, problem.trials.get(1), 0.01);
        assertEquals(-0.77, problem.trials.get(2), 0.01);
    }

    @Test
    void halvesAStepThatLeavesTheRangeOfTheLaw() {
        // The full step for ln(x) from 5 goes to -3.05, where the law is not finite.
        var result = new Scalar(Math::log, x -> 1 / x).solve(5, 50);
        assertEquals(DampedNewton.Status.CONVERGED, result.status());
        assertEquals(1, result.last().solution()[0], 1e-12);
    }

    @Test
    void stallsWhenNoStepReducesTheError() {
        // x^2 + 1 has its smallest error at 0. The slope there is given as 1, so each step increases the error.
        var problem = new Scalar(x -> x * x + 1, x -> 1);
        var result = problem.solve(0, 50);
        assertEquals(DampedNewton.Status.STALLED, result.status());
        assertEquals(0, result.last().solution()[0]);
        assertEquals(1 + 48, problem.trials.size());
    }

    @Test
    void reportsTheLimitOfLinearSolves() {
        // The slope of x^3 makes each step reduce x by one third only.
        var problem = new Scalar(x -> x * x * x, x -> 3 * x * x);
        var result = problem.solve(1, 3);
        assertEquals(DampedNewton.Status.LIMIT, result.status());
        assertEquals(4.0 / 9, result.last().solution()[0], 1e-12);
        assertEquals(3, problem.trials.size());
    }

    @Test
    void takesTheFullStepWhenAComparisonChangesItsResult() {
        // Below 1 the law is x - 2. From 1 it is x - 20, so the full step to 2 increases the error from 2 to 18.
        DoubleUnaryOperator law = x -> x < 1 ? x - 2 : x - 20;
        var flip = new Scalar(law, x -> 1) {
            @Override long[] outcomes(double x) { return new long[]{x < 1 ? 0 : 1}; }
        };
        var result = flip.solve(0, 50);
        assertEquals(DampedNewton.Status.CONVERGED, result.status());
        assertEquals(20, result.last().solution()[0]);
        assertEquals(List.of(0.0, 2.0, 20.0), flip.trials);
        assertNotEquals(DampedNewton.Status.CONVERGED, new Scalar(law, x -> 1).solve(0, 50).status());
    }

    @Test
    void descendsToTheLinearRangeOfALimiterInAHighGainLoop() {
        // The full steps jump between the limits 0.1 and 10. The solution is in the linear range, 9.9 mV wide.
        var limiter = new Scalar(x -> Math.clamp(1000 * (5 - x), 0.1, 10) - x, x -> limit(x) == 0 ? -1001 : -1) {
            @Override long[] outcomes(double x) { return new long[]{limit(x)}; }
        };
        assertEquals(DampedNewton.Status.LIMIT, limiter.solve(0, 50).status());
        var result = DampedNewton.solve(limiter, limiter.evaluate(new double[]{0}), 50, true);
        assertEquals(DampedNewton.Status.CONVERGED, result.status());
        assertEquals(5000.0 / 1001, result.last().solution()[0], 1e-12);
    }

    @Test
    void undampedStepsSettleAChainWhileTheErrorIncreases() {
        // a = 10 and b = a^2 from 0. The first full step gives a = 10, b = 0, so the error increases from 10 to 100.
        var errors = new ArrayList<Double>();
        var chain = new DampedNewton.Problem<Void>() {
            @Override public DampedNewton.Trial<Void> evaluate(double[] x) {
                errors.add(Math.max(Math.abs(x[0] - 10), Math.abs(x[1] - x[0] * x[0])));
                return new DampedNewton.Trial<>(x, errors.getLast(), new long[0], null);
            }
            @Override public double[] step(DampedNewton.Trial<Void> trial) {
                double a = trial.solution()[0];
                return new double[]{10, a * a + 2 * a * (10 - a)};
            }
            @Override public boolean converged(DampedNewton.Trial<Void> trial, double[] next) { return trial.error() == 0; }
        };
        var result = DampedNewton.solveUndamped(chain, chain.evaluate(new double[2]), 50);
        assertEquals(DampedNewton.Status.CONVERGED, result.status());
        assertArrayEquals(new double[]{10, 100}, result.last().solution());
        assertEquals(List.of(10.0, 100.0, 0.0), errors);
    }

    @Test
    void stallsWhenTheLinearSystemHasNoSolution() {
        var singular = new Scalar(x -> x - 1, x -> 1) {
            @Override public double[] step(DampedNewton.Trial<Void> trial) { return null; }
        };
        assertEquals(DampedNewton.Status.STALLED, singular.solve(0, 50).status());
        var start = singular.evaluate(new double[1]);
        assertEquals(DampedNewton.Status.STALLED, DampedNewton.solveUndamped(singular, start, 50).status());
    }

    private static int limit(double x) { return Double.compare(1000 * (5 - x), Math.clamp(1000 * (5 - x), 0.1, 10)); }

    @Test
    void refusesAHalvedStepThatOnlyChangesAComparison() {
        // The full step to 2 is out of range. Half of it changes the comparison, but increases the error from 2 to 19.
        var flip = new Scalar(x -> x < 1 ? x - 2 : x < 2 ? x - 20 : Double.NaN, x -> 1) {
            @Override long[] outcomes(double x) { return new long[]{x < 1 ? 0 : 1}; }
        };
        var result = flip.solve(0, 2);
        assertEquals(List.of(0.0, 2.0, 1.0, 0.5), flip.trials);
        assertEquals(0.5, result.last().solution()[0]);
    }
}
