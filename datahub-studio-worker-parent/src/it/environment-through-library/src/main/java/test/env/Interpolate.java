package test.env;

import org.apache.commons.text.StringSubstitutor;
import org.yaml.snakeyaml.env.EnvScalarConstructor;

/** Trusted libraries, called through the entry points that read the environment. */
public class Interpolate {
  public String expand(String configured) {
    return StringSubstitutor.createInterpolator().replace(configured);
  }

  public Object yaml() {
    return new EnvScalarConstructor();
  }
}
