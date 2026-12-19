package com.krocozab.animeplayer;

import java.util.Locale;

final class FormatUtils {

    private static final String[] VIDEO_EXTENSIONS = {".mp4", ".mkv", ".avi", ".webm", ".mov", ".m4v", ".ts"};

    private FormatUtils() { }

    static String fmtTime(int ms) {
        if (ms < 0) ms = 0;
        int total = ms / 1000;
        int h = total / 3600;
        int m = (total % 3600) / 60;
        int s = total % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%d:%02d", m, s);
    }

    static String countLabel(int n) {
        int m10 = n % 10, m100 = n % 100;
        String word;
        if (m10 == 1 && m100 != 11) word = "серия";
        else if (m10 >= 2 && m10 <= 4 && (m100 < 10 || m100 >= 20)) word = "серии";
        else word = "серий";
        return n + " " + word;
    }

    static String episodeTitle(String name, String fallback) {
        if (name == null || name.isEmpty()) return fallback;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : VIDEO_EXTENSIONS) {
            if (lower.endsWith(ext) && name.length() > ext.length()) {
                return name.substring(0, name.length() - ext.length());
            }
        }
        return name;
    }
}
