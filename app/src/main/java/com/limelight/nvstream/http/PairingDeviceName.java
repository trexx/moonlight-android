package com.limelight.nvstream.http;

/**
 * Derives the {@code devicename} this client sends when pairing, from the device's model name.
 *
 * <p>The name is how a host tells paired clients apart in its own UI, and every Moonlight client
 * sent the same hardcoded {@code roth} until upstream started sending {@code Build.MODEL}
 * (moonlight-android f7175201). Upstream does that through moonlight-common-c's pairing code,
 * which <em>rejects</em> a model containing a space or a query metacharacter and falls back to
 * {@code roth}. Both supported boxes have spaces in their model names - the Shield reports
 * {@code SHIELD Android TV} - so taken as-is the change would send {@code roth} on every device this
 * fork runs on. This replaces the offending characters instead, so the Shield pairs as
 * {@code SHIELD_Android_TV}.
 *
 * <p>Replacing rather than percent-encoding is deliberate. The value goes into the query string
 * raw, ahead of the arguments that matter ({@code updateState}, {@code phrase}, the salt and
 * certificate), so whatever survives has to parse identically on every host whether or not its
 * query parser decodes. The safe set is upstream's - printable ASCII without {@code & = ? #} -
 * narrowed further by {@code %} and {@code +}, which upstream lets through although a decoding
 * parser would turn them into an escape and a space.
 *
 * <p>Pure Java, no Android types, so it is covered by a JVM test. The caller reads
 * {@code Build.MODEL} and does any logging.
 */
final class PairingDeviceName {

    /** What every Moonlight client sent before this, and what a model with nothing usable maps to. */
    static final String DEFAULT = "roth";

    private PairingDeviceName() {}

    /**
     * @param model the device model, normally {@code Build.MODEL}; may be null
     * @return a name safe to put into the pairing query string unencoded, never null or empty
     */
    static String from(String model) {
        if (model == null) {
            return DEFAULT;
        }

        String trimmed = model.strip();
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean hasLetterOrDigit = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (isSafe(c)) {
                sb.append(c);
                hasLetterOrDigit |= Character.isLetterOrDigit(c);
            }
            else {
                sb.append('_');
            }
        }

        // A model made only of characters outside the safe set - a non-Latin name, say - would come
        // out as a row of underscores, which identifies nothing. The shared default at least reads as
        // "a Moonlight client" in the host's list.
        return hasLetterOrDigit ? sb.toString() : DEFAULT;
    }

    private static boolean isSafe(char c) {
        if (c <= 0x20 || c >= 0x7F) {
            return false;
        }
        return switch (c) {
            case '&', '=', '?', '#', '%', '+' -> false;
            default -> true;
        };
    }
}
