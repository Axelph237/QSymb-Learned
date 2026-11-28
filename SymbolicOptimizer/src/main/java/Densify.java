import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.Option;
import org.apache.commons.cli.Options;
import org.apache.commons.cli.ParseException;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.annotations.SerializedName;

// Labels logged states offline (schemas/labels.schema.json). For each sampled state it tries every symbolic rule and
// records whether it matched. With -gain, for each rule that matches it also runs the burst the optimizer would run
// next, once on the rewritten circuit and once on the state itself; the gain of a rule is the difference between
// those two burst results. With -rollouts, it instead continues the optimizer itself for -horizon iterations from the
// state, once per seed with no symbolic move and once per seed after each accepted match, recording the best cost
// after every iteration; with -reseed those rollouts reseed every iteration (SAControl.rollout). With -tree, it
// instead builds a deterministic two-move lookahead with no long rules, no ILP and one fixed chunk window: the burst
// after each accepted match, then every accepted match on that burst's output followed by one more burst.
public final class Densify {
    static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .disableHtmlEscaping()
            .create();

    enum MatchOutcome {
        @SerializedName("skipped_gates") SKIPPED_GATES,
        @SerializedName("no_match") NO_MATCH,
        @SerializedName("matched") MATCHED
    }

    record LoggedState(String stateHash, int step, int cost, String qasm) {}

    record LoggedBurst(int step, boolean timedOut) {}

    record BurstLabel(int costOut, boolean timedOut, long wallMs) {}

    // costs.get(i).get(h) is the best cost after iteration h + 1 of the rollout with seed i.
    record RolloutLabel(List<List<Integer>> costs, long wallMs) {}

    record Rollouts(int horizon, List<Long> seeds, boolean reseed, RolloutLabel base) {}

    // The second move of a -tree lookahead: rule ruleId matched the first burst's output, and the burst after it left
    // cost. hash names that burst's output; cached marks a burst whose input already appeared in this state's tree,
    // so its result was reused and wallMs is 0.
    record TreeLeaf(int ruleId, int costAfter, int cost, boolean timedOut, long wallMs, String hash, boolean cached) {}

    // The first burst of a -tree lookahead and the moves tried on its output. next and matchMs are null when the
    // burst timed out, since the optimizer would then lower the depth and the tree stops. A node whose output
    // already appeared in this state's tree reuses that node's leaves, marked cached.
    record TreeNode(int cost, boolean timedOut, long wallMs, String hash, boolean cached, Long matchMs, List<TreeLeaf> next) {
        TreeNode {
            if (timedOut != (next == null) || (next == null) != (matchMs == null)) {
                throw new IllegalArgumentException("a tree node has next and match_ms exactly when its burst finished");
            }
        }
    }

    // depth is the run's burst depth after the state's step, nextDepth the depth the schedule moves to after that
    // burst finishes. Every burst in the tree uses chunkSeed for its window.
    record Tree(int depth, int nextDepth, long chunkSeed, TreeNode base) {}

    record RuleLabel(int ruleId, MatchOutcome outcome, long wallMs, Integer costAfter, BurstLabel burst, RolloutLabel rollout,
                     TreeNode tree) {
        RuleLabel {
            if ((outcome == MatchOutcome.MATCHED) != (costAfter != null)) {
                throw new IllegalArgumentException("cost_after is present exactly when the rule matched");
            }
            if ((burst != null || rollout != null || tree != null) && outcome != MatchOutcome.MATCHED) {
                throw new IllegalArgumentException("only a matched rule has a burst, a rollout or a tree");
            }
        }

        static RuleLabel miss(int ruleId, MatchOutcome outcome, long wallMs) {
            return new RuleLabel(ruleId, outcome, wallMs, null, null, null, null);
        }
    }

