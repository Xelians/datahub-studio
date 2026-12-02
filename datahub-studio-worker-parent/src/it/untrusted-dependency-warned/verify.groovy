// By default a dependency that breaks a rule is listed, and the build goes on
def log = new File(basedir, 'build.log').text
assert log.contains('[WARNING] [commons-io:commons-io:2.20.0] Forbidden ')
assert !log.contains('[ERROR] [commons-io:commons-io:2.20.0]')
assert log.contains('These dependencies call APIs that harm the platform (see the lines above): commons-io:commons-io:2.20.0')
assert log.contains('The build goes on (xdh.audit.dependencies=warn)')
