package com.cpz.sim.datacenter.factory;

import com.cpz.sim.datacenter.dataset.CustomerDataset;
import com.cpz.sim.datacenter.dataset.DatasetRow;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A digest of what a workbook <b>says</b>, as opposed to the bytes it is stored in.
 *
 * <p>Two workbooks written from the same observations are not the same file. A ZIP records the
 * moment each entry was added, the order the entries went in, the compression level and the
 * producer, so writing the same data twice gives two different digests and the SHA-256 the importer
 * records — correctly — differs. That digest answers "are these the same bytes?", which is the right
 * question for a run that has to say which file it read.
 *
 * <p>It is the wrong question for "is this the same data?", and that is what this answers. Every
 * field is rendered as text, in an order that does not depend on how a map happened to iterate, and
 * only then digested. So a file rewritten a minute later, by a different library version, with its
 * entries in another order, digests the same here and differently there — which is exactly the pair
 * of facts a reproducibility claim needs.
 *
 * <p>Numbers are rendered with {@link Double#toString}, which round-trips bit for bit, so two
 * observations that differ in the last bit of a {@code double} are two different data.
 *
 * @author CPZ
 */
final class WorkbookLogicalDigest {

    private WorkbookLogicalDigest() {
        throw new AssertionError("WorkbookLogicalDigest is a static helper and is not instantiable");
    }

    /**
     * The digest of a dataset's logical content: metadata and every row of every sheet.
     *
     * @param dataset the observations
     * @return the SHA-256 of the canonical rendering, in lower-case hexadecimal
     *
     * @throws NullPointerException if {@code dataset} is {@code null}
     */
    static String of(CustomerDataset dataset) {
        Objects.requireNonNull(dataset, "dataset cannot be null");
        return digest(render(dataset));
    }

    /**
     * The canonical rendering a digest is taken of, which a failing test can print and read.
     *
     * @param dataset the observations
     * @return one line per metadata field and per row field, in a fixed order
     */
    static String render(CustomerDataset dataset) {
        Objects.requireNonNull(dataset, "dataset cannot be null");
        StringBuilder text = new StringBuilder();
        text.append("metadata\n");
        for (Map.Entry<String, Object> entry : new TreeMap<>(dataset.metadata()).entrySet())
            text.append("  ").append(entry.getKey()).append('=')
                    .append(value(entry.getValue())).append('\n');
        List<String> sheets = new ArrayList<>(dataset.sheets().keySet());
        sheets.sort(String::compareTo);
        for (String sheet : sheets) {
            List<DatasetRow> rows = dataset.rows(sheet);
            text.append("sheet ").append(sheet).append(' ').append(rows.size()).append('\n');
            // Rows keep the order the sheet declares them in: their order is part of the data.
            for (DatasetRow row : rows) {
                text.append("  row\n");
                for (Map.Entry<String, Object> field : new TreeMap<>(row.values()).entrySet())
                    text.append("    ").append(field.getKey()).append('=')
                            .append(value(field.getValue())).append('\n');
            }
        }
        return text.toString();
    }

    /**
     * How one cell is rendered: its type as well as its value, so {@code 1} and {@code "1"} differ.
     *
     * <p>Absence is rendered as absence. A blank cell is not a zero, not an empty string and not a
     * {@code false}, and a rendering that folded them together would hide exactly the substitution
     * a dataset check exists to catch.
     */
    private static String value(Object value) {
        return switch (value) {
            case null -> "<absent>";
            case Double number -> "number:" + Double.toString(number);
            case Number number -> "number:" + Double.toString(number.doubleValue());
            case Boolean flag -> "boolean:" + flag;
            default -> "text:" + value;
        };
    }

    private static String digest(String text) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", impossible);
        }
    }
}
