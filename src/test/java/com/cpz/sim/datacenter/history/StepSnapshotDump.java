package com.cpz.sim.datacenter.history;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.BaseStream;

/**
 * Complete textual dump of a captured value, field by field and in a stable order.
 *
 * <p>The dump walks record components in declaration order and then every public no-argument
 * method the record adds on top of them, so derived values, absences and failures are compared as
 * well as stored state. Every {@code double} and {@code float} is printed in decimal <b>and</b> as
 * {@link Double#toHexString}, so two dumps differ as soon as a single bit differs.</p>
 *
 * <p>Iteration order is forced where the JDK does not guarantee one: map entries and set elements
 * are sorted by the textual form of their key or element, because {@code Map.copyOf} and
 * {@code Set.of} order their contents with a per-run salt. Lists keep their own order, which is
 * part of what is being characterized.</p>
 *
 * <p>This is a test-only helper. It is public so that test packages other than this one can reuse
 * the same comparison, and it ships in no production artifact.</p>
 *
 * @author CPZ
 */
public final class StepSnapshotDump {

    private StepSnapshotDump() { }

    /** Returns the dump of one value under the given root label. */
    public static String of(String label, Object value) {
        StringBuilder builder = new StringBuilder();
        append(builder, label, value);
        return builder.toString();
    }

    /** Returns the dump of one captured step. */
    public static String of(DatacenterSimulationStepSnapshot step) {
        return of("step", step);
    }

    /** Returns the dump of a complete history, in recorded order. */
    public static String of(DatacenterSimulationHistory history) {
        StringBuilder builder = new StringBuilder();
        builder.append("history.size=").append(history.size()).append('\n');
        builder.append("history.isEmpty=").append(history.isEmpty()).append('\n');
        List<DatacenterSimulationStepSnapshot> snapshots = history.snapshots();
        for (int index = 0; index < snapshots.size(); index++)
            append(builder, "history[" + index + "]", snapshots.get(index));
        return builder.toString();
    }

    /** Returns the dump of every retained hot-aisle series, in the given code order. */
    public static String of(HotAisleTemperatureHistory history, List<String> hotAisleCodes) {
        StringBuilder builder = new StringBuilder();
        for (String code : hotAisleCodes) {
            List<HotAisleTemperatureSample> samples = history.samples(code);
            builder.append("hotAisle[").append(code).append("].size=").append(samples.size()).append('\n');
            for (int index = 0; index < samples.size(); index++)
                append(builder, "hotAisle[" + code + "][" + index + "]", samples.get(index));
        }
        return builder.toString();
    }

    private static void append(StringBuilder builder, String path, Object value) {
        if (value == null) {
            line(builder, path, "null");
            return;
        }
        switch (value) {
            case Double number -> line(builder, path, number + " " + Double.toHexString(number));
            case Float number -> line(builder, path, number + " " + Float.toHexString(number));
            case String text -> line(builder, path, "\"" + text + "\"");
            case Boolean flag -> line(builder, path, String.valueOf(flag));
            case Number number -> line(builder, path, String.valueOf(number));
            case Character character -> line(builder, path, String.valueOf(character));
            case Enum<?> constant -> line(builder, path, constant.getDeclaringClass().getSimpleName()
                    + "." + constant.name());
            case Optional<?> optional -> {
                if (optional.isEmpty()) line(builder, path, "<empty>");
                else append(builder, path + "?", optional.orElseThrow());
            }
            case OptionalDouble optional -> line(builder, path, optional.isEmpty() ? "<empty>"
                    : optional.orElseThrow() + " " + Double.toHexString(optional.orElseThrow()));
            case OptionalInt optional -> line(builder, path, optional.isEmpty() ? "<empty>"
                    : String.valueOf(optional.orElseThrow()));
            case OptionalLong optional -> line(builder, path, optional.isEmpty() ? "<empty>"
                    : String.valueOf(optional.orElseThrow()));
            case Map<?, ?> map -> appendMap(builder, path, map);
            case Set<?> set -> appendSet(builder, path, set);
            case Collection<?> collection -> appendCollection(builder, path, collection);
            default -> appendObject(builder, path, value);
        }
    }

    private static void appendMap(StringBuilder builder, String path, Map<?, ?> map) {
        line(builder, path + ".size", String.valueOf(map.size()));
        map.entrySet().stream()
                .sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey())))
                .forEach(entry -> append(builder, path + "{" + entry.getKey() + "}", entry.getValue()));
    }

    private static void appendSet(StringBuilder builder, String path, Set<?> set) {
        line(builder, path + ".size", String.valueOf(set.size()));
        List<String> elements = set.stream().map(String::valueOf).sorted().toList();
        for (int index = 0; index < elements.size(); index++)
            line(builder, path + "<" + index + ">", elements.get(index));
    }

    private static void appendCollection(StringBuilder builder, String path, Collection<?> collection) {
        line(builder, path + ".size", String.valueOf(collection.size()));
        int index = 0;
        for (Object element : collection) append(builder, path + "[" + index++ + "]", element);
    }

    private static void appendObject(StringBuilder builder, String path, Object value) {
        Class<?> type = value.getClass();
        if (!type.isRecord()) {
            line(builder, path, type.getSimpleName() + ":" + value);
            return;
        }
        line(builder, path + ".type", type.getSimpleName());
        List<String> componentNames = new ArrayList<>();
        for (RecordComponent component : type.getRecordComponents()) {
            componentNames.add(component.getName());
            append(builder, path + "." + component.getName(), read(component.getAccessor(), value));
        }
        for (Method method : derivedAccessors(type, componentNames))
            append(builder, path + "." + method.getName() + "()", read(method, value));
    }

    private static List<Method> derivedAccessors(Class<?> type, List<String> componentNames) {
        return Arrays.stream(type.getMethods())
                .filter(method -> method.getDeclaringClass() != Object.class)
                .filter(method -> method.getParameterCount() == 0)
                .filter(method -> method.getReturnType() != void.class)
                .filter(method -> !BaseStream.class.isAssignableFrom(method.getReturnType()))
                .filter(method -> !componentNames.contains(method.getName()))
                .filter(method -> !List.of("hashCode", "toString").contains(method.getName()))
                .sorted(Comparator.comparing(Method::getName))
                .toList();
    }

    private static Object read(Method accessor, Object value) {
        try {
            return accessor.invoke(value);
        } catch (InvocationTargetException exception) {
            Throwable cause = exception.getCause();
            return "<throws " + cause.getClass().getSimpleName() + ": " + cause.getMessage() + ">";
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException("cannot read " + accessor, exception);
        }
    }

    private static void line(StringBuilder builder, String path, String value) {
        builder.append(path).append('=').append(value).append('\n');
    }
}
