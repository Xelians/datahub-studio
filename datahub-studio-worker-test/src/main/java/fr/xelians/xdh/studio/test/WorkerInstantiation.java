package fr.xelians.xdh.studio.test;

import com.thoughtworks.paranamer.AnnotationParanamer;
import com.thoughtworks.paranamer.BytecodeReadingParanamer;
import com.thoughtworks.paranamer.Paranamer;
import fr.xelians.xdh.studio.WorkerConfiguration;
import fr.xelians.xdh.studio.form.InputFormType;
import fr.xelians.xdh.studio.form.InputValueType;
import fr.xelians.xdh.studio.form.WorkerForm;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Builds a worker from its configuration and the values of its form, as the platform does: the
 * checks it makes when it loads the jar (id, name, version, a form field for each parameter of the
 * constructor, of a compatible type), then the ones it makes when it starts a channel (a value for
 * each primitive parameter, of the type of the parameter), and the constructor called with the
 * values bound by name. A worker the platform would refuse is refused here.
 */
// ponytail: a copy of WorkerContext.candidate/getInstance and WorkerUtil of the platform (xdh backend);
// to move into the SDK, and the platform to use it, so that the two cannot drift apart
final class WorkerInstantiation {

    private static final Map<Class<?>, Class<?>> PRIMITIVE_OF = Map.of(
            Integer.class, int.class, Boolean.class, boolean.class, Double.class, double.class, Float.class, float.class, Long.class, long.class);
    private static final Map<Class<?>, Class<?>> WRAPPER_OF = Map.of(
            int.class, Integer.class, boolean.class, Boolean.class, double.class, Double.class, float.class, Float.class, long.class, Long.class);
    private static final Set<Class<?>> PARAMETER_TYPES = Set.of(int.class, boolean.class, double.class, float.class, long.class, Path.class, String.class);

    private WorkerInstantiation() {}

