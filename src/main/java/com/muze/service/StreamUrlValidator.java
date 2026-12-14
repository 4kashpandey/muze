package com.muze.service;

import java.net.URI;

/**
 * Validates audio stream and artwork URLs to prevent mixed-content downgrade (http://)
 * and arbitrary third-party audio/phishing URL injection.
 */
public final class StreamUrlValidator {

    private static final String AUDIUS_HOST = "api.audius.co";

    private StreamUrlValidator() {}

    public static String requireAllowedStreamUrl(String url) {
        String trimmed = (url != null) ? url.trim() : "";
        if (!isAllowedStreamUrl(trimmed)) {
            throw new IllegalArgumentException("Stream URL must use HTTPS on api.audius.co or a local /api/v1/tracks/ path");
        }
        return trimmed;
    }

    public static boolean isAllowedStreamUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("/api/v1/tracks/")) {
            return !trimmed.contains("..");
        }
        try {
            URI uri = URI.create(trimmed);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null
                    && (AUDIUS_HOST.equalsIgnoreCase(uri.getHost()) || uri.getHost().toLowerCase().endsWith("." + AUDIUS_HOST));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static String sanitizeArtworkUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("/")) {
            return trimmed;
        }
        try {
            URI uri = URI.create(trimmed);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null) {
                return trimmed;
            }
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        return null;
    }
}