    // depth, chunkSeed and base are set only with -gain, and then every matched rule carries its burst too. rollouts
    // is set only with -rollouts, and then every match the optimizer would accept (cost_after at most the state's
    // cost) carries its rollout. A rejected move leaves the state unchanged, so its rollout is the base rollout.
    // tree is set only with -tree, and then every accepted match carries its tree node.
    record Label(String stateHash, int step, Integer depth, Long chunkSeed, BurstLabel base, Rollouts rollouts,
                 Tree tree, List<RuleLabel> rules) {
        Label {
            boolean gain = base != null;
            if ((depth != null) != gain || (chunkSeed != null) != gain) {
                throw new IllegalArgumentException("depth, chunk_seed and base are present together");
            }
            for (RuleLabel r : rules) {
                if (r.outcome() == MatchOutcome.MATCHED && (r.burst() != null) != gain) {
                    throw new IllegalArgumentException("matched rules have a burst exactly when the label has a base");
                }
                if (rollouts == null && r.rollout() != null) {
                    throw new IllegalArgumentException("a rule has a rollout but the label has no rollouts");
                }
                if (tree == null && r.tree() != null) {
                    throw new IllegalArgumentException("a rule has a tree node but the label has no tree");
                }
            }
        }
    }

    record DepthState(int depth, boolean frozen) {}

    // The opt1 depth the SA loop uses for the burst after each step: it starts at 1, grows by one after every burst
    // that finishes until the ceiling, and after a timeout drops by one (floor 1) and stops growing.
    static Map<Integer, DepthState> depthAfterStep(List<LoggedBurst> bursts, int ceiling) {
        List<LoggedBurst> ordered = new ArrayList<>(bursts);
        ordered.sort((a, b) -> Integer.compare(a.step(), b.step()));
        Map<Integer, DepthState> out = new HashMap<>();
        int depth = 1;
        boolean frozen = false;
        for (LoggedBurst b : ordered) {
            if (b.timedOut()) {
                if (depth > 1) depth--;
                frozen = true;
            } else if (!frozen) {
                if (depth >= ceiling) frozen = true;
                else depth++;
            }
            out.put(b.step(), new DepthState(depth, frozen));
        }
        return out;
    }

    // The depth depthAfterStep would move to after one more burst that finishes.
    static int nextDepth(DepthState state, int ceiling) {
        return !state.frozen() && state.depth() < ceiling ? state.depth() + 1 : state.depth();
    }

    // Distinct circuits not yet labeled, in a seeded random order so a time budget cut still leaves a uniform sample.
    static List<LoggedState> pick(List<LoggedState> states, Set<String> done, int max, long seed) {
        Map<String, LoggedState> firstByHash = new LinkedHashMap<>();
        for (LoggedState s : states) firstByHash.putIfAbsent(s.stateHash(), s);
        List<LoggedState> todo = new ArrayList<>();
        for (LoggedState s : firstByHash.values()) if (!done.contains(s.stateHash())) todo.add(s);
        Collections.shuffle(todo, new Random(seed));
        int remaining = Math.max(0, max - (firstByHash.size() - todo.size()));
        return todo.subList(0, Math.min(todo.size(), remaining));
    }

    // Gate statements in a logged state's QASM, which has one statement per line.
    static int gateCount(String qasm) {
        int n = 0;
        for (String line : qasm.split("\n")) {
            String t = line.strip();
            if (t.endsWith(";") && !t.startsWith("OPENQASM") && !t.startsWith("include")
                    && !t.startsWith("qreg") && !t.startsWith("creg")) n++;
        }
        return n;
    }

    static void checkRuleKeys(List<String> loggedKeys, List<MatrixConstrainedRule> rules) {
        List<String> keys = new ArrayList<>();
        for (MatrixConstrainedRule r : rules) keys.add(FileTrajectoryLog.sha256(r.getLHS() + "\n" + r.getRHS()));
        if (!keys.equals(loggedKeys)) {
            throw new IllegalStateException("rule files do not reproduce the run's rules.json (" + keys.size()
                    + " rules loaded, " + loggedKeys.size() + " logged); pass the -r and -sr files the run used");
        }
    }

    static long chunkSeed(long seed, String stateHash) {
        return seed * 1_000_003L + Long.parseUnsignedLong(stateHash.substring(0, 15), 16);
    }

