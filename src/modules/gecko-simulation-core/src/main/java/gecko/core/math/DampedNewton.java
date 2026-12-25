package gecko.core.math;

import java.util.Arrays;

/**
 * Damped Newton iteration for a nonlinear network (ADR-0033). The caller owns the equations, the tolerances and the
 * text of a failure. This class owns the damping and the rule for a comparison that changes its result.
 */
public final class DampedNewton {
    private static final int HALVINGS = 48;

    private DampedNewton() { }

    /**
     * An evaluated solution.
     *
     * @param solution the unknowns, which nobody changes after the evaluation
     * @param error the residual measure that a damped step must reduce
     * @param outcomes a code of the comparison results of each discontinuous law
     * @param state what the caller needs to calculate the next step
     */
    public record Trial<S>(double[] solution, double error, long[] outcomes, S state) { }

    /** The equations of one solve. */
    public interface Problem<S> {
        /** @throws IllegalArgumentException if a law is not finite at the solution, so that a smaller step is necessary */
        Trial<S> evaluate(double[] solution);

        /**
         * @return the undamped Newton solution from the trial. {@link #evaluate} must not change this array. The next
         *         call of this method can use it again.
         */
        double[] step(Trial<S> trial);

        boolean converged(Trial<S> trial, double[] next);
    }

    public enum Status { CONVERGED, STALLED, LIMIT }

    /** The last accepted trial, which is the solution if the status is {@link Status#CONVERGED}. */
    public record Result<S>(Trial<S> last, Status status) { }

    /** @param limit the largest number of calls of {@link Problem#step} */
    public static <S> Result<S> solve(Problem<S> problem, Trial<S> start, int limit) {
        return solve(problem, start, limit, false);
    }

    /**
     * @param descend whether a smaller step that reduces the error comes before a full step that changes a comparison.
     *         A limiter in a loop with a high gain is continuous, and full steps jump between its two limits.
     */
    public static <S> Result<S> solve(Problem<S> problem, Trial<S> start, int limit, boolean descend) {
        Trial<S> trial = start;
        for (int solves = 1; ; solves++) {
            double[] next = problem.step(trial);
            if (problem.converged(trial, next)) return new Result<>(trial, Status.CONVERGED);
            if (solves >= limit) return new Result<>(trial, Status.LIMIT);
            Trial<S> accepted = damp(problem, trial, next, descend);
            if (accepted == null) return new Result<>(trial, Status.STALLED);
            trial = accepted;
        }
    }

    /** @return the first acceptable trial on the way to {@code next}, or null if there is none */
    private static <S> Trial<S> damp(Problem<S> problem, Trial<S> trial, double[] next, boolean descend) {
        double[] from = trial.solution();
        double fraction = 1;
        Trial<S> jump = null;
        for (int half = 0; half < HALVINGS; half++, fraction /= 2) {
            double[] candidate = new double[from.length];
            for (int row = 0; row < candidate.length; row++) {
                candidate[row] = Math.fma(fraction, next[row] - from[row], from[row]);
            }
            Trial<S> evaluated;
            try {
                evaluated = problem.evaluate(candidate);
            } catch (IllegalArgumentException outOfRange) {
                continue;  // A smaller step may stay within the finite range of each law.
            }
            // A comparison that changes its result is a jump, not a descent direction: take the full step.
            if (evaluated.error() < trial.error()) return evaluated;
            if (half == 0 && !Arrays.equals(evaluated.outcomes(), trial.outcomes())) {
                if (!descend) return evaluated;
                jump = evaluated;
            }
        }
        return jump;
    }
}
