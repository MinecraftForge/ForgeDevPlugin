/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.publish;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/// Parsing helpers for the `publishReportData` markdown files exchanged between projects via
/// the outgoing-configuration helpers (`provideFile` / `consumeFile`).
///
/// Each data file contains *two* markdown tables:
///
/// 1. **Decisions** — one row per publication, carrying the publish/skip decision:
///    `Project | Artifact | Repository | Published | Changed | Decision | Reason`.
/// 2. **Files** — one row per artifact of each publication, carrying the file detail:
///    `Project | Coordinate | File | SHA1`.
///
/// Rendering is handled by `net.minecraftforge.forgedev.util.MarkdownTable`.
/// `RootPublishReportTask` reads both tables back (see {@link #read(File)}) and renders the
/// concise or verbose report from them.
final class ReportFormat {
    private ReportFormat() {}

    /// The decisions-table column headers, in order.
    static final String[] DECISIONS = {
        "Project", "Artifact", "Repository", "Published", "Changed", "Decision", "Reason"
    };

    /// The files-table column headers, in order.
    static final String[] FILES = {
        "Project", "Coordinate", "File", "SHA1"
    };

    /// The rows of one data file, split into the two tables it contains.
    ///
    /// @param decisions decisions-table data rows (no header/separator), `Project | Artifact |
    ///                  Repository | Published | Changed | Decision | Reason`.
    /// @param files     files-table data rows (no header/separator), `Project | Coordinate |
    ///                  File | SHA1`.
    record ReportData(List<String[]> decisions, List<String[]> files) {}

    /// Decodes one markdown table line back into its cells.
    static String[] decode(String line) {
        var trimmed = line.trim();
        if (trimmed.startsWith("|"))
            trimmed = trimmed.substring(1);
        if (trimmed.endsWith("|"))
            trimmed = trimmed.substring(0, trimmed.length() - 1);

        var parts = splitOnPipe(trimmed);
        var out = new String[parts.size()];
        for (int i = 0; i < parts.size(); i++)
            out[i] = parts.get(i).trim();
        return out;
    }

    /// True if the line is a markdown separator row (only pipes, dashes and colons).
    static boolean isSeparator(String line) {
        var s = line.trim().replace(" ", "");
        if (s.isEmpty() || !s.contains("-"))
            return false;
        for (char c : s.toCharArray())
            if (c != '|' && c != '-' && c != ':')
                return false;
        return true;
    }

    /// True if the decoded row is the decisions-table header.
    static boolean isDecisionsHeader(String[] cells) {
        return matches(DECISIONS, cells);
    }

    /// True if the decoded row is the files-table header.
    static boolean isFilesHeader(String[] cells) {
        return matches(FILES, cells);
    }

    /// Reads a data file and splits its rows into the two tables they belong to, using the table
    /// headers as the only source of truth for which rows are decisions and which are files.
    static ReportData read(File file) throws IOException {
        var decisions = new ArrayList<String[]>();
        var files = new ArrayList<String[]>();
        if (!file.exists())
            return new ReportData(decisions, files);

        TableKind kind = null;
        try (BufferedReader r = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank())
                    continue;
                if (isSeparator(line))
                    continue; // skip each table's separator row
                var cells = decode(line);
                if (isDecisionsHeader(cells)) { kind = TableKind.DECISIONS; continue; }
                if (isFilesHeader(cells)) { kind = TableKind.FILES; continue; }
                if (kind == TableKind.DECISIONS)
                    decisions.add(cells);
                else if (kind == TableKind.FILES)
                    files.add(cells);
            }
        }
        return new ReportData(decisions, files);
    }

    private enum TableKind { DECISIONS, FILES }

    private static boolean matches(String[] header, String[] cells) {
        if (cells.length != header.length)
            return false;
        for (int i = 0; i < header.length; i++)
            if (!header[i].equals(cells[i]))
                return false;
        return true;
    }

    private static List<String> splitOnPipe(String s) {
        var out = new ArrayList<String>();
        var cur = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '|') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }
}
