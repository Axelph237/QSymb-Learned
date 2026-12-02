//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.google.common.hash.Hashing;
import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import ast.Expr;

// Writes the files described in schemas/README.md. Each JSONL line is flushed because runs end by timeout kill.
final class FileTrajectoryLog implements TrajectoryLog {
    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .disableHtmlEscaping()
            .create();

    private final String qasmHeader;
    private final Jsonl states;
    private final Jsonl bursts;
    private final Jsonl attempts;

    FileTrajectoryLog(Path dir, Run run, int qubits, List<MononialRule> monomials, List<MatrixConstrainedRule> matrices)
            throws IOException {
        Files.createDirectories(dir);
        this.qasmHeader = "OPENQASM 2.0;\ninclude \"qelib1.inc\";\nqreg q[" + qubits + "];\n";
        Files.writeString(dir.resolve("run.json"), GSON.toJson(run) + "\n");
        Files.writeString(dir.resolve("rules.json"), GSON.toJson(rules(run.gateset(), monomials, matrices)) + "\n");
        this.states = new Jsonl(dir.resolve("states.jsonl"));
        this.bursts = new Jsonl(dir.resolve("bursts.jsonl"));
        this.attempts = new Jsonl(dir.resolve("attempts.jsonl"));
    }

    // A matrix rule's key in rules.json: sha256 of its LHS and RHS.
    static String ruleKey(MatrixConstrainedRule r) {
        return sha256(r.getLHS() + "\n" + r.getRHS());
    }

    private static Rules rules(String gateset, List<MononialRule> monomials, List<MatrixConstrainedRule> matrices) {
        if (!monomials.isEmpty()) {
            throw new IllegalArgumentException("rules.json export of monomial rules is not implemented; optimize_SA clears them");
        }
        List<RuleEntry> rules = new ArrayList<>();
        for (MatrixConstrainedRule r : matrices) {
            rules.add(new RuleEntry(rules.size(), ruleKey(r), "matrix",
                    matrixSide(r.getLHS()), matrixSide(r.getRHS()), r.getLHS(), r.getRHS()));
        }
        return new Rules(gateset, rules);
    }

    @Override
    public AttemptLog state(int step, CircuitDAG circuit) {
        String qasm = qasmHeader + circuit.toQASM();
        String hash = sha256(qasm);
        states.write(new State(hash, step, circuit.cost(Params.OPTIMIZATION_OBJECTIVE), qasm));
        return (attempt, ruleId, outcome, after, wallMs) -> attempts.write(new Attempt(hash, step, attempt, ruleId, outcome,
                after == null ? null : after.cost(Params.OPTIMIZATION_OBJECTIVE), wallMs));
    }

    @Override
    public void burst(int step, CircuitDAG in, CircuitDAG out, boolean timedOut, long wallMs, SymbSource symbSource) {
        bursts.write(new Burst(step, in.cost(Params.OPTIMIZATION_OBJECTIVE), out.cost(Params.OPTIMIZATION_OBJECTIVE),
                timedOut, wallMs, symbSource == null ? null : symbSource.step(), symbSource == null ? null : symbSource.ruleId()));
    }

    // Same normalization filterValidMatrixRules applies before EggAstBuilder.parseCircuit.
    private static List<Object> matrixSide(String text) {
        String egg = text.replaceAll("\\bc\\b", "(Nil)")
                .replaceAll("q\\d+", "(Q \"$0\")")
                .replaceAll("theta1|theta2|theta3|theta4", "(Symbol \"$0\")");
        List<Object> items = new ArrayList<>();
        for (EggGen.Gate g : EggAstBuilder.parseCircuit(egg).gates) {
            if (g instanceof EggGen.SYMB symb) {
                items.add(new SymbItem("symb", symb.maxQubits));
            } else {
                items.add(new GateItem("gate", g.gateName().toLowerCase(), g.getQubits(),
                        g.getParameters().stream().map(Expr::toString).toList()));
            }
        }
        return items;
    }

    static String sha256(String s) {
        return Hashing.sha256().hashString(s, StandardCharsets.UTF_8).toString();
    }

    private static final class Jsonl {
        private final Writer out;

        Jsonl(Path path) throws IOException {
            this.out = Files.newBufferedWriter(path, StandardCharsets.UTF_8);
        }

        void write(Object record) {
            try {
                out.write(GSON.toJson(record));
                out.write('\n');
                out.flush();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private record State(String stateHash, int step, int cost, String qasm) {}

    private record Burst(int step, int costIn, int costOut, boolean timedOut, long wallMs, Integer symbStep, Integer symbRuleId) {}

    private record Attempt(String stateHash, int step, int attempt, int ruleId, AttemptOutcome outcome, Integer costAfter, long wallMs) {
        Attempt {
            if (outcome.matched() != (costAfter != null)) {
                throw new IllegalArgumentException("cost_after must be present exactly when the rule matched: " + outcome);
            }
        }
    }

    private record Rules(String gateset, List<RuleEntry> rules) {}

    private record RuleEntry(int id, String key, String kind, List<Object> lhs, List<Object> rhs, String lhsText, String rhsText) {}

    private record GateItem(String op, String name, List<String> qubits, List<String> params) {}

    private record SymbItem(String op, int maxQubits) {}
}
