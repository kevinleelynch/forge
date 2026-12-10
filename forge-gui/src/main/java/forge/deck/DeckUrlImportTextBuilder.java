package forge.deck;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Builds the import text for a loaded deck: the Commander section first, then each other section once. */
final class DeckUrlImportTextBuilder {
    private static final Pattern RECOGNIZED_COLLECTOR_NUMBER = Pattern.compile(DeckRecognizer.REX_COLL_NUMBER);

    private final Map<DeckSection, StringBuilder> sections = new LinkedHashMap<>();

    void add(final DeckSection section, final int quantity, final String cardName,
            final String setCode, final String collectorNumber) {
        final StringBuilder text = sections.computeIfAbsent(section, s -> new StringBuilder());
        text.append(quantity).append(' ').append(cardName);
        if (setCode != null) {
            text.append(" [").append(setCode.toUpperCase(Locale.ROOT)).append(']');
            if (collectorNumber != null && RECOGNIZED_COLLECTOR_NUMBER.matcher(collectorNumber).matches()) {
                text.append(' ').append(collectorNumber);
            }
        }
        text.append('\n');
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
