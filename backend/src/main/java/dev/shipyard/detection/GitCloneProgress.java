package dev.shipyard.detection;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the progress lines of {@code git clone --progress} into one overall percentage.
 * Git reports each stage from 0 to 100% separately; they are weighted into one scale:
 *
 * <pre>
 *  0–10   remote: Compressing objects
 * 10–85   Receiving objects
 * 85–95   Resolving deltas
 * 95–100  Updating files
 * </pre>
 *
 * The result never goes backwards. Stages git skips (small repositories, local clones) are
 * simply passed over.
 */
final class GitCloneProgress {
    private static final Pattern STAGE = Pattern.compile("(Compressing objects|Receiving objects|Resolving deltas|Updating files):\\s+(\\d{1,3})%");

    private int percent = -1;

    /** Feeds one line; returns the new overall percentage, or null when it did not change. */
    Integer accept(String line) {
        if (line == null) return null;
        Matcher m = STAGE.matcher(line);
        if (!m.find()) return null;
        int p = Math.min(100, Integer.parseInt(m.group(2)));
        int overall = switch (m.group(1)) {
            case "Compressing objects" -> p / 10;
            case "Receiving objects" -> 10 + p * 75 / 100;
            case "Resolving deltas" -> 85 + p / 10;
            default -> 95 + p / 20;
        };
        if (overall <= percent) return null;
        percent = overall;
        return overall;
    }
}
