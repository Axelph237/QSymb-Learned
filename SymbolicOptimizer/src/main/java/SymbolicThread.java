//AI_CLAUDE: Claude Code made this fork's changes to this file (git diff da9b5555 HEAD). The project's DECISIONS.md records which design choices were mine.
import java.util.List;

import java.util.ArrayList;
import java.util.Random;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SymbolicThread extends Thread {
    private static final Logger logger = LoggerFactory.getLogger(SymbolicThread.class);
    private final CircuitDAG circuit;
    private final List<MatrixConstrainedRule> symbRules;
    private final List<MononialRule> symbRulesMonomials;
    private final int minSymb;
    private final int maxSymb;

    private final Random rand;
    private final Optimizer optimizer;
    private final RuleProposer proposer;
    private final TrajectoryLog.AttemptLog attemptLog;
    private CircuitDAG result;
    private int acceptedRule = -1;
    public SymbolicThread(CircuitDAG circuit, List<MatrixConstrainedRule> symbRules, List<MononialRule> symbRulesMonomials, int minSymb, int maxSymb, Random rand, Optimizer optimizer, RuleProposer proposer, TrajectoryLog.AttemptLog attemptLog) {
        this.circuit = circuit;
        this.symbRules = symbRules;
        this.symbRulesMonomials = symbRulesMonomials;
        this.minSymb = minSymb;
        this.maxSymb = maxSymb;
        this.rand = rand;
        this.optimizer = optimizer;
        this.proposer = proposer;
        this.attemptLog = attemptLog;
        this.result = null;
    }

    public CircuitDAG getResult() {
        return result;
    }

    // The rule id whose rewrite getResult() holds, or -1 when the thread kept its input circuit.
    public int acceptedRule() {
        return acceptedRule;
    }

    private static final double SYMB_COVERAGE = Double.parseDouble(System.getProperty("symb.coverage", "0.20"));
    private static final int SYMB_TRIES_OVERRIDE = Integer.getInteger("symb.tries", 0);

    @Override
    public void run() {
        int total = symbRules.size() + symbRulesMonomials.size();
        if (total == 0) return;
        Set<String> circuitGates = circuitGateNames(circuit);

        int budget = (SYMB_TRIES_OVERRIDE > 0)
                ? Math.min(SYMB_TRIES_OVERRIDE, total)
                : Math.max(1, Math.min(total, (int) Math.round(SYMB_COVERAGE * total)));
        tryDistinct(proposer.start(circuit, total, rand), budget, (attempt, idx) -> tryRule(attempt, idx, circuitGates));
    }

    interface Attempt {
        boolean matched(int attempt, int idx);
    }

    // Repeats are skipped without spending budget; stops at the first match.
    static void tryDistinct(PrimitiveIterator.OfInt proposals, int budget, Attempt attempt) {
        java.util.HashSet<Integer> tried = new java.util.HashSet<>();
        while (tried.size() < budget) {
            int idx = proposals.nextInt();
            if (!tried.add(idx)) continue;
            if (attempt.matched(tried.size() - 1, idx)) return;
        }
    }

    private boolean tryRule(int attempt, int idx, Set<String> circuitGates) {
        long t0 = System.nanoTime();
        Optimizer.SYMB_ATTEMPTS.incrementAndGet();
        if (lacksGates(symbRulesMonomials, symbRules, idx, circuitGates)) {
            Optimizer.SYMB_SKIP_GATES.incrementAndGet();
            attemptLog.attempt(attempt, idx, AttemptOutcome.SKIPPED_GATES, null, elapsedMs(t0));
            return false;
        }
        CircuitDAG optimizedDAG = rewrite(optimizer, circuit, symbRulesMonomials, symbRules, idx, minSymb, maxSymb);
        if (optimizedDAG != null) {
            Optimizer.SYMB_APPLIED.incrementAndGet();
            AttemptOutcome outcome = applySAaccept(optimizedDAG);
            if (outcome == AttemptOutcome.ACCEPTED) acceptedRule = idx;
            attemptLog.attempt(attempt, idx, outcome, optimizedDAG, elapsedMs(t0));
            return true;
        }
        Optimizer.SYMB_NO_MATCH.incrementAndGet();
        attemptLog.attempt(attempt, idx, AttemptOutcome.NO_MATCH, null, elapsedMs(t0));
        return false;
    }

    // Rule ids index monomials followed by matrices. Only matrix rules are prefiltered by gate names.
    static boolean lacksGates(List<MononialRule> monomials, List<MatrixConstrainedRule> matrices, int idx, Set<String> circuitGates) {
        return idx >= monomials.size()
                && !circuitGates.containsAll(ruleLhsGateNames(matrices.get(idx - monomials.size()).getLHS()));
    }

    // The circuit with rule idx applied at its first verified match, or null when the rule does not match.
    static CircuitDAG rewrite(Optimizer optimizer, CircuitDAG circuit, List<MononialRule> monomials,
                              List<MatrixConstrainedRule> matrices, int idx, int minSymb, int maxSymb) {
        String appliedRuleDesc;
        CircuitDAG optimizedDAG;
        if (idx < monomials.size()) {
            MononialRule rule = monomials.get(idx);
            appliedRuleDesc = "mono idx=" + idx + " " + rule.getLhs() + " -> " + rule.getRhs();
            optimizedDAG = optimizer.symbolicMatchBeforeAfterMono(
                    circuit, rule.getRhs(), rule.getLhs(), minSymb, maxSymb, rule.getConstraints(), null);
        } else {
            MatrixConstrainedRule rule = matrices.get(idx - monomials.size());
            appliedRuleDesc = "matrix idx=" + (idx - monomials.size())
                    + " " + rule.getLHS() + " -> " + rule.getRHS();
            optimizedDAG = optimizer.symbolicMatchBeforeAfter(
                    circuit, rule.getLHS(), rule.getRHS(), minSymb, maxSymb, rule.getConstraint(), null);
        }
        if (optimizedDAG != null) {
            String d = appliedRuleDesc.length() > 160 ? appliedRuleDesc.substring(0, 160) + "..." : appliedRuleDesc;
            logger.info("[SYMBRULE applied] {}", d);
            System.out.println("[SYMBRULE applied] " + d);
        }
        return optimizedDAG;
    }

    private static long elapsedMs(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }

    private static final Pattern RULE_GATE = Pattern.compile("\\(([A-Z][A-Za-z0-9]*)\\b");
    private static final Set<String> NOT_GATES = new HashSet<>(java.util.Arrays.asList(
            "Cons", "Nil", "SYMB", "BinOp", "UnOp", "Real", "Symbol", "Q",
            "PLUS", "MINUS", "MULT", "DIV", "SUBTRACT"));

    private static Set<String> ruleLhsGateNames(String lhs) {
        Set<String> names = new HashSet<>();
        Matcher m = RULE_GATE.matcher(lhs);
        while (m.find()) {
            String tok = m.group(1);
            if (!NOT_GATES.contains(tok)) names.add(tok.toLowerCase());
        }
        return names;
    }

    static Set<String> circuitGateNames(CircuitDAG c) {
        Set<String> names = new HashSet<>();
        for (Node n : c.nodes()) {
            if (n.isGate()) names.add(n.getId().toLowerCase());
        }
        return names;
    }

    private AttemptOutcome applySAaccept(CircuitDAG optimizedDAG) {
        List<String> rulesApplied = new ArrayList<>(circuit.getRulesApplied());
        optimizedDAG.setRulesApplied(rulesApplied);
        if (optimizedDAG.cost(Params.OPTIMIZATION_OBJECTIVE) <= circuit.cost(Params.OPTIMIZATION_OBJECTIVE)) {
            result = optimizedDAG;
        } else {
            double acceptP = Math.min(1, Math.exp(-Params.TEMPERATURE
                    * ((double) optimizedDAG.cost(Params.OPTIMIZATION_OBJECTIVE)
                       / circuit.cost(Params.OPTIMIZATION_OBJECTIVE))));
            result = (rand.nextDouble() <= acceptP) ? optimizedDAG : circuit;
        }
        return result == optimizedDAG ? AttemptOutcome.ACCEPTED : AttemptOutcome.REJECTED;
    }
}