    static int shardOf(String stateHash, int shards) {
        return (int) Long.remainderUnsigned(Long.parseUnsignedLong(stateHash.substring(0, 15), 16), shards);
    }

    static List<Long> rolloutSeeds(long seed, String stateHash, int n) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(chunkSeed(seed, stateHash) + 7919L * (i + 1));
        return out;
    }

    // Seed shard i of n: every n-th seed starting at i, so several processes can split one state's rollouts.
    static List<Long> seedShard(List<Long> seeds, int i, int n) {
        List<Long> out = new ArrayList<>();
        for (int k = i; k < seeds.size(); k += n) out.add(seeds.get(k));
        return out;
    }

    // optimize.sh's -lr file for nam and ibmnew: each "lhs | rhs when cond" line of the -r file with its sides swapped.
    static List<String> reversedLongRules(List<String> rules) {
        List<String> out = new ArrayList<>();
        for (String line : rules) {
            if (line.isEmpty()) continue;
            String cond = "";
            String body = line;
            if (line.contains(" when ")) {
                cond = " when " + line.substring(line.indexOf(" when ") + 6);
                body = line.substring(0, line.lastIndexOf(" when "));
            }
            String lhs = body.substring(0, body.lastIndexOf(" | "));
            String rhs = body.substring(body.indexOf(" | ") + 3);
            out.add(rhs + " | " + lhs + cond);
        }
        return out;
    }

    // Everything optimize_SA needs besides the start state, as optimize.sh passes it: -ilp true, -symb true, uniform
    // proposals, and the reversed concrete rules as long rules.
    record RolloutSetup(List<String> rules, List<String> longRules, List<MatrixConstrainedRule> symbRules,
                        List<String> commutative, String gateset, int minSymb, int maxSymb, int horizon, int seeds,
                        boolean reseed, int seedShard, int seedShards) {}
    private final EggGen egraph;
    private final List<String> rewrites;
    private final Optimizer optimizer;
    private final List<MatrixConstrainedRule> matrices;
    private final int minSymb;
    private final int maxSymb;
    private final RolloutSetup rollout;
    private final boolean tree;
    private final int depthCeiling;

    Densify(Optimizer optimizer, EggGen egraph, List<String> rewrites, List<MatrixConstrainedRule> matrices, int minSymb,
            int maxSymb, RolloutSetup rollout, boolean tree, int depthCeiling) {
        this.optimizer = optimizer;
        this.egraph = egraph;
        this.rewrites = rewrites;
        this.matrices = matrices;
        this.minSymb = minSymb;
        this.maxSymb = maxSymb;
        this.rollout = rollout;
        this.tree = tree;
        this.depthCeiling = depthCeiling;
    }

    // The best cost after each of rollout.horizon() iterations of optimize_SA, continuing the run after loggedStep.
    private List<Integer> rollout(CircuitDAG state, CircuitDAG firstSymbolic, int loggedStep, DepthState depth, long seed) {
        List<Integer> costs = new ArrayList<>();
        EggGen.Circuit circuit = QASMAstBuilder.parse(state.toQASM());
        optimizer.optimize_SA(new EggGen.ConstrainedCircuit(circuit, new EggGen.Permutation(new ArrayList<>())),
                rollout.rules(), rollout.longRules(), rollout.symbRules(), new ArrayList<>(), 1, 1,
                rollout.minSymb(), rollout.maxSymb(), Integer.MAX_VALUE, true, rollout.commutative(), true,
                rollout.gateset(), new UniformProposer(), TrajectoryLog.Opener.DISABLED,
                SAControl.rollout(seed, rollout.reseed(), loggedStep, depth.depth(), depth.frozen(), firstSymbolic,
                        rollout.horizon(), costs::add));
        if (costs.size() != rollout.horizon()) {
            throw new IllegalStateException("rollout ran " + costs.size() + " of " + rollout.horizon() + " iterations");
        }
        return costs;
    }

    private RolloutLabel rollouts(CircuitDAG state, CircuitDAG firstSymbolic, int loggedStep, DepthState depth, List<Long> seeds) {
        long t0 = System.nanoTime();
        List<List<Integer>> costs = new ArrayList<>();
        for (long s : seeds) costs.add(rollout(state, firstSymbolic, loggedStep, depth, s));
        return new RolloutLabel(costs, elapsedMs(t0));
    }

    private record Burst(CircuitDAG out, int cost, boolean timedOut, long wallMs) {}

    // Same install, burst, and cleanup sequence as one optimize_SA iteration.
    private Burst runBurst(CircuitDAG input, int depth, long chunkSeed) {
        egraph.push();
        egraph.clearRules();
        for (String r : rewrites) egraph.addRewrite(r);
        long t0 = System.nanoTime();
        Optimizer.BurstResult result = Optimizer.burst(egraph, input, depth, new Random(chunkSeed));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (!egraph.timedOut()) egraph.pop();
        return new Burst(result.out(), result.out().cost(Params.OPTIMIZATION_OBJECTIVE), result.timedOut(), ms);
    }

    private BurstLabel burst(CircuitDAG input, int depth, long chunkSeed) {
        Burst b = runBurst(input, depth, chunkSeed);
        return new BurstLabel(b.cost(), b.timedOut(), b.wallMs());
    }

    // The symbolic thread's rewrite of rule idx, or null when the rule lacks the circuit's gates or does not match.
    private CircuitDAG rewrite(CircuitDAG circuit, Set<String> gates, int idx) {
        if (SymbolicThread.lacksGates(List.of(), matrices, idx, gates)) return null;
        return SymbolicThread.rewrite(optimizer, circuit, List.of(), matrices, idx, minSymb, maxSymb);
    }

    static String circuitHash(CircuitDAG c) {
        return FileTrajectoryLog.sha256(c.toQASM()).substring(0, 16);
    }

    // One state's -tree lookahead. Bursts are memoized on (input, depth) and match sweeps on the circuit, so a move
    // that leads to a circuit already in the tree costs nothing more.
    private final class Lookahead {
        private record Expansion(List<TreeLeaf> leaves, long matchMs) {}

        private final int depth;
        private final int nextDepth;
        private final long chunkSeed;
        private final Map<String, Burst> bursts = new HashMap<>();
        private final Map<String, Expansion> expansions = new HashMap<>();

        Lookahead(int depth, int nextDepth, long chunkSeed) {
            this.depth = depth;
            this.nextDepth = nextDepth;
            this.chunkSeed = chunkSeed;
        }

        private record Visit(Burst burst, boolean cached) {
            long wallMs() {
                return cached ? 0 : burst.wallMs();
            }
        }

        private Visit burst(CircuitDAG input, int d) {
            String key = d + ":" + circuitHash(input);
            boolean cached = bursts.containsKey(key);
            return new Visit(bursts.computeIfAbsent(key, k -> runBurst(input, d, chunkSeed)), cached);
        }

        TreeNode node(CircuitDAG input) {
            Visit v = burst(input, depth);
            Burst b = v.burst();
            boolean cached = v.cached();
            long wall = v.wallMs();
            String hash = circuitHash(b.out());
            if (b.timedOut()) return new TreeNode(b.cost(), true, wall, hash, cached, null, null);
            Expansion e = expansions.get(hash);
            if (e != null) {
                List<TreeLeaf> reused = new ArrayList<>();
                for (TreeLeaf l : e.leaves()) {
                    reused.add(new TreeLeaf(l.ruleId(), l.costAfter(), l.cost(), l.timedOut(), 0, l.hash(), true));
                }
                return new TreeNode(b.cost(), false, wall, hash, cached, 0L, reused);
            }
            e = expand(b.out());
            expansions.put(hash, e);
            return new TreeNode(b.cost(), false, wall, hash, cached, e.matchMs(), e.leaves());
        }

        private Expansion expand(CircuitDAG circuit) {
            int cost = circuit.cost(Params.OPTIMIZATION_OBJECTIVE);
            Set<String> gates = SymbolicThread.circuitGateNames(circuit);
            List<TreeLeaf> leaves = new ArrayList<>();
            long matchNs = 0;
            for (int idx = 0; idx < matrices.size(); idx++) {
                long t0 = System.nanoTime();
                CircuitDAG after = rewrite(circuit, gates, idx);
                matchNs += System.nanoTime() - t0;
                if (after == null) continue;
                int costAfter = after.cost(Params.OPTIMIZATION_OBJECTIVE);
                if (costAfter > cost) continue;
                Visit v = burst(after, nextDepth);
                leaves.add(new TreeLeaf(idx, costAfter, v.burst().cost(), v.burst().timedOut(), v.wallMs(),
                        circuitHash(v.burst().out()), v.cached()));
            }
            return new Expansion(leaves, matchNs / 1_000_000);
        }
    }

    // gainDepth is the opt1 depth for the gain bursts, or null for none. depth is the run's depth schedule after the
    // state's step; it is needed only for rollouts.
    Label label(LoggedState state, Integer gainDepth, DepthState depth, long seed) {
        CircuitDAG circuit = QASMToDAGVisitor.parse(state.qasm());
        int cost = circuit.cost(Params.OPTIMIZATION_OBJECTIVE);
        if (cost != state.cost()) {
            throw new IllegalStateException("state " + state.stateHash() + " parses to cost " + cost + ", logged " + state.cost());
        }
        long cs = chunkSeed(seed, state.stateHash());
        BurstLabel base = gainDepth == null ? null : burst(circuit, gainDepth, cs);
        List<Long> seeds = rollout == null ? null
                : seedShard(rolloutSeeds(seed, state.stateHash(), rollout.seeds()), rollout.seedShard(), rollout.seedShards());
        Rollouts rollouts = rollout == null ? null : new Rollouts(rollout.horizon(), seeds, rollout.reseed(),
                rollouts(circuit, null, state.step(), depth, seeds));
        Lookahead lookahead = tree ? new Lookahead(depth.depth(), nextDepth(depth, depthCeiling), cs) : null;
        Tree treeLabel = lookahead == null ? null
                : new Tree(lookahead.depth, lookahead.nextDepth, cs, lookahead.node(circuit));
        Set<String> gates = SymbolicThread.circuitGateNames(circuit);
        List<RuleLabel> rules = new ArrayList<>();
        for (int idx = 0; idx < matrices.size(); idx++) {
            long t0 = System.nanoTime();
            if (SymbolicThread.lacksGates(List.of(), matrices, idx, gates)) {
                rules.add(RuleLabel.miss(idx, MatchOutcome.SKIPPED_GATES, elapsedMs(t0)));
                continue;
            }
            CircuitDAG after = rewrite(circuit, gates, idx);
            long matchMs = elapsedMs(t0);
            if (after == null) {
                rules.add(RuleLabel.miss(idx, MatchOutcome.NO_MATCH, matchMs));
            } else {
                int costAfter = after.cost(Params.OPTIMIZATION_OBJECTIVE);
                boolean accepted = costAfter <= cost;
                rules.add(new RuleLabel(idx, MatchOutcome.MATCHED, matchMs, costAfter,
                        gainDepth == null ? null : burst(after, gainDepth, cs),
                        rollouts == null || !accepted ? null : rollouts(circuit, after, state.step(), depth, seeds),
                        lookahead == null || !accepted ? null : lookahead.node(after)));
            }
        }
        return new Label(state.stateHash(), state.step(), gainDepth, gainDepth == null ? null : cs, base, rollouts,
                treeLabel, rules);
    }

    private static long elapsedMs(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }

    static <T> List<T> readJsonl(Path path, Class<T> type) throws IOException {
        List<T> out = new ArrayList<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) out.add(GSON.fromJson(line, type));
        }
        return out;
    }

    static Set<String> labeledHashes(Path out) throws IOException {
        Set<String> done = new HashSet<>();
        if (!Files.exists(out)) return done;
        List<String> lines = Files.readAllLines(out, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) continue;
            try {
                done.add(JsonParser.parseString(line).getAsJsonObject().get("state_hash").getAsString());
            } catch (RuntimeException e) {
                // A job killed mid-write leaves a partial last line; drop it so the file stays one record per line.
                if (i != lines.size() - 1) throw e;
                Files.write(out, lines.subList(0, i), StandardCharsets.UTF_8);
            }
        }
        return done;
    }

    public static void main(String[] args) throws IOException {
        Options options = new Options();
        options.addOption(Option.builder("run").hasArg().required().desc("trajectory log directory to label").build());
        options.addOption(Option.builder("out").hasArg().required().desc("labels.jsonl to append to").build());
        options.addOption(Option.builder("r").hasArg().required().desc("concrete rule file the run used").build());
        options.addOption(Option.builder("sr").hasArg().required().desc("symbolic rule file the run used").build());
        options.addOption(Option.builder("states").hasArg().desc("label at most this many distinct states (default all)").build());
        options.addOption(Option.builder("budget").hasArg().desc("start no new state after this many seconds").build());
        options.addOption(Option.builder("seed").hasArg().desc("sampling and chunk-window seed (default 0)").build());
        options.addOption(Option.builder("gain").desc("also run the bursts that measure each match's gain").build());
        options.addOption(Option.builder("maxgates").hasArg().desc("skip states with more gates than this (default no limit)").build());
        options.addOption(Option.builder("rollouts").hasArg().desc("seeds per rollout arm; enables rollouts (default off)").build());
        options.addOption(Option.builder("horizon").hasArg().desc("SA iterations per rollout (default 10)").build());
        options.addOption(Option.builder("seedshard").hasArg().desc("i/n: run only seed shard i of n of each rollout arm").build());
        options.addOption(Option.builder("reseed").desc("rollouts reseed the optimizer every iteration").build());
        options.addOption(Option.builder("tree").desc("label with the deterministic two-move lookahead").build());
        options.addOption(Option.builder("shard").hasArg().desc("i/n: label only states whose hash falls in shard i of n").build());
        CommandLine cmd;
        try {
            cmd = new DefaultParser().parse(options, args);
        } catch (ParseException e) {
            System.err.println(e.getMessage());
            System.exit(2);
            return;
        }
        Path runDir = Paths.get(cmd.getOptionValue("run"));
        Path out = Paths.get(cmd.getOptionValue("out"));
        int maxStates = Integer.parseInt(cmd.getOptionValue("states", String.valueOf(Integer.MAX_VALUE)));
        long budgetNs = (long) (Double.parseDouble(cmd.getOptionValue("budget", "1e9")) * 1e9);
        long seed = Long.parseLong(cmd.getOptionValue("seed", "0"));
        boolean gain = cmd.hasOption("gain");
        int maxGates = Integer.parseInt(cmd.getOptionValue("maxgates", String.valueOf(Integer.MAX_VALUE)));
        int rolloutSeeds = Integer.parseInt(cmd.getOptionValue("rollouts", "0"));
        int horizon = Integer.parseInt(cmd.getOptionValue("horizon", "10"));
        boolean reseed = cmd.hasOption("reseed");
        boolean tree = cmd.hasOption("tree");
        String[] seedShard = cmd.getOptionValue("seedshard", "0/1").split("/");
        int seedShardIndex = Integer.parseInt(seedShard[0]);
        int seedShardCount = Integer.parseInt(seedShard[1]);
        if ((reseed || seedShardCount > 1) && rolloutSeeds == 0) {
            System.err.println("-reseed and -seedshard apply to rollouts; pass -rollouts too");
            System.exit(2);
        }
        if (seedShardIndex < 0 || seedShardIndex >= seedShardCount || seedShardCount > rolloutSeeds && rolloutSeeds > 0) {
            System.err.println("-seedshard i/n needs 0 <= i < n <= the -rollouts seed count");
            System.exit(2);
        }
        String[] shard = cmd.getOptionValue("shard", "0/1").split("/");
        int shardIndex = Integer.parseInt(shard[0]);
        int shardCount = Integer.parseInt(shard[1]);

        JsonObject run = JsonParser.parseString(Files.readString(runDir.resolve("run.json"))).getAsJsonObject();
        String gateset = run.get("gateset").getAsString();
        int minSymb = run.get("min_symb_size").getAsInt();
        int maxSymb = run.get("max_symb_size").getAsInt();
        List<String> loggedKeys = new ArrayList<>();
        JsonParser.parseString(Files.readString(runDir.resolve("rules.json"))).getAsJsonObject()
                .getAsJsonArray("rules").forEach(r -> loggedKeys.add(r.getAsJsonObject().get("key").getAsString()));

        Optimizer optimizer = new Optimizer();
        List<MatrixConstrainedRule> matrices = optimizer.filterValidMatrixRules(Optimizer.readMatrixRules(cmd.getOptionValue("sr")));
        checkRuleKeys(loggedKeys, matrices);
        EggGen egraph = Optimizer.newBurstEgraph(Optimizer.readLines("rules_" + gateset + ".txt"));
        List<String> concrete = Optimizer.readLines(cmd.getOptionValue("r"));
        List<String> rewrites = Optimizer.concreteRewrites(concrete, gateset);
        RolloutSetup rollout = null;
        if (rolloutSeeds > 0) {
            if (!Set.of("nam", "ibmnew").contains(gateset) || !Optimizer.LONGRULE_REVERSE) {
                throw new IllegalStateException("rollouts replay optimize.sh's nam and ibmnew setup; run with -Dlongrule.reverse=true");
            }
            rollout = new RolloutSetup(concrete, reversedLongRules(concrete), Optimizer.readMatrixRules(cmd.getOptionValue("sr")),
                    Optimizer.readLines("rules_" + gateset + ".txt"), gateset, minSymb, maxSymb, horizon, rolloutSeeds, reseed,
                    seedShardIndex, seedShardCount);
        }

        int ceiling = Integer.getInteger("egraph.depth.ceiling", 13);
        Map<Integer, DepthState> depths = depthAfterStep(readJsonl(runDir.resolve("bursts.jsonl"), LoggedBurst.class), ceiling);
        List<LoggedState> states = readJsonl(runDir.resolve("states.jsonl"), LoggedState.class);
        int logged = states.size();
        states.removeIf(s -> gateCount(s.qasm()) > maxGates || shardOf(s.stateHash(), shardCount) != shardIndex);
        List<LoggedState> todo = pick(states, labeledHashes(out), maxStates, seed);
        System.out.println("densify " + runDir + ": " + todo.size() + " states to label, " + matrices.size() + " rules, "
                + (logged - states.size()) + " of " + logged + " logged states over " + maxGates + " gates, "
                + (gain ? "with" : "without") + " gain bursts, "
                + (rollout == null ? "no rollouts" : rolloutSeeds + " rollouts of " + horizon + " iterations per arm"
                        + (reseed ? ", reseeded every iteration" : "")
                        + (seedShardCount > 1 ? ", seed shard " + seedShardIndex + "/" + seedShardCount : ""))
                + (tree ? ", two-move lookahead tree" : "")
                + ", shard " + shardIndex + "/" + shardCount);

        Densify densify = new Densify(optimizer, egraph, rewrites, matrices, minSymb, maxSymb, rollout, tree, ceiling);
        Files.createDirectories(out.toAbsolutePath().getParent());
        long start = System.nanoTime();
        try (Writer w = Files.newBufferedWriter(out, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (LoggedState s : todo) {
                if (System.nanoTime() - start > budgetNs) {
                    System.out.println("budget reached; stopping before state " + s.stateHash());
                    break;
                }
                long t0 = System.nanoTime();
                DepthState depth = depths.get(s.step());
                if (depth == null && (gain || rollout != null || tree)) {
                    throw new IllegalStateException("no burst logged at step " + s.step());
                }
                Label label = densify.label(s, gain ? depth.depth() : null, depth, seed);
                w.write(GSON.toJson(label));
                w.write('\n');
                w.flush();
                long matched = label.rules().stream().filter(r -> r.outcome() == MatchOutcome.MATCHED).count();
                System.out.printf("labeled step %d: %d matched, %.1fs%n", s.step(), matched, (System.nanoTime() - t0) / 1e9);
            }
        }
        System.exit(0);
    }
}
