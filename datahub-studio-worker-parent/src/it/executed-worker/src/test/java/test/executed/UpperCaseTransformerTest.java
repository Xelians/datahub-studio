package test.executed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import fr.xelians.xdh.studio.test.WorkerHarness;
import java.util.List;
import org.junit.jupiter.api.Test;

class UpperCaseTransformerTest {

	@Test
	void transformsEachFile() throws Exception {
		try (WorkerHarness harness = WorkerHarness.create()) {
			harness.input("a.txt", "hello").input("b.txt", "world");

			harness.transform(new UpperCaseTransformer());

			assertEquals(List.of("a.txt", "b.txt"), harness.published());
			assertEquals("HELLO", harness.outputText("a.txt"));
		}
	}

	@Test
	@SuppressWarnings("removal")
	void theDirectoryBasedMethodIsNotSupported() {
		assertThrows(UnsupportedOperationException.class, () -> new UpperCaseTransformer().transform(List.of(), null, null, null));
	}
}
