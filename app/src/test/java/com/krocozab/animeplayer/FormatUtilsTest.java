package com.krocozab.animeplayer;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FormatUtilsTest {

    @Test
    public void fmtTime_formatsMinutesAndSeconds() {
        assertEquals("0:00", FormatUtils.fmtTime(0));
        assertEquals("0:59", FormatUtils.fmtTime(59_999));
        assertEquals("1:05", FormatUtils.fmtTime(65_000));
        assertEquals("0:00", FormatUtils.fmtTime(-100));
    }

    @Test
    public void fmtTime_formatsHours() {
        assertEquals("1:00:00", FormatUtils.fmtTime(3_600_000));
        assertEquals("2:03:04", FormatUtils.fmtTime(7_384_000));
    }

    @Test
    public void countLabel_pluralizesRussian() {
        assertEquals("0 серий", FormatUtils.countLabel(0));
        assertEquals("1 серия", FormatUtils.countLabel(1));
        assertEquals("2 серии", FormatUtils.countLabel(2));
        assertEquals("5 серий", FormatUtils.countLabel(5));
        assertEquals("11 серий", FormatUtils.countLabel(11));
        assertEquals("12 серий", FormatUtils.countLabel(12));
        assertEquals("21 серия", FormatUtils.countLabel(21));
        assertEquals("22 серии", FormatUtils.countLabel(22));
        assertEquals("25 серий", FormatUtils.countLabel(25));
        assertEquals("111 серий", FormatUtils.countLabel(111));
    }

    @Test
    public void episodeTitle_stripsVideoExtension() {
        assertEquals("01", FormatUtils.episodeTitle("01.MP4", "Серия"));
        assertEquals("Episode 1", FormatUtils.episodeTitle("Episode 1.mkv", "Серия"));
        assertEquals("noext", FormatUtils.episodeTitle("noext", "Серия"));
        assertEquals(".mp4", FormatUtils.episodeTitle(".mp4", "Серия"));
        assertEquals("Серия", FormatUtils.episodeTitle("", "Серия"));
        assertEquals("Серия", FormatUtils.episodeTitle(null, "Серия"));
    }

    @Test
    public void compareNatural_ordersNumbersByValue() {
        org.junit.Assert.assertTrue(FormatUtils.compareNatural("ep 2.mp4", "ep 10.mp4") < 0);
        org.junit.Assert.assertTrue(FormatUtils.compareNatural("02", "1") > 0);
        org.junit.Assert.assertTrue(FormatUtils.compareNatural("ep 01", "ep 1") > 0);
        assertEquals(0, FormatUtils.compareNatural("EP 03", "ep 03"));
        org.junit.Assert.assertTrue(FormatUtils.compareNatural("EP 03", "ep 3") > 0);
        org.junit.Assert.assertTrue(FormatUtils.compareNatural("a", "b") < 0);
        org.junit.Assert.assertTrue(FormatUtils.compareNatural("a2", "a2b") < 0);
    }

    @Test
    public void compareEntries_groupsByFolderThenSortsNaturally() {
        org.junit.Assert.assertTrue(FormatUtils.compareEntries("Long", "Long 10.mp4", "Long", "Long 2.mp4") > 0);
        org.junit.Assert.assertTrue(FormatUtils.compareEntries("Long", "Long 1.mp4", "Mid", "Mid 1.mp4") < 0);
        org.junit.Assert.assertTrue(FormatUtils.compareEntries("Mid", "Mid 10.mp4", "Mid", "Mid 2.mp4") > 0);
    }

    @Test
    public void isVideoFileName_matchesSupportedExtensions() {
        org.junit.Assert.assertTrue(FormatUtils.isVideoFileName("01.MP4"));
        org.junit.Assert.assertTrue(FormatUtils.isVideoFileName("episode.mkv"));
        org.junit.Assert.assertFalse(FormatUtils.isVideoFileName("cover.jpg"));
        org.junit.Assert.assertFalse(FormatUtils.isVideoFileName(null));
    }
}
