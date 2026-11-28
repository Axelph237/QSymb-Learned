import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DensifyTest {

    static List<Densify.LoggedBurst> bursts(boolean... timedOut) {
        List<Densify.LoggedBurst> out = new ArrayList<>();
        for (int i = 0; i < timedOut.length; i++) out.add(new Densify.LoggedBurst(i + 1, timedOut[i]));
        return out;
    }

    @Test
    void depthGrowsToTheCeilingThenHolds() {
        Map<Integer, Densify.DepthState> d = Densify.depthAfterStep(bursts(false, false, false, false, false), 4);
        assertEquals(List.of(2, 3, 4, 4, 4), List.of(d.get(1).depth(), d.get(2).depth(), d.get(3).depth(), d.get(4).depth(), d.get(5).depth()));
        assertEquals(List.of(false, false, false, true, true),
                List.of(d.get(1).frozen(), d.get(2).frozen(), d.get(3).frozen(), d.get(4).frozen(), d.get(5).frozen()));
    }

    @Test
    void timeoutDropsDepthOnceAndFreezesIt() {
        Map<Integer, Densify.DepthState> d = Densify.depthAfterStep(bursts(false, false, true, false, true, true), 13);
        assertEquals(List.of(2, 3, 2, 2, 1, 1),
                List.of(d.get(1).depth(), d.get(2).depth(), d.get(3).depth(), d.get(4).depth(), d.get(5).depth(), d.get(6).depth()));
        assertFalse(d.get(2).frozen());
        assertTrue(d.get(3).frozen());
    }

    @Test
    void depthReplayIgnoresFileOrder() {
        List<Densify.LoggedBurst> shuffled = new ArrayList<>(bursts(false, true, false));
        java.util.Collections.reverse(shuffled);
        assertEquals(Densify.depthAfterStep(bursts(false, true, false), 13), Densify.depthAfterStep(shuffled, 13));
    }

    static Densify.LoggedState state(String hash, int step) {
        return new Densify.LoggedState(hash, step, 0, "");
    }

    @Test
    void pickLabelsEachDistinctCircuitOnceAndSkipsDoneOnes() {
        List<Densify.LoggedState> states = List.of(state("a", 1), state("b", 2), state("a", 3), state("c", 4));
        List<Densify.LoggedState> picked = Densify.pick(states, Set.of("b"), 10, 0);
        assertEquals(Set.of("a", "c"), Set.copyOf(picked.stream().map(Densify.LoggedState::stateHash).toList()));
        assertEquals(1, picked.stream().filter(s -> s.stateHash().equals("a")).findFirst().get().step(),
                "a repeated circuit keeps its first step");
    }

    @Test
    void pickCountsAlreadyLabeledStatesAgainstTheCap() {
        List<Densify.LoggedState> states = List.of(state("a", 1), state("b", 2), state("c", 3), state("d", 4));
        assertEquals(2, Densify.pick(states, Set.of(), 2, 5).size());
        assertEquals(1, Densify.pick(states, Set.of("a"), 2, 5).size(), "resume tops up to the cap, not past it");
        assertEquals(0, Densify.pick(states, Set.of("a", "b"), 2, 5).size());
        assertEquals(Densify.pick(states, Set.of(), 2, 5), Densify.pick(states, Set.of(), 2, 5), "seeded");
    }

    @Test
    void ruleKeysMustMatchTheRunsRulesJson() {
        List<MatrixConstrainedRule> rules = List.of(
                new MatrixConstrainedRule(TrajectoryLogTest.LHS0, TrajectoryLogTest.RHS0, new ArrayList<>(), "birewrite"),
                new MatrixConstrainedRule(TrajectoryLogTest.LHS1, TrajectoryLogTest.RHS1, new ArrayList<>(), "birewrite"));
        List<String> keys = List.of(
                FileTrajectoryLog.sha256(TrajectoryLogTest.LHS0 + "\n" + TrajectoryLogTest.RHS0),
                FileTrajectoryLog.sha256(TrajectoryLogTest.LHS1 + "\n" + TrajectoryLogTest.RHS1));
        Densify.checkRuleKeys(keys, rules);
        assertThrows(IllegalStateException.class, () -> Densify.checkRuleKeys(List.of(keys.get(1), keys.get(0)), rules));
        assertThrows(IllegalStateException.class, () -> Densify.checkRuleKeys(keys.subList(0, 1), rules));
    }

    @Test
    void ruleLabelCarriesCostExactlyWhenMatchedAndABurstOnlyThen() {
        Densify.BurstLabel b = new Densify.BurstLabel(3, false, 10);
        new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 5, 4, b, null, null);
        new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 5, 4, null, null, null);
        new Densify.RuleLabel(0, Densify.MatchOutcome.NO_MATCH, 5, null, null, null, null);
        assertThrows(IllegalArgumentException.class, () -> new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 5, null, b, null, null));
        assertThrows(IllegalArgumentException.class, () -> new Densify.RuleLabel(0, Densify.MatchOutcome.NO_MATCH, 5, 4, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new Densify.RuleLabel(0, Densify.MatchOutcome.NO_MATCH, 5, null, b, null, null));
    }

    @Test
    void labelHasBurstsEverywhereOrNowhere() {
        Densify.BurstLabel b = new Densify.BurstLabel(3, false, 10);
        List<Densify.RuleLabel> withBurst = List.of(new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 5, 4, b, null, null));
        List<Densify.RuleLabel> matchOnly = List.of(new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 5, 4, null, null, null));
        new Densify.Label("h", 1, 2, 3L, b, null, null, withBurst);
        new Densify.Label("h", 1, null, null, null, null, null, matchOnly);
        assertThrows(IllegalArgumentException.class, () -> new Densify.Label("h", 1, 2, 3L, b, null, null, matchOnly));
        assertThrows(IllegalArgumentException.class, () -> new Densify.Label("h", 1, null, null, null, null, null, withBurst));
        assertThrows(IllegalArgumentException.class, () -> new Densify.Label("h", 1, 2, null, b, null, null, withBurst));
    }

    @Test
    void gateCountSkipsTheQasmHeader() {
        String qasm = "OPENQASM 2.0;\ninclude \"qelib1.inc\";\nqreg q[3];\ncreg c[3];\nrz(-theta1) q[0];\ncx q[0],q[1];\nsx q[2];\n";
        assertEquals(3, Densify.gateCount(qasm));
    }

    @Test
    void longRulesAreReversedLikeOptimizeSh() {
        // Expected lines are optimize.sh's reversal loop run on the same input.
        List<String> in = List.of("cx q0,q1; rz(a) q0; | rz(a) q0; cx q0,q1;", "h q0; h q0; | ",
                "x q0; | sx q0; sx q0; when a | b", "p | q | r", "", "a | b when c when d");
        assertEquals(List.of("rz(a) q0; cx q0,q1; | cx q0,q1; rz(a) q0;", " | h q0; h q0;",
                "sx q0; sx q0; | x q0; when a | b", "q | r | p | q", "b when c | a when c when d"),
                Densify.reversedLongRules(in));
    }

    @Test
    void shardsPartitionStatesByHash() {
        List<String> hashes = new ArrayList<>();
        for (int i = 0; i < 40; i++) hashes.add(FileTrajectoryLog.sha256("state" + i));
        int[] counts = new int[4];
        for (String h : hashes) {
            int shard = Densify.shardOf(h, 4);
            assertEquals(shard, Densify.shardOf(h, 4));
            counts[shard]++;
        }
        for (int c : counts) assertTrue(c > 0, "every shard gets states");
        assertEquals(0, Densify.shardOf(hashes.get(0), 1));
    }

    @Test
    void rolloutSeedsAreDistinctAndDependOnTheState() {
        List<Long> a = Densify.rolloutSeeds(0, "ab".repeat(32), 4);
        assertEquals(4, Set.copyOf(a).size());
        assertEquals(a, Densify.rolloutSeeds(0, "ab".repeat(32), 4));
        assertFalse(a.equals(Densify.rolloutSeeds(0, "cd".repeat(32), 4)));
    }

    @Test
    void seedShardsPartitionTheSeeds() {
        List<Long> seeds = Densify.rolloutSeeds(0, "ab".repeat(32), 16);
        List<Long> joined = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            List<Long> part = Densify.seedShard(seeds, i, 4);
            assertEquals(4, part.size());
            joined.addAll(part);
        }
        assertEquals(Set.copyOf(seeds), Set.copyOf(joined));
        assertEquals(16, joined.size());
        assertEquals(seeds, Densify.seedShard(seeds, 0, 1));
    }

    @Test
    void rolloutsAppearOnlyWithTheLabelsRollouts() {
        Densify.RolloutLabel arm = new Densify.RolloutLabel(List.of(List.of(5, 4)), 10);
        Densify.Rollouts rollouts = new Densify.Rollouts(2, List.of(7L), false, arm);
        List<Densify.RuleLabel> rules = List.of(new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 5, 4, null, arm, null));
        new Densify.Label("h", 1, null, null, null, rollouts, null, rules);
        assertThrows(IllegalArgumentException.class, () -> new Densify.Label("h", 1, null, null, null, null, null, rules));
        assertThrows(IllegalArgumentException.class,
                () -> new Densify.RuleLabel(0, Densify.MatchOutcome.NO_MATCH, 5, null, null, arm, null));
    }

    @Test
    void lookaheadDepthFollowsTheSchedule() {
        assertEquals(5, Densify.nextDepth(new Densify.DepthState(4, false), 13));
        assertEquals(13, Densify.nextDepth(new Densify.DepthState(13, false), 13));
        assertEquals(4, Densify.nextDepth(new Densify.DepthState(4, true), 13));
    }

    @Test
    void stepSeedsDifferAcrossStepsAndRolloutSeeds() {
        Set<Long> seen = new java.util.HashSet<>();
        for (long seed : Densify.rolloutSeeds(0, "ab".repeat(32), 16)) {
            for (int step = 0; step < 1000; step++) seen.add(SAControl.stepSeed(seed, step));
        }
        assertEquals(16 * 1000, seen.size());
    }

    @Test
    void treeNodeExpandsExactlyWhenItsBurstFinished() {
        Densify.TreeLeaf leaf = new Densify.TreeLeaf(3, 9, 8, false, 100, "h1", false);
        new Densify.TreeNode(9, false, 100, "h0", false, 20L, List.of(leaf));
        new Densify.TreeNode(9, false, 100, "h0", false, 20L, List.of());
        new Densify.TreeNode(9, true, 60000, "h0", false, null, null);
        assertThrows(IllegalArgumentException.class, () -> new Densify.TreeNode(9, true, 1, "h0", false, 20L, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Densify.TreeNode(9, false, 1, "h0", false, null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Densify.TreeNode(9, false, 1, "h0", false, null, null));
    }

    @Test
    void treeNodesAppearOnlyWithTheLabelsTree() {
        Densify.TreeNode node = new Densify.TreeNode(9, false, 100, "h0", false, 20L, List.of());
        Densify.Tree tree = new Densify.Tree(4, 5, 7L, node);
        List<Densify.RuleLabel> rules = List.of(new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 5, 9, null, null, node));
        new Densify.Label("h", 1, null, null, null, null, tree, rules);
        assertThrows(IllegalArgumentException.class, () -> new Densify.Label("h", 1, null, null, null, null, null, rules));
        assertThrows(IllegalArgumentException.class,
                () -> new Densify.RuleLabel(0, Densify.MatchOutcome.NO_MATCH, 5, null, null, null, node));
    }

    @Test
    void labeledHashesDropsATruncatedLastLine(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("labels.jsonl");
        Files.writeString(out, "{\"state_hash\":\"a\"}\n{\"state_hash\":\"b\"}\n{\"state_ha");
        assertEquals(Set.of("a", "b"), Densify.labeledHashes(out));
        assertEquals(List.of("{\"state_hash\":\"a\"}", "{\"state_hash\":\"b\"}"), Files.readAllLines(out));
        Files.writeString(out, "{\"state_ha\n{\"state_hash\":\"b\"}\n");
        assertThrows(RuntimeException.class, () -> Densify.labeledHashes(out), "only the last line may be partial");
    }

    @Test
    void labelSerializesToTheSchemaShape() throws Exception {
        Densify.BurstLabel base = new Densify.BurstLabel(7, false, 120);
        Densify.Label label = new Densify.Label("ab".repeat(32), 3, 4, 99L, base, null, null, List.of(
                new Densify.RuleLabel(0, Densify.MatchOutcome.SKIPPED_GATES, 0, null, null, null, null),
                new Densify.RuleLabel(1, Densify.MatchOutcome.NO_MATCH, 12, null, null, null, null),
                new Densify.RuleLabel(2, Densify.MatchOutcome.MATCHED, 30, 7, new Densify.BurstLabel(5, true, 60000), null, null)));
        JsonObject j = JsonParser.parseString(Densify.GSON.toJson(label)).getAsJsonObject();
        assertEquals(Set.of("state_hash", "step", "depth", "chunk_seed", "base", "rules"), j.keySet());
        assertEquals(Set.of("cost_out", "timed_out", "wall_ms"), j.getAsJsonObject("base").keySet());
        JsonObject miss = j.getAsJsonArray("rules").get(1).getAsJsonObject();
        assertEquals(Set.of("rule_id", "outcome", "wall_ms"), miss.keySet());
        assertEquals("no_match", miss.get("outcome").getAsString());
        JsonObject hit = j.getAsJsonArray("rules").get(2).getAsJsonObject();
        assertEquals(Set.of("rule_id", "outcome", "wall_ms", "cost_after", "burst"), hit.keySet());
        assertEquals("matched", hit.get("outcome").getAsString());
        assertTrue(hit.getAsJsonObject("burst").get("timed_out").getAsBoolean());
        assertFalse(j.getAsJsonObject("base").get("timed_out").getAsBoolean());

        Densify.Label matchOnly = new Densify.Label("cd".repeat(32), 4, null, null, null, null, null, List.of(
                new Densify.RuleLabel(0, Densify.MatchOutcome.NO_MATCH, 12, null, null, null, null),
                new Densify.RuleLabel(1, Densify.MatchOutcome.MATCHED, 30, 7, null, null, null)));
        JsonObject m = JsonParser.parseString(Densify.GSON.toJson(matchOnly)).getAsJsonObject();
        assertEquals(Set.of("state_hash", "step", "rules"), m.keySet());
        assertEquals(Set.of("rule_id", "outcome", "wall_ms", "cost_after"), m.getAsJsonArray("rules").get(1).getAsJsonObject().keySet());

        Densify.RolloutLabel arm = new Densify.RolloutLabel(List.of(List.of(9, 8), List.of(9, 9)), 2000);
        Densify.Label withRollouts = new Densify.Label("ef".repeat(32), 5, null, null, null,
                new Densify.Rollouts(2, List.of(11L, 12L), false, arm), null, List.of(
                new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 30, 9, null, arm, null),
                new Densify.RuleLabel(1, Densify.MatchOutcome.MATCHED, 30, 12, null, null, null),
                new Densify.RuleLabel(2, Densify.MatchOutcome.NO_MATCH, 12, null, null, null, null)));
        JsonObject r = JsonParser.parseString(Densify.GSON.toJson(withRollouts)).getAsJsonObject();
        assertEquals(Set.of("state_hash", "step", "rollouts", "rules"), r.keySet());
        assertEquals(Set.of("horizon", "seeds", "reseed", "base"), r.getAsJsonObject("rollouts").keySet());
        assertEquals(Set.of("costs", "wall_ms"), r.getAsJsonObject("rollouts").getAsJsonObject("base").keySet());
        assertEquals(Set.of("rule_id", "outcome", "wall_ms", "cost_after", "rollout"),
                r.getAsJsonArray("rules").get(0).getAsJsonObject().keySet());

        assertFalse(r.getAsJsonObject("rollouts").get("reseed").getAsBoolean());

        Densify.TreeLeaf leaf = new Densify.TreeLeaf(4, 9, 7, false, 300, "0123456789abcdef", false);
        Densify.TreeNode node = new Densify.TreeNode(9, false, 400, "fedcba9876543210", false, 50L, List.of(leaf));
        Densify.Label withTree = new Densify.Label("12".repeat(32), 6, null, null, null, null,
                new Densify.Tree(4, 5, 99L, new Densify.TreeNode(9, true, 60000, "fedcba9876543210", false, null, null)),
                List.of(new Densify.RuleLabel(0, Densify.MatchOutcome.MATCHED, 30, 9, null, null, node),
                        new Densify.RuleLabel(1, Densify.MatchOutcome.MATCHED, 30, 12, null, null, null),
                        new Densify.RuleLabel(2, Densify.MatchOutcome.NO_MATCH, 12, null, null, null, null)));
        JsonObject t = JsonParser.parseString(Densify.GSON.toJson(withTree)).getAsJsonObject();
        assertEquals(Set.of("state_hash", "step", "tree", "rules"), t.keySet());
        assertEquals(Set.of("depth", "next_depth", "chunk_seed", "base"), t.getAsJsonObject("tree").keySet());
        assertEquals(Set.of("cost", "timed_out", "wall_ms", "hash", "cached"), t.getAsJsonObject("tree").getAsJsonObject("base").keySet());
        JsonObject treeHit = t.getAsJsonArray("rules").get(0).getAsJsonObject().getAsJsonObject("tree");
        assertEquals(Set.of("cost", "timed_out", "wall_ms", "hash", "cached", "match_ms", "next"), treeHit.keySet());
        assertEquals(Set.of("rule_id", "cost_after", "cost", "timed_out", "wall_ms", "hash", "cached"),
                treeHit.getAsJsonArray("next").get(0).getAsJsonObject().keySet());

        Path sample = Paths.get(System.getProperty("basedir", "SymbolicOptimizer"), "target", "sample-labels.jsonl");
        Files.createDirectories(sample.getParent());
        Files.writeString(sample, Densify.GSON.toJson(label) + "\n" + Densify.GSON.toJson(matchOnly) + "\n"
                + Densify.GSON.toJson(withRollouts) + "\n" + Densify.GSON.toJson(withTree) + "\n", StandardCharsets.UTF_8);
    }
}
