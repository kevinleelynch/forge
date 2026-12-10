package forge.deck;

import forge.util.Localizer;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ArchidektDeckUrlProvider implements DeckUrlProvider {
    private static final Pattern DECK_URL = Pattern.compile("(?i)(?:^|/)decks/(\\d+)(?:[/?#]|$)");
    private static final String API_BASE = "https://archidekt.com/api/decks/";
    private static final String PROVIDER_NAME = "Archidekt";
    private static final Localizer localizer = Localizer.getInstance();

    @Override
    public RemoteDeck load(final String normalizedUrl, final Iterable<Deck> savedDecks) throws IOException {
        final String deckId = getDeckId(normalizedUrl);
        return fromJson(normalizedUrl, DeckUrlLoader.readUrl(API_BASE + deckId + "/", PROVIDER_NAME), savedDecks);
    }

    /** Reads the site's answer for a deck, without the network. */
    static RemoteDeck fromJson(final String normalizedUrl, final String json, final Iterable<Deck> savedDecks) throws IOException {
        final String deckId = getDeckId(normalizedUrl);
        final Map<?, ?> root = DeckUrlLoader.parseJsonObject(json, PROVIDER_NAME);

        final DeckUrlImportTextBuilder builder = new DeckUrlImportTextBuilder();
        addCards(builder, root);

        return new RemoteDeck(
                DeckUrlLoader.getDeckName(root, deckId, normalizedUrl,
                        localizer.getMessage("lblDeckUrlDefaultDeckName", PROVIDER_NAME), savedDecks),
                getDeckFormat(root.get("deckFormat")),
                normalizedUrl,
                builder.toString(),
                PROVIDER_NAME);
    }

    static String getDeckId(final String deckUrl) throws IOException {
        final Matcher matcher = DECK_URL.matcher(deckUrl);
        if (matcher.find()) {
            return matcher.group(1);
        }
        throw new IOException(localizer.getMessage("lblCouldNotFindDeckUrlId", PROVIDER_NAME));
    }

    private static void addCards(final DeckUrlImportTextBuilder builder, final Map<?, ?> root) throws IOException {
        if (!(root.get("cards") instanceof List<?> cards)) {
            throw new IOException(localizer.getMessage("lblDeckUrlUnexpectedResponse", PROVIDER_NAME));
        }

        final Set<String> excludedCategories = getExcludedCategories(root);
        final Set<String> premierCategories = getPremierCategories(root);
        for (final Object cardValue : cards) {
            if (!(cardValue instanceof Map<?, ?> cardEntry) || cardEntry.get("deletedAt") != null) {
                continue;
            }

            final int quantity = DeckUrlLoader.getInt(cardEntry.get("quantity"), 1);
            if (quantity <= 0 || isExcludedCard(cardEntry, excludedCategories)) {
                continue;
            }

            final String cardName = getCardName(cardEntry);
            if (cardName == null) {
                continue;
            }

            builder.add(getSection(cardEntry, premierCategories), quantity, cardName,
                    DeckUrlLoader.getNestedString(cardEntry, "card", "edition", "editioncode"),
                    DeckUrlLoader.getNestedString(cardEntry, "card", "collectorNumber"));
        }
    }

    private static Set<String> getExcludedCategories(final Map<?, ?> root) {
        final Set<String> excludedCategories = new HashSet<>();
        if (!(root.get("categories") instanceof List<?> categories)) {
            return excludedCategories;
        }
        for (final Object categoryValue : categories) {
            if (categoryValue instanceof Map<?, ?> category && Boolean.FALSE.equals(category.get("includedInDeck"))) {
                final String name = DeckUrlLoader.getString(category.get("name"), null);
                if (name != null && !"Sideboard".equalsIgnoreCase(name)) {
                    excludedCategories.add(name);
                }
            }
        }
        return excludedCategories;
    }

    /** The categories Archidekt shows as the deck's commander: flagged isPremier, whatever their name. */
    private static Set<String> getPremierCategories(final Map<?, ?> root) {
        final Set<String> premierCategories = new HashSet<>();
        if (!(root.get("categories") instanceof List<?> categories)) {
            return premierCategories;
        }
        for (final Object categoryValue : categories) {
            if (categoryValue instanceof Map<?, ?> category && Boolean.TRUE.equals(category.get("isPremier"))) {
                final String name = DeckUrlLoader.getString(category.get("name"), null);
                if (name != null) {
                    premierCategories.add(name);
                }
            }
        }
        return premierCategories;
    }

    /** Archidekt places a card by its first category: a later category not in the deck does not take it out. */
    private static String getFirstCategory(final Map<?, ?> cardEntry) {
        if (cardEntry.get("categories") instanceof List<?> categories && !categories.isEmpty()
                && categories.get(0) instanceof String category) {
            return category;
        }
        return null;
    }

    private static boolean isExcludedCard(final Map<?, ?> cardEntry, final Set<String> excludedCategories) {
        final String firstCategory = getFirstCategory(cardEntry);
        return firstCategory != null && excludedCategories.contains(firstCategory);
    }

    private static DeckSection getSection(final Map<?, ?> cardEntry, final Set<String> premierCategories) {
        if (Boolean.TRUE.equals(cardEntry.get("companion"))) {
            return DeckSection.Sideboard;
        }
        final String firstCategory = getFirstCategory(cardEntry);
        if (firstCategory != null && premierCategories.contains(firstCategory)) {
            return DeckSection.Commander;
        }
        if (cardEntry.get("categories") instanceof List<?> categories) {
            for (final Object categoryValue : categories) {
                if (!(categoryValue instanceof String category)) {
                    continue;
                }
                if ("Commander".equalsIgnoreCase(category)) {
                    return DeckSection.Commander;
                }
                if ("Sideboard".equalsIgnoreCase(category)) {
                    return DeckSection.Sideboard;
                }
            }
        }
        return DeckSection.Main;
    }

    private static String getCardName(final Map<?, ?> cardEntry) {
        String cardName = DeckUrlLoader.getNestedString(cardEntry, "card", "displayName");
        if (cardName == null) {
            cardName = DeckUrlLoader.getNestedString(cardEntry, "card", "oracleCard", "name");
        }
        return cardName;
    }

    private static DeckFormat getDeckFormat(final Object formatValue) {
        if (!(formatValue instanceof Number number)) {
            return DeckFormat.Constructed;
        }
        return switch (number.intValue()) {
            case 3, 11, 12 -> DeckFormat.Commander;
            case 6 -> DeckFormat.Pauper;
            // 13 is the old 60-card Brawl, 20 Historic Brawl and 26 Arena's Competitive Brawl
            case 13, 20, 26 -> DeckFormat.Brawl;
            default -> DeckFormat.Constructed;
        };
    }
}
