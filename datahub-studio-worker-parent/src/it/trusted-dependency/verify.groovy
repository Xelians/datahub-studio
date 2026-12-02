def log = new File(basedir, 'build.log').text
assert log.contains('Trusted: commons-io:commons-io:2.20.0 (commons-io:commons-io = [2.15,3))')
assert !log.contains('Forbidden ')
