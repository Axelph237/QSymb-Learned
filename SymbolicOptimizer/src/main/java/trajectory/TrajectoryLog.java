//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;

// Called only from the main thread; the AttemptLog returned by state() is used only by the symbolic thread.
public interface TrajectoryLog {
    TrajectoryLog DISABLED = new TrajectoryLog() {
        @Override
        public AttemptLog state(int step, CircuitDAG circuit) {
            return AttemptLog.DISABLED;
        }

        @Override
        public void burst(int step, CircuitDAG in, CircuitDAG out, boolean timedOut, long wallMs, SymbSource symbSource) {}
    };

    AttemptLog state(int step, CircuitDAG circuit);

    // symbSource names the accepted symbolic move whose result is in, or is null when in did not come from one.
    void burst(int step, CircuitDAG in, CircuitDAG out, boolean timedOut, long wallMs, SymbSource symbSource);

    record SymbSource(int step, int ruleId) {}

    interface AttemptLog {
        AttemptLog DISABLED = (attempt, ruleId, outcome, after, wallMs) -> {};

        // after is the rewritten circuit, non-null exactly when outcome.matched().
        void attempt(int attempt, int ruleId, AttemptOutcome outcome, CircuitDAG after, long wallMs);
    }

    // Opening takes the filtered rule lists, which only optimize_SA has, so all five files exist from the first write.
    // Rule ids are positions in monomials followed by matrices, the order SymbolicThread indexes them.
    interface Opener {
        Opener DISABLED = (monomials, matrices) -> TrajectoryLog.DISABLED;

        TrajectoryLog open(List<MononialRule> monomials, List<MatrixConstrainedRule> matrices);
    }

    static Opener at(Path dir, Run run, int qubits) {
        return (monomials, matrices) -> {
            try {
                return new FileTrajectoryLog(dir, run, qubits, monomials, matrices);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    // states.jsonl declares one register q[n]; toQASM() keeps the input's register names, so any other layout
    // would log programs that reference undeclared registers.
    static int singleQRegisterSize(String benchmarkQasm) {
        QASMParser parser = new QASMParser(new CommonTokenStream(new QASMLexer(CharStreams.fromString(benchmarkQasm))));
        List<QASMParser.Qreg_declContext> qregs = parser.program().declaration().stream()
                .map(QASMParser.DeclarationContext::qreg_decl).filter(Objects::nonNull).toList();
        if (qregs.size() != 1 || !qregs.get(0).ID().getText().equals("q")) {
            throw new IllegalArgumentException("-log-dir needs an input with exactly one register named q; found "
                    + qregs.stream().map(r -> r.ID().getText() + "[" + r.INT_LITERAL().getText() + "]").toList());
        }
        return Integer.parseInt(qregs.get(0).INT_LITERAL().getText());
    }

    record Run(String runId, String gateset, String circuit, String objective, String policy,
               int timeoutS, double temperature, int minSymbSize, int maxSymbSize, int seed, String startedAt) {}
}
