/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.forgedev.tasks.publish;

import java.util.ArrayList;
import java.util.List;

/// Parsing helpers for the `publishReportData` markdown-table files exchanged between projects
/// via the outgoing-configuration helpers (`provideFile` / `consumeFile`).
///
/// Rendering is handled by `net.minecraftforge.forgedev.util.MarkdownTable`.
///
/// Each file is a plain, human-readable markdown table with one row per published artifact:
///
/// | Project | Artifact | File         | Version | SHA1      | Repository  | Published | Changed | Decision | Reason           |
/// | ------- | -------- | ------------ | ------- | --------- | ----------- | --------- | ------- | -------- | ---------------- |
/// | :subA   | subA     | subA-1.0.jar | 1.0     | 5d41402.. | file:...    | false     | false   | PUBLISH  | Not published    |
final class ReportFormat {
    private ReportFormat() {}

    /// The report column headers, in order.
    static final String[] HEADER = {
        "Project", "Artifact", "File", "Version", "SHA1", "Repository", "Published", "Changed", "Decision", "Reason"
    };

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

    /// True if the decoded row matches the standard header row.
    static boolean isHeader(String[] cells) {
        if (cells.length != HEADER.length)
            return false;
        for (int i = 0; i < HEADER.length; i++)
            if (!HEADER[i].equals(cells[i]))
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
