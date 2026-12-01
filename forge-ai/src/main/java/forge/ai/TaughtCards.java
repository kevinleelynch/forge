package forge.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * commander-agents ai-cards: cards flagged AI:RemoveDeck:All that our fork has taught Forge's AI to play, each one
 * passing its AI exam (docs/superpowers/specs/2026-11-30-forge-ai-cards-design.md in commander-agents). Forge's AI
 * drops a flagged card from its choices; a card on this list is played on its own logic again, without changing its
 * card file (which would make friends download Forge's card files again). The list is
 * forge-ai/src/main/resources/commander-agents-taught.txt, one card name a line. Kept in a file of its own so
 * Forge's releases have little of ours to meet.
 */
public final class TaughtCards {
    private static final String LIST = "/commander-agents-taught.txt";
    private static final Set<String> TAUGHT = load();
    private static final Set<String> LIFTED = ConcurrentHashMap.newKeySet();

    private TaughtCards() {
    }

    /** True for a card on the list, or one an exam lifted for now. */
    public static boolean taught(final String name) {
        return name != null && (TAUGHT.contains(name) || LIFTED.contains(name));
    }

    /** The cards on the list. */
    public static Set<String> names() {
        return TAUGHT;
    }

    /** For an AI exam: the AI treats the card as taught until the handle is closed. */
    public static AutoCloseable lift(final String name) {
        final boolean added = LIFTED.add(name);
        return () -> {
            if (added) {
                LIFTED.remove(name);
            }
        };
    }

    private static Set<String> load() {
        final Set<String> out = new LinkedHashSet<>();
        try (InputStream in = TaughtCards.class.getResourceAsStream(LIST)) {
            if (in == null) {
                return Collections.unmodifiableSet(out);
            }
            final BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                line = line.strip();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    out.add(line);
                }
            }
        } catch (IOException e) {
            // an unreadable list teaches nothing: every flagged card stays dropped, as in Forge
        }
        return Collections.unmodifiableSet(out);
    }
}
