package org.ggp.tiltyard;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;

/**
 * Generates deterministic clean SVG identicons (zero external placekitten.com calls)
 * and validates uploaded avatar image bytes.
 */
public final class AvatarService {
    public static final int MAX_AVATAR_BYTES = 2 * 1024 * 1024; // 2 MiB

    private static final String[] PALETTE = {
        "#2563eb", "#0891b2", "#059669", "#7c3aed",
        "#d97706", "#dc2626", "#4f46e5", "#0d9488"
    };

    private AvatarService() {}

    public static Optional<String> detectImageContentType(byte[] data) {
        if (data == null || data.length < 12 || data.length > MAX_AVATAR_BYTES) {
            return Optional.empty();
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if ((data[0] & 0xFF) == 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47
            && data[4] == 0x0D && data[5] == 0x0A && data[6] == 0x1A && data[7] == 0x0A) {
            return Optional.of("image/png");
        }
        // JPEG: FF D8 FF
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
            return Optional.of("image/jpeg");
        }
        // WebP: RIFF....WEBP
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
            && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return Optional.of("image/webp");
        }
        return Optional.empty();
    }

    public static String extensionForContentType(String contentType) {
        return switch (contentType) {
            case "image/png" -> "png";
            case "image/jpeg" -> "jpg";
            case "image/webp" -> "webp";
            default -> "bin";
        };
    }

    /**
     * Generates a safe 5x5 symmetric SVG identicon derived from SHA-256 of the player name.
     */
    public static String generateIdenticonSvg(String playerName) {
        String safeName = (playerName == null || playerName.isBlank()) ? "player" : playerName.trim();
        byte[] hash = sha256(safeName);
        String fg = PALETTE[(hash[0] & 0xFF) % PALETTE.length];
        StringBuilder svg = new StringBuilder(512);
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 50 50\" width=\"150\" height=\"150\" role=\"img\" aria-label=\"Avatar\">");
        svg.append("<rect width=\"50\" height=\"50\" rx=\"8\" fill=\"#f1f5f9\"/>");
        for (int row = 0; row < 5; row++) {
            for (int col = 0; col < 3; col++) {
                int idx = 1 + (row * 3 + col);
                if ((hash[idx % hash.length] & 1) == 1) {
                    int x = 5 + col * 8;
                    int y = 5 + row * 8;
                    svg.append("<rect x=\"").append(x).append("\" y=\"").append(y)
                        .append("\" width=\"8\" height=\"8\" fill=\"").append(fg).append("\"/>");
                    int mirrorCol = 4 - col;
                    if (mirrorCol != col) {
                        int mx = 5 + mirrorCol * 8;
                        svg.append("<rect x=\"").append(mx).append("\" y=\"").append(y)
                            .append("\" width=\"8\" height=\"8\" fill=\"").append(fg).append("\"/>");
                    }
                }
            }
        }
        svg.append("</svg>");
        return svg.toString();
    }

    private static byte[] sha256(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
