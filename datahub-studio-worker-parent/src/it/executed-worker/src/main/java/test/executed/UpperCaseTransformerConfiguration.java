package test.executed;

import fr.xelians.xdh.studio.form.WorkerForm;
import fr.xelians.xdh.studio.transformer.Transformer;
import fr.xelians.xdh.studio.transformer.TransformerConfiguration;
import fr.xelians.xdh.studio.translation.Label;

/** What the platform reads when it loads the jar: run, and covered, when the harness builds the worker. */
public class UpperCaseTransformerConfiguration implements TransformerConfiguration {

	@Override
	public Label.Translation name() {
		return Label.of("Majuscules", "Upper case");
	}

	@Override
	public String id() {
		return "upper-case";
	}

	@Override
	public String version() {
		return "1.0";
	}

	@Override
	public WorkerForm.Form form() {
		return WorkerForm.builder().build();
	}

	@Override
	public Class<? extends Transformer> getTransformerClass() {
		return UpperCaseTransformer.class;
	}
}
