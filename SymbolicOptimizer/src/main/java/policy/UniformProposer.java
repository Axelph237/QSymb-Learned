//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import java.util.PrimitiveIterator;
import java.util.Random;

// One rand.nextInt(ruleCount) per proposal, so a fixed seed reproduces the original SymbolicThread loop.
public final class UniformProposer implements RuleProposer {
    @Override
    public PrimitiveIterator.OfInt start(CircuitDAG circuit, int ruleCount, Random rand) {
        return new PrimitiveIterator.OfInt() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public int nextInt() {
                return rand.nextInt(ruleCount);
            }
        };
    }
}
