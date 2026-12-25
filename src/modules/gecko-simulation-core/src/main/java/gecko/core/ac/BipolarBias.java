package gecko.core.ac;

import gecko.core.math.LUDecomposition;
import gecko.core.math.Matrix;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.DoubleFunction;
import java.util.function.Function;

/** Source stepping for nonlinear bipolar feedback circuits. */
final class BipolarBias {
    private static final int SOURCE_STEPS = 150;
    private static final int MAX_ITERATIONS = 160;
    private static final double RESIDUAL_LIMIT = 1e-10;

    /**
     * The equations linearised at a bias, a code of the comparison outcomes of its behavioural sources, and the
     * rounding of the linear terms of each row. No step can reduce a residual below that rounding.
     */
    record Equations(Complex[][] matrix, Complex[] rhs, long branches, double[] rounding) {
        double[] residual(Complex[] bias, double[] weights) {
            double[] result = new double[bias.length];
            for (int row = 0; row < bias.length; row++) {
                double voltageOrCurrent = -rhs[row].real();
                for (int column = 0; column < bias.length; column++) {
                    voltageOrCurrent = Math.fma(matrix[row][column].real(), bias[column].real(), voltageOrCurrent);
                }
                result[row] = voltageOrCurrent * weights[row];
            }
            return result;
        }

        /** True when each row's residual is within the rounding of its own terms, as in ADR-0033. */
        boolean withinRounding(Complex[] bias, double[] residual, double[] weights) {
            for (int row = 0; row < bias.length; row++) {
                double terms = rhs[row].abs();
                for (int column = 0; column < bias.length; column++) terms += matrix[row][column].abs() * bias[column].abs();
                if (Math.abs(residual[row]) > 8 * Math.ulp(terms) * weights[row]) return false;
            }
            return true;
        }

        double[][] jacobian(double[] weights) {
            var result = new double[weights.length][weights.length];
            for (int row = 0; row < weights.length; row++) {
                for (int column = 0; column < weights.length; column++) {
                    result[row][column] = matrix[row][column].real() * weights[row];
                }
            }
            return result;
        }
    }

    private record Trial(Complex[] bias, Equations equations, double[] residual, double error) { }

    private BipolarBias() { }

    static Complex[] solve(int size, double[] weights, DoubleFunction<Function<Complex[], Equations>> equations) {
        var bias = new Complex[size];
        Arrays.fill(bias, Complex.ZERO);
        bias = settle(weights, equations.apply(0), bias, false, 0, 1);
        // The fraction counts ticks, so that the nominal stages stay exactly stage / SOURCE_STEPS.
        long unit = 1L << 20, end = SOURCE_STEPS * unit, done = 0, stride = unit;
        for (int attempt = 0; done < end; attempt++) {
            long next = Math.min(end, done + stride);
            double fraction = next / (double) end;
            try {
                bias = settle(weights, equations.apply(fraction), bias, next == end, fraction, 1);
                done = next;
                stride = Math.min(unit, stride * 2);
            } catch (IllegalArgumentException failed) {
                // Like SPICE, retry a failed source step in smaller steps.
                // ponytail: a fixed attempt cap; a path that needs more stages reports nonconvergence.
                if (stride == 1 || attempt >= 20 * SOURCE_STEPS) throw failed;
                stride /= 2;
            }
        }
        return bias;
    }

    /** Solves the circuit with its full sources from a known start. A slack of more than 1 gives a start for a next solve. */
    static Complex[] settle(double[] weights, Function<Complex[], Equations> evaluate, Complex[] start, double slack) {
        return settle(weights, evaluate, start, slack == 1, 1, slack);
    }

