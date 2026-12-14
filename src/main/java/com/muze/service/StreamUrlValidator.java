package com.muze.service;

import java.net.URI;
import java.util.Locale;

/**
 * Validates audio stream and artwork URLs to prevent mixed-content downgrade (http://),
 * encoded path traversal, protocol-relative/backslash authority confusion, and third-party injection.
 */
public final class StreamUrlValidator {

    private static final String AUDIUS_HOST = "api.audius.co";
    private static final String LOCAL_TRACKS_PREFIX = "/api/v1/tracks/";

    private StreamUrlValidator() {}

    public static String requireAllowedStreamUrl(String url) {
        String trimmed = (url != null) ? url.trim() : "";
        if (!isAllowedStreamUrl(url)) {
            throw new IllegalArgumentException("Stream URL must use HTTPS on api.audius.co or a local /api/v1/tracks/ path");
        }
        return trimmed;
    }

    public static boolean isAllowedStreamUrl(String url) {
        if (url == null || url.isBlank() || hasControlCharsOrBackslash(url)) {
            return false;
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("/")) {
            return isAllowedLocalPath(trimmed, LOCAL_TRACKS_PREFIX);
        }
        try {
            URI uri = URI.create(trimmed);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null
                    && uri.getRawUserInfo() == null
                    && (AUDIUS_HOST.equalsIgnoreCase(uri.getHost())
                    || uri.getHost().toLowerCase(Locale.ROOT).endsWith("." + AUDIUS_HOST));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static String sanitizeArtworkUrl(String url) {
        if (url == null || url.isBlank() || hasControlCharsOrBackslash(url)) {
            return null;
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("/")) {
            return isAllowedLocalPath(trimmed, "/") ? trimmed : null;
        }
        try {
            URI uri = URI.create(trimmed);
            if ("https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null
                    && !uri.getHost().isBlank()
                    && uri.getRawUserInfo() == null) {
                return trimmed;
            }
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        return null;
    }

    private static boolean isAllowedLocalPath(String candidate, String requiredPrefix) {
        if (candidate.startsWith("//")) {
            return false;
        }
        try {
            URI uri = URI.create(candidate);
            if (uri.getScheme() != null || uri.getAuthority() != null || uri.getHost() != null) {
                return false;
            }
            String rawPath = uri.getRawPath();
            if (rawPath == null || rawPath.startsWith("//") || !rawPath.startsWith(requiredPrefix)) {
                return false;
            }
            if (hasEncodedDotOrSeparator(rawPath) || rawPath.indexOf(';') >= 0) {
                return false;
            }
            for (String segment : rawPath.split("/", -1)) {
                if (".".equals(segment) || "..".equals(segment)) {
                    return false;
                }
            }
            String normalizedPath = uri.normalize().getRawPath();
            return normalizedPath != null
                    && !normalizedPath.startsWith("//")
                    && normalizedPath.startsWith(requiredPrefix);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean hasControlCharsOrBackslash(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (Character.isISOControl(ch) || ch == '\\') {
                return true;
            }
        }
        return false;
    }

    private static boolean hasEncodedDotOrSeparator(String rawPath) {
        String lower = rawPath.toLowerCase(Locale.ROOT);
        return lower.contains("%2e")
                || lower.contains("%2f")
                || lower.contains("%5c")
                || lower.contains("%25");
    }
}
