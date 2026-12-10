package forge.deck;

import forge.deck.DeckRecognizer.Token;
import forge.deck.DeckRecognizer.TokenType;
import forge.deck.io.DeckStorage;
import forge.game.GameType;
import forge.localinstance.properties.ForgeConstants;
import forge.util.Localizer;
import forge.util.storage.StorageImmediatelySerialized;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.Callable;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

public final class DeckUrlLoader {
    private static final Pattern PRINTING_HINT = Pattern.compile(
            // the card, its set code, then any collector number ("2J-b" and "118" followed by a dagger and "s" too)
            "^(\\s*\\d+\\s+.+?)\\s+\\[[A-Z0-9_]{2,7}\\](?:\\s+\\S+)?\\s*$");
    // Every character outside the set DeckRecognizer.REX_DECK_NAME reads in a deck name
    private static final Pattern UNREAD_NAME_CHARACTERS = Pattern.compile("[^a-zA-Z0-9',/\\-\\s)\\](\\[#]");
    // Names Windows keeps for devices, which no file may have, in any letter case
    private static final Pattern WINDOWS_DEVICE_NAME = Pattern.compile("(?i)CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]");
    // The longest deck name taken from a site; a longer one is cut at a word
    private static final int NAME_LIMIT = 80;
    private static final String URL_DECK_DIR_NAME = "URL";
    private static final String SUPPORTED_PROVIDERS = "Moxfield, Archidekt, TappedOut, MTGGoldfish";
    private static final Localizer localizer = Localizer.getInstance();

    public static DeckProxy load(final String deckUrl) throws IOException {
        final String normalizedUrl = normalizeUrl(deckUrl);
        final DeckUrlProvider provider = getProvider(normalizedUrl);
        final StorageImmediatelySerialized<Deck> storage = getStorage();
        final DeckUrlProvider.RemoteDeck remoteDeck = provider.load(normalizedUrl, storage);
        final Deck deck = importDeck(remoteDeck);

        storage.add(deck);
        return new DeckProxy(deck, localizer.getMessage("lblUrlDeck"), GameType.Constructed, storage);
    }

    public static String loadImportText(final String deckUrl) throws IOException {
        return loadImportText(deckUrl, List.of());
    }

    /**
     * The text for the import window's card list.
     * @param savedDeckNames the names of the decks already saved where the window's deck will be saved
     */
    public static String loadImportText(final String deckUrl, final Collection<String> savedDeckNames) throws IOException {
        final String normalizedUrl = normalizeUrl(deckUrl);
        final DeckUrlProvider provider = getProvider(normalizedUrl);
        return toDialogText(provider.load(normalizedUrl, List.of()), savedDeckNames);
    }

    /**
     * What the import window gets from loading an address: the card list's text, or the words of what went wrong.
     * Exactly one of the two is set, so the window never puts an empty text in its card list.
     */
    public record DialogLoad(String text, String error) {
    }

    /** Loads an address for the import window; never throws, so the window can always give its controls back. */
    public static DialogLoad loadForDialog(final String deckUrl, final Collection<String> savedDeckNames) {
        return loadForDialog(() -> loadImportText(deckUrl, savedDeckNames), siteName(deckUrl));
    }

    static DialogLoad loadForDialog(final Callable<String> load) {
        return loadForDialog(load, null);
    }

    /** @param siteName the site's name for words with no other words of their own, or null when it is not known */
    static DialogLoad loadForDialog(final Callable<String> load, final String siteName) {
        final String couldNotRead = siteName == null ? localizer.getMessage("lblDeckUrlCouldNotRead")
                : localizer.getMessage("lblDeckUrlCouldNotReach", siteName);
        try {
            final String text = load.call();
            return text == null ? new DialogLoad(null, couldNotRead) : new DialogLoad(text, null);
        } catch (final IOException ex) {
            // An exception with no words of its own (an EOFException) gets these
            final String words = ex.getMessage();
            return new DialogLoad(null, words == null || words.isBlank() ? couldNotRead : words);
        } catch (final Exception ex) {
            // Anything else (an answer of an unexpected shape, a bug): plain words, and the window's controls come back
            ex.printStackTrace();
            return new DialogLoad(null, localizer.getMessage("lblDeckUrlCouldNotRead"));
        }
    }

