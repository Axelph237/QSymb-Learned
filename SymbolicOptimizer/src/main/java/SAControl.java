import java.util.function.IntConsumer;

// How optimize_SA starts and stops. normal() is an ordinary run; rollout() continues a logged run from one of its
// states for a fixed number of iterations, so Densify can measure what a symbolic move leads to.
record SAControl(
        long seed,
        boolean reseedEachStep,
        int startStep,
        int startDepth,
        boolean startDepthFrozen,
        boolean initialIlp,
        CircuitDAG firstSymbolic,
        boolean synchronousSymbolic,
        int maxSteps,
        IntConsumer onStep) {

    static SAControl normal() {
        return new SAControl(Params.SA_SEED, false, Integer.getInteger("longrule.k", 1), 1, false, true, null, false,
                Integer.MAX_VALUE, best -> {});
    }

    // Picks up after step `loggedStep` of a run: the next iteration is loggedStep + 1, with the depth schedule where
    // the run left it. firstSymbolic, when not null, is the symbolic move that iteration's burst starts from. The
    // symbolic thread is joined right after it starts, so the result depends only on the seed. onStep receives the
    // best cost seen so far after every iteration.
    //
    // With reseedEachStep, every iteration reseeds the optimizer's random streams from (seed, step). Rollouts of
    // different arms then draw the same numbers at the same iteration even after their circuits diverge, instead of
    // drifting onto unrelated streams after the first extra draw.
    static SAControl rollout(long seed, boolean reseedEachStep, int loggedStep, int depth, boolean depthFrozen,
                             CircuitDAG firstSymbolic, int steps, IntConsumer onStep) {
        return new SAControl(seed, reseedEachStep, loggedStep + 1, depth, depthFrozen, false, firstSymbolic, true,
                steps, onStep);
    }

    static long stepSeed(long seed, int step) {
        return seed + 0x9E3779B97F4A7C15L * step;
    }
}
