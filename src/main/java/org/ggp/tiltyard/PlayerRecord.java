package org.ggp.tiltyard;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Immutable representation of a legacy Datastore {@code Player} entity.
 */
public record PlayerRecord(
    String name,
    String url,
    boolean enabled,
    boolean pingable,
    boolean registeredForTourney,
    String gdlVersion,
    String visibleEmail,
    String visibleWebsite,
    String exponentUrl,
    String exponentVizUrl,
    String countryCode,
    String infoStatus,
    String infoError,
    String infoFull,
    int strikes,
    int pingStrikes,
    String imageLargeUrl,
    String imageThumbUrl,
    String avatarObjectKey,
    Set<String> ownerEmails,
    Set<String> ownerLocalIds,
    long lastActiveAt
) {
    public static final long RECENT_ACTIVITY_WINDOW_MS = 7L * 24L * 60L * 60L * 1000L;
    public static final int STRIKES_BEFORE_DISABLING = 3;
    public static final int PING_STRIKES_BEFORE_DISABLING = 10;

    public PlayerRecord(
        String name,
        String url,
        boolean enabled,
        boolean pingable,
        boolean registeredForTourney,
        String gdlVersion,
        String visibleEmail,
        String visibleWebsite,
        String exponentUrl,
        String exponentVizUrl,
        String countryCode,
        String infoStatus,
        String infoError,
        String infoFull,
        int strikes,
        int pingStrikes,
        String imageLargeUrl,
        String imageThumbUrl,
        String avatarObjectKey,
        Set<String> ownerEmails,
        Set<String> ownerLocalIds
    ) {
        this(
            name, url, enabled, pingable, registeredForTourney, gdlVersion,
            visibleEmail, visibleWebsite, exponentUrl, exponentVizUrl, countryCode,
            infoStatus, infoError, infoFull, strikes, pingStrikes,
            imageLargeUrl, imageThumbUrl, avatarObjectKey, ownerEmails, ownerLocalIds,
            0L
        );
    }

    public boolean isCurrentlyActive() {
        if (!enabled) {
            return false;
        }
        if (!pingable) {
            return true;
        }
        String s = infoStatus == null ? "" : infoStatus.trim().toLowerCase(Locale.ROOT);
        return "available".equals(s) || "busy".equals(s);
    }

    public boolean isAvailableForMatch() {
        if (!enabled || url == null || url.isBlank()) {
            return false;
        }
        if (!pingable) {
            return true;
        }
        return "available".equalsIgnoreCase(infoStatus == null ? "" : infoStatus.trim());
    }

    public String activityState(long nowMs) {
        if (isCurrentlyActive()) {
            return "active";
        }
        if (lastActiveAt > 0L && (nowMs - lastActiveAt) <= RECENT_ACTIVITY_WINDOW_MS) {
            return "recent";
        }
        return "inactive";
    }

    public PlayerRecord withPingResult(
        String nextStatus,
        String nextError,
        String nextFull,
        int nextPingStrikes,
        boolean nextEnabled,
        long nextLastActiveAt
    ) {
        return new PlayerRecord(
            name, url, nextEnabled, pingable, registeredForTourney, gdlVersion,
            visibleEmail, visibleWebsite, exponentUrl, exponentVizUrl, countryCode,
            nextStatus, nextError, nextFull, strikes, nextPingStrikes,
            imageLargeUrl, imageThumbUrl, avatarObjectKey, ownerEmails, ownerLocalIds,
            nextLastActiveAt
        );
    }

    public PlayerRecord withMatchStrikeResult(
        int nextStrikes,
        int nextPingStrikes,
        boolean nextEnabled,
        long nextLastActiveAt
    ) {
        return new PlayerRecord(
            name, url, nextEnabled, pingable, registeredForTourney, gdlVersion,
            visibleEmail, visibleWebsite, exponentUrl, exponentVizUrl, countryCode,
            nextEnabled ? infoStatus : "", infoError, infoFull, nextStrikes, nextPingStrikes,
            imageLargeUrl, imageThumbUrl, avatarObjectKey, ownerEmails, ownerLocalIds,
            nextLastActiveAt
        );
    }

    public boolean isPersonallyOwnedBy(String uid, String email, boolean emailVerified) {
        if (uid != null && !uid.isBlank() && ownerLocalIds.contains(uid)) {
            return true;
        }
        if (emailVerified && email != null && !email.isBlank()) {
            String normalized = email.trim().toLowerCase(Locale.ROOT);
            for (String ownerEmail : ownerEmails) {
                if (ownerEmail != null && ownerEmail.trim().toLowerCase(Locale.ROOT).equals(normalized)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean isOwnedBy(String uid, String email, boolean emailVerified, boolean admin) {
        return admin || isPersonallyOwnedBy(uid, email, emailVerified);
    }

    private static String normalizeImageUrl(String url) {
        String trimmed = url.trim();
        if (trimmed.regionMatches(true, 0, "http://", 0, 7)) {
            return "https://" + trimmed.substring(7);
        }
        return trimmed;
    }

    public String effectiveLargeImageUrl() {
        if (imageLargeUrl != null && !imageLargeUrl.isBlank()) {
            return normalizeImageUrl(imageLargeUrl);
        }
        return "/api/players/" + name + "/avatar.svg";
    }

    public String effectiveThumbImageUrl() {
        if (imageThumbUrl != null && !imageThumbUrl.isBlank()) {
            return normalizeImageUrl(imageThumbUrl);
        }
        return "/api/players/" + name + "/avatar.svg";
    }

    public List<String> safeOwnerEmailList() {
        return List.copyOf(ownerEmails);
    }
}
