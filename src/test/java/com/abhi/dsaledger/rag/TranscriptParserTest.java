package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.abhi.dsaledger.rag.TranscriptParser.Cue;
import org.junit.jupiter.api.Test;

class TranscriptParserTest {

    @Test
    void parsesWebVttSkippingHeaderNotesAndTags() {
        String vtt = """
            WEBVTT
            Kind: captions

            NOTE written by hand

            intro
            00:00:01.000 --> 00:00:04.000 align:start
            <c.colorE5E5E5>Hello</c> <00:00:02.000>there

            01:02.500 --> 01:05.000
            Second cue
            on two lines
            """;
        List<Cue> cues = TranscriptParser.parse(vtt);
        assertThat(cues).containsExactly(new Cue(1, "Hello there"), new Cue(62, "Second cue on two lines"));
    }

    @Test
    void parsesSrtWithHourTimestampsAndCrLf() {
        String srt = "1\r\n01:00:05,000 --> 01:00:07,000\r\nAn hour in\r\n\r\n2\r\n01:00:08,000 --> 01:00:09,000\r\nNext\r\n";
        assertThat(TranscriptParser.parse(srt)).containsExactly(new Cue(3605, "An hour in"), new Cue(3608, "Next"));
    }

    @Test
    void dropsRepeatedCaptionLines() {
        String vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:02.000
            same words

            00:00:02.000 --> 00:00:03.000
            same words

            00:00:03.000 --> 00:00:04.000
            new words
            """;
        assertThat(TranscriptParser.parse(vtt)).extracting(Cue::text).containsExactly("same words", "new words");
    }

    @Test
    void plainTextUsesBracketStampsAndCarriesTheLastTimeForward() {
        String text = """
            First line without a stamp
            [1:30] Ninety seconds in
            continuation line

            [1:02:03] Over an hour
            """;
        assertThat(TranscriptParser.parse(text)).containsExactly(
            new Cue(0, "First line without a stamp"),
            new Cue(90, "Ninety seconds in"),
            new Cue(90, "continuation line"),
            new Cue(3723, "Over an hour"));
    }

    @Test
    void parsesTheSampleFiles() throws Exception {
        assertThat(TranscriptParser.parse(Files.readString(Path.of("samples", "binary-search.vtt")))).hasSize(11);
        assertThat(TranscriptParser.parse(Files.readString(Path.of("samples", "graph-traversal.srt")))).hasSize(9);
    }

    @Test
    void formatsTimestamps() {
        assertThat(TranscriptParser.formatTimestamp(5)).isEqualTo("0:05");
        assertThat(TranscriptParser.formatTimestamp(754)).isEqualTo("12:34");
        assertThat(TranscriptParser.formatTimestamp(3723)).isEqualTo("1:02:03");
    }
}
