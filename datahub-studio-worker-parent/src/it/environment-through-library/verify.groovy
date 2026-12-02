// The library is trusted, its entry points that read the environment are banned in the worker
def log = new File(basedir, 'build.log').text
assert log.contains('Forbidden method invocation: org.apache.commons.text.StringSubstitutor#createInterpolator() [Reads the environment')
assert log.contains('Forbidden class/interface use: org.yaml.snakeyaml.env.EnvScalarConstructor [Reads the environment')
