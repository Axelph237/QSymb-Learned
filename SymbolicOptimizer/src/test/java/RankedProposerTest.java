//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.PrimitiveIterator;
import java.util.Random;

import org.junit.jupiter.api.Test;

class RankedProposerTest {
    private static final List<String> KEYS = List.of("a", "b", "c", "d", "e");

    private static int[] order(List<Integer> ids, List<String> keys) {
        return RankedProposer.order(new RankedProposer.RankingFile(ids, keys, 0), KEYS);
    }

    private static int[] order(List<Integer> ids) {
        List<String> keys = new ArrayList<>();
        for (int i : ids) keys.add(KEYS.get(i));
        return order(ids, keys);
    }

    @Test
    void rankedRulesComeFirstAndTheRestFollowInIndexOrder() {
        assertArrayEquals(new int[] {3, 1, 0, 2, 4}, order(List.of(3, 1)));
        assertArrayEquals(new int[] {0, 1, 2, 3, 4}, order(List.of()));
    }

    @Test
    void rulesWithTheSameKeyAreRankedByIndex() {
        List<String> dup = List.of("a", "b", "a", "c");
        assertArrayEquals(new int[] {2, 3, 0, 1},
                RankedProposer.order(new RankedProposer.RankingFile(List.of(2, 3, 0), List.of("a", "c", "a"), 0), dup));
    }

    @Test
    void rankingsForAnotherRuleSetOrRepeatedRulesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> order(List.of(0), List.of("b")), "key does not match index");
        assertThrows(IllegalArgumentException.class, () -> order(List.of(9), List.of("a")), "index out of range");
        assertThrows(IllegalArgumentException.class, () -> order(List.of(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> order(List.of(0, 1), List.of("a")));
    }

    @Test
    void theThreadAppliesTheHighestRankedMatch() {
        RankedProposer p = new RankedProposer(order(List.of(3, 1, 4)), 0);
        List<Integer> tried = new ArrayList<>();
        SymbolicThread.tryDistinct(p.start(null, 5, new Random(0)), 3, (attempt, idx) -> {
            tried.add(idx);
            return idx == 1 || idx == 4;
        });
        assertEquals(List.of(3, 1), tried, "rule d misses, rule b is the first ranked match");
    }

    @Test
    void theBudgetFillsWhenNothingMatches() {
        RankedProposer p = new RankedProposer(order(List.of(2)), 0);
        List<Integer> tried = new ArrayList<>();
        SymbolicThread.tryDistinct(p.start(null, 5, new Random(0)), 5, (attempt, idx) -> tried.add(idx) && false);
        assertEquals(List.of(2, 0, 1, 3, 4), tried);
    }

    @Test
    void epsilonOneIsUniform() {
        PrimitiveIterator.OfInt it = new RankedProposer(new int[] {4, 3, 2, 1, 0}, 1.0).start(null, 5, new Random(7));
        Random r = new Random(7);
        for (int i = 0; i < 20; i++) {
            r.nextDouble();
            assertEquals(r.nextInt(5), it.nextInt());
        }
        assertThrows(IllegalStateException.class, () -> new RankedProposer(new int[] {0, 1}, 0).start(null, 5, new Random(0)));
    }

    @Test
    void rankingFilesParseWithSnakeCaseKeys() {
        RankedProposer.RankingFile f = RankedProposer.parse(
                "{\"rule_ids\": [1, 0], \"rule_keys\": [\"b\", \"a\"], \"epsilon\": 0.1, \"source\": \"x\"}");
        assertEquals(List.of(1, 0), f.ruleIds());
        assertEquals(List.of("b", "a"), f.ruleKeys());
        assertEquals(0.1, f.epsilon());
        assertThrows(IllegalArgumentException.class, () -> RankedProposer.parse("{\"rule_keys\": [\"a\"]}"));
    }
}
