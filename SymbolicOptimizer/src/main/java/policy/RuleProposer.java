import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.Random;
import java.util.function.Supplier;

// Default package like dag/CircuitDAG.java: a named package could not see CircuitDAG.
public interface RuleProposer {
    Map<String, Supplier<RuleProposer>> BY_NAME = Map.of("uniform", UniformProposer::new);

    // Yields rule indices in [0, ruleCount) lazily; may repeat. SymbolicThread owns the budget and dedup.
    PrimitiveIterator.OfInt start(CircuitDAG circuit, int ruleCount, Random rand);
}
