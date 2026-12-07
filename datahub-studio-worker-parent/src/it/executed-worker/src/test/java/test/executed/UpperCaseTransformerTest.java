package test.executed;

import static org.junit.jupiter.api.Assertions.assertEquals;

import fr.xelians.xdh.studio.test.WorkerHarness;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class UpperCaseTransformerTest {

	@Test
	void transformsEachFile() throws Exception {
		try (WorkerHarness harness = WorkerHarness.create()) {
			harness.input("a.txt", "hello").input("b.txt", "world");

			// Built as the platform does: the configuration and the constructor are watched, and count
			harness.transform(UpperCaseTransformerConfiguration.class, Map.of());

			assertEquals(List.of("a.txt", "b.txt"), harness.published());
			assertEquals("HELLO", harness.outputText("a.txt"));
		}
	}

}
