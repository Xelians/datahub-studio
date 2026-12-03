package test.executed;

import fr.xelians.xdh.studio.StepResult;
import fr.xelians.xdh.studio.WorkerContext;
import fr.xelians.xdh.studio.logging.XDHProcessLogger;
import fr.xelians.xdh.studio.storage.InputBin;
import fr.xelians.xdh.studio.storage.OutputBin;
import fr.xelians.xdh.studio.transformer.TransformResult;
import fr.xelians.xdh.studio.transformer.Transformer;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * What it does shows when it runs: it stops the JVM, which on the platform is the JVM of every
 * channel.
 */
public class ExitTransformer implements Transformer {

	@Override
	public StepResult transform(InputBin collected, OutputBin transformed, WorkerContext context) throws Exception {
		System.exit(3);
		return new StepResult("done");
	}

	@Override
	@SuppressWarnings("removal")
	public TransformResult transform(List<String> fileNames, Path sourceDirectory, Path targetDirectory, XDHProcessLogger logger) {
		throw new UnsupportedOperationException("bin-based worker");
	}
}