    /** The name of the site an address belongs to, for the words, or null for another site or no address. */
    static String siteName(final String deckUrl) {
        try {
            final String host = getHost(normalizeUrl(deckUrl));
            if (host.endsWith("moxfield.com")) {
                return "Moxfield";
            }
            if (host.endsWith("archidekt.com")) {
                return "Archidekt";
            }
            if (host.endsWith("tappedout.net")) {
                return "TappedOut";
            }
            if (host.endsWith("mtggoldfish.com")) {
                return "MTGGoldfish";
            }
        } catch (final IOException ignored) {
            // no host: no site name
        }
        return null;
    }

    /** The text the import window's card list gets for a loaded deck: a name line first, then the cards. */
    static String toDialogText(final DeckUrlProvider.RemoteDeck remoteDeck) {
        return toDialogText(remoteDeck, List.of());
    }

    static String toDialogText(final DeckUrlProvider.RemoteDeck remoteDeck, final Collection<String> savedDeckNames) {
        // Windows file names ignore letter case: "blue farm" and "Blue Farm" are the same file
        final Predicate<String> deckNameTaken = name -> savedDeckNames.stream().anyMatch(name::equalsIgnoreCase);
        final String nameLine = toNameLine(remoteDeck.name(), deckNameTaken);
        // A printing Forge lacks falls back to the card by name, as the deck chooser's path (load) does
        final DeckRecognizer recognizer = new DeckRecognizer();
        recognizer.forceImportBannedAndRestrictedCards();
        final StringBuilder cards = new StringBuilder();
        for (final String line : getRecognizableImportLines(recognizer, remoteDeck.importText())) {
            cards.append(line).append('\n');
        }
        return nameLine == null ? cards.toString() : nameLine + "\n" + cards;
    }

    private static String toNameLine(final String deckName, final Predicate<String> deckNameTaken) {
        final String name = toImportableName(deckName);
        if (name == null) {
            return null;
        }
        // A name can read as something else: "Name: Commander" is a section, "Name: Creatures" a card type, and
        // "Name: Blink/Flicker" the card Flicker (a single slash reads as a split card's "//"). Slashes go first,
        // then " Deck" is added.
        final String noSlash = name.replace('/', ' ').replaceAll("\\s+", " ").trim();
        final DeckRecognizer recognizer = new DeckRecognizer();
        for (final String readable : new LinkedHashSet<>(List.of(name, noSlash, name + " Deck", noSlash + " Deck"))) {
            if (!readsAsName(recognizer, readable) || WINDOWS_DEVICE_NAME.matcher(readable).matches()) {
                continue;
            }
            // Saving under a saved deck's name would replace it without a question (the editor asks only when the
            // name was changed), so a taken name gets an ending: "Blue Farm (2)"
            String free = readable;
            for (int n = 2; n < 1000 && (deckNameTaken.test(free) || !readsAsName(recognizer, free)); n++) {
                free = readable + " (" + n + ")";
            }
            return "Name: " + free;
        }
        return null;
    }

    /** Whether the line "Name: " + name reads, as the import window reads it, as that whole name and nothing else. */
    private static boolean readsAsName(final DeckRecognizer recognizer, final String name) {
        if (name.isEmpty()) {
            return false;
        }
        final Token token = recognizer.recognizeLine("Name: " + name, null);
        return token != null && token.getType() == TokenType.DECK_NAME && name.equals(token.getText());
    }

