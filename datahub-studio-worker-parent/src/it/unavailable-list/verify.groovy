def log = new File(basedir, 'build.log').text
assert log.contains('dependencies not audited, the signing CI will audit them')
assert !log.contains('Forbidden ')
