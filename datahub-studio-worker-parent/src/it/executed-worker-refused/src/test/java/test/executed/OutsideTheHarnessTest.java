package test.executed;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

class OutsideTheHarnessTest {

	/** Runs a line of the worker without the harness: not watched, so not covered for the audit. */
	@Test
	void aLineRunWithoutTheHarnessDoesNotCount() {
		assertNotNull(new UpperCaseTransformer());
	}
}
