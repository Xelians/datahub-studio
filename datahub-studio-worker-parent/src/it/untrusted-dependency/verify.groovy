def log = new File(basedir, 'build.log').text
assert log.contains('commons-io:commons-io:2.20.0 is trusted in other versions only (commons-io:commons-io = [2.21,3))')
assert log.contains('[commons-io:commons-io:2.20.0] Forbidden ')
assert log.contains('These dependencies call APIs that harm the platform (see the lines above): commons-io:commons-io:2.20.0')