    static <C extends WorkerConfiguration, W> W instantiate(Class<? extends C> configurationClass, Function<C, Class<? extends W>> workerClass, Map<String, ?> values)
            throws Exception {
        // When the platform loads the jar: the configuration, then what it says
        C configuration;
        try {
            configuration = configurationClass.getConstructor().newInstance();
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        } catch (ReflectiveOperationException e) {
            throw refused(configurationClass, "no public constructor without parameter: " + e);
        }
        Class<? extends W> type = workerClass.apply(configuration);
        if (configuration.id() == null || configuration.id().isEmpty()) {
            throw refused(type, "the id of the worker is empty");
        }
        if (configuration.name() == null) {
            throw refused(type, "the name of the worker is empty");
        }
        if (configuration.version() == null || configuration.version().isEmpty()) {
            throw refused(type, "the version of the worker is empty");
        }
        configuration.description();
        WorkerForm.Form form = configuration.form();
        if (type.getDeclaredConstructors().length == 0) {
            throw refused(type, "no constructor");
        }
        // The platform takes the first one: a worker has one constructor
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        Map<String, Parameter> parameters = parametersByName(constructor);
        List<String> errors = checkForm(form, parameters);
        if (!errors.isEmpty()) {
            throw refused(type, "its form does not match its constructor: " + errors);
        }

        // When the platform starts a channel: the values come from the form
        Set<String> fields = new HashSet<>();
        form.inputForms().forEach(field -> fields.add(field.getParameter()));
        Set<String> unknown = new TreeSet<>(values.keySet());
        unknown.removeAll(fields);
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("No field of the form of " + type.getName() + " for " + unknown + ": the platform could not give these values");
        }
        List<Object> arguments = new ArrayList<>();
        for (Map.Entry<String, Parameter> entry : parameters.entrySet()) {
            Object value = values.get(entry.getKey());
            Parameter parameter = entry.getValue();
            if (value == null && parameter.getType().isPrimitive()) {
                throw new IllegalArgumentException("The platform refuses to start " + type.getName() + ": mandatory parameter " + entry.getKey() + " not present");
            }
            if (value != null && !isValidValue(parameter, value)) {
                throw new IllegalArgumentException("The platform refuses to start " + type.getName() + ": the value " + value + " of " + entry.getKey()
                        + " is not of type " + parameter.getParameterizedType().getTypeName());
            }
            arguments.add(value);
        }
        // No setAccessible: a constructor the platform cannot call fails here as well
        try {
            return type.cast(constructor.newInstance(arguments.toArray()));
        } catch (InvocationTargetException e) {
            // What the constructor of the worker threw, as the test would see it
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

    private static IllegalStateException refused(Class<?> type, String reason) {
        return new IllegalStateException("The platform refuses to load " + type.getName() + ": " + reason);
    }

    private static Map<String, Parameter> parametersByName(Constructor<?> constructor) {
        Paranamer paranamer = new AnnotationParanamer(new BytecodeReadingParanamer());
        String[] names = paranamer.lookupParameterNames(constructor);
        Map<String, Parameter> parameters = new LinkedHashMap<>();
        Parameter[] all = constructor.getParameters();
        for (int i = 0; i < all.length; i++) {
            Class<?> type = all[i].getType() == List.class ? genericClass(all[i].getParameterizedType()) : all[i].getType();
            boolean table = all[i].getType() == List.class && type != null && type.isAssignableFrom(Map.class);
            if (type != null && !table && !PRIMITIVE_OF.containsKey(type) && !PARAMETER_TYPES.contains(type)) {
                throw refused(constructor.getDeclaringClass(), "parameter type " + type.getName() + " not allowed");
            }
            parameters.put(names[i], all[i]);
        }
        return parameters;
    }

    private static List<String> checkForm(WorkerForm.Form form, Map<String, Parameter> parameters) {
        List<String> errors = new ArrayList<>();
        if (form == null) {
            errors.add("form cannot be null");
            return errors;
        }
        Map<String, WorkerForm.InputFormBase> fieldByParameter = new LinkedHashMap<>();
        for (WorkerForm.InputFormBase field : form.inputForms()) {
            if (fieldByParameter.put(field.getParameter(), field) != null) {
                errors.add("Duplicate form input for parameter: " + field.getParameter());
            }
        }
        if (!errors.isEmpty()) {
            return errors;
        }
        parameters.forEach((name, parameter) -> {
            WorkerForm.InputFormBase field = fieldByParameter.get(name);
            if (field == null) {
                errors.add("No form input define for parameter : " + name);
            } else {
                errors.addAll(checkField(field, name, parameter));
            }
        });
        return errors;
    }

    private static List<String> checkField(WorkerForm.InputFormBase field, String name, Parameter parameter) {
        List<String> errors = new ArrayList<>();
        Class<?> type = parameter.getType();
        Class<?> generic = genericClass(parameter.getParameterizedType());
        if (type.equals(Path.class)) {
            if (field.getInputFormType() != InputFormType.FILE) {
                errors.add("type parameter Path should have input form type file");
            }
        } else if (type.equals(List.class) && generic != null && generic.isAssignableFrom(Map.class)) {
            if (field.getInputFormType() != InputFormType.TABLE) {
                errors.add("type parameter List<Map>> should have input form type Table");
            }
        } else if (field instanceof WorkerForm.InputFormBaseValue value) {
            if (type.equals(List.class)) {
                if (value.getInputFormType() != InputFormType.CHECKBOX) {
                    errors.add("type parameter list should have form input of type checkbox for parameter : " + name);
                } else if (!isAssignableTo(generic, classOf(value.getInputValueType()))) {
                    errors.add("type " + generic + " is not compatible with type " + value.getInputValueType() + " for parameter : " + name);
                }
            } else {
                if (type.isPrimitive() && !value.isMandatory()) {
                    errors.add("primitive " + type + " should be mandatory for parameter : " + name);
                }
                if (!List.of(InputFormType.SELECT, InputFormType.TEXT, InputFormType.RADIO).contains(value.getInputFormType())) {
                    errors.add("type parameter " + type + " should have input form of type select text or radio");
                }
                if (!isAssignableTo(type, classOf(value.getInputValueType()))) {
                    errors.add("type " + type + " is not compatible with type " + value.getInputValueType() + " for parameter : " + name);
                }
            }
        } else if (field.getInputFormType() == InputFormType.TOGGLE) {
            if (!isAssignableTo(type, Boolean.class)) {
                errors.add("parameter type should be of type boolean for parameter : " + name);
            }
        } else if (field.getInputFormType() == InputFormType.TEXTAREA) {
            if (!isAssignableTo(type, String.class)) {
                errors.add("parameter type should be of type string for parameter : " + name);
            }
        } else {
            errors.add("input form should be of type InputFormBaseValue for parameter : " + name);
        }
        return errors;
    }

    private static boolean isValidValue(Parameter parameter, Object value) {
        if (parameter.getType().equals(List.class)) {
            Class<?> generic = genericClass(parameter.getParameterizedType());
            if (!(value instanceof List<?> list)) {
                return false;
            }
            return generic == null || list.stream().allMatch(v -> v != null && isAssignableTo(v.getClass(), generic));
        }
        return isAssignableTo(value.getClass(), parameter.getType());
    }

    private static boolean isAssignableTo(Class<?> c, Class<?> a) {
        Class<?> primitive = PRIMITIVE_OF.get(c);
        Class<?> wrapper = WRAPPER_OF.get(c);
        return a.isAssignableFrom(c) || primitive != null && primitive.isAssignableFrom(a) || wrapper != null && wrapper.isAssignableFrom(a);
    }

    private static Class<?> classOf(InputValueType type) {
        return switch (type) {
            case DOUBLE -> Double.class;
            case LONG -> Long.class;
            case TEXT -> String.class;
            case FLOAT -> Float.class;
            case BOOLEAN -> Boolean.class;
            case INTEGER -> Integer.class;
        };
    }

    private static Class<?> genericClass(Type type) {
        if (type instanceof ParameterizedType parameterized) {
            Type argument = parameterized.getActualTypeArguments()[0];
            return argument instanceof ParameterizedType p ? (Class<?>) p.getRawType() : (Class<?>) argument;
        }
        return null;
    }
}
