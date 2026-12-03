package test.bad;

import java.nio.file.Paths;

/** The rules of the signatures file broken in each of their ways; the rest is seen at run time, not here. */
public class Bad {

	void all() throws Exception {
		System.out.println("x");
		System.err.println("x");
		org.slf4j.LoggerFactory.getLogger(Bad.class).info("x");
		System.getenv("HOME");
		System.getenv();
		Paths.get("x");
		new Thread(() -> { }).start();
	}
}
