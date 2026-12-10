package forge.deck;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Builds the import text for a loaded deck: the Commander section first, then each other section once. */
final class DeckUrlImportTextBuilder {
    private static final Pattern RECOGNIZED_COLLECTOR_NUMBER = Pattern.compile(DeckRecognizer.REX_COLL_NUMBER);

    // Look alike characters (by code, so none is hidden in the source) and the plain ones Forge's card names use
    private static final int[] COLONS = {0xA789, 0xFF1A};
    private static final int[] APOSTROPHES = {0x2018, 0x2019, 0x201B, 0x02BC, 0x2032, 0xFF07};
    private static final int[] QUOTES = {0x201C, 0x201D, 0x201F, 0x2033, 0xFF02};
    private static final int[] DASHES = {0x2010, 0x2011, 0x2012, 0x2013, 0x2014, 0x2015, 0x2212};
    private static final int[] SPACES = {0x00A0, 0x2007, 0x2009, 0x200A, 0x202F};
    private static final int ELLIPSIS = 0x2026;

    private final Map<DeckSection, StringBuilder> sections = new LinkedHashMap<>();

    void add(final DeckSection section, final int quantity, final String cardName,
            final String setCode, final String collectorNumber) {
        final StringBuilder text = sections.computeIfAbsent(section, s -> new StringBuilder());
        text.append(quantity).append(' ').append(toForgeSpelling(cardName));
        if (setCode != null) {
            text.append(" [").append(setCode.toUpperCase(Locale.ROOT)).append(']');
            if (collectorNumber != null && RECOGNIZED_COLLECTOR_NUMBER.matcher(collectorNumber).matches()) {
                text.append(' ').append(collectorNumber);
            }
        }
        text.append('\n');
    }

    /**
     * A card name with the look alike characters the sites use put back to the plain ones Forge's card names use
     * (Forge's names have no other punctuation outside plain ASCII): the sites write Ratonhnhake:ton's colon as
     * U+A789, and some names come with curly quotes, long dashes or non breaking spaces.
     */
    static String toForgeSpelling(final String cardName) {
        final StringBuilder out = new StringBuilder(cardName.length());
        for (int i = 0; i < cardName.length(); i++) {
            final char c = cardName.charAt(i);
            if (isOneOf(c, COLONS)) {
                out.append(':');
            } else if (isOneOf(c, APOSTROPHES)) {
                out.append('\'');
            } else if (isOneOf(c, QUOTES)) {
                out.append('"');
            } else if (isOneOf(c, DASHES)) {
                out.append('-');
            } else if (isOneOf(c, SPACES)) {
                out.append(' ');
            } else if (c == ELLIPSIS) {
                out.append("...");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isOneOf(final char c, final int[] codes) {
        for (final int code : codes) {
            if (c == code) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        final StringBuilder out = new StringBuilder();
        appendSection(out, DeckSection.Commander);
        for (final DeckSection section : sections.keySet()) {
            if (section != DeckSection.Commander) {
                appendSection(out, section);
            }
        }
        return out.toString();
    }

    private void appendSection(final StringBuilder out, final DeckSection section) {
        final StringBuilder cards = sections.get(section);
        if (cards != null) {
            out.append(section.name()).append('\n').append(cards);
        }
    }
}
