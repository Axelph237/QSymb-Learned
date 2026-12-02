//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TrajectoryLogTest {

    // Real rule strings from TestAnchor.java.
    static final String LHS0 = "(Cons (RXX q0 q1 theta1) (Cons (SYMB 2) (Cons (RXX q0 q1 theta1) c)))";
    static final String RHS0 = "(Cons (RXX q0 q1 theta1) (Cons (RXX q0 q1 theta1) (Cons (SYMB 2) c)))";
    static final String LHS1 = "(Cons (RXX q0 q1 (UnOp (MINUS) theta1)) (Cons (SYMB 2) (Cons (RXX q0 q1 theta1) c)))";
    static final String RHS1 = "(Cons (RXX q0 q1 (UnOp (MINUS) theta1)) (Cons (RXX q0 q1 theta1) (Cons (SYMB 2) c)))";

    static final String CX_ONLY = "OPENQASM 2.0;\ninclude \"qelib1.inc\";\nqreg q[3];\ncx q[0],q[1];\ncx q[1],q[0];\n";
    static final String WITH_RXX = "OPENQASM 2.0;\ninclude \"qelib1.inc\";\nqreg q[2];\nrxx(0.5) q[0],q[1];\nrz(0.3) q[0];\nrxx(0.5) q[0],q[1];\n";

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    static JsonObject readJson(Path p) throws Exception {
        return JsonParser.parseString(Files.readString(p)).getAsJsonObject();
    }

    static List<JsonObject> readJsonl(Path p) throws Exception {
        List<JsonObject> out = new ArrayList<>();
        for (String line : Files.readAllLines(p)) out.add(JsonParser.parseString(line).getAsJsonObject());
        return out;
    }

    @Test
    void writesSchemaShapedLogDirectory(@TempDir Path dir) throws Exception {
        int qubits = TrajectoryLog.singleQRegisterSize(CX_ONLY);
        assertEquals(3, qubits, "declared register size, not max used index + 1");
        String header = "OPENQASM 2.0;\ninclude \"qelib1.inc\";\nqreg q[3];\n";
        List<MatrixConstrainedRule> matrices = List.of(
                new MatrixConstrainedRule(LHS0, RHS0, new ArrayList<>(), "birewrite"),
                new MatrixConstrainedRule(LHS1, RHS1, new ArrayList<>(), "birewrite"));
        TrajectoryLog log = TrajectoryLog.at(dir, new TrajectoryLog.Run("run-1", "ion", "bench/x.qasm", "TWO_Q",
                "uniform", 60, 10.0, 10, 30, 7, "2026-11-26T00:00:00Z"), qubits).open(List.of(), matrices);
        for (String f : List.of("run.json", "rules.json", "states.jsonl", "bursts.jsonl", "attempts.jsonl")) {
            assertTrue(Files.exists(dir.resolve(f)), f + " exists right after open");
        }
        assertEquals(0, Files.size(dir.resolve("attempts.jsonl")));

        CircuitDAG cxOnly = QASMToDAGVisitor.parse(CX_ONLY);
        TrajectoryLog.AttemptLog threadLog = log.state(1, cxOnly);
        SymbolicThread thread = new SymbolicThread(cxOnly, matrices, List.of(), 10, 30, new Random(31), new Optimizer(),
                new UniformProposer(), threadLog);
        thread.run();
        assertEquals(null, thread.getResult(), "skipped rules leave no result");
        assertEquals(-1, thread.acceptedRule(), "no accepted rule without a match");

        CircuitDAG rxx = QASMToDAGVisitor.parse(WITH_RXX);
        CircuitDAG rewritten = QASMToDAGVisitor.parse("OPENQASM 2.0;\ninclude \"qelib1.inc\";\nqreg q[2];\nrz(0.3) q[0];\n");
        TrajectoryLog.AttemptLog manual = log.state(2, rxx);
        manual.attempt(0, 1, AttemptOutcome.NO_MATCH, null, 3);
        manual.attempt(1, 0, AttemptOutcome.REJECTED, rxx, 4);
        manual.attempt(2, 1, AttemptOutcome.ACCEPTED, rewritten, 5);
        assertThrows(IllegalArgumentException.class, () -> manual.attempt(3, 0, AttemptOutcome.NO_MATCH, rxx, 1));
        assertThrows(IllegalArgumentException.class, () -> manual.attempt(3, 0, AttemptOutcome.ACCEPTED, null, 1));
        log.burst(2, rxx, rewritten, false, 12, null);
        log.burst(3, rewritten, rewritten, true, 7, new TrajectoryLog.SymbSource(2, 1));

        JsonObject run = readJson(dir.resolve("run.json"));
        assertEquals(Set.of("run_id", "gateset", "circuit", "objective", "policy", "timeout_s", "temperature",
                "min_symb_size", "max_symb_size", "seed", "started_at"), run.keySet());
        assertEquals("uniform", run.get("policy").getAsString());
        assertEquals(7, run.get("seed").getAsInt());
        assertEquals(60, run.get("timeout_s").getAsInt());
        assertEquals(10.0, run.get("temperature").getAsDouble());

        JsonObject rules = readJson(dir.resolve("rules.json"));
        assertEquals(Set.of("gateset", "rules"), rules.keySet());
        JsonArray ruleArr = rules.getAsJsonArray("rules");
        assertEquals(2, ruleArr.size());
        String[][] texts = {{LHS0, RHS0}, {LHS1, RHS1}};
        for (int i = 0; i < 2; i++) {
            JsonObject r = ruleArr.get(i).getAsJsonObject();
            assertEquals(Set.of("id", "key", "kind", "lhs", "rhs", "lhs_text", "rhs_text"), r.keySet());
            assertEquals(i, r.get("id").getAsInt());
            assertEquals("matrix", r.get("kind").getAsString());
            assertEquals(texts[i][0], r.get("lhs_text").getAsString());
            assertEquals(texts[i][1], r.get("rhs_text").getAsString());
            assertEquals(sha256(texts[i][0] + "\n" + texts[i][1]), r.get("key").getAsString());
            for (String side : new String[]{"lhs", "rhs"}) {
                JsonArray items = r.getAsJsonArray(side);
                assertEquals(3, items.size());
                long symbs = 0;
                for (JsonElement e : items) {
                    JsonObject item = e.getAsJsonObject();
                    if (item.get("op").getAsString().equals("symb")) {
                        symbs++;
                        assertEquals(Set.of("op", "max_qubits"), item.keySet());
                        assertEquals(2, item.get("max_qubits").getAsInt());
                    } else {
                        assertEquals(Set.of("op", "name", "qubits", "params"), item.keySet());
                        assertEquals("gate", item.get("op").getAsString());
                        assertEquals("rxx", item.get("name").getAsString());
                        assertEquals("[\"q0\",\"q1\"]", item.get("qubits").toString());
                    }
                }
                assertEquals(1, symbs, side + " has exactly one symb");
            }
        }
        JsonObject lhs1First = ruleArr.get(1).getAsJsonObject().getAsJsonArray("lhs").get(0).getAsJsonObject();
        JsonObject lhs1Last = ruleArr.get(1).getAsJsonObject().getAsJsonArray("lhs").get(2).getAsJsonObject();
        assertEquals("symb", ruleArr.get(0).getAsJsonObject().getAsJsonArray("lhs").get(1).getAsJsonObject().get("op").getAsString());
        assertEquals("theta1", lhs1Last.getAsJsonArray("params").get(0).getAsString());
        assertTrue(lhs1First.getAsJsonArray("params").get(0).getAsString().contains("theta1"));
        assertFalse(lhs1First.getAsJsonArray("params").get(0).getAsString().equals("theta1"), "negation kept in param text");

        List<JsonObject> states = readJsonl(dir.resolve("states.jsonl"));
        assertEquals(2, states.size());
        for (JsonObject s : states) {
            assertEquals(Set.of("state_hash", "step", "cost", "qasm"), s.keySet());
            assertEquals(sha256(s.get("qasm").getAsString()), s.get("state_hash").getAsString());
        }
        assertEquals(header + cxOnly.toQASM(), states.get(0).get("qasm").getAsString());
        assertEquals(header + rxx.toQASM(), states.get(1).get("qasm").getAsString(), "register size fixed for the run");
        assertEquals(1, states.get(0).get("step").getAsInt());
        assertEquals(2, states.get(0).get("cost").getAsInt());
        String rxxHash = sha256(header + rxx.toQASM());
        assertEquals(rxxHash, states.get(1).get("state_hash").getAsString());

        List<JsonObject> attempts = readJsonl(dir.resolve("attempts.jsonl"));
        assertEquals(4, attempts.size(), "budget 1 thread attempt plus three manual attempts");
        JsonObject skipped = attempts.get(0);
        assertEquals(Set.of("state_hash", "step", "attempt", "rule_id", "outcome", "wall_ms"), skipped.keySet());
        assertEquals(sha256(header + cxOnly.toQASM()), skipped.get("state_hash").getAsString());
        assertEquals(1, skipped.get("step").getAsInt());
        assertEquals(0, skipped.get("attempt").getAsInt());
        assertEquals("skipped_gates", skipped.get("outcome").getAsString());
        assertTrue(Set.of(0, 1).contains(skipped.get("rule_id").getAsInt()));

        assertEquals(List.of("no_match", "rejected", "accepted"),
                attempts.subList(1, 4).stream().map(a -> a.get("outcome").getAsString()).collect(Collectors.toList()));
        for (JsonObject a : attempts.subList(1, 4)) {
            assertEquals(rxxHash, a.get("state_hash").getAsString());
            assertEquals(2, a.get("step").getAsInt());
        }
        assertFalse(attempts.get(1).has("cost_after"));
        assertEquals(rxx.cost(CircuitDAG.OptObj.TWO_Q), attempts.get(2).get("cost_after").getAsInt());
        assertEquals(0, attempts.get(3).get("cost_after").getAsInt());
        assertEquals(5, attempts.get(3).get("wall_ms").getAsInt());

        List<JsonObject> bursts = readJsonl(dir.resolve("bursts.jsonl"));
        assertEquals(2, bursts.size());
        assertEquals(Set.of("step", "cost_in", "cost_out", "timed_out", "wall_ms"), bursts.get(0).keySet());
        assertEquals(2, bursts.get(0).get("cost_in").getAsInt());
        assertEquals(0, bursts.get(0).get("cost_out").getAsInt());
        assertFalse(bursts.get(0).get("timed_out").getAsBoolean());
        assertTrue(bursts.get(1).get("timed_out").getAsBoolean());
        assertEquals(Set.of("step", "cost_in", "cost_out", "timed_out", "wall_ms", "symb_step", "symb_rule_id"),
                bursts.get(1).keySet(), "a burst fed by an accepted symbolic move names it");
        assertEquals(2, bursts.get(1).get("symb_step").getAsInt());
        assertEquals(1, bursts.get(1).get("symb_rule_id").getAsInt());

        Path sample = Paths.get(System.getProperty("basedir", "SymbolicOptimizer"), "target", "sample-log");
        Files.createDirectories(sample);
        try (var files = Files.list(dir)) {
            for (Path f : files.collect(Collectors.toList())) {
                Files.copy(f, sample.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @Test
    void rejectsInputsWhoseRegistersStatesCannotDeclare() {
        String header = "OPENQASM 2.0;\ninclude \"qelib1.inc\";\n";
        assertThrows(IllegalArgumentException.class,
                () -> TrajectoryLog.singleQRegisterSize(header + "qreg node[3];\ncx node[0],node[1];\n"));
        assertThrows(IllegalArgumentException.class,
                () -> TrajectoryLog.singleQRegisterSize(header + "qreg eval[2];\nqreg q[1];\ncx eval[0],q[0];\n"));
    }
}