    private static Complex[] settle(double[] weights, Function<Complex[], Equations> evaluate, Complex[] start,
            boolean last, double fraction, double slack) {
        var trial = trial(evaluate, weights, start);
        for (int iteration = 0; !converged(trial, weights, slack) && iteration < MAX_ITERATIONS; iteration++) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("The AC bias solve was stopped.");
            var jacobian = trial.equations.jacobian(weights);
            var direction = linearSolve(jacobian, trial.residual);
            var next = improve(evaluate, weights, trial, direction);
            if (next == null) next = regularizedStep(evaluate, weights, trial, jacobian);
            if (next == null) break;
            trial = next;
        }
        if (!converged(trial, weights, slack)) {
            throw new IllegalArgumentException("The bipolar DC bias did not converge at source fraction "
                    + fraction + " (weighted residual " + trial.error + ").");
        }
        double[] correction = linearSolve(trial.equations.jacobian(weights), trial.residual);
        if (correction == null) throw new IllegalArgumentException("The bipolar DC bias has a singular Jacobian.");
        if (last) {
            for (int i = 0; i < weights.length; i++) {
                if (Math.abs(correction[i]) > 1e-9 * (1 + trial.bias[i].abs())) {
                    throw new IllegalArgumentException("The bipolar DC bias voltage correction is too large.");
                }
            }
        }
        return trial.bias;
    }

    private static boolean converged(Trial trial, double[] weights, double slack) {
        return trial.error <= RESIDUAL_LIMIT * slack || trial.equations.withinRounding(trial.bias, trial.residual, weights);
    }

    private static Trial trial(Function<Complex[], Equations> evaluate, double[] weights, Complex[] bias) {
        var equations = evaluate.apply(bias);
        var residual = equations.residual(bias, weights);
        double error = 0;
        for (int row = 0; row < residual.length; row++) {
            error = Math.hypot(error, Math.max(0, Math.abs(residual[row]) - equations.rounding[row] * weights[row]));
        }
        return new Trial(bias, equations, residual, error);
    }

    private static Trial step(Function<Complex[], Equations> evaluate, double[] weights, Trial from, double[] direction) {
        if (direction == null) return null;
        var bias = new Complex[weights.length];
        for (int row = 0; row < bias.length; row++) bias[row] = new Complex(from.bias[row].real() + direction[row], 0);
        try {
            return trial(evaluate, weights, bias);
        } catch (IllegalArgumentException outOfRange) {
            return null;
        }
    }

    private static Trial improve(Function<Complex[], Equations> evaluate, double[] weights, Trial previous,
            double[] direction) {
        if (direction == null) return null;
        double scale = 1;
        for (int half = 0; half < 20; half++, scale /= 2) {
            var bias = new Complex[weights.length];
            for (int row = 0; row < bias.length; row++) {
                bias[row] = new Complex(Math.fma(scale, direction[row], previous.bias[row].real()), 0);
            }
            Trial next;
            try {
                next = trial(evaluate, weights, bias);
            } catch (IllegalArgumentException outOfRange) {
                continue;
            }
            // A full step that changes a comparison result is a jump, not a descent direction (ADR-0033).
            if (next.error < previous.error * (1 - 1e-7)
                    || half == 0 && next.equations.branches != previous.equations.branches) return next;
            if (half == 0) {
                // A full step also fails to descend when an unknown that nothing else reads lags its own curved
                // row, such as an unclamped duty behind a limit. One more Newton step from there settles that row.
                var settled = step(evaluate, weights, next, linearSolve(next.equations.jacobian(weights), next.residual));
                if (settled != null && settled.error < previous.error * (1 - 1e-7)) return settled;
            }
        }
        return null;
    }

    private static Trial regularizedStep(Function<Complex[], Equations> evaluate, double[] weights, Trial previous,
            double[][] jacobian) {
        int n = weights.length;
        var normal = new double[n][n];
        var rhs = new double[n];
        for (int row = 0; row < n; row++) {
            for (int i = 0; i < n; i++) {
                rhs[i] = Math.fma(jacobian[row][i], previous.residual[row], rhs[i]);
                for (int j = 0; j <= i; j++) normal[i][j] = Math.fma(jacobian[row][i], jacobian[row][j], normal[i][j]);
            }
        }
        var diagonal = new double[n];
        for (int i = 0; i < n; i++) {
            diagonal[i] = normal[i][i];
            for (int j = 0; j < i; j++) normal[j][i] = normal[i][j];
        }
        for (double factor = 1e-12; factor <= 1; factor *= 10) {
            for (int i = 0; i < n; i++) normal[i][i] = diagonal[i] + factor * Math.max(1, diagonal[i]);
            var next = improve(evaluate, weights, previous, linearSolve(normal, rhs));
            if (next != null) return next;
        }
        return null;
    }

    private static double[] linearSolve(double[][] matrix, double[] residual) {
        var rhs = residual.clone();
        for (int i = 0; i < rhs.length; i++) rhs[i] = -rhs[i];
        var factor = new LUDecomposition(new Matrix(matrix));
        if (!factor.isNonsingular()) return null;
        var direction = factor.solve(new Matrix(rhs, rhs.length)).getColumnPackedCopy();
        for (double value : direction) if (!Double.isFinite(value)) return null;
        return direction;
    }
}
