def log = new File(basedir, 'build.log').text
assert log.contains('Executed 1 time(s) under the harness: test.executed.UpperCaseTransformer')
assert log.contains('executed-worker passes the audit of its executions: 1 worker(s)')
// what the signing CI signs: the jar this build made
def attestation = new groovy.json.JsonSlurper().parse(new File(basedir, 'target/attestation.json'))
assert attestation.artifact == 'fr.xelians.it:executed-worker:1.0'
assert attestation.file == 'executed-worker-1.0.jar'
assert attestation.sha256 ==~ /[0-9a-f]{64}/
assert attestation.workers == [[class: 'test.executed.UpperCaseTransformer', executions: 1]]
assert attestation.coverage == '100%'
// and nothing to say against its code
assert log.contains('for forbidden API invocations')
assert !log.contains('Forbidden ')
