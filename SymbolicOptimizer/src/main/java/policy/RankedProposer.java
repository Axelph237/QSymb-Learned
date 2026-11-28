import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.Random;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.GsonBuilder;

// Proposes rules in a fixed order, best first, cycling so SymbolicThread's budget always fills. With probability
// epsilon a proposal is uniform instead, so every rule keeps some chance of being tried.
public final class RankedProposer implements RuleProposer {
    // The JSON a ranking file holds: rule keys (rules.json's sha256 of LHS and RHS), best first.
    record RankingFile(List<String> ruleKeys, double epsilon) {}

    private final int[] order;
    private final double epsilon;

    RankedProposer(int[] order, double epsilon) {
        if (epsilon < 0 || epsilon > 1) throw new IllegalArgumentException("epsilon " + epsilon + " is outside [0, 1]");
        this.order = order.clone();
        this.epsilon = epsilon;
    }

    // Rule indices in ranked order. Every ranked key must be one of the run's rules; rules the ranking leaves out
    // follow in index order.
    static int[] order(List<String> rankedKeys, List<String> ruleKeys) {
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < ruleKeys.size(); i++) index.put(ruleKeys.get(i), i);
        List<Integer> out = new ArrayList<>();
        boolean[] placed = new boolean[ruleKeys.size()];
        for (String k : rankedKeys) {
            Integer i = index.get(k);
            if (i == null) throw new IllegalArgumentException("ranked rule " + k + " is not in this run's rule set");
            if (placed[i]) throw new IllegalArgumentException("ranked rule " + k + " appears twice");
            placed[i] = true;
            out.add(i);
        }
        for (int i = 0; i < placed.length; i++) if (!placed[i]) out.add(i);
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    static RankingFile parse(String json) {
        RankingFile f = new GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()
                .fromJson(json, RankingFile.class);
        if (f == null || f.ruleKeys() == null) throw new IllegalArgumentException("ranking file has no rule_keys");
        return f;
    }

    static RankedProposer load(Path file, List<MatrixConstrainedRule> rules) throws IOException {
        RankingFile f = parse(Files.readString(file, StandardCharsets.UTF_8));
        List<String> keys = new ArrayList<>();
        for (MatrixConstrainedRule r : rules) keys.add(FileTrajectoryLog.ruleKey(r));
        return new RankedProposer(order(f.ruleKeys(), keys), f.epsilon());
    }

    @Override
    public PrimitiveIterator.OfInt start(CircuitDAG circuit, int ruleCount, Random rand) {
        if (ruleCount != order.length) {
            throw new IllegalStateException("ranking covers " + order.length + " rules, the thread has " + ruleCount);
        }
        return new PrimitiveIterator.OfInt() {
            private int next = 0;

            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public int nextInt() {
                if (epsilon > 0 && rand.nextDouble() < epsilon) return rand.nextInt(ruleCount);
                return order[next++ % order.length];
            }
        };
    }
}
