package forge.game.combat;

import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.staticability.StaticAbilityMode;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * commander-agents attack-reasons: names the card whose rule is in the way of an attack, instead of refusing it with no
 * reason (Kevin, 2026-11-30: Kardur, Doomscourge's effect stopped his attack and Forge said only "Attack declaration
 * invalid"; a creature that cannot attack a player was dropped without a word). Kept in a file of its own so Forge's
 * releases have little of ours to meet.
 */
public final class AttackExplain {
    /** Forge's words when no rule in play explains the refusal. */
    public static final String INVALID = "Attack declaration invalid";

    private AttackExplain() {
    }

    /**
     * Why attacker cannot attack defender now, naming the creature, the defender and each card whose rule forbids it;
     * null when it can.
     */
    public static String whyCantAttack(final Card attacker, final GameEntity defender) {
        if (attacker == null || defender == null || CombatUtil.canAttack(attacker, defender)) {
            return null;
        }
        List<String> reasons = new ArrayList<>();
        if (!attacker.isCreature()) {
            reasons.add("it is not a creature");
        }
        if (attacker.isTapped()) {
            reasons.add("it is tapped");
        }
        if (attacker.isPhasedOut()) {
            reasons.add("it is phased out");
        }
        if (CombatUtil.isAttackerSick(attacker, defender)) {
            reasons.add("it came under your control this turn");
        }
        if (attacker.isDetained()) {
            reasons.add("it is detained");
        }
        if (attacker.hasKeyword("CARDNAME can't attack.") || attacker.hasKeyword("CARDNAME can't attack or block.")) {
            reasons.add("it can't attack");
        }
        if (attacker.isGoaded()) {
            reasons.add("it is goaded by " + names(attacker.getGoaded()) + " and must attack another player if able");
        }
        Set<String> rules = new LinkedHashSet<>();
        for (final Card ca : attacker.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility stAb : ca.getStaticAbilities()) {
                if (stAb.checkConditions(StaticAbilityMode.CantAttack)
                        && StaticAbilityCantAttackBlock.applyCantAttackAbility(stAb, attacker, defender)) {
                    rules.add(rule(stAb));
                }
            }
        }
        reasons.addAll(rules);
        if (reasons.isEmpty()) {
            reasons.add("a rule in play forbids it");
        }
        return attacker.getName() + " can't attack " + name(defender) + ": " + String.join("; ", reasons) + ".";
    }

    /**
     * Why the attacking player's declaration was refused: each card whose rule says which creatures must attack, whom,
     * or how many may, with its rule text. Forge's own words when no such rule is in play.
     */
    public static String whyAttackIsInvalid(final Player attacking) {
        Set<String> rules = new LinkedHashSet<>();
        List<Card> creatures = attacking.getCreaturesInPlay();
        for (final Card ca : attacking.getGame().getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility stAb : ca.getStaticAbilities()) {
                if (stAb.checkConditions(StaticAbilityMode.MustAttack)) {
                    for (Card c : creatures) {
                        if (stAb.matchesValidParam("ValidCreature", c)) {
                            rules.add(rule(stAb));
                            break;
                        }
                    }
                } else if (stAb.checkConditions(StaticAbilityMode.PlayerMustAttack)
                        && stAb.matchesValidParam("ValidPlayer", attacking)) {
                    rules.add(rule(stAb));
                } else if (stAb.checkConditions(StaticAbilityMode.AttackRequirement)) {
                    for (Card c : creatures) {
                        if (stAb.matchesValidParam("ValidCard", c)) {
                            rules.add(rule(stAb));
                            break;
                        }
                    }
                } else if (stAb.checkConditions(StaticAbilityMode.AttackRestrict)) {
                    rules.add(rule(stAb));
                }
            }
        }
        for (Card c : creatures) {
            if (c.isGoaded()) {
                rules.add(c.getName() + " is goaded by " + names(c.getGoaded())
                        + ": it attacks each combat if able, and a player other than them if able");
            }
        }
        if (rules.isEmpty()) {
            return INVALID;
        }
        return "Your attack breaks a rule in play, so it was not accepted. " + String.join(" ", bullets(rules))
                + " Change the attack and declare it again.";
    }

    private static List<String> bullets(Set<String> rules) {
        List<String> out = new ArrayList<>();
        for (String r : rules) {
            out.add(r.endsWith(".") ? r : r + ".");
        }
        return out;
    }

    /** The card a rule comes from (the card that made an effect, for an effect such as Kardur's) and its text. */
    private static String rule(final StaticAbility stAb) {
        Card host = stAb.getHostCard();
        Card source = host;
        if (host.isImmutable() && host.getEffectSource() != null) {
            source = host.getEffectSource();
        }
        String text = stAb.toString();
        if (host != source) {
            text = text.replace(host.getName(), source.getName());
        }
        if (text.isBlank() && stAb.getKeyword() != null) {
            // A keyword's own rule, such as defender, has no text of its own.
            return source.getName() + " has " + stAb.getKeyword().getKeyword().toString().toLowerCase(java.util.Locale.ROOT);
        }
        return text.isBlank() ? source.getName() : source.getName() + ": " + text;
    }

    private static String name(final GameEntity e) {
        return e == null ? "that player" : e.getName();
    }

    private static String names(final Iterable<Player> players) {
        List<String> n = new ArrayList<>();
        for (Player p : players) {
            n.add(p.getName());
        }
        return String.join(" and ", n);
    }
}
