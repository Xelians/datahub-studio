// What a trusted library pulls is trusted with it
def log = new File(basedir, 'build.log').text
assert log.contains('Trusted: org.apache.commons:commons-text:1.14.0 (org.apache.commons:commons-text)')
assert log =~ /Trusted: org\.apache\.commons:commons-lang3:\S+ \(through org\.apache\.commons:commons-text:1\.14\.0, org\.apache\.commons:commons-text\)/
assert !log.contains('Forbidden ')
