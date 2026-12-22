package com.cygray.pocketkaraoke;

import java.util.ArrayDeque;

/** The last three minutes, plus session metadata. No PCM or pairing credentials. */
final class MicReport {
    private final String heading;
    private final ArrayDeque<String> rows = new ArrayDeque<>();
    private String setup = "";

    MicReport(String id) {
        heading = "pocket-karaoke android diag-v2 session=" + id;
    }

    void line(String row) {
        if (row.startsWith("sdk=")) {
            setup = row;
            return;
        }
        if (rows.size() >= 181) rows.removeFirst();
        rows.addLast(row);
    }

    String text() {
        return heading + "\n" + setup + "\n" + String.join("\n", rows) + "\n";
    }
}
