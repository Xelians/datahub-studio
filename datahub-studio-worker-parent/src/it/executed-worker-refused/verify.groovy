def log = new File(basedir, 'build.log').text
// seen at run time, whatever the test did with the refusal of the harness
assert log.contains('test.executed.CuriousTransformer (transform): read outside the bins and the temporary directory: ')
assert log.contains('pom.xml')
// a worker of the jar the tests never ran
assert log.contains('test.executed.UpperCaseTransformer was never executed under the harness')
// and the lines nobody watched
assert log.contains('test.executed.UpperCaseTransformer: ')
assert log.contains('are not run under the harness')
assert log.contains('executed-worker-refused does not pass the audit of its executions')
assert !new File(basedir, 'target/attestation.json').exists()
// its constructor is run by a test, but outside the harness: it does not count
assert log.contains('test.executed.UpperCaseTransformer: 10 line(s) out of 10 are not run under the harness')
