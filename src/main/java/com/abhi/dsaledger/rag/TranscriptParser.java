package com.abhi.dsaledger.rag;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a WebVTT or SRT transcript into timed cues. Anything else is read as plain text: one cue per
 * non-blank line, all at 0 s, unless a line starts with a [m:ss] or [h:mm:ss] stamp.
 */
public final class TranscriptParser {

    public record Cue(int startSeconds, String text) {
    }

    // 00:01:02.345 --> ...  or  01:02.345 --> ...  (VTT uses '.', SRT uses ',')
    private static final Pattern TIMING = Pattern.compile(
        "^\\s*(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})[.,]\\d{1,3}\\s*-->.*$");
    private static final Pattern STAMPED_LINE = Pattern.compile("^\\s*\\[(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})]\\s*(.*)$");
    private static final Pattern TAGS = Pattern.compile("<[^>]*>");

    private TranscriptParser() {
    }

    public static List<Cue> parse(String transcript) {
        String text = transcript.replace("\r\n", "\n").replace('\r', '\n').replace("﻿", "");
        boolean timed = text.lines().anyMatch(l -> TIMING.matcher(l).matches());
        List<Cue> cues = timed ? parseTimed(text) : parsePlain(text);
        return dedupe(cues);
    }

    private static List<Cue> parseTimed(String text) {
        List<Cue> cues = new ArrayList<>();
        Integer start = null;
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            Matcher m = TIMING.matcher(line);
            if (m.matches()) {
                flush(cues, start, body);
                start = seconds(m.group(1), m.group(2), m.group(3));
            } else if (line.isBlank()) {
                flush(cues, start, body);
                start = null;
            } else if (start != null) {
                String clean = TAGS.matcher(line).replaceAll("").trim();
                if (!clean.isEmpty()) {
                    body.append(body.isEmpty() ? "" : " ").append(clean);
                }
            }
            // Lines outside a cue (WEBVTT header, NOTE blocks, SRT sequence numbers) are skipped.
        }
        flush(cues, start, body);
        return cues;
    }

    private static void flush(List<Cue> cues, @Nullable Integer start, StringBuilder body) {
        if (start != null && !body.isEmpty()) {
            cues.add(new Cue(start, body.toString()));
        }
        body.setLength(0);
    }

    private static List<Cue> parsePlain(String text) {
        List<Cue> cues = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            Matcher m = STAMPED_LINE.matcher(line);
            if (m.matches()) {
                if (!m.group(4).isBlank()) {
                    cues.add(new Cue(seconds(m.group(1), m.group(2), m.group(3)), m.group(4).trim()));
                }
            } else {
                int at = cues.isEmpty() ? 0 : cues.get(cues.size() - 1).startSeconds();
                cues.add(new Cue(at, line.trim()));
            }
        }
        return cues;
    }

    /** Auto-generated captions often repeat the previous line in the next cue; drop exact repeats. */
    private static List<Cue> dedupe(List<Cue> cues) {
        List<Cue> out = new ArrayList<>(cues.size());
        for (Cue c : cues) {
            if (out.isEmpty() || !out.get(out.size() - 1).text().equals(c.text())) {
                out.add(c);
            }
        }
        return out;
    }

    private static int seconds(String h, String m, String s) {
        return (h == null ? 0 : Integer.parseInt(h) * 3600) + Integer.parseInt(m) * 60 + Integer.parseInt(s);
    }

    public static String formatTimestamp(int seconds) {
        int h = seconds / 3600;
        int m = (seconds % 3600) / 60;
        int s = seconds % 60;
        return h > 0 ? "%d:%02d:%02d".formatted(h, m, s) : "%d:%02d".formatted(m, s);
    }
}
