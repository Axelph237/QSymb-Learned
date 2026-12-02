//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class UniformProposerParityTest {

    record Trace(List<Integer> order, int draws, long nextAfter) {}

    // The pre-policy SymbolicThread.run() loop, with rule application replaced by predicates.
    static Trace originalLoop(Random rand, int total, int budget, IntPredicate skipsGates, IntPredicate matches) {
        List<Integer> order = new ArrayList<>();
        int draws = 0;
        java.util.HashSet<Integer> tried = new java.util.HashSet<>();

        while (tried.size() < budget) {
            int idx = rand.nextInt(total);
            draws++;
            if (!tried.add(idx)) continue;

            order.add(idx);
            if (skipsGates.test(idx)) {
                continue;
            }
            if (matches.test(idx)) {
                rand.nextDouble();
                return new Trace(order, draws, rand.nextLong());
            }
        }
        return new Trace(order, draws, rand.nextLong());
    }

    static Trace viaProposer(Random rand, int total, int budget, IntPredicate skipsGates, IntPredicate matches) {
        List<Integer> order = new ArrayList<>();
        List<Integer> attempts = new ArrayList<>();
        SymbolicThread.tryDistinct(new UniformProposer().start(null, total, rand), budget, (attempt, idx) -> {
            attempts.add(attempt);
            order.add(idx);
            if (skipsGates.test(idx)) return false;
            if (matches.test(idx)) {
                rand.nextDouble();
                return true;
            }
            return false;
        });
        for (int i = 0; i < attempts.size(); i++) assertEquals(i, attempts.get(i), "attempt numbers are 0..n-1");
        return new Trace(order, -1, rand.nextLong());
    }

    @Test
    void sameAttemptOrderAndRandomStateAsOriginalLoop() {
        long[] seeds = {0, 1, 30, 31, 12345};
        int[] totals = {1, 2, 5, 37, 400};
        List<IntPredicate[]> predicateSets = List.of(
                new IntPredicate[]{i -> false, i -> false},
                new IntPredicate[]{i -> i % 3 == 0, i -> false},
                new IntPredicate[]{i -> i % 3 == 0, i -> i % 7 == 4},
                new IntPredicate[]{i -> false, i -> i % 2 == 1});
        int casesWithRepeats = 0;
        int casesWithSkips = 0;
        for (long seed : seeds) {
            for (int total : totals) {
                int coverageBudget = Math.max(1, Math.min(total, (int) Math.round(0.20 * total)));
                for (int budget : new int[]{coverageBudget, total}) {
                    for (IntPredicate[] p : predicateSets) {
                        Trace expected = originalLoop(new Random(seed), total, budget, p[0], p[1]);
                        Trace actual = viaProposer(new Random(seed), total, budget, p[0], p[1]);
                        String label = "seed=" + seed + " total=" + total + " budget=" + budget;
                        assertEquals(expected.order(), actual.order(), label);
                        assertEquals(expected.nextAfter(), actual.nextAfter(), "Random state after loop, " + label);
                        if (expected.draws() > expected.order().size()) casesWithRepeats++;
                        if (expected.order().stream().anyMatch(p[0]::test)) casesWithSkips++;
                    }
                }
            }
        }
        assertTrue(casesWithRepeats > 0, "repeat-rejection path exercised");
        assertTrue(casesWithSkips > 0, "skipped-gates path exercised");
    }
}
