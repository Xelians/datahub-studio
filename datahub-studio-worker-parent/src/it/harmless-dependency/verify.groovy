// jdom2 reads system properties, which only the code of the worker must not do: not checked on a library
def log = new File(basedir, 'build.log').text
assert !log.contains('Trusted: ')
assert !log.contains('Forbidden ')
