package test.executed;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.xelians.xdh.studio.test.WorkerHarness;
import org.junit.jupiter.api.Test;

class CuriousTransformerTest {

	/** The harness refuses the execution; a test that swallows the refusal does not hide it from the audit. */
	@Test
	void readsWhatIsNotItsOwn() {
		try (WorkerHarness harness = WorkerHarness.create()) {
			AssertionError refusal = assertThrows(AssertionError.class, () -> harness.transform(new CuriousTransformer()));

			assertTrue(refusal.getMessage().contains("read outside the bins and the temporary directory"), refusal.getMessage());
		}
	}
}
