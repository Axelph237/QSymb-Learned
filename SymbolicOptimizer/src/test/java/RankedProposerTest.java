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

    @Test
    void rankedKeysComeFirstAndTheRestFollowInIndexOrder() {
        assertArrayEquals(new int[] {3, 1, 0, 2, 4}, RankedProposer.order(List.of("d", "b"), KEYS));
        assertArrayEquals(new int[] {0, 1, 2, 3, 4}, RankedProposer.order(List.of(), KEYS));
    }

    @Test
    void unknownOrRepeatedKeysAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> RankedProposer.order(List.of("z"), KEYS));
        assertThrows(IllegalArgumentException.class, () -> RankedProposer.order(List.of("a", "a"), KEYS));
    }

    @Test
    void theThreadAppliesTheHighestRankedMatch() {
        RankedProposer p = new RankedProposer(RankedProposer.order(List.of("d", "b", "e"), KEYS), 0);
        List<Integer> tried = new ArrayList<>();
        SymbolicThread.tryDistinct(p.start(null, 5, new Random(0)), 3, (attempt, idx) -> {
            tried.add(idx);
            return idx == 1 || idx == 4;
        });
        assertEquals(List.of(3, 1), tried, "rule d misses, rule b is the first ranked match");
    }

    @Test
    void theBudgetFillsWhenNothingMatches() {
        RankedProposer p = new RankedProposer(RankedProposer.order(List.of("c"), KEYS), 0);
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
        RankedProposer.RankingFile f = RankedProposer.parse("{\"rule_keys\": [\"b\", \"a\"], \"epsilon\": 0.1, \"source\": \"x\"}");
        assertEquals(List.of("b", "a"), f.ruleKeys());
        assertEquals(0.1, f.epsilon());
        assertThrows(IllegalArgumentException.class, () -> RankedProposer.parse("{\"epsilon\": 0}"));
    }
}
