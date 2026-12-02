//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import java.util.PrimitiveIterator;
import java.util.Random;

// Default package like dag/CircuitDAG.java: a named package could not see CircuitDAG.
public interface RuleProposer {
    // Yields rule indices in [0, ruleCount) lazily; may repeat. SymbolicThread owns the budget and dedup.
    PrimitiveIterator.OfInt start(CircuitDAG circuit, int ruleCount, Random rand);
}