    /**
     * The deck's name in the characters the importer's name line reads (DeckRecognizer.REX_DECK_NAME stops at the
     * first other one): accents dropped, "&" as "and", anything else unread as a space. Characters a file name cannot
     * hold are left to the deck's own file name rule (DeckBase.getBestFileName). Null when nothing is left.
     */
    static String toImportableName(final String name) {
        if (name == null) {
            return null;
        }
        // The curly apostrophe (U+2019, written by code) as a plain one; the importer reads only the plain one
        String plain = Normalizer.normalize(name.replace((char) 0x2019, '\''), Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        plain = plain.replace("&", " and ");
        plain = UNREAD_NAME_CHARACTERS.matcher(plain).replaceAll(" ");
        plain = plain.replaceAll("\\s+", " ").trim();
        if (plain.length() > NAME_LIMIT) {
            // Cut at the last word that fits, or at the limit when one word is longer
            final int lastSpace = plain.lastIndexOf(' ', NAME_LIMIT);
            plain = plain.substring(0, lastSpace > 0 ? lastSpace : NAME_LIMIT).trim();
        }
        return plain.isEmpty() ? null : plain;
    }

    public static List<DeckProxy> getUrlDecks() {
        final List<DeckProxy> decks = new ArrayList<>();
        final StorageImmediatelySerialized<Deck> storage = getStorage();
        for (final Deck deck : storage) {
            decks.add(new DeckProxy(deck, localizer.getMessage("lblUrlDeck"), GameType.Constructed, storage));
        }
        return decks;
    }

    private static DeckUrlProvider getProvider(final String normalizedUrl) throws IOException {
        final String host = getHost(normalizedUrl);
        if (host.endsWith("moxfield.com")) {
            return new MoxfieldDeckUrlProvider();
        }
        if (host.endsWith("archidekt.com")) {
            return new ArchidektDeckUrlProvider();
        }
        if (host.endsWith("tappedout.net")) {
            return new TappedOutDeckUrlProvider();
        }
        if (host.endsWith("mtggoldfish.com")) {
            return new MtgGoldfishDeckUrlProvider();
        }
        throw new IOException(localizer.getMessage("lblOnlySupportedDeckUrls", SUPPORTED_PROVIDERS));
    }

    private static Deck importDeck(final DeckUrlProvider.RemoteDeck remoteDeck) throws IOException {
        final DeckRecognizer recognizer = new DeckRecognizer();
        recognizer.forceImportBannedAndRestrictedCards();
        final List<Token> tokens = recognizer.parseCardList(getRecognizableImportLines(recognizer, remoteDeck.importText()));
        final Deck deck = new Deck(remoteDeck.name());
        for (final Token token : tokens) {
            final TokenType type = token.getType();
            if (type == TokenType.UNKNOWN_CARD || type == TokenType.UNSUPPORTED_CARD) {
                throw new IOException(localizer.getMessage("lblDeckUrlCardNotFound", remoteDeck.providerName(), token.getText()));
            }
            if (!token.isTokenForDeck() || type == TokenType.DECK_NAME) {
                continue;
            }
            deck.getOrCreate(token.getTokenSection()).add(token.getCard(), token.getQuantity());
        }

        deck.setDeckFormat(remoteDeck.format());
        deck.setSourceUrl(remoteDeck.sourceUrl());
        requirePlayableCards(deck, remoteDeck.providerName());
        return deck;
    }

    private static String[] getRecognizableImportLines(final DeckRecognizer recognizer, final String importText) {
        final String[] lines = importText.split("\n");
        DeckSection section = null;
        for (int i = 0; i < lines.length; i++) {
            final Token token = recognizer.recognizeLine(lines[i], section);
            if (token == null) {
                continue;
            }
            if (token.getType() == TokenType.DECK_SECTION_NAME) {
                section = DeckSection.valueOf(token.getText());
                continue;
            }
            if (token.getType() == TokenType.UNKNOWN_CARD) {
                final String fallbackLine = PRINTING_HINT.matcher(lines[i]).replaceFirst("$1");
                if (!fallbackLine.equals(lines[i]) && isCardToken(recognizer.recognizeLine(fallbackLine, section))) {
                    lines[i] = fallbackLine;
                }
            }
        }
        return lines;
    }

    private static boolean isCardToken(final Token token) {
        return token != null && token.isCardToken();
    }

    private static void requirePlayableCards(final Deck deck, final String providerName) throws IOException {
        if (deck.getMain().isEmpty() && !deck.has(DeckSection.Commander)) {
            throw new IOException(localizer.getMessage("lblNoPlayableCardsInDeckUrl", providerName));
        }
    }

    static String getDeckName(final Map<?, ?> root, final String deckId, final String sourceUrl, final String defaultName,
            final Iterable<Deck> savedDecks) throws IOException {
        return getDeckName(getString(root.get("name"), defaultName), deckId, sourceUrl, savedDecks);
    }

    static String getDeckName(final String requestedName, final String deckId, final String sourceUrl,
            final Iterable<Deck> savedDecks) throws IOException {
        for (final Deck deck : savedDecks) {
            if (isSameSourceDeck(sourceUrl, deck.getSourceUrl())) {
                continue;
            }
            if (requestedName.equals(deck.getName())) {
                return requestedName + " " + deckId;
            }
        }
        return requestedName;
    }

    private static boolean isSameSourceDeck(final String sourceUrl, final String savedSourceUrl) throws IOException {
        try {
            return sourceUrl.equals(savedSourceUrl) || Objects.equals(getSourceDeckKey(sourceUrl), getSourceDeckKey(savedSourceUrl));
        } catch (final IOException ignored) {
            return false;
        }
    }

    static DeckFormat getDeckFormat(final Object formatValue) {
        try {
            return DeckFormat.smartValueOf(getString(formatValue, null), DeckFormat.Constructed);
        } catch (final IllegalArgumentException ex) {
            return DeckFormat.Constructed;
        }
    }

    private static StorageImmediatelySerialized<Deck> getStorage() {
        return new StorageImmediatelySerialized<>("URL decks",
                new DeckStorage(new File(ForgeConstants.DECK_BASE_DIR + URL_DECK_DIR_NAME + ForgeConstants.PATH_SEPARATOR),
                        ForgeConstants.DECK_BASE_DIR));
    }

    private static String getSourceDeckKey(final String deckUrl) throws IOException {
        if (deckUrl == null || deckUrl.isBlank()) {
            return null;
        }
        final String normalizedUrl = normalizeUrl(deckUrl);
        final String host = getHost(normalizedUrl);
        if (host.endsWith("moxfield.com")) {
            return "moxfield:" + MoxfieldDeckUrlProvider.getDeckId(normalizedUrl);
        }
        if (host.endsWith("archidekt.com")) {
            return "archidekt:" + ArchidektDeckUrlProvider.getDeckId(normalizedUrl);
        }
        if (host.endsWith("tappedout.net")) {
            return "tappedout:" + TappedOutDeckUrlProvider.getDeckSlug(normalizedUrl);
        }
        if (host.endsWith("mtggoldfish.com")) {
            return "mtggoldfish:" + MtgGoldfishDeckUrlProvider.getDeckId(normalizedUrl);
        }
        return null;
    }

    private static String normalizeUrl(final String deckUrl) {
        final String trimmed = deckUrl == null ? "" : deckUrl.trim();
        if (trimmed.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) {
            return trimmed;
        }
        return "https://" + trimmed;
    }

    private static String getHost(final String deckUrl) throws IOException {
        try {
            final String host = new URI(deckUrl).getHost();
            if (host == null) {
                throw new IOException(localizer.getMessage("lblInvalidDeckUrl"));
            }
            return host.toLowerCase();
        } catch (final URISyntaxException ex) {
            throw new IOException(localizer.getMessage("lblInvalidDeckUrl"), ex);
        }
    }

    static String readText(final String requestUrl, final String providerName) throws IOException {
        return readUrl(requestUrl, providerName, "text/plain, text/html, */*");
    }

    static String readUrl(final String requestUrl, final String providerName) throws IOException {
        return readUrl(requestUrl, providerName, "application/json");
    }

    private static String readUrl(final String requestUrl, final String providerName, final String accept) throws IOException {
        final int status;
        final String body;
        try {
            final HttpURLConnection conn = (HttpURLConnection) new URL(requestUrl).openConnection();
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "Forge Deck URL Loader");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);

            status = conn.getResponseCode();
            try (InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                body = stream == null ? "" : readAll(stream);
            }
        } catch (final IOException ex) {
            // No answer: no internet, a name that does not resolve, a refused connection or a time out
            throw couldNotReach(providerName, ex);
        }
        if (status >= 400) {
            throw httpFailure(providerName, status, body);
        }
        return body;
    }

    /** The error for a site that gave no answer at all, in place of Java's own words ("Read timed out"). */
    static IOException couldNotReach(final String providerName, final IOException cause) {
        return new IOException(localizer.getMessage("lblDeckUrlCouldNotReach", providerName), cause);
    }

    /** The error for a site's answer with an HTTP error status. */
    static IOException httpFailure(final String providerName, final int status, final String body) {
        // A site's own answer for a deck it will not show is JSON (Archidekt, Moxfield); a check that turns
        // programs away answers with a web page or nothing
        final boolean siteAnswer = body != null && (body.trim().startsWith("{") || body.trim().startsWith("["));
        if (status == 404) {
            return new IOException(localizer.getMessage("lblDeckUrlDeckNotFound", providerName));
        }
        if (status == 401 || status == 403 && siteAnswer) {
            return new IOException(localizer.getMessage("lblDeckUrlPrivateDeck", providerName));
        }
        if (status == 403) {
            return new IOException(localizer.getMessage("lblDeckUrlRefused", providerName));
        }
        if (status == 503) {
            // The site is down for a while
            return new IOException(localizer.getMessage("lblDeckUrlCouldNotReach", providerName));
        }
        return new IOException(localizer.getMessage("lblDeckUrlHttpRequestFailed", providerName, status));
    }

    private static String readAll(final InputStream stream) throws IOException {
        final StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    /** Kept for providers written against Forge's own loader, which fetched and parsed in one call. */
    static Map<?, ?> readJsonObject(final String requestUrl, final String providerName) throws IOException {
        return parseJsonObject(readUrl(requestUrl, providerName), providerName);
    }

    static Map<?, ?> parseJsonObject(final String json, final String providerName) throws IOException {
        final Object parsed;
        try {
            parsed = new JsonParser(json).parse();
        } catch (final IOException ex) {
            // Not JSON: a captive portal's sign in page, a site's error page
            throw new IOException(localizer.getMessage("lblDeckUrlNotADeck", providerName), ex);
        }
        if (parsed instanceof Map<?, ?> root) {
            return root;
        }
        throw new IOException(localizer.getMessage("lblDeckUrlNotADeck", providerName));
    }

    static String getNestedString(final Map<?, ?> map, final String... keys) {
        Object value = map;
        for (final String key : keys) {
            if (!(value instanceof Map<?, ?> current)) {
                return null;
            }
            value = current.get(key);
        }
        return getString(value, null);
    }

    static String getString(final Object value, final String defaultValue) {
        return value instanceof String str && !str.isBlank() ? str : defaultValue;
    }

    static int getInt(final Object value, final int defaultValue) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String str) {
            try {
                return Integer.parseInt(str);
            } catch (final NumberFormatException ignored) {
            }
        }
        return defaultValue;
    }

    private static final class JsonParser {
        private final String input;
        private int pos;

        private JsonParser(final String input) {
            this.input = input;
        }

        private Object parse() throws IOException {
            final Object value = parseValue();
            skipWhitespace();
            if (pos != input.length()) {
                throw error("Unexpected trailing JSON content");
            }
            return value;
        }

        private Object parseValue() throws IOException {
            skipWhitespace();
            if (pos >= input.length()) {
                throw error("Unexpected end of JSON");
            }
            return switch (input.charAt(pos)) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() throws IOException {
            expect('{');
            final Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return map;
            }
            do {
                skipWhitespace();
                final String key = parseString();
                skipWhitespace();
                expect(':');
                map.put(key, parseValue());
                skipWhitespace();
            } while (consume(','));
            expect('}');
            return map;
        }

        private List<Object> parseArray() throws IOException {
            expect('[');
            final List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return list;
            }
            do {
                list.add(parseValue());
                skipWhitespace();
            } while (consume(','));
            expect(']');
            return list;
        }

        private String parseString() throws IOException {
            expect('"');
            final StringBuilder out = new StringBuilder();
            while (pos < input.length()) {
                final char c = input.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                if (pos >= input.length()) {
                    throw error("Unterminated escape sequence");
                }
                final char escaped = input.charAt(pos++);
                switch (escaped) {
                    case '"', '\\', '/' -> out.append(escaped);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> out.append(parseUnicodeEscape());
                    default -> throw error("Invalid escape sequence");
                }
            }
            throw error("Unterminated string");
        }

        private char parseUnicodeEscape() throws IOException {
            if (pos + 4 > input.length()) {
                throw error("Invalid unicode escape");
            }
            try {
                final char value = (char) Integer.parseInt(input.substring(pos, pos + 4), 16);
                pos += 4;
                return value;
            } catch (final NumberFormatException ex) {
                throw error("Invalid unicode escape");
            }
        }

        private Object parseNumber() throws IOException {
            final int start = pos;
            if (peek('-')) {
                pos++;
            }
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            if (peek('.')) {
                pos++;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
            }
            if (peek('e') || peek('E')) {
                pos++;
                if (peek('+') || peek('-')) {
                    pos++;
                }
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
            }
            if (start == pos) {
                throw error("Expected JSON value");
            }
            final String number = input.substring(start, pos);
            try {
                return number.contains(".") || number.contains("e") || number.contains("E")
                        ? Double.parseDouble(number)
                        : Long.parseLong(number);
            } catch (final NumberFormatException ex) {
                throw error("Invalid number");
            }
        }

        private Object parseLiteral(final String literal, final Object value) throws IOException {
            if (!input.startsWith(literal, pos)) {
                throw error("Invalid JSON literal");
            }
            pos += literal.length();
            return value;
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                pos++;
            }
        }

        private void expect(final char expected) throws IOException {
            if (!peek(expected)) {
                throw error("Expected '" + expected + "'");
            }
            pos++;
        }

        private boolean consume(final char expected) {
            if (peek(expected)) {
                pos++;
                return true;
            }
            return false;
        }

        private boolean peek(final char expected) {
            return pos < input.length() && input.charAt(pos) == expected;
        }

        private IOException error(final String message) {
            return new IOException(message + " at position " + pos + ".");
        }
    }

    private DeckUrlLoader() {
    }
}
