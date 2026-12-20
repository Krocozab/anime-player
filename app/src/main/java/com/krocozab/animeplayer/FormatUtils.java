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

    static boolean isVideoFileName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String extension : VIDEO_EXTENSIONS) {
            if (lower.endsWith(extension)) return true;
        }
        return false;
    }

    /** Порядок серий: сначала по папке, затем естественно по имени файла. */
    static int compareEntries(String folderA, String nameA, String folderB, String nameB) {
        int c = compareNatural(folderA, folderB);
        return c != 0 ? c : compareNatural(nameA, nameB);
    }

    /** Сравнение имён с числовыми фрагментами: episode 2 идёт перед episode 10. */
    static int compareNatural(String left, String right) {
        if (left == null) left = "";
        if (right == null) right = "";
        int i = 0, j = 0;
        while (i < left.length() && j < right.length()) {
            char a = left.charAt(i), b = right.charAt(j);
            if (Character.isDigit(a) && Character.isDigit(b)) {
                int aEnd = i, bEnd = j;
                while (aEnd < left.length() && Character.isDigit(left.charAt(aEnd))) aEnd++;
                while (bEnd < right.length() && Character.isDigit(right.charAt(bEnd))) bEnd++;
                String aDigits = left.substring(i, aEnd);
                String bDigits = right.substring(j, bEnd);
                String aValue = aDigits.replaceFirst("^0+(?!$)", "");
                String bValue = bDigits.replaceFirst("^0+(?!$)", "");
                int compared = Integer.compare(aValue.length(), bValue.length());
                if (compared == 0) compared = aValue.compareTo(bValue);
                if (compared != 0) return compared;
                compared = Integer.compare(aDigits.length(), bDigits.length());
                if (compared != 0) return compared;
                i = aEnd;
                j = bEnd;
            } else {
                int compared = Character.compare(Character.toLowerCase(a), Character.toLowerCase(b));
                if (compared != 0) return compared;
                i++;
                j++;
            }
        }
        int compared = Integer.compare(left.length() - i, right.length() - j);
        return compared != 0 ? compared : left.compareToIgnoreCase(right);
    }
}
