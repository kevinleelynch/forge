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
        final int unnamed = addCards(builder, root) + countCustomCards(root);
        // Cards Forge cannot name are not dropped silently: a note line the import window shows in its card list
        final String note = unnamed == 0 ? ""
                : "// " + (unnamed == 1 ? localizer.getMessage("lblDeckUrlCardWithoutName")
                        : localizer.getMessage("lblDeckUrlCardsWithoutName", unnamed)) + "\n";

        return new RemoteDeck(
                DeckUrlLoader.getDeckName(root, deckId, normalizedUrl,
                        localizer.getMessage("lblDeckUrlDefaultDeckName", PROVIDER_NAME), savedDecks),
                getDeckFormat(root.get("deckFormat")),
                normalizedUrl,
                note + builder,
                PROVIDER_NAME);
    }

    /** The site's own custom cards in the deck: Forge has none of them. */
    private static int countCustomCards(final Map<?, ?> root) {
        if (!(root.get("customCards") instanceof List<?> customCards)) {
            return 0;
        }
        final Set<String> excludedCategories = getExcludedCategories(root);
        int count = 0;
        for (final Object cardValue : customCards) {
            if (cardValue instanceof Map<?, ?> cardEntry && cardEntry.get("deletedAt") == null
                    && !isExcludedCard(cardEntry, excludedCategories)) {
                count += Math.max(0, DeckUrlLoader.getInt(cardEntry.get("quantity"), 1));
            }
        }
        return count;
    }

    static String getDeckId(final String deckUrl) throws IOException {
        final Matcher matcher = DECK_URL.matcher(deckUrl);
        if (matcher.find()) {
            return matcher.group(1);
        }
        throw new IOException(localizer.getMessage("lblCouldNotFindDeckUrlId", PROVIDER_NAME));
    }

    /** Adds the deck's cards; gives back how many it left out for having no name Forge can read. */
    private static int addCards(final DeckUrlImportTextBuilder builder, final Map<?, ?> root) throws IOException {
        if (!(root.get("cards") instanceof List<?> cards)) {
            throw new IOException(localizer.getMessage("lblDeckUrlNotADeck", PROVIDER_NAME));
        }

        final Set<String> excludedCategories = getExcludedCategories(root);
        final Set<String> premierCategories = getPremierCategories(root);
        int unnamed = 0;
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
                unnamed += quantity;
                continue;
            }

            builder.add(getSection(cardEntry, premierCategories), quantity, cardName,
                    DeckUrlLoader.getNestedString(cardEntry, "card", "edition", "editioncode"),
                    DeckUrlLoader.getNestedString(cardEntry, "card", "collectorNumber"));
        }
        return unnamed;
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
        // As on the site, the first category places the card
        final String firstCategory = getFirstCategory(cardEntry);
        if (firstCategory == null) {
            return DeckSection.Main;
        }
        if (premierCategories.contains(firstCategory) || "Commander".equalsIgnoreCase(firstCategory)) {
            return DeckSection.Commander;
        }
        if ("Sideboard".equalsIgnoreCase(firstCategory)) {
            return DeckSection.Sideboard;
        }
        return DeckSection.Main;
    }

    private static String getCardName(final Map<?, ?> cardEntry) {
        // The oracle name first: it is the card's own name, which Forge always has. displayName is the name printed on
        // an alternate printing (Godzilla, Doom Inevitable for Yidaro), which Forge knows only for some printings.
        String cardName = DeckUrlLoader.getNestedString(cardEntry, "card", "oracleCard", "name");
        if (cardName == null) {
            cardName = DeckUrlLoader.getNestedString(cardEntry, "card", "displayName");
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
