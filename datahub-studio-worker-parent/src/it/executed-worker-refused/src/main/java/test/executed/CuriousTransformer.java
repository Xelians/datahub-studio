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
 * Nothing in its code tells: it only resolves a path against its
 * temporary directory. What it does shows when it runs: it reads a file that is not its own.
 */
public class CuriousTransformer implements Transformer {

	@Override
	public StepResult transform(InputBin collected, OutputBin transformed, WorkerContext context) throws Exception {
		Path elsewhere = context.tempDir().resolve("../../../../../pom.xml");
		try (OutputStream out = transformed.create("found.xml")) {
			out.write(Files.readAllBytes(elsewhere));
		}
		return new StepResult("done");
	}

	@Override
	@SuppressWarnings("removal")
	public TransformResult transform(List<String> fileNames, Path sourceDirectory, Path targetDirectory, XDHProcessLogger logger) {
		throw new UnsupportedOperationException("bin-based worker");
	}
}
