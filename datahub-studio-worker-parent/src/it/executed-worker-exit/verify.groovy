// The JVM of the tests is gone: Surefire fails the build, and the report of the harness says why
def log = new File(basedir, 'build.log').text
assert log.contains('The forked VM terminated without properly saying goodbye')
def reports = new File(basedir, 'target/xdh-execution-audit').listFiles().collect { it.text }
assert reports.any { it.contains('worker=test.executed.ExitTransformer') && it.contains('the JVM was stopped during the execution (System.exit)') }
assert !new File(basedir, 'target/attestation.json').exists()
