def log = new File(basedir, 'build.log').text
[
    'Forbidden field access: java.lang.System#out',
    'Forbidden field access: java.lang.System#err',
    'Forbidden class/interface use: org.slf4j.LoggerFactory',
    'Forbidden method invocation: java.lang.System#getenv(java.lang.String)',
    'Forbidden method invocation: java.lang.System#getenv()',
].each { assert log.contains(it) : "missing: $it" }
// the rest is the business of the audit of the executions, not of the code
assert !log.contains('java.nio.file.Paths#get')
assert !log.contains('java.lang.Thread#start')
