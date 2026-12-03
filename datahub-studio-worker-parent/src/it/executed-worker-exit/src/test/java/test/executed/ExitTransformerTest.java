package test.executed;

import fr.xelians.xdh.studio.test.WorkerHarness;
import org.junit.jupiter.api.Test;

class ExitTransformerTest {

	@Test
	void stopsTheJvm() throws Exception {
		try (WorkerHarness harness = WorkerHarness.create()) {
			harness.input("a.txt", "hello");
			harness.transform(new ExitTransformer());
		}
	}
}
