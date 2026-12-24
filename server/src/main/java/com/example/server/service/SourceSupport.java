package com.example.server.service;

/**
 * Shared text checks for online and video evidence. This is deliberately conservative:
 * it only drops empty or symbol-only text, never tries to improve ASR or OCR output.
 */
public final class SourceSupport {
    private SourceSupport() {
    }

    public static boolean usable(String text) {
        if (text == null) return false;
        String trimmed = text.strip();
        if (trimmed.isEmpty()) return false;
        int nonWhitespace = 0;
        int meaningful = 0;
        for (int i = 0; i < trimmed.length(); ) {
            int codePoint = trimmed.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint)) continue;
            nonWhitespace++;
            if (Character.isLetterOrDigit(codePoint)) meaningful++;
        }
        return meaningful >= 2 && meaningful * 2 >= nonWhitespace;
    }
}
