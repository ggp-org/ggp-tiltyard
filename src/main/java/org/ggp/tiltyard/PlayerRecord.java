package org.ggp.tiltyard;

import java.util.List;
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
    Set<String> ownerLocalIds
) {
    public boolean isOwnedBy(String uid, String email, boolean emailVerified, boolean admin) {
        if (admin) {
            return true;
        }
        if (uid != null && !uid.isBlank() && ownerLocalIds.contains(uid)) {
            return true;
        }
        if (emailVerified && email != null && !email.isBlank()) {
            String normalized = email.trim().toLowerCase();
            for (String ownerEmail : ownerEmails) {
                if (ownerEmail != null && ownerEmail.trim().toLowerCase().equals(normalized)) {
                    return true;
                }
            }
        }
        return false;
    }

    public String effectiveLargeImageUrl() {
        if (imageLargeUrl != null && !imageLargeUrl.isBlank()) {
            return imageLargeUrl;
        }
        return "/api/players/" + name + "/avatar.svg";
    }

    public String effectiveThumbImageUrl() {
        if (imageThumbUrl != null && !imageThumbUrl.isBlank()) {
            return imageThumbUrl;
        }
        return "/api/players/" + name + "/avatar.svg";
    }

    public List<String> safeOwnerEmailList() {
        return List.copyOf(ownerEmails);
    }
}
