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

// Labels logged states offline (schemas/labels.schema.json). For each sampled state it tries every symbolic rule,
// and for each rule that matches it runs the burst the optimizer would run next, once on the rewritten circuit and
// once on the state itself. The gain of a rule is the difference between those two burst results.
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

    record RuleLabel(int ruleId, MatchOutcome outcome, long wallMs, Integer costAfter, BurstLabel burst) {
        RuleLabel {
            if ((outcome == MatchOutcome.MATCHED) != (costAfter != null && burst != null)) {
                throw new IllegalArgumentException("cost_after and burst are present exactly when the rule matched");
            }
        }
    }

    record Label(String stateHash, int step, int depth, long chunkSeed, BurstLabel base, List<RuleLabel> rules) {}

    // The opt1 depth the SA loop uses for the burst after each step: it starts at 1, grows by one after every burst
    // that finishes until the ceiling, and after a timeout drops by one (floor 1) and stops growing.
    static Map<Integer, Integer> depthAfterStep(List<LoggedBurst> bursts, int ceiling) {
        List<LoggedBurst> ordered = new ArrayList<>(bursts);
        ordered.sort((a, b) -> Integer.compare(a.step(), b.step()));
        Map<Integer, Integer> out = new HashMap<>();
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
            out.put(b.step(), depth);
        }
        return out;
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

    private final EggGen egraph;
    private final List<String> rewrites;
    private final Optimizer optimizer;
    private final List<MatrixConstrainedRule> matrices;
    private final int minSymb;
    private final int maxSymb;

    Densify(Optimizer optimizer, EggGen egraph, List<String> rewrites, List<MatrixConstrainedRule> matrices, int minSymb, int maxSymb) {
        this.optimizer = optimizer;
        this.egraph = egraph;
        this.rewrites = rewrites;
        this.matrices = matrices;
        this.minSymb = minSymb;
        this.maxSymb = maxSymb;
    }

    // Same install, burst, and cleanup sequence as one optimize_SA iteration.
    private BurstLabel burst(CircuitDAG input, int depth, long chunkSeed) {
        egraph.push();
        egraph.clearRules();
        for (String r : rewrites) egraph.addRewrite(r);
        long t0 = System.nanoTime();
        Optimizer.BurstResult result = Optimizer.burst(egraph, input, depth, new Random(chunkSeed));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (!egraph.timedOut()) egraph.pop();
        return new BurstLabel(result.out().cost(Params.OPTIMIZATION_OBJECTIVE), result.timedOut(), ms);
    }

    Label label(LoggedState state, int depth, long seed) {
        CircuitDAG circuit = QASMToDAGVisitor.parse(state.qasm());
        int cost = circuit.cost(Params.OPTIMIZATION_OBJECTIVE);
        if (cost != state.cost()) {
            throw new IllegalStateException("state " + state.stateHash() + " parses to cost " + cost + ", logged " + state.cost());
        }
        long cs = chunkSeed(seed, state.stateHash());
        BurstLabel base = burst(circuit, depth, cs);
        Set<String> gates = SymbolicThread.circuitGateNames(circuit);
        List<MononialRule> monomials = List.of();
        List<RuleLabel> rules = new ArrayList<>();
        for (int idx = 0; idx < matrices.size(); idx++) {
            long t0 = System.nanoTime();
            if (SymbolicThread.lacksGates(monomials, matrices, idx, gates)) {
                rules.add(new RuleLabel(idx, MatchOutcome.SKIPPED_GATES, elapsedMs(t0), null, null));
                continue;
            }
            CircuitDAG after = SymbolicThread.rewrite(optimizer, circuit, monomials, matrices, idx, minSymb, maxSymb);
            long matchMs = elapsedMs(t0);
            if (after == null) {
                rules.add(new RuleLabel(idx, MatchOutcome.NO_MATCH, matchMs, null, null));
            } else {
                rules.add(new RuleLabel(idx, MatchOutcome.MATCHED, matchMs, after.cost(Params.OPTIMIZATION_OBJECTIVE),
                        burst(after, depth, cs)));
            }
        }
        return new Label(state.stateHash(), state.step(), depth, cs, base, rules);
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
        List<String> rewrites = Optimizer.concreteRewrites(Optimizer.readLines(cmd.getOptionValue("r")), gateset);

        Map<Integer, Integer> depths = depthAfterStep(readJsonl(runDir.resolve("bursts.jsonl"), LoggedBurst.class),
                Integer.getInteger("egraph.depth.ceiling", 13));
        List<LoggedState> todo = pick(readJsonl(runDir.resolve("states.jsonl"), LoggedState.class),
                labeledHashes(out), maxStates, seed);
        System.out.println("densify " + runDir + ": " + todo.size() + " states to label, " + matrices.size() + " rules");

        Densify densify = new Densify(optimizer, egraph, rewrites, matrices, minSymb, maxSymb);
        Files.createDirectories(out.toAbsolutePath().getParent());
        long start = System.nanoTime();
        try (Writer w = Files.newBufferedWriter(out, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (LoggedState s : todo) {
                if (System.nanoTime() - start > budgetNs) {
                    System.out.println("budget reached; stopping before state " + s.stateHash());
                    break;
                }
                long t0 = System.nanoTime();
                Integer depth = depths.get(s.step());
                if (depth == null) throw new IllegalStateException("no burst logged at step " + s.step());
                Label label = densify.label(s, depth, seed);
                w.write(GSON.toJson(label));
                w.write('\n');
                w.flush();
                long matched = label.rules().stream().filter(r -> r.outcome() == MatchOutcome.MATCHED).count();
                System.out.printf("labeled step %d depth %d: %d matched, %.1fs%n", s.step(), label.depth(), matched,
                        (System.nanoTime() - t0) / 1e9);
            }
        }
        System.exit(0);
    }
}
