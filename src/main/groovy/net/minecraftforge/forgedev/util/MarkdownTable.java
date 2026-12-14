/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.util;

import java.util.ArrayList;
import java.util.List;

/// Renders a markdown table with equal-width columns, suitable for monospace terminal display.
///
/// Each column is padded so that all cells in the same column align:
///
/// | Project | Artifact | File         | Version | SHA1      | Published | Changed | Decision | Reason          |
/// | ------- | -------- | ------------ | ------- | --------- | --------- | ------- | -------- | --------------- |
/// | :subA   | subA     | subA-1.0.jar | 1.0     | 5d41402.. | false     | false   | PUBLISH  | Not published   |
///
/// Cells must be single-line strings without pipe characters.
public final class MarkdownTable {
    private final String[] headers;
    private final List<String[]> rows = new ArrayList<>();

    /// @param headers the column headers, in display order.
    public MarkdownTable(String... headers) {
        this.headers = headers;
    }

    /// Adds a single row to the table.
    public void addRow(String... cells) {
        rows.add(cells);
    }

    /// Adds multiple rows to the table.
    public void addRows(Iterable<String[]> newRows) {
        for (var r : newRows)
            rows.add(r);
    }

    /// The number of columns (determined by the header).
    public int getColumnCount() {
        return headers.length;
    }

    /// The number of data rows added so far.
    public int getRowCount() {
        return rows.size();
    }

    /// Renders the complete markdown table (header, separator, and all rows) with columns
    /// padded to their maximum width.
    public String render() {
        int cols = headers.length;
        int[] widths = new int[cols];
        for (int i = 0; i < cols; i++)
            widths[i] = safeLength(headers[i]);
        for (var row : rows)
            for (int i = 0; i < Math.min(cols, row.length); i++)
                widths[i] = Math.max(widths[i], safeLength(row[i]));

        var sb = new StringBuilder();
        appendRow(sb, headers, widths);
        appendSeparator(sb, widths);
        for (var row : rows)
            appendRow(sb, row, widths);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n')
            sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, String[] cells, int[] widths) {
        sb.append('|');
        for (int i = 0; i < widths.length; i++) {
            String cell = (i < cells.length && cells[i] != null) ? cells[i] : "";
            sb.append(' ').append(pad(cell, widths[i])).append(" |");
        }
        sb.append('\n');
    }

    private static void appendSeparator(StringBuilder sb, int[] widths) {
        sb.append('|');
        for (int w : widths) {
            sb.append(' ');
            for (int i = 0; i < w; i++)
                sb.append('-');
            sb.append(" |");
        }
        sb.append('\n');
    }

    private static int safeLength(String s) {
        return s != null ? s.length() : 0;
    }

    private static String pad(String s, int width) {
        if (s.length() >= width)
            return s;
        return s + " ".repeat(width - s.length());
    }
}
