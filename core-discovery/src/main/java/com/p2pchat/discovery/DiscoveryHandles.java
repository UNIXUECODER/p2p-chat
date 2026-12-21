package com.p2pchat.discovery;

import com.p2pchat.model.wire.WireExtension;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Signed human-readable {@code @handle} and display-name DR-7 extensions carried inside the
 * Ed25519-signed byte region of {@link DiscoveryRecordCodec} ({@code 0x04}) with zero wire break.
 *
 * <ul>
 *   <li>{@link #EXTENSION_HANDLE} ({@code 0x0001}, non-critical): lowercase ASCII handle matching
 *       {@code ^[a-z0-9][a-z0-9_]{2,31}$} (3–32 characters, stored without leading {@code @}).
 *   <li>{@link #EXTENSION_DISPLAY_NAME} ({@code 0x0002}, non-critical): optional UTF-8 display name
 *       (up to 64 code points, no control/line-break characters) so adding a contact via
 *       {@code @handle} populates their display name directly from their signed discovery record.
 * </ul>
 */
public final class DiscoveryHandles {

    public static final int EXTENSION_HANDLE = 0x0001;
    public static final int EXTENSION_DISPLAY_NAME = 0x0002;
    public static final int MAX_DISPLAY_NAME_CODE_POINTS = 64;

    private static final Pattern HANDLE_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_]{2,31}$");

    private DiscoveryHandles() {
    }

    /**
     * Validates and normalizes {@code rawHandle} (stripping an optional leading {@code '@'},
     * trimming whitespace, and lowercasing ASCII).
     *
     * @return normalized handle without leading {@code '@'} (e.g. {@code "alice_99"})
     * @throws IllegalArgumentException if {@code rawHandle} is null or violates handle syntax
     */
    public static String normalizeHandle(String rawHandle) {
        if (rawHandle == null) {
            throw new IllegalArgumentException("handle must not be null");
        }
        String trimmed = rawHandle.trim();
        if (trimmed.startsWith("@")) {
            trimmed = trimmed.substring(1);
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!HANDLE_PATTERN.matcher(lower).matches()) {
            throw new IllegalArgumentException(
                    "Invalid handle '" + rawHandle
                            + "': must be 3-32 characters of [a-z0-9_], starting with a letter or digit");
        }
        return lower;
    }

    /** Returns the normalized handle without {@code '@'}, or {@code null} if invalid. */
    public static String normalizeOrNull(String rawHandle) {
        if (rawHandle == null || rawHandle.isBlank()) {
            return null;
        }
        try {
            return normalizeHandle(rawHandle);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Formats a normalized handle with a leading {@code '@'} (e.g. {@code "@alice"}). */
    public static String formatAtHandle(String handle) {
        return "@" + normalizeHandle(handle);
    }

    /** Builds signed DR-7 extensions for optional {@code handle} and {@code displayName}. */
    public static List<WireExtension> buildExtensions(String handle, String displayName) {
        List<WireExtension> list = new ArrayList<>(2);
        if (handle != null && !handle.isBlank()) {
            String normalized = normalizeHandle(handle);
            list.add(new WireExtension(EXTENSION_HANDLE, normalized.getBytes(StandardCharsets.UTF_8)));
        }
        if (displayName != null && !displayName.isBlank()) {
            validateDisplayName(displayName);
            list.add(new WireExtension(EXTENSION_DISPLAY_NAME, displayName.getBytes(StandardCharsets.UTF_8)));
        }
        return List.copyOf(list);
    }

    /**
     * Extracts and validates the signed normalized handle (without {@code '@'}) from
     * {@code extensions}, returning {@code null} if no handle extension is present.
     *
     * @throws DiscoveryRecordException if a handle extension is present with malformed syntax
     */
    public static String extractHandleOrNull(List<WireExtension> extensions) throws DiscoveryRecordException {
        if (extensions == null || extensions.isEmpty()) {
            return null;
        }
        String found = null;
        for (WireExtension ext : extensions) {
            if (ext.type() == EXTENSION_HANDLE) {
                if (found != null) {
                    throw new DiscoveryRecordException(
                            DiscoveryRecordException.Reason.MALFORMED,
                            "Discovery record contains duplicate EXTENSION_HANDLE entries");
                }
                String raw = new String(ext.data(), StandardCharsets.UTF_8);
                if (!HANDLE_PATTERN.matcher(raw).matches()) {
                    throw new DiscoveryRecordException(
                            DiscoveryRecordException.Reason.MALFORMED,
                            "Discovery record carries malformed handle extension: " + raw);
                }
                found = raw;
            }
        }
        return found;
    }

    /** Extracts a valid display name from {@code extensions}, or {@code null} if absent/invalid. */
    public static String extractDisplayNameOrNull(List<WireExtension> extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return null;
        }
        for (WireExtension ext : extensions) {
            if (ext.type() == EXTENSION_DISPLAY_NAME) {
                String candidate = new String(ext.data(), StandardCharsets.UTF_8).trim();
                if (!candidate.isEmpty() && isValidDisplayName(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static void validateDisplayName(String displayName) {
        if (!isValidDisplayName(displayName)) {
            throw new IllegalArgumentException("Invalid displayName for discovery extension");
        }
    }

    private static boolean isValidDisplayName(String displayName) {
        if (displayName == null || displayName.isEmpty()) {
            return false;
        }
        if (displayName.codePointCount(0, displayName.length()) > MAX_DISPLAY_NAME_CODE_POINTS) {
            return false;
        }
        return displayName.codePoints().noneMatch(cp -> {
            int type = Character.getType(cp);
            return type == Character.CONTROL
                    || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR;
        });
    }
}
