package forge.ai.ability;

import forge.ai.AiAbilityDecision;
import forge.ai.AiPlayDecision;
import forge.ai.ComputerUtilCard;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardLists;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * commander-agents ai-cards: what Forge's AI is taught about cards flagged AI:RemoveDeck:All in our decks, each case
 * proven by an AI exam (docs/superpowers/specs/2026-11-30-forge-ai-cards-design.md in commander-agents). Kept in a file
 * of its own; each effect's AI calls in at one line, so Forge's releases have little of ours to meet.
 */
public final class CommanderCardsAi {
    private CommanderCardsAi() {
    }

    /** Life a wipe paid for in life leaves at least (a Commander game starts at 40). */
    static final int LIFE_KEPT = 10;
    /** What one point of life is worth against a creature's value (ComputerUtilCard.evaluateCreature, about 100 to 300). */
    static final int LIFE_WORTH = 8;
    /** How much better the opponents' losses must be than its own, as Forge's own -X/-X check asks. */
    static final int MARGIN = 200;

    /**
     * "Pay X life: all creatures get -X/-X" (Toxic Deluge): Forge's AI read -X before any X was chosen, so it never saw
     * a wipe, and it counted only the strongest opponent. Chooses the X that kills the most of every opponent's
     * creatures for the least of its own and its life, and casts only when that clearly wins. Null for other spells.
     */
    public static AiAbilityDecision lifeWipe(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.PumpAll || !"-X".equals(sa.getParam("NumDef")) || sa.getPayCosts() == null
                || !paysLifeX(sa)) {
            return null;
        }
        final String valid = sa.getParamOrDefault("ValidCards", "Creature");
        final Card source = sa.getHostCard();
        final CardCollection mine = CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), valid, ai, source, sa);
        final CardCollection theirs = CardLists.getValidCards(ai.getOpponents().getCardsIn(ZoneType.Battlefield), valid, ai, source, sa);
        final int most = ai.getLife() - LIFE_KEPT;
        int bestX = 0;
        int bestScore = Integer.MIN_VALUE;
        for (int x = 1; x <= most; x++) {
            final int lose = x;
            final int score = ComputerUtilCard.evaluateCreatureList(CardLists.filter(theirs, c -> c.getNetToughness() <= lose))
                    - ComputerUtilCard.evaluateCreatureList(CardLists.filter(mine, c -> c.getNetToughness() <= lose))
                    - x * LIFE_WORTH;
            if (score > bestScore) {
                bestScore = score;
                bestX = x;
            }
        }
        if (bestX == 0 || bestScore < MARGIN) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.setXManaCostPaid(bestX);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** Extra combat damage "creatures you control become X/X" must add for the mana (ai-cards 2). */
    static final int PUMP_GAIN = 2;

    /**
     * "X: creatures you control have base power and toughness X/X" (Mirror Entity): Forge's AI had no logic for it and
     * never used it. In its own combat, once blockers are declared, it pays the most X it can when that adds at least
     * PUMP_GAIN damage from its unblocked attackers; at any other time it holds (the ability ends with the turn). Null
     * for other abilities.
     */
    public static AiAbilityDecision mirrorPump(final Player ai, final SpellAbility sa) {
        // batch 4: or X counted by the card itself (Jolrael, Mwonvuli Recluse: the cards in its hand)
        if (sa.getApi() != ApiType.AnimateAll || !"X".equals(sa.getParam("Power")) || !"X".equals(sa.getParam("Toughness"))
                || !sa.costHasManaX() && (sa.isSpell() || !sa.getHostCard().hasSVar("X"))) {
            return null;
        }
        final forge.game.Game game = ai.getGame();
        final forge.game.combat.Combat combat = game.getCombat();
        if (combat == null || !ai.equals(combat.getAttackingPlayer())
                || !game.getPhaseHandler().is(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        final CardCollection unblocked = CardLists.filter(combat.getAttackers(),
                c -> c.getController().equals(ai) && !combat.isBlocked(c));
        if (unblocked.isEmpty()) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        final int x = sa.costHasManaX() ? forge.ai.ComputerUtilCost.setMaxXValue(sa, ai, false)
                : forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), "X", sa);
        int now = 0;
        for (final Card c : unblocked) {
            now += Math.max(0, c.getNetCombatDamage());
        }
        // X/X also sets its blocked attackers: none of them may shrink (final review: a blocked commander could die).
        final boolean shrinksBlocked = combat.getAttackers().anyMatch(c -> c.getController().equals(ai)
                && combat.isBlocked(c) && (x < c.getNetPower() || x < c.getNetToughness()));
        if (shrinksBlocked || x * unblocked.size() - now < PUMP_GAIN) {
            if (sa.costHasManaX()) {
                sa.getRootAbility().setXManaCostPaid(null);
            }
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * Multikicker that buys "up to X target cards" from an enters trigger (Marshal's Anthem: return up to X creature
     * cards from your graveyard): Forge's AI paid every kick it could afford, even with nothing to return. At most one
     * kick per card it could target. Integer.MAX_VALUE (no limit) for other cards.
     */
    public static int kicksWorthPaying(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (host == null || !host.getSVar("X").contains("TimesKicked")) {
            return Integer.MAX_VALUE;
        }
        for (final forge.game.trigger.Trigger t : host.getTriggers()) {
            final SpellAbility trig = t.ensureAbility();
            if (trig == null || !trig.usesTargeting() || !"X".equals(trig.getParam("TargetMax"))
                    || !trig.hasParam("Origin") || !trig.hasParam("ValidTgts")) {
                continue;
            }
            final CardCollection candidates = new CardCollection();
            for (final ZoneType zone : ZoneType.listValueOf(trig.getParam("Origin"))) {
                candidates.addAll(ai.getCardsIn(zone));
            }
            return CardLists.getValidCards(candidates, trig.getParam("ValidTgts"), ai, host, trig).size();
        }
        return Integer.MAX_VALUE;
    }

    /** Life a draw that costs life must leave (ai-cards 2). */
    static final int DRAW_LIFE_KEPT = 5;

    /**
     * "Draw X and lose X life, X counted from target player" (Corpse Augur's dies trigger): Forge's AI targeted itself,
     * drawing what its own graveyard gave. Measures X for each player it may target, with Forge's own count, and
     * takes the most cards that keep DRAW_LIFE_KEPT life (when the draw costs life) and a card in its library; with
     * none such, the fewest. Null for other draws, so Forge's own targeting stays.
     */
    public static Boolean drawCountedFromTarget(final Player ai, final SpellAbility sa) {
        final Card source = sa.getHostCard();
        // Only when the drawer is fixed and the target only counts (final review: in Eldritch Pact or Peer into the
        // Abyss the targeted player draws, which stays Forge's own choice).
        if (source == null || !sa.usesTargeting() || !sa.hasParam("NumCards") || !sa.hasParam("Defined")
                || sa.getParam("Defined").startsWith("Targeted")
                || !source.getSVar(sa.getParam("NumCards")).startsWith("TargetedPlayer$")) {
            return null;
        }
        final SpellAbility loseLife = sa.findSubAbilityByType(ApiType.LoseLife);
        final boolean costsLife = loseLife != null && sa.getParam("Defined").equals(loseLife.getParam("Defined"));
        final int library = ai.getCardsIn(ZoneType.Library).size();
        Player best = null;
        int bestN = -1;
        Player fewest = null;
        int fewestN = Integer.MAX_VALUE;
        for (final Player p : ai.getGame().getPlayers()) {
            if (!sa.canTarget(p)) {
                continue;
            }
            sa.resetTargets();
            sa.getTargets().add(p);
            final int n = forge.game.ability.AbilityUtils.calculateAmount(source, sa.getParam("NumCards"), sa);
            if (n < fewestN) {
                fewest = p;
                fewestN = n;
            }
            final boolean safe = n < library && (!costsLife || ai.getLife() - n >= DRAW_LIFE_KEPT);
            if (safe && n > bestN) {
                best = p;
                bestN = n;
            }
        }
        sa.resetTargets();
        final Player chosen = best != null ? best : fewest;
        if (chosen == null) {
            return false;
        }
        sa.getTargets().add(chosen);
        return true;
    }

    /**
     * "You may have that player gain control of equipped creature until end of turn" (Assault Suit, at each opponent's
     * upkeep; the creature cannot attack its owner): Forge's AI always said yes. Lends only a creature with no activated
     * ability other than mana abilities (a lent Royal Assassin could destroy its own creatures) to a player who has
     * someone else to attack. Null for other effects or when it must.
     */
    public static AiAbilityDecision lendEquipped(final Player ai, final SpellAbility sa, final boolean mandatory) {
        if (mandatory || sa.getApi() != ApiType.GainControl || !"Equipped".equals(sa.getParam("Defined"))
                || !sa.hasParam("NewController") || sa.getHostCard() == null) {
            return null;
        }
        final Card creature = sa.getHostCard().getEquipping();
        final Player taker = ai.getGame().getPhaseHandler().getPlayerTurn();
        if (creature == null || taker == null || !taker.isOpponentOf(ai)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        // Its printed static and triggered abilities work for the borrower too (final review: a lord pumps the
        // borrower's attackers, Elesh Norn shrinks its own creatures): only keywords and mana abilities are lent.
        final boolean usable = creature.getSpellAbilities().anyMatch(s -> s.isAbility() && !s.isManaAbility())
                || creature.getStaticAbilities().anyMatch(s -> s.getKeyword() == null)
                || creature.getTriggers().anyMatch(t -> t.getKeyword() == null);
        final boolean someoneElse = taker.getOpponents().anyMatch(p -> !p.equals(ai) && p.isInGame());
        return usable || !someoneElse ? new AiAbilityDecision(0, AiPlayDecision.CantPlayAi)
                : new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** Effects whose copy would only repeat what happens to everyone, so copying them gains nothing. */
    private static final java.util.Set<ApiType> NOT_WORTH_COPYING = java.util.EnumSet.of(ApiType.DestroyAll,
            ApiType.DamageAll, ApiType.ChangeZoneAll, ApiType.SacrificeAll, ApiType.PumpAll);

    /**
     * "Copy target instant or sorcery spell" from a trigger (Dualcaster Mage enters): Forge's AI said yes to the
     * mandatory trigger without choosing a target, so it went nowhere. Targets the spell on the stack worth the most
     * to copy: one that draws, removes, deals damage or otherwise acts on a target that a copy can aim again, the
     * highest mana value first; not an effect on everything (a second wipe adds nothing). Null for other abilities.
     */
    public static AiAbilityDecision copyTargetSpell(final Player ai, final SpellAbility sa, final boolean mandatory) {
        if (sa.getApi() != ApiType.CopySpellAbility || !sa.usesTargeting() || !"Spell".equals(sa.getParam("TargetType"))) {
            return null;
        }
        SpellAbility best = null;
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility s = si.getSpellAbility();
            if (!s.isSpell() || !sa.canTargetSpellAbility(s) || NOT_WORTH_COPYING.contains(s.getApi())) {
                continue;
            }
            if (best == null || s.getHostCard().getCMC() > best.getHostCard().getCMC()) {
                best = s;
            }
        }
        sa.resetTargets();
        if (best == null) {
            return mandatory ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                    : new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** Its creatures an opponent's wipe on the stack would destroy or sacrifice (Wrath of God's ValidCards). */
    static CardCollection wipeThreatened(final Player ai) {
        final CardCollection out = new CardCollection();
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility s = si.getSpellAbility();
            if (s.getActivatingPlayer() == null || !s.getActivatingPlayer().isOpponentOf(ai)
                    || (s.getApi() != ApiType.DestroyAll && s.getApi() != ApiType.SacrificeAll) || !s.hasParam("ValidCards")) {
                continue;
            }
            for (final Card c : CardLists.getValidCards(ai.getCreaturesInPlay(), s.getParam("ValidCards"),
                    s.getActivatingPlayer(), s.getHostCard(), s)) {
                if (!out.contains(c)) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /**
     * "Target creatures gain persist (or undying) until end of turn" (Cauldron of Souls): Forge's AI saw a pump with
     * nothing to gain. Answers an opponent's wipe or removal on the stack (Undying Evil against a Murder): targets its
     * threatened creatures that would come back (no -1/-1 counter for persist, no +1/+1 counter for undying); holds
     * otherwise. Null for other pumps.
     */
    public static AiAbilityDecision persistFromWipe(final Player ai, final SpellAbility sa) {
        final String kw = sa.getParamOrDefault("KW", "");
        if (sa.getApi() != ApiType.Pump || !sa.usesTargeting() || !(kw.equals("Persist") || kw.equals("Undying"))) {
            return null;
        }
        final forge.game.card.CounterEnumType blocked = kw.equals("Persist") ? forge.game.card.CounterEnumType.M1M1
                : forge.game.card.CounterEnumType.P1P1;
        sa.resetTargets();
        final int max = sa.getTargetRestrictions().getMaxTargets(sa.getHostCard(), sa);
        final CardCollection threatened = wipeThreatened(ai);
        for (final forge.game.GameObject o : forge.ai.ComputerUtil.predictThreatenedObjects(ai, null)) {
            if (o instanceof Card c && c.isCreature() && ai.equals(c.getController()) && !threatened.contains(c)) {
                threatened.add(c);
            }
        }
        for (final Card c : threatened) {
            if (sa.getTargets().size() < max && c.getCounters(blocked) == 0 && sa.canTarget(c)) {
                sa.getTargets().add(c);
            }
        }
        return sa.getTargets().isEmpty() ? new AiAbilityDecision(0, AiPlayDecision.CantPlayAi)
                : new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Exile enchanted creature and its auras; return them at the next end step" (Flickerform): Forge's AI saw a pump of
     * nothing. Flickers when the enchanted creature is threatened by something on the stack; holds otherwise. Null for
     * other pumps.
     */
    public static AiAbilityDecision flickerToSave(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.Pump || !"Enchanted".equals(sa.getParam("Defined")) || sa.usesTargeting()) {
            return null;
        }
        boolean exiles = false;
        for (SpellAbility part = sa.getSubAbility(); part != null; part = part.getSubAbility()) {
            if (part.getApi() == ApiType.ChangeZoneAll && "Exile".equals(part.getParam("Destination"))) {
                exiles = true;
            }
        }
        final Card enchanted = sa.getHostCard().getAttachedTo();
        if (!exiles || enchanted == null) {
            return null;
        }
        final boolean threatened = enchanted.getController().equals(ai)
                && (forge.ai.ComputerUtil.predictThreatenedObjects(ai, null).contains(enchanted)
                || wipeThreatened(ai).contains(enchanted));
        return threatened ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * "You may cast this spell as though it had flash if it targets a commander" (Timely Ward): Forge's AI checked the
     * timing before choosing a target, so it never had flash. When its own commander is threatened by something on the
     * stack, aims the spell at it first; true when the spell may then be cast now. False for other spells.
     */
    public static boolean flashOntoCommander(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (!sa.isSpell() || !sa.usesTargeting() || host.getStaticAbilities().stream().noneMatch(st ->
                st.checkMode(forge.game.staticability.StaticAbilityMode.CastWithFlash)
                        && st.getParamOrDefault("ValidSA", "").contains("IsCommander"))) {
            return false;
        }
        // final review: only what indestructible stops (destroy, damage), not exile, bounce or sacrifice
        for (final Card c : destroyThreatened(ai)) {
            if (c.isCommander() && ai.equals(c.getController()) && sa.canTarget(c)) {
                sa.resetTargets();
                sa.getTargets().add(c);
                if (sa.canCastTiming(ai)) {
                    COMMANDER_FLASH.put(sa.getRootAbility(), c);
                    return true;
                }
                return false;
            }
        }
        return false;
    }

    /** The commander flashOntoCommander aimed at, for AttachAi to keep (its flash counts only with that target). */
    private static final java.util.Map<SpellAbility, Card> COMMANDER_FLASH =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** The target flashOntoCommander chose, when the spell may be cast now only because of it; null otherwise. */
    public static Card plannedCommanderFlash(final Player ai, final SpellAbility sa) {
        final Card c = COMMANDER_FLASH.get(sa.getRootAbility());
        return c != null && !ai.canCastSorcery() && sa.canTarget(c) ? c : null;
    }

    /**
     * Its creatures an opponent's spell or ability on the stack would destroy or deal damage to: what indestructible
     * stops. Destroy and damage with targets, DestroyAll, and DamageAll that reaches their toughness.
     */
    static CardCollection destroyThreatened(final Player ai) {
        final CardCollection out = new CardCollection();
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility top = si.getSpellAbility();
            if (top.getActivatingPlayer() == null || !top.getActivatingPlayer().isOpponentOf(ai)) {
                continue;
            }
            for (SpellAbility s = top; s != null; s = s.getSubAbility()) {
                final ApiType api = s.getApi();
                if ((api == ApiType.Destroy || api == ApiType.DealDamage) && s.usesTargeting()) {
                    for (final Card c : s.getTargets().getTargetCards()) {
                        if (c.isCreature() && ai.equals(c.getController()) && !out.contains(c)) {
                            out.add(c);
                        }
                    }
                } else if ((api == ApiType.DestroyAll || api == ApiType.DamageAll) && s.hasParam("ValidCards")) {
                    final int dmg = api == ApiType.DamageAll ? forge.game.ability.AbilityUtils.calculateAmount(
                            s.getHostCard(), s.getParamOrDefault("NumDmg", "0"), s) : Integer.MAX_VALUE;
                    for (final Card c : CardLists.getValidCards(ai.getCreaturesInPlay(), s.getParam("ValidCards"),
                            s.getActivatingPlayer(), s.getHostCard(), s)) {
                        if ((api == ApiType.DestroyAll || c.getNetToughness() <= dmg) && !out.contains(c)) {
                            out.add(c);
                        }
                    }
                }
            }
        }
        return out;
    }

    /** Whether paying sa's cost exiles or sacrifices its own card. */
    static boolean costsItself(final SpellAbility sa) {
        return sa.getPayCosts() != null && sa.getPayCosts().getCostParts().stream().anyMatch(p ->
                (p instanceof forge.game.cost.CostExile || p instanceof forge.game.cost.CostSacrifice) && p.payCostFromSource());
    }

    /** A library this short is worth refilling from the graveyard (Perpetual Timepiece). */
    static final int SHORT_LIBRARY = 7;

    /**
     * "Exile this: return target card from your graveyard to your hand" (Nyx Weaver), or "exile this: shuffle any
     * number of target cards from your graveyard into your library" (Perpetual Timepiece): Forge's AI returned a Forest
     * for the Weaver, and never refilled a running out library. To the hand: only a card worth more than the card paid.
     * To the library: only once the library has SHORT_LIBRARY cards or fewer, taking every card it can. Null for other
     * returns.
     */
    public static AiAbilityDecision graveyardForSelf(final Player ai, final SpellAbility sa) {
        final String to = sa.getParamOrDefault("Destination", "");
        // not a land paid (Buried Ruin keeps Forge's timing), not a cantrip (Conjurer's Bauble), and to the library only
        // when it shuffles back (Perpetual Timepiece)
        if (sa.getApi() != ApiType.ChangeZone || !"Graveyard".equals(sa.getParam("Origin")) || !sa.usesTargeting()
                || !(to.equals("Hand") || to.equals("Library") && "True".equals(sa.getParam("Shuffle")))
                || !costsItself(sa) || sa.getHostCard().isLand() || sa.getSubAbility() != null) {
            return null;
        }
        final Card host = sa.getHostCard();
        final CardCollection cards = CardLists.filter(ai.getCardsIn(ZoneType.Graveyard), c -> !c.equals(host) && sa.canTarget(c));
        sa.resetTargets();
        if (to.equals("Hand")) {
            final Card best = ComputerUtilCard.getBestAI(cards);
            if (best == null || worth(best) <= worth(host)) {
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            sa.getTargets().add(best);
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        if (ai.getCardsIn(ZoneType.Library).size() > SHORT_LIBRARY || cards.isEmpty()) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        final int max = sa.getTargetRestrictions().getMaxTargets(host, sa);
        final java.util.List<Card> byWorth = new java.util.ArrayList<>(cards);
        byWorth.sort(java.util.Comparator.comparingInt(CommanderCardsAi::worth).reversed());
        for (final Card c : byWorth) {
            if (sa.getTargets().size() < max) {
                sa.getTargets().add(c);
            }
        }
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Exile target instant or sorcery card from your graveyard", with "cast the cards exiled with this" on the same card
     * (Izzet Chemister): Forge's AI would not exile its own card. Exiles the one with the highest mana value; holds when
     * there is none. Null for other exiles.
     */
    public static AiAbilityDecision exileForLater(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (sa.getApi() != ApiType.ChangeZone || !"Graveyard".equals(sa.getParam("Origin"))
                || !"Exile".equals(sa.getParam("Destination")) || !sa.usesTargeting()
                || host.getSpellAbilities().stream().noneMatch(s -> s.getApi() == ApiType.Play
                        && s.getParamOrDefault("Valid", "").contains("ExiledWithSource"))) {
            return null;
        }
        Card best = null;
        for (final Card c : ai.getCardsIn(ZoneType.Graveyard)) {
            if (sa.canTarget(c) && (best == null || c.getCMC() > best.getCMC())) {
                best = c;
            }
        }
        sa.resetTargets();
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Sacrifice X other creatures: return X target creature cards from your graveyard to the battlefield" (Champion of
     * Stray Souls): Forge's AI paid with its best creatures for worse ones. Holds unless some X brings back more than its
     * X least valuable other creatures are worth; null to let Forge choose then, and for other returns.
     */
    public static AiAbilityDecision returnForSacrificed(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.ChangeZone || !"Graveyard".equals(sa.getParam("Origin"))
                || !"Battlefield".equals(sa.getParam("Destination")) || sa.getPayCosts() == null
                || sa.getPayCosts().getCostParts().stream().noneMatch(p -> p instanceof forge.game.cost.CostSacrifice
                        && "X".equals(p.getAmount()))) {
            return null;
        }
        final Card host = sa.getHostCard();
        final java.util.List<Integer> mine = new java.util.ArrayList<>();
        for (final Card c : ai.getCreaturesInPlay()) {
            if (!c.equals(host)) {
                mine.add(worth(c));
            }
        }
        final java.util.List<Integer> back = new java.util.ArrayList<>();
        for (final Card c : ai.getCardsIn(ZoneType.Graveyard)) {
            if (c.isCreature() && sa.canTarget(c)) {
                back.add(worth(c));
            }
        }
        java.util.Collections.sort(mine);
        back.sort(java.util.Collections.reverseOrder());
        int gain = 0;
        for (int n = 0; n < Math.min(mine.size(), back.size()); n++) {
            gain += back.get(n) - mine.get(n);
            if (gain > 0) {
                return null;
            }
        }
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * "You may cast a creature spell from your graveyard this turn" (Chainer, Nightmare Adept): Forge's AI saw an effect
     * with nothing to gain. In its own main phase with the stack empty, plays it when its graveyard holds a creature it
     * has the mana to cast; holds otherwise. Null for other effects.
     */
    public static AiAbilityDecision castFromGraveyardEffect(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.Effect || !sa.hasParam("StaticAbilities") || sa.isPwAbility()) {
            return null;
        }
        final Card host = sa.getHostCard();
        boolean graveyardCreatures = false;
        for (final String name : sa.getParam("StaticAbilities").split(",")) {
            final String st = host.getSVar(name.strip());
            // the creature may be named by the static (Chainer) or by the target (Havengul Lich)
            final boolean creature = st.contains("Creature") || sa.usesTargeting()
                    && "Graveyard".equals(sa.getParam("TgtZone")) && sa.getParamOrDefault("ValidTgts", "").startsWith("Creature");
            if (st.contains("MayPlay$ True") && st.contains("AffectedZone$ Graveyard") && creature) {
                graveyardCreatures = true;
            }
        }
        if (!graveyardCreatures) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(ai) || !ph.getPhase().isMain() || !ai.getGame().getStack().isEmpty()) {
            return new AiAbilityDecision(0, AiPlayDecision.AnotherTime);
        }
        // the mana left once this ability is paid; a targeted one (Havengul Lich) may take any graveyard's creature
        final int mana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(ai, false)
                - (sa.getPayCosts() == null ? 0 : sa.getPayCosts().getTotalMana().getCMC());
        final CardCollection castable = CardLists.filter(sa.usesTargeting()
                ? ai.getGame().getCardsIn(ZoneType.Graveyard) : ai.getCardsIn(ZoneType.Graveyard),
                c -> c.isCreature() && c.getCMC() <= mana && (!sa.usesTargeting() || sa.canTarget(c)));
        final Card best = ComputerUtilCard.getBestCreatureAI(castable);
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        if (sa.usesTargeting()) {
            sa.resetTargets();
            sa.getTargets().add(best);
        }
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "{N}: this becomes a copy of target creature until end of turn" (Mirage Mirror, Mirror of the Forebears): Forge's
     * AI did not use it. In its own turn before attackers, when the card itself could attack this turn, becomes a copy of
     * the best creature it may target; holds at any other time (the copy ends with the turn). Null for other clones.
     */
    public static AiAbilityDecision copyToAttack(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (!copiesToAttack(sa)) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(ai) || !ph.getPhase().isBefore(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS)
                || host.isTapped() || host.isFirstTurnControlled()) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        final Card best = ComputerUtilCard.getBestCreatureAI(CardLists.filter(
                ai.getGame().getCardsIn(ZoneType.Battlefield), c -> c.isCreature() && sa.canTarget(c)));
        sa.resetTargets();
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Each player reveals the top card of their library; add {G} for each nonland card; then each player draws"
     * (Selvala, Explorer Returned): Forge's AI used it whenever it could, handing every opponent a card. Uses it only in
     * its own main phase when its hand holds a spell that needs more mana than it has; holds otherwise. Null for other
     * reveals.
     */
    public static AiAbilityDecision parleyForMana(final Player ai, final SpellAbility sa) {
        boolean mana = false;
        for (SpellAbility part = sa.getSubAbility(); part != null; part = part.getSubAbility()) {
            mana |= part.getApi() == ApiType.Mana;
        }
        if (sa.getApi() != ApiType.PeekAndReveal || !"Player".equals(sa.getParam("Defined")) || !mana) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        final int have = forge.ai.ComputerUtilMana.getAvailableManaEstimate(ai, false);
        final boolean needsMore = ai.getCardsIn(ZoneType.Hand).anyMatch(c -> !c.isLand() && c.getCMC() > have);
        return ph.isPlayerTurn(ai) && ph.getPhase().isMain() && needsMore
                ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** Final round 1: the cards a Myojin's draw must bring to spend the counter that keeps it indestructible. */
    static final int DIVINITY_DRAW = 5;
    /** Final round 1: the mana value of creature cards a Myojin must put from hand to spend that counter. */
    static final int DIVINITY_PUT = 8;

    /**
     * Final round 1 (Myojin of Seeing Winds, Myojin of Life's Web): the divinity counter is the Myojin's
     * indestructibility, so it is spent only for a big gain: five cards or more, or creature cards from hand worth eight
     * mana or more. The other divinity abilities (the wipes, the discard) keep Forge's own decision.
     */
    public static boolean divinityWorthSpending(final SpellAbility sa) {
        final Card source = sa.getHostCard();
        if (sa.getApi() == ApiType.Draw) {
            return forge.game.ability.AbilityUtils.calculateAmount(source, sa.getParamOrDefault("NumCards", "1"), sa)
                    >= DIVINITY_DRAW;
        }
        if (sa.getApi() == ApiType.ChangeZone && "Hand".equals(sa.getParam("Origin"))
                && "Battlefield".equals(sa.getParam("Destination"))) {
            return CardLists.filter(sa.getActivatingPlayer().getCardsIn(ZoneType.Hand), Card::isCreature).stream()
                    .mapToInt(Card::getCMC).sum() >= DIVINITY_PUT;
        }
        return true;
    }

    /**
     * Final round 1: an ability whose cost removes a divinity counter for too little (Myojin of Life's Web), for the
     * effect AIs that never check a counter removal cost.
     */
    public static boolean spendsDivinityForLittle(final SpellAbility sa) {
        return sa.getPayCosts() != null && sa.getPayCosts().getCostParts().stream()
                .anyMatch(p -> p instanceof forge.game.cost.CostRemoveCounter r && r.counter.is(forge.game.card.CounterEnumType.DIVINITY))
                && !divinityWorthSpending(sa);
    }

    /**
     * The creature that pays "remove N +1/+1 counters from a creature you control" (Ghave, Guru of Spores) and lives:
     * the one with the most counters among those left with toughness 1 or more. Null when none can spare them.
     */
    public static Card spareCounterCard(final Iterable<Card> cards, final int n) {
        Card best = null;
        for (final Card c : cards) {
            final int have = c.getCounters(forge.game.card.CounterEnumType.P1P1);
            if (have >= n && c.getNetToughness() - n >= 1 && (best == null
                    || have > best.getCounters(forge.game.card.CounterEnumType.P1P1))) {
                best = c;
            }
        }
        return best;
    }

    /**
     * A token made by removing a +1/+1 counter from a creature it controls (Ghave, Guru of Spores): Forge's AI never paid
     * that cost and left the choice to chance. Makes the token at an opponent's end step or in its own second main phase
     * when a creature can spare the counter; holds otherwise. Null for other tokens.
     */
    public static AiAbilityDecision tokenForCounter(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.Token || sa.getPayCosts() == null) {
            return null;
        }
        for (final forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostRemoveCounter rc && !rc.payCostFromSource()
                    && rc.counter != null && rc.counter.is(forge.game.card.CounterEnumType.P1P1)) {
                final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
                final boolean time = ph.getPlayerTurn().isOpponentOf(ai) && ph.is(forge.game.phase.PhaseType.END_OF_TURN)
                        || ph.isPlayerTurn(ai) && ph.is(forge.game.phase.PhaseType.MAIN2);
                final Card spare = spareCounterCard(CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield),
                        rc.getType().split(";"), ai, sa.getHostCard(), sa), rc.getAbilityAmount(sa));
                return time && spare != null ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                        : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
        }
        return null;
    }

    /** The shape copyToAttack decides, whose timing CloneAi's phase check would refuse. */
    public static boolean copiesToAttack(final SpellAbility sa) {
        final Card host = sa.getHostCard();
        return sa.getApi() == ApiType.Clone && sa.usesTargeting() && "UntilEndOfTurn".equals(sa.getParam("Duration"))
                && !sa.hasParam("Defined") && !host.isCreature() && !host.isLand() && !host.isPlaneswalker()
                && java.util.Arrays.stream(sa.getTargetRestrictions().getValidTgts()).anyMatch(v -> v.startsWith("Creature"));
    }

    /** The shape welderSwap decides (Goblin Welder), whose timing PumpAi's phase check would refuse. */
    public static boolean swapsArtifacts(final SpellAbility sa) {
        final SpellAbility yard = sa.getSubAbility();
        return sa.getApi() == ApiType.Pump && sa.usesTargeting() && !sa.hasParam("KW") && !sa.hasParam("NumAtt")
                && yard != null && yard.getApi() == ApiType.Pump && "Graveyard".equals(yard.getParam("TgtZone"))
                && "ParentTargetedController".equals(yard.getParam("TargetsWithDefinedController"));
    }

    /** How much better a swap must be than what it gives up. */
    static final int WELD_GAIN = 100;

    /**
     * "Choose target artifact a player controls and target artifact card in that player's graveyard; that player
     * sacrifices the first and returns the second" (Goblin Welder): Forge's AI never used it. Takes the swap worth most:
     * its own weakest artifact for its best one in its graveyard, or an opponent's best artifact for their weakest one in
     * their graveyard; plays it when that gains WELD_GAIN or more (worth).
     * Null for other pumps.
     */
    public static AiAbilityDecision welderSwap(final Player ai, final SpellAbility sa) {
        if (!swapsArtifacts(sa)) {
            return null;
        }
        final SpellAbility yard = sa.getSubAbility();
        Card give = null;
        Card take = null;
        int gain = 0;
        for (final Player p : ai.getGame().getPlayers()) {
            if (!p.equals(ai) && !p.isOpponentOf(ai)) {
                continue;
            }
            final CardCollection field = CardLists.filter(p.getCardsIn(ZoneType.Battlefield), c -> c.isArtifact() && sa.canTarget(c));
            final CardCollection grave = CardLists.filter(p.getCardsIn(ZoneType.Graveyard), Card::isArtifact);
            if (field.isEmpty() || grave.isEmpty()) {
                continue;
            }
            for (final Card f : field) {
                for (final Card g : grave) {
                    final int g2 = p.equals(ai) ? worth(g) - worth(f) : worth(f) - worth(g);
                    if (g2 > gain) {
                        gain = g2;
                        give = f;
                        take = g;
                    }
                }
            }
        }
        if (give == null || gain < WELD_GAIN) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.resetTargets();
        sa.getTargets().add(give);
        yard.resetTargets();
        if (!yard.canTarget(take)) {
            sa.resetTargets();
            return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
        }
        yard.getTargets().add(take);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** Effects that give the chosen player something (batch 4: the Offerings' gifts). */
    private static final java.util.Set<ApiType> GIFTS = java.util.EnumSet.of(ApiType.Token, ApiType.Draw,
            ApiType.GainLife, ApiType.UntapAll, ApiType.Untap);

    /**
     * "Choose an opponent; you and that player each ..." with a gift for the chosen opponent (Sylvan Offering,
     * Benevolent Offering, Intellectual Offering): Forge's AI took the first opponent, whatever their board. Gives the
     * gift to the opponent whose board is weakest (ComputerUtil.evaluateBoardPosition). Null when the effects up to the
     * next choice give that player nothing, or when the choice is not of opponents.
     */
    public static Player giftReceiver(final Player ai, final SpellAbility sa, final Iterable<Player> choices) {
        if (sa.getApi() != ApiType.ChoosePlayer || !"Player.Opponent".equals(sa.getParam("Choices"))) {
            return null;
        }
        boolean gift = false;
        for (SpellAbility part = sa.getSubAbility(); part != null && part.getApi() != ApiType.ChoosePlayer;
                part = part.getSubAbility()) {
            final String who = part.getParamOrDefault("TokenOwner", "") + " " + part.getParamOrDefault("Defined", "")
                    + " " + part.getParamOrDefault("ValidCards", "");
            if (GIFTS.contains(part.getApi()) && who.contains("Chosen")) {
                gift = true;
            }
        }
        if (!gift) {
            return null;
        }
        final forge.game.player.PlayerCollection opponents = new forge.game.player.PlayerCollection(choices)
                .filter(p -> p.isOpponentOf(ai));
        return opponents.isEmpty() ? null : opponents.min(forge.ai.AiPlayerPredicates.compareByBoardPosition);
    }

    /** Effects a trigger of its own does for it, so a copy does it again (batch 4). */
    private static final java.util.Set<ApiType> WORTH_COPYING_FOR_ME = java.util.EnumSet.of(ApiType.Draw, ApiType.Token,
            ApiType.GainLife, ApiType.PutCounter, ApiType.DealDamage, ApiType.Mana, ApiType.Dig, ApiType.Scry,
            ApiType.ChangeZone, ApiType.CopyPermanent, ApiType.Pump);

    /**
     * "Copy target triggered ability you control" (Strionic Resonator, Kirol, Mister Fantastic): Forge's AI refused to
     * copy any trigger. Targets its own trigger on the stack whose effect does it good (draws, makes tokens, gains life,
     * puts counters, deals damage), unless twice the life it loses to that trigger leaves it at 0 or less. Null for
     * other copies.
     */
    public static AiAbilityDecision copyOwnTrigger(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.CopySpellAbility || !sa.usesTargeting()
                || !"Triggered.YouCtrl".equals(sa.getParam("TargetType"))) {
            return null;
        }
        SpellAbility best = null;
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility s = si.getSpellAbility();
            if (!s.isTrigger() || !ai.equals(s.getActivatingPlayer()) || !sa.canTargetSpellAbility(s)) {
                continue;
            }
            final SpellAbility effect = s instanceof forge.game.trigger.WrappedAbility w ? w.getWrappedAbility() : s;
            boolean good = false;
            int lifeLost = 0;
            for (SpellAbility part = effect; part != null; part = part.getSubAbility()) {
                if (WORTH_COPYING_FOR_ME.contains(part.getApi())) {
                    good = true;
                }
                if (part.getApi() == ApiType.LoseLife && "You".equals(part.getParamOrDefault("Defined", "You"))) {
                    lifeLost += forge.game.ability.AbilityUtils.calculateAmount(part.getHostCard(),
                            part.getParamOrDefault("LifeAmount", "1"), part);
                }
            }
            if (good && ai.getLife() - 2 * lifeLost > 0) {
                best = s;
                break;
            }
        }
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
        }
        sa.resetTargets();
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Exile X target creatures; each controller makes a token for each" (Curse of the Swine: a 2/2 Boar): Forge's AI
     * paid X for every opponent's creature, even one worth no more than the token it becomes. Drops the opponents'
     * creatures worth no more than that token (ComputerUtilCard.evaluateCreature). The list unchanged for other spells.
     */
    public static CardCollection worthReplacing(final Player ai, final SpellAbility sa, final CardCollection list) {
        SpellAbility token = null;
        for (SpellAbility sub = sa.getSubAbility(); sub != null && token == null; sub = sub.getSubAbility()) {
            final SpellAbility each = sub.getApi() == ApiType.RepeatEach ? sub.getAdditionalAbility("RepeatSubAbility") : sub;
            if (each != null && each.getApi() == ApiType.Token && each.hasParam("TokenScript")
                    && each.getParamOrDefault("TokenOwner", "").contains("Controller")) {
                token = each;
            }
        }
        if (token == null || !"Exile".equals(sa.getParam("Destination"))) {
            return list;
        }
        final Card proto = forge.game.card.token.TokenInfo.getProtoType(token.getParam("TokenScript").split(",")[0], token, ai);
        if (proto == null || !proto.isCreature()) {
            return list;
        }
        // On the board alone: Forge's value adds 20 for a card over a token, and more for its mana value, so a Grizzly
        // Bears would always look better than the 2/2 Boar it becomes.
        final int worth = ComputerUtilCard.evaluateCreature(proto, true, false) + (proto.isToken() ? 20 : 0);
        return CardLists.filter(list, c -> !c.isCreature() || !c.getController().isOpponentOf(ai)
                || ComputerUtilCard.evaluateCreature(c, true, false) + (c.isToken() ? 20 : 0) > worth);
    }

    /**
     * "As this enters, choose a color" with no AILogic (Utopia Sprawl): Forge's enters check asked ChooseColorAi, which
     * has no answer without AILogic, so the AI never cast the card. Choosing a color for itself harms nothing; the card's
     * other parts are judged as before.
     */
    public static boolean ownColorChoice(final SpellAbility sa) {
        return sa.getApi() == ApiType.ChooseColor && !sa.hasParam("AILogic")
                && "You".equals(sa.getParamOrDefault("Defined", "You"));
    }

    /**
     * Modes of a modal spell that Forge's CharmAi could not fill: modes that may repeat (Mystic Confluence: with nothing
     * to counter or bounce it drew no cards, as CharmAi does not repeat), and a last required mode that may have no
     * targets (Profane Command: "up to X creatures gain fear" with none chosen, next to the life loss that matters).
     * Repeats only modes that take no target, since a second counter or bounce on the same target does nothing. An
     * empty list when even that does not reach the modes required.
     */
    /**
     * A mode whose second and third time are plainly more of the same good thing (final review I1): draw, tokens, life,
     * or damage or life loss to the opponents only. Not a mode that touches every creature (Fiery Confluence's 1 damage
     * to each creature was judged once, and three times kills its own creatures) or that needs a target.
     */
    static boolean repeatsWell(final SpellAbility mode) {
        if (mode.usesTargeting()) {
            return false;
        }
        final ApiType api = mode.getApi();
        if (api == ApiType.Draw || api == ApiType.Token || api == ApiType.GainLife) {
            return "You".equals(mode.getParamOrDefault("Defined", "You")) || mode.hasParam("TokenScript");
        }
        return (api == ApiType.DealDamage || api == ApiType.LoseLife)
                && mode.getParamOrDefault("Defined", "").startsWith("Player.Opponent");
    }

    public static java.util.List<forge.game.spellability.AbilitySub> charmModes(final Player ai, final SpellAbility sa,
            final java.util.List<forge.game.spellability.AbilitySub> choices, final int num, final int min) {
        final java.util.List<forge.game.spellability.AbilitySub> chosen = new java.util.ArrayList<>();
        final Card host = sa.getHostCard();
        if (host == null || sa.hasParam("Pawprint") || host.hasKeyword(forge.game.keyword.Keyword.SPREE)
                || host.hasKeyword(forge.game.keyword.Keyword.ESCALATE) || host.hasKeyword(forge.game.keyword.Keyword.TIERED)) {
            // Final review I1: modes with an extra cost stay CharmAi's, which checks each one can be paid.
            return chosen;
        }
        if (sa.costHasManaX()) {
            sa.setXManaCostPaid(null);
        }
        for (final forge.game.spellability.AbilitySub sub : choices) {
            sub.setActivatingPlayer(ai);
            if (chosen.size() < num && forge.ai.SpellApiToAi.Converter.get(sub).canPlayWithSubs(ai, sub).willingToPlay()) {
                chosen.add(sub);
            }
        }
        sa.setSubAbility(null);
        if (chosen.isEmpty()) {
            return new java.util.ArrayList<>();
        }
        if (sa.hasParam("CanRepeatModes")) {
            for (final forge.game.spellability.AbilitySub good : new java.util.ArrayList<>(chosen)) {
                while (repeatsWell(good) && chosen.size() < num) {
                    chosen.add(good);
                }
            }
        }
        for (final forge.game.spellability.AbilitySub sub : choices) {
            if (chosen.size() < min && !chosen.contains(sub) && "0".equals(sub.getParam("TargetMin"))) {
                chosen.add(sub);
            }
        }
        return chosen.size() >= min ? chosen : new java.util.ArrayList<>();
    }

    /**
     * A spell whose own effect is an empty pump, there only to carry cascade (Throes of Chaos): PumpAi found nothing to
     * pump and never cast it, so the cascade never happened.
     */
    public static boolean cascadeOnly(final SpellAbility sa) {
        return sa.isSpell() && sa.getApi() == ApiType.Pump && sa.getHostCard() != null
                && sa.getHostCard().hasKeyword(forge.game.keyword.Keyword.CASCADE) && !sa.usesTargeting()
                && !sa.hasParam("Defined") && !sa.hasParam("NumAtt") && !sa.hasParam("NumDef") && !sa.hasParam("KW")
                && sa.getSubAbility() == null;
    }

    /**
     * "Choose a creature type; target player draws X and loses X life, X its creatures of that type" (Pact of the
     * Serpent): ChooseTypeAi had no logic without AILogic. Draws itself when its most common creature type counts at
     * least two and the life lost keeps DRAW_LIFE_KEPT. Null for other type choices.
     */
    public static AiAbilityDecision typeCountedDraw(final Player ai, final SpellAbility sa) {
        final SpellAbility draw = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChooseType || !"Creature".equals(sa.getParam("Type")) || draw == null
                || draw.getApi() != ApiType.Draw || !draw.usesTargeting() || !draw.hasParam("NumCards")
                || !sa.getHostCard().getSVar(draw.getParam("NumCards")).contains("ChosenType")) {
            return null;
        }
        final java.util.Map<String, Integer> count = new java.util.HashMap<>();
        for (final Card c : ai.getCreaturesInPlay()) {
            for (final String type : c.getType().getCreatureTypes()) {
                count.merge(type, 1, Integer::sum);
            }
        }
        final int n = count.values().stream().max(Integer::compare).orElse(0);
        if (n < 2 || ai.getLife() - n < DRAW_LIFE_KEPT || n >= ai.getCardsIn(ZoneType.Library).size() || !draw.canTarget(ai)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        draw.resetTargets();
        draw.getTargets().add(ai);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** What the creatures bought back from graveyards must be worth at least (about a good four drop). */
    static final int REANIMATE_WORTH = 250;

    /**
     * "Choose creature and planeswalker cards in graveyards; you take damage equal to their mana values; put them onto
     * the battlefield" (Command the Dreadhorde): ChooseCardAi did not know the shape. Takes the best cards first while
     * the damage keeps LIFE_KEPT life, and casts when they are worth REANIMATE_WORTH. Null for other card choices.
     */
    public static AiAbilityDecision reanimateForLife(final Player ai, final SpellAbility sa) {
        final SpellAbility damage = sa.getSubAbility();
        final SpellAbility back = damage == null ? null : damage.getSubAbility();
        if (sa.getApi() != ApiType.ChooseCard || !sa.usesTargeting() || !"Graveyard".equals(sa.getParam("TgtZone"))
                || damage == null || damage.getApi() != ApiType.DealDamage || !"You".equals(damage.getParam("Defined"))
                || back == null || back.getApi() != ApiType.ChangeZone || !"Battlefield".equals(back.getParam("Destination"))) {
            return null;
        }
        final CardCollection cards = new CardCollection();
        for (final Card c : ai.getGame().getCardsIn(ZoneType.Graveyard)) {
            if (sa.canTarget(c)) {
                cards.add(c);
            }
        }
        cards.sort((a, b) -> Integer.compare(worth(b), worth(a)));
        sa.resetTargets();
        int life = ai.getLife() - LIFE_KEPT;
        int total = 0;
        for (final Card c : cards) {
            if (c.getCMC() <= life && sa.canAddMoreTarget()) {
                sa.getTargets().add(c);
                life -= c.getCMC();
                total += worth(c);
            }
        }
        if (total < REANIMATE_WORTH) {
            sa.resetTargets();
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "New targets for target instant or sorcery spell, then copy it" (Wild Ricochet): ChangeTargetsAi had no logic for
     * an opponent's spell. Targets the opponent's spell worth the most to copy, as copyTargetSpell; Forge's AI chooses
     * the new targets when it resolves. Null for other target changes.
     */
    public static AiAbilityDecision turnAndCopy(final Player ai, final SpellAbility sa) {
        final SpellAbility copy = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChangeTargets || !sa.usesTargeting() || copy == null
                || copy.getApi() != ApiType.CopySpellAbility) {
            return null;
        }
        SpellAbility best = null;
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility s = si.getSpellAbility();
            if (s.isSpell() && s.getActivatingPlayer() != null && s.getActivatingPlayer().isOpponentOf(ai)
                    && sa.canTargetSpellAbility(s) && !NOT_WORTH_COPYING.contains(s.getApi())
                    && (best == null || s.getHostCard().getCMC() > best.getHostCard().getCMC())) {
                best = s;
            }
        }
        sa.resetTargets();
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** The copy half of turnAndCopy: "then copy that spell" copies what its parent retargeted (Wild Ricochet). */
    public static boolean copiesRetargetedSpell(final SpellAbility sa) {
        return sa.getApi() == ApiType.CopySpellAbility && "Targeted".equals(sa.getParam("Defined"))
                && sa.getParent() != null && sa.getParent().getApi() == ApiType.ChangeTargets;
    }

    /** Combat damage coming at it that is worth a card to send elsewhere. */
    static final int SEND_AWAY_DAMAGE = 5;

    /**
     * "Remove all attacking creatures from combat; they attack again, but not you" (Illusionist's Gambit): Forge's AI
     * never cast it. In an opponent's declare blockers step, when the creatures attacking it would deal at least
     * SEND_AWAY_DAMAGE, or all of its life. Null for other removals from combat (Gideon Jura's stays Forge's).
     */
    public static AiAbilityDecision sendAttackElsewhere(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.RemoveFromCombat || !"Valid Creature.attacking".equals(sa.getParam("Defined"))) {
            return null;
        }
        final forge.game.combat.Combat combat = ai.getGame().getCombat();
        if (combat == null || combat.getAttackingPlayer() == null || !combat.getAttackingPlayer().isOpponentOf(ai)
                || !ai.getGame().getPhaseHandler().is(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        int damage = 0;
        for (final Card c : combat.getAttackersOf(ai)) {
            damage += Math.max(0, c.getNetCombatDamage());
        }
        return damage >= SEND_AWAY_DAMAGE || damage >= ai.getLife() ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** Cards a creature's combat damage must draw to be worth the spell. */
    static final int DAMAGE_DRAW_AT_LEAST = 2;

    /**
     * "Whenever target creature you control deals combat damage to a player this turn, draw that many cards" (Hunter's
     * Insight): EffectAi had no logic for it. In its own combat once blockers are declared, it targets its unblocked
     * attacker with the most power, when that power is at least DAMAGE_DRAW_AT_LEAST. Null for other effects.
     */
    public static AiAbilityDecision drawOnCombatDamage(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.Effect || !sa.usesTargeting() || !sa.hasParam("Triggers") || sa.getHostCard() == null) {
            return null;
        }
        final String trigger = sa.getHostCard().getSVar(sa.getParam("Triggers"));
        final String execute = trigger.replaceAll(".*Execute\\$ (\\w+).*", "$1");
        if (!trigger.contains("Mode$ DamageDone") || !trigger.contains("CombatDamage$ True")
                || !sa.getHostCard().getSVar(execute).startsWith("DB$ Draw")) {
            return null;
        }
        final forge.game.combat.Combat combat = ai.getGame().getCombat();
        if (combat == null || !ai.equals(combat.getAttackingPlayer())
                || !ai.getGame().getPhaseHandler().is(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        Card best = null;
        for (final Card c : combat.getAttackers()) {
            if (c.getController().equals(ai) && !combat.isBlocked(c) && sa.canTarget(c)
                    && (best == null || c.getNetCombatDamage() > best.getNetCombatDamage())) {
                best = c;
            }
        }
        if (best == null || best.getNetCombatDamage() < DAMAGE_DRAW_AT_LEAST) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.resetTargets();
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** What the opponents must lose beyond its own loss for a symmetric wipe to be cast (as MARGIN, from batch 1). */
    static int wipeGain(final int theirs, final int mine) {
        return theirs - mine;
    }

    /**
     * "Remove all counters from all permanents and exile all tokens" (Aether Snap): RemoveCounterAll goes to Forge's
     * CannotPlayAi. Casts when the opponents' tokens are worth MARGIN more than its own. Null for other effects.
     */
    public static AiAbilityDecision tokenSnap(final Player ai, final SpellAbility sa) {
        final SpellAbility exile = sa.getSubAbility();
        if (sa.getApi() != ApiType.RemoveCounterAll || exile == null || exile.getApi() != ApiType.ChangeZoneAll
                || !exile.getParamOrDefault("ChangeType", "").contains("token")) {
            return null;
        }
        int mine = 0;
        int theirs = 0;
        for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            if (!c.isToken()) {
                continue;
            }
            if (c.getController().equals(ai)) {
                mine += worth(c);
            } else if (c.getController().isOpponentOf(ai)) {
                theirs += worth(c);
            }
        }
        return wipeGain(theirs, mine) >= MARGIN ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * "X -1/-1 counters on each creature" (Black Sun's Zenith): CountersPutAllAi did not choose X for a curse on every
     * creature. Chooses the X up to what it can pay that kills the most of the opponents' creatures for the least of its
     * own, and casts when that wins by MARGIN. Null for other counters.
     */
    public static AiAbilityDecision shrinkAllX(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.PutCounterAll || !"M1M1".equals(sa.getParam("CounterType"))
                || !"X".equals(sa.getParam("CounterNum")) || !sa.costHasManaX()) {
            return null;
        }
        final CardCollection all = CardLists.getValidCards(ai.getGame().getCardsIn(ZoneType.Battlefield),
                sa.getParamOrDefault("ValidCards", "Creature"), ai, sa.getHostCard(), sa);
        final int most = forge.ai.ComputerUtilCost.setMaxXValue(sa, ai, false);
        int bestX = 0;
        int best = Integer.MIN_VALUE;
        for (int x = 1; x <= most; x++) {
            final int lose = x;
            int mine = 0;
            int theirs = 0;
            for (final Card c : all) {
                if (c.getNetToughness() > lose) {
                    continue;
                }
                if (c.getController().equals(ai)) {
                    mine += worth(c);
                } else if (c.getController().isOpponentOf(ai)) {
                    theirs += worth(c);
                }
            }
            if (wipeGain(theirs, mine) > best) {
                best = wipeGain(theirs, mine);
                bestX = x;
            }
        }
        if (bestX == 0 || best < MARGIN) {
            sa.getRootAbility().setXManaCostPaid(null);
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.getRootAbility().setXManaCostPaid(bestX);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Reveal a creature card from your hand: X damage to each creature your opponents control, X its mana value"
     * (Disaster Radius): DamageAllAi could not count X before the reveal. Counts the biggest creature card in hand and
     * casts when the opponents' creatures that die are worth MARGIN. Null for other damage.
     */
    public static AiAbilityDecision revealedDamageAll(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (sa.getApi() != ApiType.DamageAll || host == null || !sa.hasParam("NumDmg")
                || !host.getSVar(sa.getParam("NumDmg")).startsWith("Revealed$CardManaCost")) {
            return null;
        }
        int damage = 0;
        Card revealed = null;
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            if (c.isCreature() && !c.equals(host) && c.getCMC() > damage) {
                damage = c.getCMC();
                revealed = c;
            }
        }
        // Forge's AI would reveal the creature it least wants (AiCostDecision), so the counted one is planned
        if (revealed != null) {
            REVEAL.put(sa.getRootAbility(), revealed);
        }
        int theirs = 0;
        for (final Card c : CardLists.getValidCards(ai.getGame().getCardsIn(ZoneType.Battlefield),
                sa.getParamOrDefault("ValidCards", "Creature.OppCtrl"), ai, host, sa)) {
            if (c.getController().isOpponentOf(ai) && c.getNetToughness() <= damage) {
                theirs += worth(c);
            }
        }
        return theirs >= MARGIN ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** The creature card revealedDamageAll counted, read when the reveal cost is paid (final review I2). */
    private static final java.util.Map<SpellAbility, Card> REVEAL =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** The creature card revealedDamageAll counted, for the reveal cost to pay with (batch 3 review I2). */
    public static Card plannedReveal(final SpellAbility sa) {
        return sa == null ? null : REVEAL.get(sa.getRootAbility());
    }

    /** Power the opponent's creatures must have over its own for an exchange of armies to be worth it. */
    static final int SWAP_GAIN = 4;

    /**
     * "Untap all creatures you control and target opponent's; exchange control of them until end of turn; they gain
     * haste" (Reins of Power): UntapAllAi had no logic for it. In its own first main phase, targets the opponent whose
     * creatures have the most power, when that is SWAP_GAIN more than its own. Null for other untaps.
     */
    public static AiAbilityDecision swapArmies(final Player ai, final SpellAbility sa) {
        final SpellAbility gain = sa.getSubAbility();
        if (sa.getApi() != ApiType.UntapAll || !sa.usesTargeting() || gain == null || gain.getApi() != ApiType.GainControl
                || !gain.getParamOrDefault("AllValid", "").contains("TargetedPlayerCtrl")) {
            return null;
        }
        if (!ai.getGame().getPhaseHandler().is(forge.game.phase.PhaseType.MAIN1, ai)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        int mine = 0;
        for (final Card c : ai.getCreaturesInPlay()) {
            mine += Math.max(0, c.getNetPower());
        }
        Player best = null;
        int bestPower = 0;
        for (final Player p : ai.getOpponents()) {
            int power = 0;
            for (final Card c : p.getCreaturesInPlay()) {
                power += Math.max(0, c.getNetPower());
            }
            if (sa.canTarget(p) && power > bestPower) {
                best = p;
                bestPower = power;
            }
        }
        if (best == null || bestPower < mine + SWAP_GAIN) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.resetTargets();
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** The gain control halves of an exchange of armies (Reins of Power), judged as a whole by swapArmies. */
    public static boolean partOfSwap(final SpellAbility sa) {
        final SpellAbility root = sa.getRootAbility();
        return sa.getApi() == ApiType.GainControl && root != sa && root.getApi() == ApiType.UntapAll
                && root.getSubAbility() != null && root.getSubAbility().getApi() == ApiType.GainControl
                && root.getSubAbility().getParamOrDefault("AllValid", "").contains("TargetedPlayerCtrl");
    }

    /**
     * "Exile all creatures you control; at the next end step, reveal and put that many creatures from your library"
     * (Synthetic Destiny): ChangeZoneAllAi had no logic for exiling its own creatures. Casts in answer to a spell or
     * ability that would destroy at least two of them. Null for other zone changes.
     */
    public static AiAbilityDecision hideFromWipe(final Player ai, final SpellAbility sa) {
        final SpellAbility later = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChangeZoneAll || !"Creature.YouCtrl".equals(sa.getParam("ChangeType"))
                || !"Exile".equals(sa.getParam("Destination")) || later == null || later.getApi() != ApiType.DelayedTrigger) {
            return null;
        }
        // Forge's predictThreatenedObjects sees targeted removal, not a wipe: the opponents' wipes on the stack are
        // counted here (Wrath of God's ValidCards).
        int threatened = 0;
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility s = si.getSpellAbility();
            if (s.getActivatingPlayer() == null || !s.getActivatingPlayer().isOpponentOf(ai)
                    || (s.getApi() != ApiType.DestroyAll && s.getApi() != ApiType.SacrificeAll) || !s.hasParam("ValidCards")) {
                continue;
            }
            threatened += CardLists.getValidCards(ai.getCreaturesInPlay(), s.getParam("ValidCards"), s.getActivatingPlayer(),
                    s.getHostCard(), s).size();
        }
        return threatened >= 2 ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * "Each creature deals damage to itself equal to its power" (Wave of Reckoning): DamageEachAi had no logic for it.
     * A creature dies when its power is at least its toughness; casts when the opponents lose MARGIN more than it does.
     * Null for other damage.
     */
    public static AiAbilityDecision selfDamageAll(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.EachDamage || !"True".equals(sa.getParam("EachToItself"))) {
            return null;
        }
        int mine = 0;
        int theirs = 0;
        for (final Card c : CardLists.getValidCards(ai.getGame().getCardsIn(ZoneType.Battlefield),
                sa.getParamOrDefault("ValidCards", "Creature"), ai, sa.getHostCard(), sa)) {
            if (c.getNetPower() <= 0 || c.getNetPower() < c.getNetToughness() || c.hasKeyword(forge.game.keyword.Keyword.INDESTRUCTIBLE)) {
                continue;
            }
            if (c.getController().equals(ai)) {
                mine += worth(c);
            } else if (c.getController().isOpponentOf(ai)) {
                theirs += worth(c);
            }
        }
        return wipeGain(theirs, mine) >= MARGIN ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * "You get four energy, then may pay energy equal to target artifact or creature's mana value to gain control of
     * it" (Confiscation Coup): CountersPutAi saw only energy for itself. Targets the opponents' best artifact or creature
     * the energy pays for. Null for other counters.
     */
    public static AiAbilityDecision energyTheft(final Player ai, final SpellAbility sa) {
        final SpellAbility take = sa.getSubAbility();
        if (sa.getApi() != ApiType.PutCounter || !"ENERGY".equals(sa.getParam("CounterType")) || take == null
                || take.getApi() != ApiType.GainControl || !take.usesTargeting()) {
            return null;
        }
        final int energy = ai.getCounters(forge.game.card.CounterEnumType.ENERGY)
                + forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParamOrDefault("CounterNum", "0"), sa);
        take.setActivatingPlayer(ai);
        Card best = null;
        for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            if (c.getController().isOpponentOf(ai) && c.getCMC() <= energy && take.canTarget(c)
                    && (best == null || worth(c) > worth(best))) {
                best = c;
            }
        }
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        take.resetTargets();
        take.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** "A token for each creature the target players control": the count waits for the targets. */
    public static boolean countsTargetedPlayersCreatures(final SpellAbility sa) {
        return sa.getApi() == ApiType.Token && sa.usesTargeting() && sa.hasParam("TokenAmount") && sa.getHostCard() != null
                && sa.getHostCard().getSVar(sa.getParam("TokenAmount")).contains("TargetedPlayerCtrl");
    }

    /** Tokens a spell must make to be worth casting. */
    static final int TOKENS_AT_LEAST = 2;

    /**
     * "A token for each creature the target opponents control" (Call the Coppercoats, strive): TokenAi counted none
     * before choosing targets. Targets the opponent with the most creatures, when that makes TOKENS_AT_LEAST. Null for
     * other tokens.
     */
    public static AiAbilityDecision tokensPerOpposingCreature(final Player ai, final SpellAbility sa) {
        if (!countsTargetedPlayersCreatures(sa)) {
            return null;
        }
        Player best = null;
        for (final Player p : ai.getOpponents()) {
            if (sa.canTarget(p) && (best == null || p.getCreaturesInPlay().size() > best.getCreaturesInPlay().size())) {
                best = p;
            }
        }
        if (best == null || best.getCreaturesInPlay().size() < TOKENS_AT_LEAST) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.resetTargets();
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * Damage Forge's DamageDealAi misjudged. Radiance (Cleansing Beam: 2 to the target and each creature sharing a color
     * with it): it chose the target alone, burning its own creatures of that color too; now the target whose shared
     * colors kill MARGIN more of the opponents' creatures than its own. Damage paid in life and divided (Fire Covenant):
     * it never cast it; now the opponents' best creatures, each given its toughness, while the life keeps LIFE_KEPT.
     * Null for other damage.
     */
    public static AiAbilityDecision taughtDamage(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.DealDamage || !sa.usesTargeting()) {
            return null;
        }
        final AiAbilityDecision sacrificed = sacrificeFor(ai, sa);
        if (sacrificed != null) {
            return sacrificed;
        }
        if ("True".equals(sa.getParam("Radiance"))) {
            final int dmg = forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParamOrDefault("NumDmg", "0"), sa);
            Card best = null;
            int bestGain = Integer.MIN_VALUE;
            for (final Card t : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
                if (!t.isCreature() || !sa.canTarget(t) || !t.getController().isOpponentOf(ai)) {
                    continue;
                }
                int mine = 0;
                int theirs = 0;
                for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
                    if (!c.isCreature() || (!c.equals(t) && !c.getColor().sharesColorWith(t.getColor()))
                            || c.getNetToughness() - c.getDamage() > dmg) {
                        continue;
                    }
                    if (c.getController().equals(ai)) {
                        mine += worth(c);
                    } else if (c.getController().isOpponentOf(ai)) {
                        theirs += worth(c);
                    }
                }
                if (theirs - mine > bestGain) {
                    bestGain = theirs - mine;
                    best = t;
                }
            }
            if (best == null || bestGain < MARGIN) {
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            sa.resetTargets();
            sa.getTargets().add(best);
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        if (sa.hasParam("DividedAsYouChoose") && sa.getPayCosts() != null && paysLifeX(sa)) {
            final CardCollection theirs = CardLists.filter(ai.getGame().getCardsIn(ZoneType.Battlefield),
                    c -> c.isCreature() && c.getController().isOpponentOf(ai) && sa.canTarget(c));
            theirs.sort((a, b) -> Integer.compare(worth(b), worth(a)));
            int life = ai.getLife() - LIFE_KEPT;
            int x = 0;
            int gain = 0;
            sa.resetTargets();
            for (final Card c : theirs) {
                final int need = Math.max(1, c.getNetToughness() - c.getDamage());
                if (need <= life && sa.canAddMoreTarget()) {
                    sa.getTargets().add(c);
                    sa.addDividedAllocation(c, need);
                    life -= need;
                    x += need;
                    gain += worth(c);
                }
            }
            if (x == 0 || gain < MARGIN) {
                sa.resetTargets();
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            sa.setXManaCostPaid(x);
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        return null;
    }

    /** Instants and sorceries its graveyard must hold for flashback to all of them to be worth a card. */
    static final int FLASHBACK_AT_LEAST = 2;

    /**
     * PumpAll shapes Forge's PumpAllAi did not value. Flashback for the instants and sorceries in its graveyard (Past in
     * Flames): casts with FLASHBACK_AT_LEAST of them there. +0/+N and reach for its creatures (Tower Defense): casts
     * when an opponent attacks it with a flier and it has an untapped creature that cannot block one now. Null for
     * other pumps.
     */
    public static AiAbilityDecision taughtPumpAll(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.PumpAll) {
            return null;
        }
        final String kw = sa.getParamOrDefault("KW", "");
        if (kw.contains("Flashback") && "Graveyard".equals(sa.getParam("PumpZone"))) {
            final int spells = CardLists.filter(ai.getCardsIn(ZoneType.Graveyard), c -> c.isInstant() || c.isSorcery()).size();
            return spells >= FLASHBACK_AT_LEAST ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                    : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        if (kw.contains("Reach") && "Creature.YouCtrl".equals(sa.getParam("ValidCards"))) {
            final forge.game.combat.Combat combat = ai.getGame().getCombat();
            if (combat == null || combat.getAttackingPlayer() == null || !combat.getAttackingPlayer().isOpponentOf(ai)) {
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            final boolean flier = combat.getAttackersOf(ai).anyMatch(c -> c.hasKeyword(forge.game.keyword.Keyword.FLYING));
            final boolean grounded = ai.getCreaturesInPlay().anyMatch(c -> c.isUntapped()
                    && !c.hasKeyword(forge.game.keyword.Keyword.FLYING) && !c.hasKeyword(forge.game.keyword.Keyword.REACH));
            return flier && grounded ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                    : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        return null;
    }

    /**
     * An ability that destroys every nonland permanent but those marked (Oblivion Stone): DestroyAllAi refused it. Casts
     * when the opponents lose MARGIN more than it does. Null for spells and other wipes.
     */
    public static AiAbilityDecision permanentWipe(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.DestroyAll || sa.isSpell() || !sa.getParamOrDefault("ValidCards", "").startsWith("Permanent")) {
            return null;
        }
        int mine = 0;
        int theirs = 0;
        for (final Card c : CardLists.getValidCards(ai.getGame().getCardsIn(ZoneType.Battlefield), sa.getParam("ValidCards"),
                ai, sa.getHostCard(), sa)) {
            if (c.equals(sa.getHostCard())) {
                continue;
            }
            if (c.getController().equals(ai)) {
                mine += worth(c);
            } else if (c.getController().isOpponentOf(ai)) {
                theirs += worth(c);
            }
        }
        return theirs - mine >= MARGIN ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** "Remove all counters" following a permanent wipe (Oblivion Stone's fate counters): part of the wipe's decision. */
    public static boolean cleanupAfterWipe(final SpellAbility sa) {
        return sa.getApi() == ApiType.RemoveCounterAll && sa.getParent() != null && sa.getParent().getApi() == ApiType.DestroyAll;
    }

    /** A sacrifice of its own source that the ability's decision already weighed: a wheel, a permanent wipe. */
    public static boolean sacrificeItselfWeighed(final SpellAbility sa) {
        if (sa == null || sa.isSpell()) {
            return false;
        }
        final SpellAbility draw = sa.getSubAbility();
        final boolean wheel = sa.getApi() == ApiType.Discard && "Hand".equals(sa.getParam("Mode"))
                && "Player".equals(sa.getParam("Defined")) && draw != null && draw.getApi() == ApiType.Draw;
        final boolean wipe = sa.getApi() == ApiType.DestroyAll && sa.getParamOrDefault("ValidCards", "").startsWith("Permanent");
        // batch 4: casting what it exiled is the point of sacrificing it (Izzet Chemister)
        // final review: only when the exiled cards' mana values add up to more than the card's own
        final boolean castExiled = sa.getApi() == ApiType.Play && sa.getParamOrDefault("Valid", "").contains("ExiledWithSource")
                && sa.getHostCard().getGame().getCardsIn(ZoneType.Exile).stream()
                        .filter(c -> sa.getHostCard().equals(c.getExiledWith())).mapToInt(Card::getCMC).sum() > sa.getHostCard().getCMC();
        // batch 4: sacrificeItselfToRemove chose a target of at least its own mana value (Kami of Ancient Law); final
        // round 5: also as a charm's chosen mode (Cankerbloom: destroy an artifact or an enchantment)
        boolean removes = false;
        final java.util.List<SpellAbility> steps = new java.util.ArrayList<>();
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            steps.add(s);
        }
        if (sa.getChosenList() != null) {
            steps.addAll(sa.getChosenList()); // a charm's modes are kept apart from its chain until it resolves
        }
        for (final SpellAbility step : steps) {
            if (removes) {
                break;
            }
            removes = (step.getApi() == ApiType.Destroy || step.getApi() == ApiType.Pump && step.isCurse())
                    && step.getTargets() != null && step.getTargets().getTargetCards().anyMatch(t -> t.getCMC() >= sa.getHostCard().getCMC()
                    && t.getController().isOpponentOf(sa.getActivatingPlayer()));
        }
        return wheel || wipe || castExiled || removes;
    }

    /** The sacrifice each decision of sacrificeFor chose, for the cost payment to make (as movePlanned, batch 1). */
    private static final java.util.Map<SpellAbility, Card> SACRIFICE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** The card sacrificeFor chose to sacrifice for this ability, or null. */
    public static Card plannedSacrifice(final SpellAbility sa) {
        return sa == null ? null : SACRIFICE.get(sa.getRootAbility());
    }

    /** A pump with nothing to pump, used only to target a player for what follows (Recurring Insight, Suffer the Past). */
    public static boolean carriesPlayerTarget(final SpellAbility sa) {
        final SpellAbility next = sa.getSubAbility();
        if (sa.getApi() != ApiType.Pump || !sa.usesTargeting() || next == null || sa.hasParam("KW")
                || sa.hasParam("NumAtt") || sa.hasParam("NumDef") || !sa.getTargetRestrictions().canTgtPlayer()
                || sa.getTargetRestrictions().canTgtCreature()) {
            return false;
        }
        // only the two shapes playerTargetCarrier decides: a draw counted from the target's hand, a graveyard exile for X
        final boolean handDraw = next.getApi() == ApiType.Draw && sa.getHostCard()
                .getSVar(next.getParamOrDefault("NumCards", "")).contains("TargetedPlayer$CardsInHand");
        final boolean graveDrain = next.getApi() == ApiType.ChangeZone && "Graveyard".equals(next.getParam("Origin"))
                && sa.costHasManaX();
        return handDraw || graveDrain;
    }

    /**
     * "Draw cards equal to the number of cards in target opponent's hand" (Recurring Insight) and "exile X cards from
     * target player's graveyard; that player loses that much life, you gain it" (Suffer the Past): Forge's PumpAi saw a
     * combat trick with nothing to pump. The draw targets the opponent with the most cards in hand, two or more. The
     * drain targets the opponent it can drain out of the game, else the one with the most cards in their graveyard,
     * three or more, paying X for that many. Null for other pumps.
     */
    public static AiAbilityDecision playerTargetCarrier(final Player ai, final SpellAbility sa) {
        if (!carriesPlayerTarget(sa)) {
            return null;
        }
        final SpellAbility next = sa.getSubAbility();
        sa.resetTargets();
        if (next.getApi() == ApiType.Draw) {
            final Player most = ai.getOpponents().filter(sa::canTarget)
                    .max(java.util.Comparator.comparingInt(p -> p.getCardsIn(ZoneType.Hand).size()));
            if (most == null || most.getCardsIn(ZoneType.Hand).size() < 2) {
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            sa.getTargets().add(most);
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        if (next.getApi() == ApiType.ChangeZone && "Graveyard".equals(next.getParam("Origin")) && sa.costHasManaX()) {
            final int maxX = forge.ai.ComputerUtilCost.setMaxXValue(sa, ai, false);
            Player best = null;
            int bestX = 0;
            for (final Player p : ai.getOpponents()) {
                if (!sa.canTarget(p)) {
                    continue;
                }
                final int x = Math.min(maxX, p.getCardsIn(ZoneType.Graveyard).size());
                final boolean lethal = x > 0 && x >= p.getLife();
                if (lethal || x > bestX) {
                    best = p;
                    bestX = x;
                    if (lethal) {
                        break;
                    }
                }
            }
            if (best == null || bestX < 3 && bestX < best.getLife()) {
                sa.setXManaCostPaid(null);
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            sa.setXManaCostPaid(bestX);
            sa.getTargets().add(best);
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        return null;
    }

    /** The instant or sorcery in cards worth recasting most: the highest mana value, never a wipe (NOT_WORTH_COPYING). */
    static Card bestToRecast(final Iterable<Card> cards, final SpellAbility sa) {
        Card best = null;
        for (final Card c : cards) {
            if (!sa.canTarget(c) || !(c.isInstant() || c.isSorcery()) || c.getFirstSpellAbility() == null
                    || NOT_WORTH_COPYING.contains(c.getFirstSpellAbility().getApi())) {
                continue;
            }
            if (best == null || c.getCMC() > best.getCMC()) {
                best = c;
            }
        }
        return best;
    }

    /**
     * Recasting instants and sorceries from graveyards: "exile target instant or sorcery card from a graveyard, then cast
     * a copy" (Mizzix's Mastery; Spelltwine, one from its graveyard and one from an opponent's) and "cast target instant
     * or sorcery from an opponent's graveyard" (Memory Plunder). Forge's AI chose no target, or a wipe that hit its own
     * board. Each target is the best spell its zone allows that is not a wipe; holds when one is missing. Null for other
     * abilities.
     */
    public static AiAbilityDecision recastBest(final Player ai, final SpellAbility sa) {
        final boolean plunder = sa.getApi() == ApiType.Play && "Graveyard".equals(sa.getParam("TgtZone"));
        boolean exileThenPlay = false;
        if (sa.getApi() == ApiType.ChangeZone && "Graveyard".equals(sa.getParam("Origin"))
                && "Exile".equals(sa.getParam("Destination"))) {
            for (SpellAbility part = sa.getSubAbility(); part != null; part = part.getSubAbility()) {
                exileThenPlay |= part.getApi() == ApiType.Play && "Remembered".equals(part.getParam("Defined"));
            }
        }
        if (!sa.usesTargeting() || !(plunder || exileThenPlay) || !sa.isSpell()) {
            return null;
        }
        for (SpellAbility part = sa; part != null; part = part.getSubAbility()) {
            if (!part.usesTargeting() || part != sa && !(part.getApi() == ApiType.ChangeZone
                    && "Graveyard".equals(part.getParam("Origin")))) {
                continue;
            }
            part.resetTargets();
            final Card best = bestToRecast(ai.getGame().getCardsIn(ZoneType.Graveyard), part);
            if (best == null) {
                sa.resetTargets();
                return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
            }
            part.getTargets().add(best);
        }
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** Total power a borrowed army must bring (Call for Aid). */
    static final int BORROWED_POWER = 6;

    /**
     * "Gain control of all creatures target opponent controls until end of turn; untap them; they gain haste" (Call for
     * Aid): Forge's AI found no target. In its own turn before attackers, targets the opponent whose creatures have the
     * most power, at least BORROWED_POWER; holds otherwise. Null for other control effects.
     */
    public static AiAbilityDecision borrowArmy(final Player ai, final SpellAbility sa) {
        // not an exchange of armies (Twist Allegiance gives its own creatures away too)
        if (sa.getApi() != ApiType.GainControl || !sa.usesTargeting() || !sa.hasParam("AllValid")
                || !"EOT".equals(sa.getParam("LoseControl"))
                || sa.getSubAbility() != null && sa.getSubAbility().getApi() == ApiType.GainControl) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        sa.resetTargets();
        if (!ph.isPlayerTurn(ai) || !ph.getPhase().isBefore(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS)) {
            return new AiAbilityDecision(0, AiPlayDecision.AnotherTime);
        }
        Player best = null;
        int power = 0;
        for (final Player p : ai.getOpponents()) {
            int sum = 0;
            for (final Card c : p.getCreaturesInPlay()) {
                sum += Math.max(0, c.getNetPower());
            }
            // final review: someone else must be left to attack ("you can't attack that player this turn")
            final boolean another = ai.getOpponents().anyMatch(o -> !o.equals(p) && o.isInGame() && o.getLife() > 0);
            if (sa.canTarget(p) && sum > power && another) {
                best = p;
                power = sum;
            }
        }
        if (best == null || power < BORROWED_POWER) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** A creature this valuable is worth sending to the bottom for a random one (Proteus Staff). */
    static final int POLYMORPH_WORTH = 250;

    /**
     * "Put target creature on the bottom of its owner's library; that player reveals until a creature and puts it onto
     * the battlefield" (Proteus Staff): Forge's AI only looked at its own creatures. Targets the opponents' best creature
     * when it is worth POLYMORPH_WORTH or more (ComputerUtilCard.evaluateCreature), as the random creature that replaces
     * it is likely worse; holds otherwise. Null for other moves.
     */
    public static AiAbilityDecision polymorphAway(final Player ai, final SpellAbility sa) {
        final SpellAbility dig = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChangeZone || !"Battlefield".equals(sa.getParam("Origin"))
                || !"Library".equals(sa.getParam("Destination")) || !sa.usesTargeting() || dig == null
                || dig.getApi() != ApiType.DigUntil || !"TargetedController".equals(dig.getParam("Defined"))) {
            return null;
        }
        final Card best = ComputerUtilCard.getBestCreatureAI(CardLists.filter(ai.getOpponents().getCreaturesInPlay(),
                sa::canTarget));
        sa.resetTargets();
        if (best == null || ComputerUtilCard.evaluateCreature(best) < POLYMORPH_WORTH) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** What creatures with toughness at most dmg are worth for each side: {theirs, mine}. */
    static int[] killedBy(final Player ai, final Iterable<Card> creatures, final java.util.function.ToIntFunction<Card> dmg) {
        return killedBy(ai, creatures, dmg, true);
    }

    /** As above; -1/-1 counters (run 11) kill an indestructible creature too, so they pass indestructibleSaves false. */
    static int[] killedBy(final Player ai, final Iterable<Card> creatures, final java.util.function.ToIntFunction<Card> dmg,
            final boolean indestructibleSaves) {
        final int[] out = new int[2];
        for (final Card c : creatures) {
            if (!c.isCreature() || (indestructibleSaves && c.hasKeyword(forge.game.keyword.Keyword.INDESTRUCTIBLE))
                    || c.getNetToughness() > dmg.applyAsInt(c)) {
                continue;
            }
            if (c.getController().equals(ai)) {
                out[1] += worth(c);
            } else if (c.getController().isOpponentOf(ai)) {
                out[0] += worth(c);
            }
        }
        return out;
    }

    /**
     * "For each player, deal damage to that player and each creature they control equal to the creatures they control"
     * (Incite Rebellion): Forge's AI cast it whatever it hit. Casts when the opponents' creatures it kills are worth
     * MARGIN more than its own and its own life stays above LIFE_KEPT. Null for other spells.
     */
    public static AiAbilityDecision eachPlayerOwnCount(final Player ai, final SpellAbility sa) {
        final SpellAbility repeat = sa.getAdditionalAbility("RepeatSubAbility");
        if (repeat == null || !sa.hasParam("RepeatPlayers") || repeat.getApi() != ApiType.DamageAll
                || !"Remembered".equals(repeat.getParam("ValidPlayers"))
                || !sa.getHostCard().getSVar(repeat.getParamOrDefault("NumDmg", "")).contains("RememberedPlayerCtrl")) {
            return null;
        }
        final int[] killed = killedBy(ai, ai.getGame().getCardsIn(ZoneType.Battlefield),
                c -> c.getController().getCreaturesInPlay().size());
        final boolean worth = killed[0] - killed[1] >= MARGIN && ai.getLife() - ai.getCreaturesInPlay().size() > LIFE_KEPT;
        return new AiAbilityDecision(worth ? 100 : 0, worth ? AiPlayDecision.WillPlay : AiPlayDecision.CantPlayAi);
    }

    /**
     * Run 12: a targeted life loss whose amount is what its cost sacrifices (Wall of Limbs: itself; Starlit Sanctum: a
     * Cleric) reads 0 before paying, so Forge's AI never used it. The opponent with the least life that a sacrifice
     * kills, when it can be targeted and can lose the game; null otherwise, so nothing short of lethal is changed. The
     * card to sacrifice is planned for the cost payment (plannedSacrifice): the least valuable one still lethal, among
     * those the cost can take (run 12's final review: the payment otherwise took the cheapest card, not the one
     * counted).
     */
    public static Player lethalBySacrifice(final Player ai, final SpellAbility sa, final String amountStr) {
        final Card host = sa.getHostCard();
        final String svar = host == null || amountStr == null ? "" : host.getSVar(amountStr);
        final boolean power = svar.startsWith("Sacrificed$CardPower");
        if (!power && !svar.startsWith("Sacrificed$CardToughness") || !sa.usesTargeting() || sa.getPayCosts() == null) {
            return null;
        }
        final CardCollection can = new CardCollection();
        for (final forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostSacrifice sac) {
                can.addAll(sac.payCostFromSource() ? new CardCollection(host)
                        : CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), sac.getType().split(";"), ai, host, sa));
            }
        }
        final java.util.function.ToIntFunction<Card> size = c -> power ? c.getNetPower() : c.getNetToughness();
        final CardCollection takeable = CardLists.filter(can, forge.game.card.CardPredicates.canBeSacrificedBy(sa, false));
        int best = 0;
        for (final Card c : takeable) {
            best = Math.max(best, size.applyAsInt(c));
        }
        Player dies = null;
        for (final Player opp : ai.getOpponents()) {
            if (best > 0 && opp.getLife() <= best && opp.canLoseLife() && !opp.cantLoseForZeroOrLessLife()
                    && sa.canTarget(opp) && (dies == null || opp.getLife() < dies.getLife())) {
                dies = opp;
            }
        }
        if (dies == null) {
            return null;
        }
        Card pay = null;
        for (final Card c : takeable) {
            if (size.applyAsInt(c) >= dies.getLife() && (pay == null || worth(c) < worth(pay))) {
                pay = c;
            }
        }
        SACRIFICE.put(sa.getRootAbility(), pay);
        return dies;
    }

    /**
     * Run 11: the land drops worth weighing, without those clearly worse than another in hand. A second Urza land of a
     * kind it already controls loses to one of a kind it lacks (Urza's Mine, Power-Plant, Tower: the set makes seven);
     * a land whose every mana ability needs more lands than it will control after this drop (Temple of the False God
     * below five) loses to a land that taps. The list as it was when neither applies; never empty.
     */
    public static CardCollection landDropsWorthIt(final Player ai, final CardCollection lands) {
        final java.util.Set<String> held = new java.util.HashSet<>();
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            final String kind = urzaKind(c);
            if (kind != null) {
                held.add(kind);
            }
        }
        CardCollection out = lands;
        if (lands.anyMatch(c -> urzaKind(c) != null && !held.contains(urzaKind(c)))) {
            out = CardLists.filter(out, c -> urzaKind(c) == null || !held.contains(urzaKind(c)));
        }
        final CardCollection live = CardLists.filter(out, c -> c.getManaAbilities().anyMatch(m -> tapsAfterDrop(ai, c, m)));
        if (!live.isEmpty()) {
            out = CardLists.filter(out, c -> c.getManaAbilities().isEmpty() || live.contains(c));
        }
        return out.isEmpty() ? lands : out;
    }

    /** Mine, Power-Plant or Tower for an Urza's land; null for other cards. */
    private static String urzaKind(final Card c) {
        if (!c.isLand() || !c.getType().hasSubtype("Urza's")) {
            return null;
        }
        for (final String kind : new String[] {"Mine", "Power-Plant", "Tower"}) {
            if (c.getType().hasSubtype(kind)) {
                return kind;
            }
        }
        return null;
    }

    /**
     * Whether a land's mana ability meets its own IsPresent condition once that land is played (Temple: five lands). It
     * reads only a count of its controller's battlefield; a condition naming more (PresentPlayer, PresentZone,
     * PresentDefined, IsPresent2) counts as met, so such a land is left to Forge's own choice (run 11's final review).
     */
    private static boolean tapsAfterDrop(final Player ai, final Card land, final SpellAbility mana) {
        if (!mana.hasParam("IsPresent") || mana.hasParam("PresentPlayer") || mana.hasParam("PresentZone")
                || mana.hasParam("PresentDefined") || mana.hasParam("IsPresent2")) {
            return true;
        }
        final String valid = mana.getParam("IsPresent");
        final String compare = mana.getParamOrDefault("PresentCompare", "GE1");
        int count = CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), valid, ai, land, mana).size();
        if (land.isValid(valid, ai, land, mana)) {
            count++;
        }
        final int right = forge.game.ability.AbilityUtils.calculateAmount(land, compare.substring(2), mana);
        return forge.util.Expressions.compare(count, compare, right);
    }

    /**
     * A trigger of the card itself entering the battlefield: "Card.Self", or (run 11) a narrowed self such as
     * "Card.wasCastFromYourHandByYou+Self" (Deathbringer Regent, Reiver Demon). A "cast from your hand" self is false
     * when the card is cast from elsewhere (a commander from the command zone): the trigger will not fire.
     */
    static boolean selfEnters(final forge.game.trigger.Trigger t) {
        final String valid = t.getParamOrDefault("ValidCard", "");
        if (valid.contains("wasCastFromYourHand") && !t.getHostCard().isInZone(ZoneType.Hand)) {
            return false;
        }
        return t.getMode() == forge.game.trigger.TriggerType.ChangesZone && "Battlefield".equals(t.getParam("Destination"))
                && ("Card.Self".equals(valid) || valid.endsWith("+Self"));
    }

    /**
     * Run 11: false when the trigger's own condition fails on today's board (Deathbringer Regent wipes only with five
     * other creatures out), so a wipe that will not happen is not weighed. It reads only a battlefield count, the card
     * itself included when it matches (it is on the battlefield when its enter condition is checked); a condition naming
     * more (PresentZone, PresentDefined, IsPresent2) counts as met, so the wipe is weighed as before run 11.
     */
    static boolean wouldTrigger(final forge.game.trigger.Trigger t, final forge.game.Game game) {
        if (!t.hasParam("IsPresent") || t.hasParam("PresentZone") || t.hasParam("PresentDefined") || t.hasParam("IsPresent2")) {
            return true;
        }
        // Trigger.requirementsCheck refuses outside a game's play stage and checks far more; this reads only the
        // battlefield count the condition names, as CardTraitBase.meetsCommonRequirements does
        final Card host = t.getHostCard();
        final Player you = host.getController();
        final String who = t.getParamOrDefault("PresentPlayer", "Any");
        final CardCollection seen = new CardCollection();
        for (final Card c : game.getCardsIn(ZoneType.Battlefield)) {
            final boolean mine = c.getController().equals(you);
            if ("Any".equals(who) || ("You".equals(who) && mine) || ("Opponent".equals(who) && c.getController().isOpponentOf(you))) {
                seen.add(c);
            }
        }
        final String compare = t.getParamOrDefault("PresentCompare", "GE1");
        int count = CardLists.getValidCards(seen, t.getParam("IsPresent"), you, host, t).size();
        if (!host.isInZone(ZoneType.Battlefield) && !"Opponent".equals(who) && host.isValid(t.getParam("IsPresent"), you, host, t)) {
            count++;
        }
        final int right = forge.game.ability.AbilityUtils.calculateAmount(host, compare.substring(2), t);
        return forge.util.Expressions.compare(count, compare, right);
    }

    /**
     * An amount in a trigger of a creature about to be cast. Run 11: a count of the cards it controls of a kind it is
     * itself (Thundercloud Shaman: its Giants) counts it too, as it is on the battlefield when the trigger resolves.
     */
    static int enterAmount(final Card host, final SpellAbility s, final String param) {
        final String value = s.getParamOrDefault(param, "1");
        int n = forge.game.ability.AbilityUtils.calculateAmount(host, value, s);
        final java.util.regex.Matcher m = java.util.regex.Pattern.compile("^Count\\$Valid (\\S+)$").matcher(host.getSVar(value));
        if (m.find() && host.isValid(m.group(1), host.getController(), host, s)) {
            n++;
        }
        return n;
    }

    /**
     * A creature whose enters trigger deals damage to each creature (Magma Giant: 2 to each creature and player):
     * Forge's AI cast it whatever the damage killed. Holds when its own creatures that die are worth more than the
     * opponents'. Run 11: also -1/-1 counters on each creature as it enters (Soul Snuffers) or at each of its upkeeps
     * (Midnight Banshee), and damage counted from its board (Thundercloud Shaman). Every such trigger of the card is
     * weighed, the card itself among the creatures hit; an upkeep trigger is weighed for one upkeep. Null otherwise, to
     * let Forge decide.
     */
    public static AiAbilityDecision enterDamageAll(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (!sa.isSpell() || !host.isCreature()) {
            return null;
        }
        boolean found = false;
        final int[] total = new int[2];
        for (final forge.game.trigger.Trigger t : host.getTriggers()) {
            final boolean upkeep = t.getMode() == forge.game.trigger.TriggerType.Phase && "Upkeep".equals(t.getParam("Phase"))
                    && "You".equals(t.getParam("ValidPlayer"));
            if (!(selfEnters(t) || upkeep) || !t.hasParam("Execute") || !wouldTrigger(t, ai.getGame())) {
                continue;
            }
            final SpellAbility s = t.ensureAbility();
            if (s == null || !s.getParamOrDefault("ValidCards", "").startsWith("Creature")) {
                continue;
            }
            final boolean damage = !upkeep && s.getApi() == ApiType.DamageAll;
            final boolean shrink = s.getApi() == ApiType.PutCounterAll && "M1M1".equals(s.getParam("CounterType"));
            if (!damage && !shrink) {
                continue;
            }
            final int n = enterAmount(host, s, damage ? "NumDmg" : "CounterNum");
            // only the creatures it hits (Cloudthresher: fliers; Midnight Banshee: nonblack)
            final CardCollection hit = CardLists.getValidCards(ai.getGame().getCardsIn(ZoneType.Battlefield),
                    s.getParam("ValidCards"), ai, host, s);
            // the card itself, on the battlefield by then (run 11's final review)
            if (!hit.contains(host) && host.isValid(s.getParam("ValidCards"), ai, host, s)) {
                hit.add(host);
            }
            final int[] killed = killedBy(ai, hit, c -> n, damage);
            total[0] += killed[0];
            total[1] += killed[1];
            found = true;
        }
        return found && total[1] > total[0] ? new AiAbilityDecision(0, AiPlayDecision.BadEtbEffects) : null;
    }

    /**
     * "Each player exiles the artifact cards in their graveyard, sacrifices the artifacts they control, then returns the
     * exiled cards" (Scrap Mastery): Forge's AI cast it whatever came back. Casts when what it gets back is worth MARGIN
     * more than what it gives up, and more than the opponents together gain. Null for other moves.
     */
    public static AiAbilityDecision artifactSwapAll(final Player ai, final SpellAbility sa) {
        final SpellAbility sac = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChangeZoneAll || !"Artifact".equals(sa.getParam("ChangeType"))
                || !"Graveyard".equals(sa.getParam("Origin")) || sac == null || sac.getApi() != ApiType.SacrificeAll
                || !"Artifact".equals(sac.getParam("ValidCards"))) {
            return null;
        }
        int mine = 0;
        int theirs = 0;
        for (final Player p : ai.getGame().getPlayers()) {
            int gain = 0;
            for (final Card c : p.getCardsIn(ZoneType.Graveyard)) {
                gain += c.isArtifact() ? worth(c) : 0;
            }
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                gain -= c.isArtifact() ? worth(c) : 0;
            }
            if (p.equals(ai)) {
                mine = gain;
            } else if (p.isOpponentOf(ai)) {
                theirs += Math.max(0, gain);
            }
        }
        final boolean worth = mine >= MARGIN && mine > theirs;
        return new AiAbilityDecision(worth ? 100 : 0, worth ? AiPlayDecision.WillPlay : AiPlayDecision.CantPlayAi);
    }

    /**
     * Join forces milling (Shared Trauma: each player pays any amount, then each player mills the total): Forge's AI cast
     * it even when it would mill itself out. Casts only when an opponent's library is no bigger than the mana it can
     * pay and its own library holds at least five more. Null for other spells.
     */
    public static AiAbilityDecision joinForcesMill(final Player ai, final SpellAbility sa) {
        final SpellAbility repeat = sa.getAdditionalAbility("RepeatSubAbility");
        final SpellAbility mill = sa.getSubAbility();
        if (repeat == null || repeat.getApi() != ApiType.ChooseNumber || mill == null || mill.getApi() != ApiType.Mill
                || !"Player".equals(mill.getParam("Defined"))) {
            return null;
        }
        final int mana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(ai, false)
                - sa.getPayCosts().getTotalMana().getCMC();
        final boolean decks = ai.getOpponents().anyMatch(p -> p.getCardsIn(ZoneType.Library).size() <= mana);
        final boolean safe = ai.getCardsIn(ZoneType.Library).size() >= mana + 5;
        return decks && safe ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * Final round 5: "becomes an N/N creature until end of turn" plus an effect that makes it unblockable (Dimir Keyrune):
     * Forge's AI judged the animated copy's attack without the unblockable effect (a 2/2 into a Grizzly Bears) and never
     * animated it. On its own turn before attackers, with the card untapped and not new, when its power is lethal to an
     * opponent, it animates. Null otherwise, so Forge decides.
     */
    public static AiAbilityDecision unblockableLethal(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (sa.getApi() != ApiType.Animate || !"Self".equals(sa.getParam("Defined")) || !sa.hasParam("Power")
                || host == null || !host.isInZone(ZoneType.Battlefield) || host.isTapped() || host.isFirstTurnControlled()
                // final review I1: once is enough (it stays a creature for the turn)
                || host.isCreature() || AnimateAi.isAnimatedThisTurn(ai, host)) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(ai) || !ph.getPhase().isBefore(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS)) {
            return null;
        }
        boolean unblockable = false;
        for (SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility()) {
            for (final String name : s.getParamOrDefault("StaticAbilities", "").split(",")) {
                final String text = host.getSVar(name.trim());
                if (text.contains("Mode$ CantBlockBy") && text.contains("Card.IsRemembered")
                        && !text.contains("ValidBlocker")) {
                    unblockable = true;
                }
            }
        }
        if (!unblockable) {
            return null;
        }
        // final review M5: the animated copy as it would be (statics included), alive and able to attack the opponent
        final Card copy = AnimateAi.becomeAnimated(host, sa);
        if (copy.getNetToughness() <= 0) {
            return null;
        }
        final int power = copy.getNetPower();
        for (final Player opp : ai.getOpponents()) {
            if (power > 0 && opp.getLife() <= power && opp.canLoseLife() && !opp.cantLoseForZeroOrLessLife()
                    && forge.game.combat.CombatUtil.canAttack(copy, opp)) {
                forge.ai.AiCardMemory.rememberCard(ai, host, forge.ai.AiCardMemory.MemorySet.ANIMATED_THIS_TURN);
                return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
            }
        }
        return null;
    }

    /**
     * Final round 5: "you may cast spells this turn as though they had flash" (Alchemist's Refuge): Forge's AI never used
     * it. At the end step before its own turn, when a spell in hand that is not already an instant or flash card could be
     * cast with the mana left after the activation, it activates (that mana would go unused otherwise). A refusal at any
     * other time; null for other effects.
     */
    public static AiAbilityDecision flashForHand(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        // a planeswalker's ability (Teferi's +1) is used on its own turn only, so it stays Forge's (the scan)
        if (sa.getApi() != ApiType.Effect || host == null || sa.isPwAbility()) {
            return null;
        }
        String valid = null;
        for (final String name : sa.getParamOrDefault("StaticAbilities", "").split(",")) {
            final String text = host.getSVar(name.trim());
            if (text.contains("Mode$ CastWithFlash") && text.contains("Caster$ You")) {
                // final review M4: only the cards the static covers (Winding Canyons: creatures)
                final java.util.regex.Matcher m = java.util.regex.Pattern.compile("ValidCard\\$ ([^ |]+)").matcher(text);
                valid = m.find() ? m.group(1) : "Card";
            }
        }
        if (valid == null) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.is(forge.game.phase.PhaseType.END_OF_TURN) || !ph.isPlayerNextTurn(ai)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        int spare = forge.ai.ComputerUtilMana.getAvailableManaEstimate(ai, false)
                - (sa.getPayCosts() == null ? 0 : sa.getPayCosts().getTotalMana().getCMC());
        if (sa.getPayCosts() != null && sa.getPayCosts().hasTapCost() && !host.getManaAbilities().isEmpty()) {
            spare--; // the tapped source makes no mana for the spell
        }
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            if (!c.isLand() && !c.isInstant() && !c.hasKeyword(forge.game.keyword.Keyword.FLASH) && c.getCMC() <= spare
                    && c.isValid(valid, ai, host, sa) && c.getFirstSpellAbility() != null
                    // its colors too, from what it has now (the activation's own colors are not set aside)
                    && forge.ai.ComputerUtilMana.canPayManaCost(c.getFirstSpellAbility(), ai, 0, false)) {
                return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
            }
        }
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * Final round 5, group 3: "discard your hand" (One with Nothing), "discard your hand, then draw two" (Dangerous
     * Wager): Forge's AI cast them over a hand of good cards. Casts only when the cards it loses, not counting madness
     * cards that come back, are no more than the cards it draws. Null for other discards.
     */
    public static AiAbilityDecision discardOwnHand(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (sa.getApi() != ApiType.Discard || !"Hand".equals(sa.getParam("Mode")) || !sa.isSpell() || host == null
                || sa.hasParam("Defined") && !"You".equals(sa.getParam("Defined")) || sa.usesTargeting()) {
            return null;
        }
        int draws = 0;
        for (SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility()) {
            // a plain number of cards only: "draw that many" (Tolarian Winds, Change of Fortune) reads 0 before the discard
            // and stays Forge's (the scan)
            if (s.getApi() == ApiType.Draw && (!s.hasParam("Defined") || "You".equals(s.getParam("Defined")))
                    && s.getParamOrDefault("NumCards", "1").matches("\\d+")) {
                draws += Integer.parseInt(s.getParamOrDefault("NumCards", "1"));
            } else {
                return null; // anything else it does is not weighed here
            }
        }
        // 0.44.0 review M3: a madness card is kept only while its madness cost fits the mana left after the spell
        int left = forge.ai.ComputerUtilMana.getAvailableManaEstimate(ai, false) - host.getCMC();
        int lost = 0;
        final java.util.List<Card> others = new java.util.ArrayList<>();
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            if (!c.equals(host)) {
                others.add(c);
            }
        }
        others.sort(java.util.Comparator.comparingInt(CommanderCardsAi::madnessCost));
        for (final Card c : others) {
            final int madness = madnessCost(c);
            if (madness >= 0 && madness <= left) {
                left -= madness;
            } else {
                lost++;
            }
        }
        return lost <= draws ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * Final round 5, group 3: permanents that hit every player alike, weighed. Manabarbs (each land tapped for mana deals
     * 1 damage to its player): cast when its own margin, life less lands, is above the weakest opponent's. Ensnaring
     * Bridge (creatures with power above its controller's hand size cannot attack): cast when the opponents' creatures
     * it stops have more power than its own. Null for other permanents.
     */
    public static AiAbilityDecision symmetricPermanent(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (host == null || !sa.isSpell() || !host.isPermanent()) {
            return null;
        }
        for (final forge.game.trigger.Trigger t : host.getTriggers()) {
            if (t.getMode() == forge.game.trigger.TriggerType.TapsForMana && "Land".equals(t.getParam("ValidCard"))
                    && host.getSVar(t.getParamOrDefault("Execute", "")).contains("Defined$ TriggeredActivator")
                    && host.getSVar(t.getParamOrDefault("Execute", "")).startsWith("DB$ DealDamage")
                    // 0.44.0 review M2: damage only, not symmetric ramp too (Overabundance stays Forge's)
                    && !host.getSVar(t.getParamOrDefault("Execute", "")).contains("SubAbility$")) {
                final java.util.function.ToIntFunction<Player> margin = p -> p.getLife() - p.getLandsInPlay().size();
                int weakest = Integer.MAX_VALUE;
                for (final Player opp : ai.getOpponents()) {
                    weakest = Math.min(weakest, margin.applyAsInt(opp));
                }
                return margin.applyAsInt(ai) > weakest ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                        : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
        }
        for (final forge.game.staticability.StaticAbility st : host.getStaticAbilities()) {
            // Everlasting Torment: players cannot gain life; held when its own life gain engine is the bigger one, else
            // Forge's (in its Blight deck its point is the wither)
            if ("CantGainLife".equals(st.getParam("Mode")) && "Player".equals(st.getParam("ValidPlayer"))) {
                int mine = 0;
                int theirs = 0;
                for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
                    if (gainsLife(c)) {
                        if (c.getController().equals(ai)) {
                            mine++;
                        } else if (c.getController().isOpponentOf(ai)) {
                            theirs++;
                        }
                    }
                }
                return mine > theirs ? new AiAbilityDecision(0, AiPlayDecision.CantPlayAi) : null;
            }
            if ("CantAttack".equals(st.getParam("Mode")) && "Creature.powerGTX".equals(st.getParam("ValidCard"))
                    && host.getSVar("X").startsWith("Count$ValidHand Card.YouOwn")) {
                // 0.44.0 review M5: a second one adds nothing
                if (ai.getCardsIn(ZoneType.Battlefield).anyMatch(c -> c.getName().equals(host.getName()))) {
                    return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
                }
                final int hand = ai.getCardsIn(ZoneType.Hand).size() - (host.isInZone(ZoneType.Hand) ? 1 : 0);
                int mine = 0;
                int theirs = 0;
                for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
                    if (c.isCreature() && c.getNetPower() > hand) {
                        if (c.getController().equals(ai)) {
                            mine += c.getNetPower();
                        } else if (c.getController().isOpponentOf(ai)) {
                            theirs += c.getNetPower();
                        }
                    }
                }
                return theirs > mine ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                        : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
        }
        return null;
    }

    /**
     * Final round 5, group 3: whether a creature's own enter trigger gives an opponent tokens (Hunted Horror: target
     * opponent creates two 3/3 Centaurs), so blinking it (Soulherder) helps the opponents. False for other cards.
     */
    public static boolean entryHelpsOpponents(final Card c) {
        for (final forge.game.trigger.Trigger t : c.getTriggers()) {
            if (!selfEnters(t) || !t.hasParam("Execute")) {
                continue;
            }
            final String exec = c.getSVar(t.getParam("Execute"));
            if (exec.startsWith("DB$ Token") && (exec.contains("TokenOwner$ Opponent")
                    || exec.contains("TokenOwner$ Targeted") && exec.contains("ValidTgts$ Opponent"))) {
                return true;
            }
        }
        return false;
    }

    /** A card's madness cost in mana, or -1 when it has no madness (final round 5's review). */
    static int madnessCost(final Card c) {
        for (final forge.game.keyword.KeywordInterface k : c.getKeywords(forge.game.keyword.Keyword.MADNESS)) {
            final String[] parts = k.getOriginal().split(":");
            if (parts.length > 1) {
                return new forge.game.cost.Cost(parts[1], false).getTotalMana().getCMC();
            }
        }
        return -1;
    }

    /** A permanent that gains life or grows from it: lifelink, a life gain ability or trigger (Soul Warden, Pridemate). */
    static boolean gainsLife(final Card c) {
        if (c.hasKeyword(forge.game.keyword.Keyword.LIFELINK)) {
            return true;
        }
        for (final forge.game.trigger.Trigger t : c.getTriggers()) {
            // 0.44.0 review I1: an engine, not the card's own enters trigger (a gain land's once only life)
            if (t.getMode() == forge.game.trigger.TriggerType.LifeGained
                    || !selfEnters(t) && c.getSVar(t.getParamOrDefault("Execute", "")).startsWith("DB$ GainLife")) {
                return true;
            }
        }
        for (final SpellAbility s : c.getSpellAbilities()) {
            // and not an ability that uses the card up (a Food's sacrifice)
            if (s.getApi() == ApiType.GainLife && (s.getPayCosts() == null || !s.getPayCosts().getCostParts().stream()
                    .anyMatch(p -> p instanceof forge.game.cost.CostSacrifice && p.payCostFromSource()))) {
                return true;
            }
        }
        return false;
    }

    /** The library a shared draw leaves at least, so it never helps deck the AI (final round 5). */
    static final int SHARED_DRAW_LIBRARY = 5;

    /**
     * Final round 5: "you and target opponent each draw a card" (Loran of the Third Path, Teyo, Geometric Tactician):
     * Forge's AI never aimed a draw at an opponent. With three opponents, a card for itself and one for one of them is a
     * card ahead of the other two, so it draws while its library keeps SHARED_DRAW_LIBRARY cards after, giving the card
     * to the opponent with the least life (the least threat). A refusal when the library is short; null for other draws.
     */
    public static AiAbilityDecision sharedDraw(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.Draw || !"TargetedAndYou".equals(sa.getParam("Defined")) || !sa.usesTargeting()
                || ai.getOpponents().size() < 2) {
            return null;
        }
        final int n = sa.hasParam("NumCards")
                ? forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("NumCards"), sa) : 1;
        // final review M2: an opponent the draw decks is Forge's own play (killsOpponent); leave it to Forge
        for (final Player opp : ai.getOpponents()) {
            if (sa.canTarget(opp) && opp.getCardsIn(ZoneType.Library).size() < n && opp.canLoseLife()) {
                return null;
            }
        }
        if (ai.getCardsIn(ZoneType.Library).size() - n < SHARED_DRAW_LIBRARY) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        // final review M3: a creature that taps to draw (Loran) keeps itself back as a blocker until the end step
        if (forge.ai.ComputerUtil.waitForBlocking(sa)) {
            return new AiAbilityDecision(0, AiPlayDecision.WaitForCombat);
        }
        Player give = null;
        for (final Player opp : ai.getOpponents()) {
            if (sa.canTarget(opp) && (give == null || opp.getLife() < give.getLife())) {
                give = opp;
            }
        }
        if (give == null) {
            return null;
        }
        sa.resetTargets();
        sa.getTargets().add(give);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Each player draws X cards" (Skyscribing): Forge's AI handed every opponent as many cards as it drew. Casts only to
     * deck an opponent: X one more than the smallest opponent's library, when it can pay that and its own library holds
     * more. Null for other draws.
     */
    public static AiAbilityDecision eachPlayerDrawsX(final Player ai, final SpellAbility sa) {
        // final review: only a card with forecast (Skyscribing); Prosperity keeps Forge's own logic
        if (sa.getApi() != ApiType.Draw || !"Player".equals(sa.getParam("Defined")) || !sa.isSpell() || !sa.costHasManaX()
                || sa.getHostCard().getSpellAbilities().stream().noneMatch(s -> s.hasParam("Forecast"))) {
            return null;
        }
        final int maxX = forge.ai.ComputerUtilCost.setMaxXValue(sa, ai, false);
        int smallest = Integer.MAX_VALUE;
        for (final Player p : ai.getOpponents()) {
            smallest = Math.min(smallest, p.getCardsIn(ZoneType.Library).size());
        }
        final int x = smallest == Integer.MAX_VALUE ? -1 : smallest + 1;
        if (x < 1 || x > maxX || ai.getCardsIn(ZoneType.Library).size() <= x) {
            sa.setXManaCostPaid(null);
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.setXManaCostPaid(x);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Choose a color; your white creatures gain protection from it" (Brave the Elements): Forge's AI cast it with
     * nothing to answer. Casts only when a creature it would protect is threatened by something on the stack, or in a
     * combat after blockers are declared. Null for other choices.
     */
    public static AiAbilityDecision protectWhenThreatened(final Player ai, final SpellAbility sa) {
        final SpellAbility protect = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChooseColor || protect == null || protect.getApi() != ApiType.ProtectionAll) {
            return null;
        }
        final forge.game.Game game = ai.getGame();
        final CardCollection mine = CardLists.getValidCards(ai.getCreaturesInPlay(),
                protect.getParamOrDefault("ValidCards", "Creature.YouCtrl"), ai, sa.getHostCard(), protect);
        final boolean threatened = forge.ai.ComputerUtil.predictThreatenedObjects(ai, null).stream()
                .anyMatch(o -> o instanceof Card c && mine.contains(c));
        final boolean combat = game.getCombat() != null
                && game.getPhaseHandler().is(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS)
                // final review: only a creature of its own that this combat would kill
                && mine.anyMatch(c -> game.getCombat().isAttacking(c) && forge.ai.ComputerUtilCombat.attackerWouldBeDestroyed(ai, c, game.getCombat())
                        || game.getCombat().isBlocking(c) && forge.ai.ComputerUtilCombat.blockerWouldBeDestroyed(ai, c, game.getCombat()));
        return threatened || combat ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * "X target creatures can't block this turn" (Wave of Indifference): Forge's AI cast it for X 0. In its own turn
     * before attackers, targets every untapped creature of the opponent its attackers can then kill (their power at
     * least that opponent's life), when X covers them; holds otherwise. Null for other pumps.
     */
    public static AiAbilityDecision cantBlockForLethal(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.Pump || !sa.usesTargeting() || !sa.getParamOrDefault("KW", "").contains("can't block")
                || !sa.costHasManaX()) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(ai) || !ph.getPhase().isBefore(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        int power = 0;
        for (final Card c : ai.getCreaturesInPlay()) {
            if (forge.game.combat.CombatUtil.canAttack(c)) {
                power += Math.max(0, c.getNetCombatDamage());
            }
        }
        final int maxX = forge.ai.ComputerUtilCost.setMaxXValue(sa, ai, false);
        for (final Player p : ai.getOpponents()) {
            final CardCollection blockers = CardLists.filter(p.getCreaturesInPlay(), c -> c.isUntapped() && sa.canTarget(c));
            if (power > 0 && power >= p.getLife() && !blockers.isEmpty() && blockers.size() <= maxX) {
                sa.resetTargets();
                blockers.forEach(c -> sa.getTargets().add(c));
                sa.setXManaCostPaid(blockers.size());
                return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
            }
        }
        sa.setXManaCostPaid(null);
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** "You and the chosen opponent each sacrifice a creature" (Infernal Offering's first choice). */
    static boolean sacrificeWithChosen(final SpellAbility sa) {
        final SpellAbility next = sa.getSubAbility();
        return sa.getApi() == ApiType.ChoosePlayer && next != null && next.getApi() == ApiType.Sacrifice
                && next.getParamOrDefault("Defined", "").contains("Chosen");
    }

    /** The least valuable creature a player controls is what they sacrifice; 0 when they have none. */
    static int worstCreatureWorth(final Player p) {
        int out = Integer.MAX_VALUE;
        for (final Card c : p.getCreaturesInPlay()) {
            out = Math.min(out, worth(c));
        }
        return out == Integer.MAX_VALUE ? 0 : out;
    }

    /**
     * Infernal Offering's choices: for "you and that player each sacrifice a creature", the opponent whose least valuable
     * creature is worth most (an opponent with one great creature); for "you and that player each return a creature",
     * the opponent whose best creature card in the graveyard is worth least. Null for other choices.
     */
    public static Player offeringOpponent(final Player ai, final SpellAbility sa, final Iterable<Player> choices) {
        final SpellAbility next = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChoosePlayer || !"Player.Opponent".equals(sa.getParam("Choices")) || next == null) {
            return null;
        }
        final forge.game.player.PlayerCollection opps = new forge.game.player.PlayerCollection(choices).filter(p -> p.isOpponentOf(ai));
        if (opps.isEmpty()) {
            return null;
        }
        if (sacrificeWithChosen(sa)) {
            return opps.max(java.util.Comparator.comparingInt(CommanderCardsAi::worstCreatureWorth));
        }
        boolean returns = false;
        for (SpellAbility part = next; part != null; part = part.getSubAbility()) {
            returns |= part.getApi() == ApiType.ChangeZone && "Graveyard".equals(part.getParam("Origin"))
                    && part.getParamOrDefault("ChangeType", "").contains("ChosenCtrl");
        }
        if (!returns) {
            return null;
        }
        return opps.min(java.util.Comparator.comparingInt(p -> {
            int best = 0;
            for (final Card c : p.getCardsIn(ZoneType.Graveyard)) {
                best = Math.max(best, c.isCreature() ? worth(c) : 0);
            }
            return best;
        }));
    }

    /**
     * Whether Infernal Offering is worth casting: the opponent's sacrifice must be worth more than its own, which is its
     * least valuable creature. Null for other spells.
     */
    public static AiAbilityDecision offeringWorth(final Player ai, final SpellAbility sa) {
        if (!sa.isSpell() || !sacrificeWithChosen(sa)) {
            return null;
        }
        int theirs = 0;
        for (final Player p : ai.getOpponents()) {
            theirs = Math.max(theirs, worstCreatureWorth(p));
        }
        return theirs > worstCreatureWorth(ai) ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * The color a protection choice should name (Brave the Elements): that of the opponent's spell or ability on the stack
     * nearest the top whose source has one of the colors offered. Null when the choice is not followed by protection or
     * nothing of an opponent's is on the stack.
     */
    public static String threatColor(final Player ai, final SpellAbility sa, final java.util.List<String> choices) {
        // final round 2: a color a rule already chose when it decided to play (Sudden Demise, Prismatic Strands)
        final String planned = sa == null ? null : COLOR_PLAN.get(sa.getRootAbility());
        if (planned != null && choices.stream().anyMatch(planned::equalsIgnoreCase)) {
            return choices.stream().filter(planned::equalsIgnoreCase).findFirst().get();
        }
        final SpellAbility protect = sa.getSubAbility();
        if (sa.getApi() != ApiType.ChooseColor || protect == null || protect.getApi() != ApiType.ProtectionAll) {
            return null;
        }
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            final SpellAbility s = si.getSpellAbility();
            if (s.getActivatingPlayer() == null || !s.getActivatingPlayer().isOpponentOf(ai) || s.getHostCard() == null) {
                continue;
            }
            for (final String color : choices) {
                if (s.getHostCard().getColor().hasAnyColor(forge.card.MagicColor.fromName(color))) {
                    return color;
                }
            }
        }
        return null;
    }

    /**
     * "As this enters, choose a card type: players can't cast spells of that type" (Archon of Valor's Reach): Forge's AI
     * named the first type offered. Names the type the opponents have shown most (their battlefields and graveyards)
     * less the ones it holds itself (hand, battlefield, graveyard). Null for other type choices.
     */
    public static String typeToBan(final Player ai, final SpellAbility sa, final java.util.Collection<String> types) {
        final Card host = sa == null ? null : sa.getHostCard();
        if (host == null || types.isEmpty() || host.getStaticAbilities().stream().noneMatch(st ->
                st.checkMode(forge.game.staticability.StaticAbilityMode.CantBeCast)
                        && st.getParamOrDefault("ValidCard", "").contains("ChosenType"))) {
            return null;
        }
        String best = null;
        int bestScore = Integer.MIN_VALUE;
        for (final String type : types) {
            int score = 0;
            for (final Player p : ai.getOpponents()) {
                score += CardLists.getType(p.getCardsIn(ZoneType.Battlefield), type).size()
                        + CardLists.getType(p.getCardsIn(ZoneType.Graveyard), type).size();
            }
            score -= CardLists.getType(ai.getCardsIn(java.util.List.of(ZoneType.Hand, ZoneType.Battlefield, ZoneType.Graveyard)), type).size();
            if (score > bestScore) {
                best = type;
                bestScore = score;
            }
        }
        return best;
    }

    /**
     * An aura whose trigger sacrifices the enchanted creature (Breath of Fury: combat damage to a player, sacrifice it,
     * move the aura, another combat): Forge's AI put it on its best creature. Attaches to its least valuable creature
     * that can attack this turn. Null for other auras.
     */
    public static Card attachToSpare(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (host == null || !host.isAura() || host.getTriggers().stream().noneMatch(t -> t.hasParam("Execute")
                && host.getSVar(t.getParam("Execute")).contains("SacrificeAll")
                && host.getSVar(t.getParam("Execute")).contains("Card.EnchantedBy"))) {
            return null;
        }
        Card spare = null;
        for (final Card c : ai.getCreaturesInPlay()) {
            if (sa.canTarget(c) && forge.game.combat.CombatUtil.canAttack(c) && (spare == null || worth(c) < worth(spare))) {
                spare = c;
            }
        }
        return spare;
    }

    /**
     * "Put a feather counter on target creature: it is a 3/1 flier while it has one" (Aven Mimeomancer): Forge's AI put
     * it on the Mimeomancer itself. Targets the opponents' creature with the most power above 3 (it shrinks to 3/1);
     * otherwise declines. Null for other counters.
     */
    public static AiAbilityDecision featherShrink(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.PutCounter || !"FEATHER".equals(sa.getParam("CounterType")) || !sa.usesTargeting()) {
            return null;
        }
        Card best = null;
        for (final Card c : ai.getOpponents().getCreaturesInPlay()) {
            if (c.getNetPower() > 3 && sa.canTarget(c) && (best == null || c.getNetPower() > best.getNetPower())) {
                best = c;
            }
        }
        sa.resetTargets();
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * "Sacrifice any number of other permanents, then draw that many cards" (God-Eternal Bontu): Forge's AI sacrificed
     * every permanent it had. Gives up only what costs next to nothing: tokens, and creatures worth no more than a 2/2.
     * Null for other sacrifices.
     */
    public static CardCollection sacrificeForCards(final Player ai, final SpellAbility sa, final forge.game.card.CardCollectionView valid,
            final int max) {
        final SpellAbility draw = sa == null ? null : sa.getSubAbility();
        if (sa == null || sa.getApi() != ApiType.Sacrifice || !"True".equals(sa.getParam("Optional")) || draw == null
                || draw.getApi() != ApiType.Draw || !"Remembered$Amount".equals(sa.getHostCard().getSVar(draw.getParamOrDefault("NumCards", "")))) {
            return null;
        }
        final CardCollection out = new CardCollection();
        for (final Card c : valid) {
            if (out.size() < max && !c.isLand() && (c.isToken() || c.isCreature() && worth(c) <= BEAR_WORTH)) {
                out.add(c);
            }
        }
        return out;
    }

    /**
     * What a taught card sacrifices when its script names no preference (Eater of Hope): its least valuable token or
     * creature worth no more than SACRIFICE_FODDER, never anything that makes mana (final review: Trading Post would have
     * given up a Sol Ring); a land only when the cost takes nothing else. Null when there is none, or for a card not taught.
     */
    public static Card taughtSacrificeFodder(final Player ai, final Card activate, final CardCollection list) {
        if (activate == null || !forge.ai.TaughtCards.taught(activate.getName())) {
            return null;
        }
        // a cost that only a land can pay (Sylvan Safekeeper) gives up the least valuable land
        if (!list.isEmpty() && list.allMatch(Card::isLand)) {
            return ComputerUtilCard.getWorstLand(list);
        }
        Card best = null;
        for (final Card c : list) {
            if (c.isLand() || !c.getManaAbilities().isEmpty() || !(c.isToken() || c.isCreature())
                    || c.isCreature() && ComputerUtilCard.evaluateCreature(c) > SACRIFICE_FODDER) {
                continue;
            }
            if (best == null || worth(c) < worth(best)) {
                best = c;
            }
        }
        return best;
    }

    /** The most a creature a taught card sacrifices without a preference may be worth (Forge's default, 135). */
    static final int SACRIFICE_FODDER = 135;

    /** What a vanilla 2/2 is worth (ComputerUtilCard.evaluateCreature of Grizzly Bears, about 160). */
    static final int BEAR_WORTH = 160;

    /**
     * A spell that answers an attack (Sudden Spoiling: an attacking player's creatures become 0/2 without abilities;
     * Merciful Mandate: untap its creatures and end the combat): Forge's AI held them through a lethal attack. Casts
     * when an opponent attacks it and the combat puts its life in danger, aiming at the attacking player; holds
     * otherwise. Null for other spells.
     */
    public static AiAbilityDecision answerLethalAttack(final Player ai, final SpellAbility sa) {
        boolean endsCombat = false;
        for (SpellAbility part = sa; part != null; part = part.getSubAbility()) {
            endsCombat |= part.getApi() == ApiType.EndCombatPhase;
        }
        final boolean blanks = sa.getApi() == ApiType.AnimateAll && sa.usesTargeting() && "True".equals(sa.getParam("RemoveAllAbilities"))
                && sa.getTargetRestrictions().canTgtPlayer();
        if (!sa.isSpell() || !(blanks || sa.getApi() == ApiType.UntapAll && endsCombat)) {
            return null;
        }
        final forge.game.combat.Combat combat = ai.getGame().getCombat();
        final boolean danger = combat != null && combat.getAttackingPlayer().isOpponentOf(ai)
                && !combat.getAttackersOf(ai).isEmpty() && forge.ai.ComputerUtilCombat.lifeInDanger(ai, combat);
        if (!danger) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        if (blanks) {
            sa.resetTargets();
            if (!sa.canTarget(combat.getAttackingPlayer())) {
                return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
            }
            sa.getTargets().add(combat.getAttackingPlayer());
        }
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** Whether c stops its controller's opponents from losing (Abyssal Persecutor). */
    static boolean stopsOpponentsLosing(final Card c) {
        return c.getReplacementEffects().anyMatch(re -> "GameLoss".equals(re.getParam("Event"))
                && "Opponent".equals(re.getParam("ValidPlayer")));
    }

    /**
     * Its own Abyssal Persecutor keeps an opponent at 0 life or less in the game: Forge's AI never sacrificed it. Any
     * activated ability of its own that may sacrifice the Persecutor as its cost is played, with the Persecutor planned
     * as the sacrifice. False for other abilities and boards.
     */
    public static boolean sacrificeToWin(final Player ai, final SpellAbility sa) {
        if (!sa.isActivatedAbility() || sa.getPayCosts() == null || sa.usesTargeting()
                || !ai.getOpponents().anyMatch(p -> p.getLife() <= 0)) {
            return false;
        }
        for (final forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
            if (!(part instanceof forge.game.cost.CostSacrifice sac)) {
                continue;
            }
            final CardCollection can = sac.payCostFromSource() ? new CardCollection(sa.getHostCard())
                    : CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), sac.getType().split(";"), ai,
                    sa.getHostCard(), sa);
            for (final Card c : can) {
                if (ai.equals(c.getController()) && stopsOpponentsLosing(c)) {
                    SACRIFICE.put(sa.getRootAbility(), c);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * "Sacrifice this: destroy target ..." or "sacrifice this: target creature gets -N/-N" (Kami of Ancient Law, Phyrexian
     * Plaguelord): Forge's AI never paid with the card itself. Targets the opponents' permanent with the highest mana
     * value it removes (a creature only when -N/-N kills it), when that mana value is at least the card's own; holds
     * otherwise. Null for other abilities.
     */
    public static AiAbilityDecision sacrificeItselfToRemove(final Player ai, final SpellAbility sa) {
        final boolean destroy = sa.getApi() == ApiType.Destroy;
        final boolean shrink = sa.getApi() == ApiType.Pump && sa.isCurse() && sa.hasParam("NumDef")
                && sa.getParam("NumDef").startsWith("-");
        if (!(destroy || shrink) || !sa.usesTargeting() || sa.isSpell() || sa.getPayCosts() == null
                || sa.getPayCosts().getCostParts().stream().noneMatch(p ->
                        p instanceof forge.game.cost.CostSacrifice && p.payCostFromSource())) {
            return null;
        }
        final Card host = sa.getHostCard();
        if (host.isLand()) {
            return null; // a land's mana value says nothing of its worth (Demolition Field keeps Forge's own logic)
        }
        final int shrinkBy = shrink ? -forge.game.ability.AbilityUtils.calculateAmount(host, sa.getParam("NumDef"), sa) : 0;
        Card best = null;
        for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            if (!c.getController().isOpponentOf(ai) || !sa.canTarget(c) || c.getCMC() < host.getCMC()
                    || shrink && (!c.isCreature() || c.getNetToughness() > shrinkBy)
                    || destroy && c.hasKeyword(forge.game.keyword.Keyword.INDESTRUCTIBLE)) {
                continue;
            }
            if (best == null || c.getCMC() > best.getCMC()) {
                best = c;
            }
        }
        sa.resetTargets();
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** What a 2/2 token is worth against a creature sacrificed for tokens. */
    static final int TOKEN_WORTH = 130;

    /** The amount an effect takes from the sacrificed card (its mana value or power), or -1 for a fixed amount. */
    private static int fromSacrificed(final SpellAbility sa, final String param, final Card c) {
        final String svar = sa.getHostCard().getSVar(sa.getParamOrDefault(param, ""));
        if (svar.startsWith("Sacrificed$CardManaCost")) {
            return c.getCMC();
        }
        if (svar.startsWith("Sacrificed$CardPower")) {
            return Math.max(0, c.getNetPower());
        }
        return -1;
    }

    /** Whether a token effect counts the sacrificed card (Ghoulcaller Gisa): its count is known only once chosen. */
    public static boolean countsSacrificed(final SpellAbility sa) {
        return sa.getApi() == ApiType.Token && sa.getHostCard() != null && sa.hasParam("TokenAmount")
                && sa.getHostCard().getSVar(sa.getParam("TokenAmount")).startsWith("Sacrificed$");
    }

    /**
     * Abilities that sacrifice another permanent as a cost and do something with it, which Forge's AI never used: it
     * saw an amount of 0 before the sacrifice and had no preference for what to sacrifice. Damage (Bosh, Iron Golem:
     * the artifact's mana value; Goblin Bombardment: 1) when it is lethal to an opponent, or when the sacrificed card
     * would die anyway; cards for its power (Greater Good) when that creature would die anyway; tokens for its power
     * (Ghoulcaller Gisa) when they are worth more than the creature. Chooses the cheapest card that does it, and the
     * cost payment sacrifices that card (plannedSacrifice). Null when the ability has no such cost.
     */
    public static AiAbilityDecision sacrificeFor(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        // final round 3: a draw spell paid with a sacrifice too (Life's Legacy, Momentous Fall), not only abilities
        if (host == null || sa.isSpell() && sa.getApi() != ApiType.Draw || sa.getPayCosts() == null) {
            return null;
        }
        forge.game.cost.CostSacrifice sac = null;
        for (final forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostSacrifice s && !s.payCostFromSource()) {
                sac = s;
            }
        }
        final ApiType api = sa.getApi();
        if (sac == null || (api != ApiType.DealDamage && api != ApiType.Draw && api != ApiType.Token
                && api != ApiType.PutCounter)) {
            return null;
        }
        // ai-cards 10b (final round 4): "sacrifice a creature: put a +1/+1 counter on this" (Bloodflow Connoisseur) gives
        // up only a creature about to die anyway, such as one an opponent's removal targets; anything else stays Forge's.
        // Final round 5: a fixed token too (Knight of the Last Breath: sacrifice another nontoken creature for a Spirit).
        if (api == ApiType.PutCounter || fixedTokenForCreature(sa, sac)) {
            // final review M1 and M2: no plan left from an earlier decision, and only a cost of exactly one creature
            // (not Zopandrel's two, Jolene's Treasures or Copper-Leaf Angel's X lands)
            SACRIFICE.remove(sa.getRootAbility());
            final boolean creatureCost = api == ApiType.Token ? sac.getType().startsWith("Creature")
                    : "Creature".equals(sac.getType());
            if (sa.isSpell() || !creatureCost || !"1".equals(sac.getAmount())) {
                return null;
            }
            final java.util.List<forge.game.GameObject> doomed = doomedForGood(ai);
            Card fodder = null;
            for (final Card c : CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), sac.getType().split(";"), ai, host, sa)) {
                if (c != host && doomed.contains(c) && (fodder == null || worth(c) < worth(fodder))) {
                    fodder = c;
                }
            }
            if (fodder == null) {
                return null;
            }
            SACRIFICE.put(sa.getRootAbility(), fodder);
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        // Final review C1: an amount that does not come from the sacrificed card is one Forge already judges (Siege-Gang
        // Commander, Retrofitter Foundry, Trading Post): a fixed draw or token count stays Forge's entirely, and fixed
        // damage only gets this plan when it is lethal or saves a card that would die anyway.
        final String amountParam = api == ApiType.DealDamage ? "NumDmg" : api == ApiType.Draw ? "NumCards" : "TokenAmount";
        final boolean counted = host.getSVar(sa.getParamOrDefault(amountParam, "")).startsWith("Sacrificed$");
        if (!counted && api != ApiType.DealDamage) {
            return null;
        }
        final CardCollection choices = CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), sac.getType().split(";"),
                ai, host, sa);
        choices.remove(host);
        choices.sort((a, b) -> Integer.compare(worth(a), worth(b)));
        final java.util.List<forge.game.GameObject> threatened = forge.ai.ComputerUtil.predictThreatenedObjects(ai, null);
        SACRIFICE.remove(sa.getRootAbility());
        Card chosen = null;
        forge.game.GameObject target = null;
        for (final Card c : choices) {
            if (api == ApiType.DealDamage) {
                final int from = fromSacrificed(sa, "NumDmg", c);
                final int dmg = from >= 0 ? from : forge.game.ability.AbilityUtils.calculateAmount(host, sa.getParam("NumDmg"), sa);
                for (final Player p : ai.getOpponents()) {
                    if (dmg > 0 && p.getLife() <= dmg && p.canLoseLife() && sa.canTarget(p)) {
                        target = p;
                    }
                }
                if (target == null && threatened.contains(c) && dmg > 0) {
                    for (final Card t : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
                        if (t.isCreature() && t.getController().isOpponentOf(ai) && sa.canTarget(t)
                                && t.getNetToughness() - t.getDamage() <= dmg && (target == null || worth(t) > worth((Card) target))) {
                            target = t;
                        }
                    }
                }
                if (target != null) {
                    chosen = c;
                    break;
                }
            } else if (api == ApiType.Draw && fromSacrificed(sa, "NumCards", c) >= 2 && threatened.contains(c)) {
                chosen = c;
                break;
            } else if (api == ApiType.Token && fromSacrificed(sa, "TokenAmount", c) * TOKEN_WORTH > worth(c) + TOKEN_WORTH) {
                chosen = c;
                break;
            }
        }
        if (chosen == null) {
            return counted ? new AiAbilityDecision(0, AiPlayDecision.CantPlayAi) : null;
        }
        if (target != null) {
            sa.resetTargets();
            sa.getTargets().add(target);
        }
        SACRIFICE.put(sa.getRootAbility(), chosen);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * What the stack threatens for good, for the sacrifice outlets of rule 10b (final round 5's review I2 and M6): nothing
     * while anything on the stack only borrows a creature (a steal until end of turn, an exile that returns it) or hits
     * every creature (a wipe, which would take the token too), so a creature that would come back, or a token that
     * would die with the rest, is never paid for. Otherwise Forge's prediction.
     */
    static java.util.List<forge.game.GameObject> doomedForGood(final Player ai) {
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            SpellAbility top = si.getSpellAbility();
            if (top.isWrapper()) {
                top = ((forge.game.trigger.WrappedAbility) top).getWrappedAbility();
            }
            boolean exiles = false;
            boolean returns = false;
            for (SpellAbility s = top; s != null; s = s.getSubAbility()) {
                final ApiType api = s.getApi();
                if (api == ApiType.GainControl && s.hasParam("LoseControl")
                        || api == ApiType.DestroyAll || api == ApiType.DamageAll || api == ApiType.SacrificeAll
                        || api == ApiType.ChangeZoneAll || api == ApiType.PutCounterAll) {
                    return new java.util.ArrayList<>();
                }
                exiles |= api == ApiType.ChangeZone && "Exile".equals(s.getParam("Destination"));
                returns |= api == ApiType.DelayedTrigger || "Battlefield".equals(s.getParam("Destination"));
            }
            if (exiles && returns) {
                return new java.util.ArrayList<>();
            }
        }
        return forge.ai.ComputerUtil.predictThreatenedObjects(ai, null);
    }

    /** A token ability with a fixed count paid by sacrificing one other creature (Knight of the Last Breath). */
    private static boolean fixedTokenForCreature(final SpellAbility sa, final forge.game.cost.CostSacrifice sac) {
        return sa.getApi() == ApiType.Token && sac != null && !sac.payCostFromSource()
                && sac.getType().startsWith("Creature") && "1".equals(sac.getAmount())
                && !sa.getHostCard().getSVar(sa.getParamOrDefault("TokenAmount", "")).startsWith("Sacrificed$");
    }

    /**
     * Final round 5: whether a fixed token ability paid with another creature has a creature about to die to pay with,
     * so its phase restrictions give way (Knight of the Last Breath in answer to removal); sacrificeFor then plans it.
     */
    public static boolean sacrificesDoomed(final Player ai, final SpellAbility sa) {
        if (sa.isSpell() || sa.getPayCosts() == null || sa.getHostCard() == null) {
            return false;
        }
        for (final forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostSacrifice s && fixedTokenForCreature(sa, s)) {
                final java.util.List<forge.game.GameObject> doomed = doomedForGood(ai);
                for (final Card c : CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), s.getType().split(";"), ai,
                        sa.getHostCard(), sa)) {
                    if (c != sa.getHostCard() && doomed.contains(c)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** How much more an enters wipe may cost it than the opponents and still be cast (about a 2/2's worth). */
    static final int ENTER_WIPE_SLACK = 160;

    /** A permanent's worth for weighing a wipe: Forge's creature value, or about a 2/2's per mana for others. */
    static int worth(final Card c) {
        return c.isCreature() ? ComputerUtilCard.evaluateCreature(c) : 60 + 30 * c.getCMC();
    }

    /**
     * ai-cards 13f (final round 5, group 4): an aura on a player that sends the enchanted player's cards elsewhere
     * instead of their graveyard (Wheel of Sun and Moon). Forge's AttachAi took any player aura without a Curse logic
     * for a gift and put it on the AI itself, where it shuts off its own graveyard and its own creatures' dies
     * triggers.
     * It goes on the targetable opponent with the most cards in their graveyard (the first such on a tie). Null for
     * other auras, or when no opponent can be chosen.
     */
    public static Player graveyardHateTarget(final Player ai, final SpellAbility sa,
            final java.util.List<Player> targetable) {
        final Card host = sa.getHostCard();
        if (host == null || !host.isAura()) {
            return null;
        }
        boolean hate = false;
        for (final forge.game.replacement.ReplacementEffect re : host.getReplacementEffects()) {
            if (re.getMode() == forge.game.replacement.ReplacementType.Moved
                    && "Graveyard".equals(re.getParam("Destination"))
                    && re.getParamOrDefault("ValidCard", "").contains("OwnedBy Player.EnchantedBy")) {
                hate = true;
                break;
            }
        }
        if (!hate) {
            return null;
        }
        Player best = null;
        for (final Player p : targetable) {
            if (p.isOpponentOf(ai) && (best == null
                    || p.getCardsIn(ZoneType.Graveyard).size() > best.getCardsIn(ZoneType.Graveyard).size())) {
                best = p;
            }
        }
        return best;
    }

    /**
     * ai-cards 13f (final round 5, group 4): a sorcery that returns a card of its own from its graveyard to the
     * battlefield (Sevinne's Reclamation flashed back for Grizzly Bears). ChangeZoneAi timed every single target with
     * ComputerUtilCard.useRemovalNow, made for removal, which holds a creature target in the second main phase. A
     * sorcery has no later moment this turn, and its own creature is no removal target. A noncreature keeps Forge's
     * timing, which also holds a card that only hurts it (Jinxed Idol).
     */
    public static boolean returnsOwnCardBySorcery(final Player ai, final SpellAbility sa, final Card choice,
            final java.util.List<ZoneType> origin, final ZoneType destination) {
        return choice != null && choice.isCreature() && sa.isSpell() && sa.getHostCard().isSorcery()
                && destination == ZoneType.Battlefield
                && origin.contains(ZoneType.Graveyard) && !origin.contains(ZoneType.Battlefield)
                && ai.equals(choice.getOwner());
    }

    /**
     * ai-cards 13f (final round 5, group 4): "copy this spell, you may choose new targets for the copy" (Sevinne's
     * Reclamation, when cast by flashback). Forge's CopySpellAbilityAi only copies a spell already on the stack, so as
     * a part of the spell it weighed, the copy failed it. The caster's own optional copy of the spell it is casting
     * adds to a spell it chose to cast. True for a copy of its parent with no other controller, no unless cost and no
     * AILogic (the Chain cards keep Forge's).
     */
    public static boolean copiesItsOwnSpell(final SpellAbility sa) {
        return sa.getApi() == ApiType.CopySpellAbility && "Parent".equals(sa.getParam("Defined"))
                && !sa.hasParam("Controller") && !sa.hasParam("UnlessCost") && !sa.hasParam("AILogic");
    }

    /**
     * ai-cards 13h (0.45.0 review I3): of these opponents, the one with the least life that can lose life and lose the
     * game, for a targeted life loss (Sanguine Bond's drain); LifeLoseAi took the first in seat order. Null when none.
     */
    public static Player weakestThatCanLose(final Iterable<Player> opps) {
        Player weakest = null;
        for (final Player p : opps) {
            if (p.canLoseLife() && !p.cantLoseForZeroOrLessLife()
                    && (weakest == null || p.getLife() < weakest.getLife())) {
                weakest = p;
            }
        }
        return weakest;
    }

    /** The least a Legions to Ashes target must take with it: about a 2/2's worth (a lone 1/1 token is about 105). */
    static final int EXILE_WITH_TOKENS_FLOOR = 150;

    /**
     * A pump with nothing to pump that only aims what follows: "exile target nonland permanent an opponent controls and
     * all tokens that player controls with the same name" (Legions to Ashes). Forge's PumpAi looked for a creature of
     * its own to pump.
     */
    public static boolean aimsExileWithTokens(final SpellAbility sa) {
        final SpellAbility next = sa.getSubAbility();
        // Declaration in Stone keeps Forge's own AILogic; a return to hand (Echoing Truth) or from a graveyard is not
        // this
        return sa.getApi() == ApiType.Pump && sa.usesTargeting() && next != null && !sa.hasParam("KW")
                && !sa.hasParam("NumAtt") && !sa.hasParam("NumDef") && !sa.hasParam("AILogic")
                && !sa.hasParam("TgtZone") && next.getApi() == ApiType.ChangeZoneAll
                && "Exile".equals(next.getParam("Destination"))
                && "Battlefield".equals(next.getParamOrDefault("Origin", "Battlefield"))
                && next.getParamOrDefault("ChangeType", "").startsWith("TargetedCard.Self,")
                && next.getParamOrDefault("ChangeType", "").contains("sharesNameWith Targeted");
    }

    /**
     * ai-cards 13f (final round 5, group 4): Legions to Ashes aims at the opponents' permanent that takes the most with
     * it: its own worth plus that of each token of the same name its controller has (each permanent of the name, for
     * Legion's End and Sever the Bloodline). Sever the Bloodline takes every player's, so its own namesakes count
     * against the target, and it holds when nothing comes out ahead (0.45.0 review I1). A target worth less than
     * about a
     * 2/2 (EXILE_WITH_TOKENS_FLOOR) is not worth the card (review M3). Null for other pumps.
     */
    public static AiAbilityDecision exileWithTokens(final Player ai, final SpellAbility sa) {
        if (!aimsExileWithTokens(sa)) {
            return null;
        }
        final SpellAbility next = sa.getSubAbility();
        final String type = next.getParam("ChangeType");
        // Legions to Ashes takes only tokens with the name; Legion's End and Sever the Bloodline take any creature
        final boolean tokensOnly = type.contains("+token");
        // Legions to Ashes and Legion's End take only the target controller's; Sever the Bloodline takes everyone's
        final boolean controllersOnly = type.contains("ControlledBy TargetedController")
                || "TargetedController".equals(next.getParam("Defined"));
        Card best = null;
        int bestWorth = EXILE_WITH_TOKENS_FLOOR - 1;
        for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
            if (!c.getController().isOpponentOf(ai) || !sa.canTarget(c)) {
                continue;
            }
            int w = worth(c);
            for (final Card t : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
                if (t == c || !(t.isToken() || !tokensOnly) || !t.sharesNameWith(c)) {
                    continue;
                }
                if (t.getController().equals(c.getController())) {
                    w += worth(t);
                } else if (!controllersOnly) {
                    w += t.getController().isOpponentOf(ai) ? worth(t) : -worth(t);
                }
            }
            if (w > bestWorth) {
                best = c;
                bestWorth = w;
            }
        }
        sa.resetTargets();
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
        }
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * A permanent whose enters trigger destroys or sacrifices broadly (Desolation Giant: all its other creatures, or
     * kicked all other creatures; Cataclysmic Gearhulk: each player keeps one of each permanent type): Forge's AI cast
     * them without weighing it. Holds when it would lose ENTER_WIPE_SLACK more than all opponents together; a kicker
     * counts as paid when it can pay it too. Null for other permanents, or to let Forge decide when the wipe is fine.
     */
    public static AiAbilityDecision enterWipe(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (host == null || !sa.isSpell()) {
            return null;
        }
        final boolean kickable = canPayKicker(ai, sa);
        boolean found = false;
        int mine = 0;
        int theirs = 0;
        for (final forge.game.trigger.Trigger t : host.getTriggers()) {
            // run 11: a self narrowed to "cast from your hand" too, and only when the trigger's own condition holds
            if (!selfEnters(t) || !wouldTrigger(t, ai.getGame())) {
                continue;
            }
            for (SpellAbility s = t.ensureAbility(); s != null; s = s.getSubAbility()) {
                final String condition = s.getParamOrDefault("ConditionPresent", "");
                if (condition.contains("kicked") && condition.contains("!kicked") == kickable) {
                    continue;
                }
                if (s.getApi() == ApiType.DestroyAll && s.hasParam("ValidCards")) {
                    found = true;
                    for (final Card c : CardLists.getValidCards(ai.getGame().getCardsIn(ZoneType.Battlefield),
                            s.getParam("ValidCards"), ai, host, s)) {
                        if (c.getController().equals(ai)) {
                            mine += worth(c);
                        } else if (c.getController().isOpponentOf(ai)) {
                            theirs += worth(c);
                        }
                    }
                } else if (s.getApi() == ApiType.ChooseCard && s.hasParam("ChooseEach") && s.getSubAbility() != null
                        && s.getSubAbility().getApi() == ApiType.SacrificeAll) {
                    found = true;
                    final String[] kinds = s.getParam("ChooseEach").split(" & ");
                    for (final Player p : ai.getGame().getPlayers()) {
                        final int lost = lostKeepingOne(p, kinds);
                        if (p.equals(ai)) {
                            mine += lost;
                        } else if (p.isOpponentOf(ai)) {
                            theirs += lost;
                        }
                    }
                }
            }
        }
        if (!found || mine - theirs <= ENTER_WIPE_SLACK) {
            return null;
        }
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** What a player loses when it keeps its best nonland permanent of each kind and sacrifices the rest. */
    private static int lostKeepingOne(final Player p, final String[] kinds) {
        final CardCollection all = CardLists.filter(p.getCardsIn(ZoneType.Battlefield), c -> !c.isLand());
        final CardCollection kept = new CardCollection();
        for (final String kind : kinds) {
            Card best = null;
            for (final Card c : all) {
                if (!kept.contains(c) && c.getType().hasStringType(kind.trim()) && (best == null || worth(c) > worth(best))) {
                    best = c;
                }
            }
            if (best != null) {
                kept.add(best);
            }
        }
        int lost = 0;
        for (final Card c : all) {
            if (!kept.contains(c)) {
                lost += worth(c);
            }
        }
        return lost;
    }

    /** Whether it can pay the spell's cost with its kicker added. */
    private static boolean canPayKicker(final Player ai, final SpellAbility sa) {
        for (final forge.game.keyword.KeywordInterface ki : sa.getHostCard().getKeywords(forge.game.keyword.Keyword.KICKER)) {
            final forge.game.cost.Cost kicker = new forge.game.cost.Cost(ki.getOriginal().split(":")[1], false);
            if (!kicker.hasManaCost() || sa.getPayCosts() == null) {
                continue;
            }
            final forge.card.mana.ManaCost total = forge.card.mana.ManaCost.combine(sa.getPayCosts().getTotalMana(),
                    kicker.getTotalMana());
            if (forge.ai.ComputerUtilMana.canPayManaCost(new forge.game.mana.ManaCostBeingPaid(total), sa, ai, false)) {
                return true;
            }
        }
        return false;
    }

    /** Damage the opponents must take from "each creature deals damage to its controller" for it to be worth a card. */
    static final int HIT_AT_LEAST = 4;
    /** How many more nonland permanents the opponents must lose than it does, for "keep one of each kind" to be worth it. */
    static final int LOSE_MORE_BY = 3;

    /**
     * "Repeat for each" with no AI logic of its own: Forge's AI cast it whatever it did (RepeatEachAi's last line). Two
     * shapes from our decks: each creature deals damage to its controller (Rakdos Charm), and each player keeps one
     * permanent of each kind and sacrifices the rest (Tragic Arrogance). Null for other shapes.
     */
    public static AiAbilityDecision repeatEach(final Player ai, final SpellAbility sa) {
        final SpellAbility repeat = sa.getAdditionalAbility("RepeatSubAbility");
        if (repeat == null) {
            return null;
        }
        if (sa.hasParam("RepeatCards") && repeat.getApi() == ApiType.DealDamage
                && "RememberedController".equals(repeat.getParam("Defined"))) {
            final int each = forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), repeat.getParamOrDefault("NumDmg", "1"), repeat);
            final CardCollection all = CardLists.getValidCards(ai.getGame().getCardsIn(ZoneType.Battlefield),
                    sa.getParam("RepeatCards"), ai, sa.getHostCard(), sa);
            final int toThem = CardLists.filter(all, c -> c.getController().isOpponentOf(ai)).size() * each;
            final int toMe = CardLists.filter(all, c -> c.getController().equals(ai)).size() * each;
            final boolean worth = toThem >= HIT_AT_LEAST && toThem > 2 * toMe && ai.getLife() - toMe > LIFE_KEPT;
            return new AiAbilityDecision(worth ? 100 : 0, worth ? AiPlayDecision.WillPlay : AiPlayDecision.CantPlayAi);
        }
        final SpellAbility after = sa.getSubAbility();
        if (sa.hasParam("RepeatPlayers") && repeat.getApi() == ApiType.ChooseCard && after != null
                && after.getApi() == ApiType.SacrificeAll && after.getParamOrDefault("ValidCards", "").contains("!IsRemembered")) {
            int theyLose = 0;
            for (final Player opp : ai.getOpponents()) {
                theyLose += lostKeepingOneOfEach(opp);
            }
            final boolean worth = theyLose >= lostKeepingOneOfEach(ai) + LOSE_MORE_BY;
            return new AiAbilityDecision(worth ? 100 : 0, worth ? AiPlayDecision.WillPlay : AiPlayDecision.CantPlayAi);
        }
        // final round 2: each player returns the creature cards of the type it chooses from its graveyard
        // (Patriarch's Bidding): worth it when it gains MARGIN more than the opponents together
        if (sa.hasParam("RepeatPlayers") && repeat.getApi() == ApiType.ChooseType && after != null
                && after.getApi() == ApiType.ChangeZoneAll && "Graveyard".equals(after.getParam("Origin"))
                && "Battlefield".equals(after.getParam("Destination"))) {
            return weighed(-bestTypeInGraveyard(ai), ai, p -> -bestTypeInGraveyard(p));
        }
        // final round 2: each player keeps only colorless permanents and those of the one color it chooses
        // (Selective Obliteration)
        if (sa.hasParam("RepeatPlayers") && repeat.getApi() == ApiType.ChooseColor && after != null
                && after.getApi() == ApiType.ChangeZoneAll && "Exile".equals(after.getParam("Destination"))) {
            return weighed(lostKeepingOneColor(ai), ai, CommanderCardsAi::lostKeepingOneColor);
        }
        return null;
    }

    /**
     * Final round 2: a symmetric spell is worth casting when the opponents together lose MARGIN more than it does. Its
     * own loss is given; each opponent's comes from the function (a gain counts as a negative loss).
     */
    static AiAbilityDecision weighed(final int mine, final Player ai, final java.util.function.ToIntFunction<Player> loss) {
        int theirs = 0;
        for (final Player opp : ai.getOpponents()) {
            theirs += loss.applyAsInt(opp);
        }
        return theirs - mine >= MARGIN ? new AiAbilityDecision(100, AiPlayDecision.WillPlay)
                : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** The worth of the creature cards of the best single type in a player's graveyard (what it returns). */
    static int bestTypeInGraveyard(final Player p) {
        final CardCollection dead = CardLists.filter(p.getCardsIn(ZoneType.Graveyard), Card::isCreature);
        int best = 0;
        for (final Card c : dead) {
            for (final String type : c.getType().getCreatureTypes()) {
                final int sum = CardLists.filter(dead, d -> d.getType().hasCreatureType(type)).stream()
                        .mapToInt(CommanderCardsAi::worth).sum();
                best = Math.max(best, sum);
            }
        }
        return best;
    }

    /** What a player loses keeping only its colorless permanents and the mono-colored ones of its best color. */
    static int lostKeepingOneColor(final Player p) {
        final CardCollection colored = CardLists.filter(p.getCardsIn(ZoneType.Battlefield), c -> !c.getColor().isColorless());
        final int all = colored.stream().mapToInt(CommanderCardsAi::worth).sum();
        int kept = 0;
        for (final byte color : forge.card.MagicColor.WUBRG) {
            kept = Math.max(kept, CardLists.filter(colored, c -> c.getColor().isMonoColor() && c.getColor().hasAnyColor(color))
                    .stream().mapToInt(CommanderCardsAi::worth).sum());
        }
        return all - kept;
    }

    /** What a player loses sacrificing its n least valuable creatures. */
    static int leastCreatures(final Player p, final int n) {
        return p.getCreaturesInPlay().stream().mapToInt(CommanderCardsAi::worth).sorted().limit(n).sum();
    }

    /** What a player loses keeping only its best creature or planeswalker (Single Combat). */
    static int lostKeepingOne(final Player p) {
        final CardCollection all = CardLists.filter(p.getCardsIn(ZoneType.Battlefield), c -> c.isCreature() || c.isPlaneswalker());
        return all.stream().mapToInt(CommanderCardsAi::worth).sum() - all.stream().mapToInt(CommanderCardsAi::worth).max().orElse(0);
    }

    /** What a player loses keeping its most valuable creatures of total power at most the limit (Slaughter the Strong). */
    static int lostKeepingPower(final Player p, final int limit) {
        final java.util.List<Card> byWorth = new java.util.ArrayList<>(p.getCreaturesInPlay());
        byWorth.sort((a, b) -> worth(b) - worth(a));
        int power = 0;
        int lost = 0;
        for (final Card c : byWorth) {
            if (power + Math.max(0, c.getNetPower()) <= limit) {
                power += Math.max(0, c.getNetPower());
            } else {
                lost += worth(c);
            }
        }
        return lost;
    }

    /**
     * Final round 2 (group 2): symmetric spells Forge's AI cast whatever the board, weighed by what each player loses.
     * Each player sacrifices N creatures (Innocent Blood, Tergrid's Shadow); each player keeps a chosen few creatures and
     * sacrifices the rest (Single Combat, Slaughter the Strong); X damage to each creature of a chosen color (Sudden
     * Demise). Null for other spells.
     */
    public static AiAbilityDecision symmetricLosses(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        final SpellAbility next = sa.getSubAbility();
        if (sa.getApi() == ApiType.Sacrifice && "Player".equals(sa.getParam("Defined")) && !sa.usesTargeting()
                && sa.getParamOrDefault("SacValid", "").equals("Creature") && sa.isSpell() && next == null) {
            final int n = forge.game.ability.AbilityUtils.calculateAmount(host, sa.getParamOrDefault("Amount", "1"), sa);
            return weighed(leastCreatures(ai, n), ai, p -> leastCreatures(p, n));
        }
        if (sa.getApi() == ApiType.ChooseCard && "Player".equals(sa.getParam("Defined")) && next != null
                && next.getApi() == ApiType.SacrificeAll && sa.isSpell()) {
            if (sa.hasParam("WithTotalPower")) {
                final int limit = Integer.parseInt(sa.getParam("WithTotalPower"));
                return weighed(lostKeepingPower(ai, limit), ai, p -> lostKeepingPower(p, limit));
            }
            // narrowed by the scan: only "keep one creature or planeswalker" (Single Combat), not Cataclysm's kinds
            if ("Creature,Planeswalker".equals(sa.getParam("Choices")) && !sa.hasParam("Amount")) {
                return weighed(lostKeepingOne(ai), ai, CommanderCardsAi::lostKeepingOne);
            }
        }
        if (sa.getApi() == ApiType.ChooseColor && next != null && next.getApi() == ApiType.DamageAll && sa.isSpell()
                && next.getParamOrDefault("ValidCards", "").contains("ChosenColor") && "X".equals(next.getParam("NumDmg"))) {
            final int x = forge.ai.ComputerUtilMana.determineLeftoverMana(sa, ai, false);
            int best = Integer.MIN_VALUE;
            byte bestColor = 0;
            for (final byte color : forge.card.MagicColor.WUBRG) {
                final java.util.function.ToIntFunction<Player> killed = p -> p.getCreaturesInPlay().stream()
                        .filter(c -> c.getColor().hasAnyColor(color) && c.getNetToughness() <= x).mapToInt(CommanderCardsAi::worth).sum();
                int theirs = 0;
                for (final Player opp : ai.getOpponents()) {
                    theirs += killed.applyAsInt(opp);
                }
                if (theirs - killed.applyAsInt(ai) > best) {
                    best = theirs - killed.applyAsInt(ai);
                    bestColor = color;
                }
            }
            if (x < 1 || best < MARGIN) {
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            sa.setXManaCostPaid(x);
            // final review: name at resolution the color weighed here, not the AILogic's guess
            planColor(sa, bestColor);
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        return null;
    }

    /**
     * Final round 2 (group 2): cards Forge's AI played with nothing to answer, now played only when needed. Reversing
     * the turn order (Aeon Engine) never helps on its own in a four player game; a coin flip that saves or sacrifices
     * its source (Frenetic Sliver) only when the source is threatened; +0/+N to a player's creatures (Shields of Velis
     * Vel) only when one of its creatures is threatened; preventing the damage of a chosen color (Prismatic Strands)
     * only against an attack on it or a threat to its creatures; returning creatures from its graveyard during an
     * opponent's combat (Wake the Dead) only while it is attacked and blockers are still to come. A refusal when not
     * needed; null when needed (the effect's own AI then decides) and for other cards.
     */
    public static AiAbilityDecision onlyWhenNeeded(final Player ai, final SpellAbility sa) {
        final forge.game.Game game = ai.getGame();
        final Card host = sa.getHostCard();
        if (sa.getApi() == ApiType.ReverseTurnOrder) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        final java.util.function.Supplier<java.util.List<forge.game.GameObject>> threatened =
                () -> forge.ai.ComputerUtil.predictThreatenedObjects(ai, null);
        final SpellAbility lose = sa.getAdditionalAbility("LoseSubAbility");
        final SpellAbility win = sa.getAdditionalAbility("WinSubAbility");
        if (sa.getApi() == ApiType.FlipCoin && lose != null && lose.getApi() == ApiType.Sacrifice && win != null
                && win.getApi() == ApiType.ChangeZone && "Self".equals(win.getParam("Defined"))) {
            return decided(threatened.get().contains(host));
        }
        if (sa.getApi() == ApiType.PumpAll && sa.usesTargeting() && sa.hasParam("NumDef") && !sa.hasParam("NumAtt")
                && !sa.hasParam("KW")) {
            // final review: only damage that +N saves its creature from, not a Murder or a bigger blast
            final int n = forge.game.ability.AbilityUtils.calculateAmount(host, sa.getParam("NumDef").replace("+", ""), sa);
            final java.util.Map<Card, Integer> hits = new java.util.HashMap<>();
            stackDamage(ai, hits, null);
            return decided(hits.entrySet().stream().anyMatch(e -> {
                final int left = e.getKey().getNetToughness() - e.getKey().getDamage();
                return e.getValue() >= left && e.getValue() < left + n;
            }));
        }
        final SpellAbility next = sa.getSubAbility();
        if (sa.getApi() == ApiType.ChooseColor && next != null && next.getApi() == ApiType.Effect && next.hasParam("ReplacementEffects")
                && host.getSVar(next.getParam("ReplacementEffects")).contains("Prevent$ True")) {
            // final review: damage coming at it or its permanents, from an attack on it or the stack, and the color
            // that brings the most of it (named at resolution)
            final java.util.Map<Byte, Integer> byColor = new java.util.HashMap<>();
            final forge.game.combat.Combat combat = game.getCombat();
            if (combat != null) {
                for (final Card c : combat.getAttackersOf(ai)) {
                    for (final byte color : forge.card.MagicColor.WUBRG) {
                        if (c.getColor().hasAnyColor(color)) {
                            byColor.merge(color, Math.max(0, c.getNetCombatDamage()), Integer::sum);
                        }
                    }
                }
            }
            stackDamage(ai, new java.util.HashMap<>(), byColor);
            final java.util.Optional<java.util.Map.Entry<Byte, Integer>> most = byColor.entrySet().stream()
                    .filter(e -> e.getValue() > 0).max(java.util.Map.Entry.comparingByValue());
            most.ifPresent(e -> planColor(sa, e.getKey()));
            return decided(most.isPresent());
        }
        if (sa.getApi() == ApiType.ChangeZone && "Graveyard".equals(sa.getParam("Origin")) && "Battlefield".equals(sa.getParam("Destination"))
                && sa.hasParam("OpponentTurn") && sa.getParamOrDefault("ActivationPhases", "").startsWith("BeginCombat")) {
            final forge.game.combat.Combat combat = game.getCombat();
            final boolean beforeBlockers = game.getPhaseHandler().getPhase().isBefore(forge.game.phase.PhaseType.COMBAT_DECLARE_BLOCKERS);
            return decided(beforeBlockers && combat != null && !combat.getAttackersOf(ai).isEmpty());
        }
        return null;
    }

    /**
     * Final round 2 (group 2): costs Forge's AI paid for too little. Discarding its hand to draw one card for each of
     * something it controls (Slate of Ancestry) only when it draws more than it discards; a creature spell is held when
     * a permanent of its own would deal it lethal damage as it enters (Marauding Raptor). A refusal, or null.
     */
    public static AiAbilityDecision costsTooMuch(final Player ai, final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (sa.getApi() == ApiType.Draw && sa.getPayCosts() != null && sa.getPayCosts().getCostParts().stream()
                        .anyMatch(p -> p instanceof forge.game.cost.CostDiscard d && "Hand".equals(d.getType()))
                && host.getSVar(sa.getParamOrDefault("NumCards", "")).startsWith("Count$Valid")) {
            final int draws = forge.game.ability.AbilityUtils.calculateAmount(host, sa.getParam("NumCards"), sa);
            return draws > ai.getCardsIn(ZoneType.Hand).size() ? null : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        if (sa.isSpell() && host.isCreature()) {
            for (final Card mine : ai.getCardsIn(ZoneType.Battlefield)) {
                for (final forge.game.trigger.Trigger t : mine.getTriggers()) {
                    if (t.getMode() != forge.game.trigger.TriggerType.ChangesZone || !"Battlefield".equals(t.getParam("Destination"))
                            || !t.getParamOrDefault("ValidCard", "").startsWith("Creature.Other+YouCtrl")) {
                        continue;
                    }
                    final String exec = mine.getSVar(t.getParamOrDefault("Execute", ""));
                    final java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("DealDamage \\| Defined\\$ TriggeredCard\\w* \\| NumDmg\\$ (\\d+)").matcher(exec);
                    if (m.find() && Integer.parseInt(m.group(1)) >= host.getNetToughness()
                            && !host.hasKeyword(forge.game.keyword.Keyword.INDESTRUCTIBLE)) {
                        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
                    }
                }
            }
        }
        return null;
    }

    /**
     * Final round 2 (group 4): "two target players exchange life totals" (Profane Transfusion, Soul Conduit): Forge's
     * AI targeted only the opponent (its own TODO), so the exchange it meant to make never had itself as the other.
     */
    public static boolean exchangesWithItself(final Player ai, final SpellAbility sa) {
        return sa.getTargetRestrictions() != null && sa.getMinTargets() >= 2 && sa.canTarget(ai)
                && !sa.getTargets().contains(ai);
    }

    /**
     * Final round 2 (group 4): a clash whose follow-up returns its target to its owner's hand (Whirlpool Whelm): Forge's
     * AI took Springjack Knight's targeting, its own best creature (its own TODO).
     */
    public static boolean clashBounces(final SpellAbility sa) {
        final SpellAbility next = sa.getSubAbility();
        return sa.getApi() == ApiType.Clash && next != null && next.getApi() == ApiType.ChangeZone
                && "Hand".equals(next.getParam("Destination")) && "Targeted".equals(next.getParam("Defined"));
    }

    /**
     * Final round 3 (group 3): an X spell whose targets depend on X (Dominate: mana value X or less; Entrancing Melody:
     * exactly X; Dance of the Manse: X or less from its graveyard; Hour of Eternity: X targets). Forge's AI looked for a
     * target before X was chosen, read X as 0, and found none ("TargetingFailed"). Chooses X first: the most it can pay
     * (and, for X targets, no more than there are), or for "exactly X" the X of the opponents' best creature it can
     * afford. Returns a refusal when no target is worth it, otherwise null with X set, so the effect's AI targets.
     */
    public static AiAbilityDecision xForTarget(final Player ai, final SpellAbility sa) {
        if (!sa.isSpell() || !sa.usesTargeting() || sa.getPayCosts() == null || sa.getPayCosts().getTotalMana() == null) {
            return null;
        }
        final int xs = sa.getPayCosts().getTotalMana().countX();
        final String valid = sa.getParamOrDefault("ValidTgts", "");
        final boolean upTo = valid.contains("cmcLEX");
        final boolean exactly = valid.contains("cmcEQX");
        final boolean count = "X".equals(sa.getParam("TargetMin")) || "X".equals(sa.getParam("TargetMax"));
        // narrowed by the scan: control spells, and moves out of a graveyard (more is better there); not bounces or
        // exiles of X permanents, where Forge could then be forced onto its own
        // final review: graveyard moves only onto the battlefield, or exiled to be copied (Hour of Eternity); not exiles
        // or returns to hand, where the most valuable first is the wrong order (Midnight Ritual, Rats' Feast, Long Rest)
        final SpellAbility next = sa.getSubAbility();
        final boolean fromGraveyard = sa.getApi() == ApiType.ChangeZone && "Graveyard".equals(sa.getParam("Origin"))
                && ("Battlefield".equals(sa.getParam("Destination"))
                    || next != null && (next.getApi() == ApiType.Clone || next.getApi() == ApiType.CopyPermanent));
        if (xs == 0 || !upTo && !exactly && !count || sa.getApi() != ApiType.GainControl && !fromGraveyard
                || fromGraveyard && exactly) {
            return null;
        }
        final int most = forge.ai.ComputerUtilMana.determineLeftoverMana(sa, ai, false); // already X, however many X
        if (most < 1) {
            return new AiAbilityDecision(0, AiPlayDecision.CantAffordX);
        }
        if (fromGraveyard) {
            sa.setXManaCostPaid(most);
            // final review: only when every card it could target is its own (a spell that may take from any
            // graveyard stays Forge's); each target checked as it is added (different mana values: Agadeem's Awakening)
            final CardCollection any = CardLists.filter(ai.getGame().getCardsIn(ZoneType.Graveyard), sa::canTarget);
            if (any.anyMatch(c -> !c.getOwner().equals(ai))) {
                return null;
            }
            final java.util.List<Card> dead = new java.util.ArrayList<>(any);
            dead.sort((a, b) -> b.getCMC() - a.getCMC());
            sa.resetTargets();
            for (final Card c : dead) {
                if (sa.getTargets().size() < most && sa.canTarget(c)) {
                    sa.getTargets().add(c);
                }
            }
            // final review: X is the count only where the count is X (Hour of Eternity); where X is a mana value limit
            // (Dance of the Manse) it stays the most it can pay, or its own targets would no longer qualify
            if ("X".equals(sa.getParam("TargetMin"))) {
                sa.setXManaCostPaid(sa.getTargets().size());
            }
            if (sa.getTargets().isEmpty() || !sa.isTargetNumberValid()) {
                sa.resetTargets();
                return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
            }
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        if (!exactly) {
            int x = most;
            if (count) {
                // final review: only the opponents' permanents count (Mass Manipulation)
                sa.setXManaCostPaid(most);
                x = Math.min(most, (int) ai.getGame().getCardsIn(ZoneType.Battlefield).stream()
                        .filter(c -> c.getController().isOpponentOf(ai) && sa.canTarget(c)).count());
            }
            if (x < 1) {
                return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
            }
            sa.setXManaCostPaid(x);
            return null;
        }
        Card best = null;
        for (int x = 0; x <= most; x++) {
            sa.setXManaCostPaid(x);
            for (final Card c : ai.getGame().getCardsIn(ZoneType.Battlefield)) {
                // final review: not a creature Forge's control AI would then refuse (a card it cannot play well)
                if (c.isCreature() && c.getController().isOpponentOf(ai) && sa.canTarget(c)
                        && !forge.ai.ComputerUtilCard.isCardRemAIDeck(c) && (best == null || worth(c) > worth(best))) {
                    best = c;
                }
            }
        }
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
        }
        sa.setXManaCostPaid(best.getCMC());
        return null;
    }

    /** Colors a rule chose when it decided to play, named at resolution by threatColor (final round 2's review). */
    private static final java.util.Map<SpellAbility, String> COLOR_PLAN =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    static void planColor(final SpellAbility sa, final byte color) {
        COLOR_PLAN.put(sa.getRootAbility(), forge.card.MagicColor.toLongString(color));
    }

    /**
     * The damage the opponents' spells and abilities on the stack would deal: to each of its creatures (into hits), and
     * to it or its creatures by the color of each source (into byColor, when given). DealDamage at targets and DamageAll
     * to valid creatures and players.
     */
    static void stackDamage(final Player ai, final java.util.Map<Card, Integer> hits, final java.util.Map<Byte, Integer> byColor) {
        for (final forge.game.spellability.SpellAbilityStackInstance si : ai.getGame().getStack()) {
            for (SpellAbility s = si.getSpellAbility(); s != null; s = s.getSubAbility()) {
                final Player who = s.getActivatingPlayer();
                final Card src = s.getHostCard();
                if (who == null || !who.isOpponentOf(ai) || src == null
                        || s.getApi() != ApiType.DealDamage && s.getApi() != ApiType.DamageAll) {
                    continue;
                }
                final int dmg = forge.game.ability.AbilityUtils.calculateAmount(src, s.getParamOrDefault("NumDmg", "0"), s);
                int total = 0;
                if (s.getApi() == ApiType.DealDamage && s.usesTargeting()) {
                    for (final Card c : s.getTargets().getTargetCards()) {
                        if (c.getController().equals(ai) && c.isCreature()) {
                            hits.merge(c, dmg, Integer::sum);
                            total += dmg;
                        }
                    }
                    for (final Player p : s.getTargets().getTargetPlayers()) {
                        total += p.equals(ai) ? dmg : 0;
                    }
                } else if (s.getApi() == ApiType.DamageAll) {
                    for (final Card c : CardLists.getValidCards(ai.getCreaturesInPlay(), s.getParamOrDefault("ValidCards", "Creature"), who, src, s)) {
                        hits.merge(c, dmg, Integer::sum);
                        total += dmg;
                    }
                    if (s.hasParam("ValidPlayers") && ai.isValid(s.getParam("ValidPlayers"), who, src, s)) {
                        total += dmg;
                    }
                }
                if (byColor != null && total > 0) {
                    for (final byte color : forge.card.MagicColor.WUBRG) {
                        if (src.getColor().hasAnyColor(color)) {
                            byColor.merge(color, total, Integer::sum);
                        }
                    }
                }
            }
        }
    }

    /** Not needed: a refusal. Needed: null, so the effect's own AI goes on to decide and choose its targets. */
    private static AiAbilityDecision decided(final boolean needed) {
        return needed ? null : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** How many more cards it must gain than the opponents do on average, for a wheel to be worth casting. */
    static final int WHEEL_AHEAD_BY = 3;

    /**
     * "Each player discards their hand, then draws as many as the most anyone discarded" (Windfall): worth it when it
     * gains clearly more cards than the opponents do. Forge's AI cast it even with a good hand of its own while the
     * opponents had none, giving each of them a new hand. Null for other spells.
     */
    public static AiAbilityDecision wheel(final Player ai, final SpellAbility sa) {
        final SpellAbility draw = sa.getSubAbility();
        if (sa.getApi() != ApiType.Discard || !"Hand".equals(sa.getParam("Mode")) || !"Player".equals(sa.getParam("Defined"))
                || draw == null || draw.getApi() != ApiType.Draw || !"Player".equals(draw.getParam("Defined"))) {
            return null;
        }
        // its own hand without the wheel itself
        final int mine = Math.max(0, ai.getCardsIn(ZoneType.Hand).size() - (sa.getHostCard().isInZone(ZoneType.Hand) ? 1 : 0));
        int most = mine;
        for (final Player opp : ai.getOpponents()) {
            most = Math.max(most, opp.getCardsIn(ZoneType.Hand).size());
        }
        double theirGain = 0;
        for (final Player opp : ai.getOpponents()) {
            theirGain += most - opp.getCardsIn(ZoneType.Hand).size();
        }
        theirGain /= Math.max(1, ai.getOpponents().size());
        final boolean worth = (most - mine) - theirGain >= WHEEL_AHEAD_BY;
        return new AiAbilityDecision(worth ? 100 : 0, worth ? AiPlayDecision.WillPlay : AiPlayDecision.CantPlayAi);
    }

    /**
     * "Move a counter from a permanent you control onto another target permanent" (Nesting Grounds, written as a pump
     * with no pump that targets the first permanent): worth it to move a -1/-1 counter off its own permanent onto an
     * opponent's creature, best one it kills. Null for other abilities.
     */
    public static AiAbilityDecision moveBadCounter(final Player ai, final SpellAbility sa) {
        final SpellAbility move = sa.getSubAbility();
        if (sa.getApi() != ApiType.Pump || sa.hasParam("NumAtt") || sa.hasParam("NumDef") || sa.hasParam("KW")
                || move == null || move.getApi() != ApiType.MoveCounter || !"ParentTarget".equals(move.getParam("Source"))) {
            return null;
        }
        Card from = null;
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            if (c.getCounters(forge.game.card.CounterEnumType.M1M1) > 0 && sa.canTarget(c)) {
                from = c;
                break;
            }
        }
        if (from == null) {
            // no -1/-1 counter to move: other cards of this shape (Rikku, Black Panther) keep Forge's own logic
            return null;
        }
        final CardCollection theirs = CardLists.filter(ai.getOpponents().getCardsIn(ZoneType.Battlefield),
                c -> c.isCreature() && move.canTarget(c));
        final CardCollection killed = CardLists.filter(theirs, c -> c.getNetToughness() <= 1);
        final Card to = ComputerUtilCard.getBestCreatureAI(killed.isEmpty() ? theirs : killed);
        if (to == null) {
            return null;
        }
        sa.resetTargets();
        sa.getTargets().add(from);
        move.resetTargets();
        move.getTargets().add(to);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /** True for the counter move of a moveBadCounter plan, with its targets already chosen. */
    public static boolean movePlanned(final SpellAbility move) {
        final SpellAbility parent = move.getParent();
        return move.getApi() == ApiType.MoveCounter && "ParentTarget".equals(move.getParam("Source"))
                && move.getTargets() != null && !move.getTargets().isEmpty() && parent != null
                && parent.getApi() == ApiType.Pump && !parent.hasParam("NumAtt") && !parent.hasParam("NumDef")
                && !parent.hasParam("KW") && parent.getTargets() != null && !parent.getTargets().isEmpty();
    }

    /**
     * "Creatures your opponents control lose hexproof and shroud" (Arcane Lighthouse): worth it when an opponent has
     * such a creature and its hand holds a spell that targets creatures. Forge's AI never used it. Null for other
     * abilities.
     */
    public static AiAbilityDecision openHexproof(final Player ai, final SpellAbility sa) {
        final String removes = sa.getParamOrDefault("RemoveKeywords", "");
        if (sa.getApi() != ApiType.AnimateAll || !removes.contains("Hexproof") || !sa.getParamOrDefault("ValidCards", "").contains("OppCtrl")) {
            return null;
        }
        final boolean shielded = ai.getOpponents().getCreaturesInPlay().anyMatch(
                c -> c.hasKeyword(forge.game.keyword.Keyword.HEXPROOF) || c.hasKeyword(forge.game.keyword.Keyword.SHROUD));
        // Only where the answer can follow before the effect ends (final review): an opponent's end step with an
        // instant answer, or its own main phase with the stack empty.
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        final boolean theirEnd = ph.getPlayerTurn().isOpponentOf(ai) && ph.is(forge.game.phase.PhaseType.END_OF_TURN);
        final boolean myMain = ph.isPlayerTurn(ai) && ph.getPhase().isMain() && ai.getGame().getStack().isEmpty();
        // The mana left after this ability: the source taps itself and the rest of its cost comes from elsewhere.
        final int left = forge.ai.ComputerUtilMana.getAvailableManaEstimate(ai, false) - 1
                - (sa.getPayCosts() == null ? 0 : sa.getPayCosts().getTotalMana().getCMC());
        boolean answer = false;
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            final boolean inTime = myMain || theirEnd && (c.isInstant() || c.hasKeyword(forge.game.keyword.Keyword.FLASH));
            if (!inTime || c.getCMC() > left) {
                continue;
            }
            for (final SpellAbility spell : c.getSpellAbilities()) {
                if (removes(spell)) {
                    answer = true;
                }
            }
        }
        final boolean worth = shielded && answer;
        return new AiAbilityDecision(worth ? 100 : 0, worth ? AiPlayDecision.WillPlay : AiPlayDecision.CantPlayAi);
    }

    /**
     * "Sacrifice this: put your commander into your hand from the command zone" (Command Beacon): worth a land only once
     * a commander there carries tax (it has been cast before); at no tax it saves nothing (final review). Null for other
     * abilities.
     */
    public static AiAbilityDecision commanderToHand(final Player ai, final SpellAbility sa) {
        // final round 2: any cost, not only a sacrifice (Netherborn Altar's soul counters cost life; it reaches Command
        // Beacon, Netherborn Altar and Road of Return, all worth it only with tax to save)
        if (sa.getApi() != ApiType.ChangeZone || !sa.getParamOrDefault("Origin", "").contains("Command")
                || !"Hand".equals(sa.getParam("Destination")) || !sa.getParamOrDefault("ChangeType", "").contains("IsCommander")) {
            return null;
        }
        final boolean taxed = ai.getCardsIn(ZoneType.Command).anyMatch(c -> c.isCommander() && ai.getCommanderCast(c) > 0);
        // final review: a life cost that grows with counters its cost adds (Netherborn Altar: 3 per soul counter,
        // counted after the new one) must leave LIFE_KEPT
        final SpellAbility next = sa.getSubAbility();
        if (taxed && next != null && next.getApi() == ApiType.LoseLife && "You".equals(next.getParamOrDefault("Defined", "You"))) {
            final Card host = sa.getHostCard();
            final java.util.regex.Matcher m = java.util.regex.Pattern.compile("Count\\$CardCounters\\.(\\w+)/Times\\.(\\d+)")
                    .matcher(host.getSVar(next.getParamOrDefault("LifeAmount", "")));
            final int loss = m.find()
                    ? (host.getCounters(forge.game.card.CounterType.getType(m.group(1))) + 1) * Integer.parseInt(m.group(2))
                    : forge.game.ability.AbilityUtils.calculateAmount(host, next.getParamOrDefault("LifeAmount", "0"), next);
            if (ai.getLife() - loss < LIFE_KEPT) {
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
        }
        return new AiAbilityDecision(taxed ? 100 : 0, taxed ? AiPlayDecision.WillPlay : AiPlayDecision.CantPlayAi);
    }

    /** A spell that destroys, exiles, bounces, damages, shrinks or takes a target creature: an answer to one. */
    static boolean removes(final SpellAbility spell) {
        if (!spell.usesTargeting() || spell.getTargetRestrictions() == null
                || java.util.Arrays.stream(spell.getTargetRestrictions().getValidTgts()).noneMatch(v -> v.startsWith("Creature"))) {
            return false;
        }
        final ApiType api = spell.getApi();
        return api == ApiType.Destroy || api == ApiType.DealDamage || api == ApiType.GainControl
                || api == ApiType.ChangeZone && !"Battlefield".equals(spell.getParam("Destination"))
                || api == ApiType.Pump && spell.isCurse();
    }

    /** How many nonland permanents a player loses keeping one artifact, creature, enchantment and planeswalker. */
    static int lostKeepingOneOfEach(final Player p) {
        final CardCollection nonland = CardLists.filter(p.getCardsIn(ZoneType.Battlefield), c -> !c.isLand());
        int kept = 0;
        final java.util.Set<Card> keep = new java.util.HashSet<>();
        for (final java.util.function.Predicate<Card> kind : java.util.List.<java.util.function.Predicate<Card>>of(
                Card::isArtifact, Card::isCreature, Card::isEnchantment, Card::isPlaneswalker)) {
            for (final Card c : nonland) {
                if (kind.test(c) && !keep.contains(c)) {
                    keep.add(c);
                    kept++;
                    break;
                }
            }
        }
        return nonland.size() - kept;
    }

    private static boolean paysLifeX(final SpellAbility sa) {
        for (final forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostPayLife life && "X".equals(life.getAmount())) {
                return true;
            }
        }
        return false;
    }

    /**
     * A tap spell whose next step removes the tapped creature when its condition holds (Dispatch with metalcraft exiles
     * it): that is removal, worth an opponent's best creature at any time. Null when the spell is only a tap.
     */
    public static AiAbilityDecision tapThatRemoves(final Player ai, final SpellAbility sa) {
        final SpellAbility next = sa.getSubAbility();
        if (!sa.usesTargeting() || next == null || next.getApi() != ApiType.ChangeZone
                || !"Targeted".equals(next.getParam("Defined")) || !next.metConditions()) {
            return null;
        }
        final String to = next.getParam("Destination");
        if (!"Exile".equals(to) && !"Graveyard".equals(to)) {
            return null;
        }
        final CardCollection theirs = CardLists.filter(ai.getOpponents().getCardsIn(ZoneType.Battlefield),
                c -> c.isCreature() && sa.canTarget(c));
        final Card best = ComputerUtilCard.getBestCreatureAI(theirs);
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
        }
        sa.resetTargets();
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * ai-cards 10e (final round 4): a cheap spell whose worth is its draw, with a first effect that costs nothing:
     * "the next creature spell you cast this turn can't be countered; draw a card" (Insist), "add two mana in any
     * combination of colors; draw a card" (Manamorphose, its mana at least its cost). Forge's AI had no reason to cast
     * either. Cast in its own main phase. Null for other spells, and for one with an AI logic of its own (Summitfest
     * Closing Ceremony's ManaRitual).
     */
    public static AiAbilityDecision castsForTheDraw(final Player ai, final SpellAbility sa) {
        if (!sa.isSpell() || sa.getHostCard() == null || sa.hasParam("AILogic")) {
            return null;
        }
        final SpellAbility draw = sa.getSubAbility();
        if (draw == null || draw.getApi() != ApiType.Draw || draw.getSubAbility() != null
                || !"1".equals(draw.getParamOrDefault("NumCards", "1")) || !"You".equals(draw.getParamOrDefault("Defined", "You"))) {
            return null;
        }
        if (sa.getApi() == ApiType.Mana) {
            final int made = forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParamOrDefault("Amount", "1"), sa);
            if (made < sa.getHostCard().getCMC()) {
                return null;
            }
        } else if (sa.getApi() != ApiType.DelayedTrigger || !"True".equals(sa.getParam("ThisTurn"))) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        return ph.isPlayerTurn(ai) && ph.getPhase().isMain()
                ? new AiAbilityDecision(100, AiPlayDecision.WillPlay) : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /**
     * ai-cards 10h (final round 4): an aura whose creature deals and is dealt no combat damage (Ghostly Possession: "all
     * combat damage that would be dealt to and dealt by enchanted creature is prevented"). Its card file says Pump, so
     * Forge's AI put it on its own creature and stopped that creature's damage; it belongs on an opponent's attacker.
     */
    public static boolean blanksCombatDamage(final Card aura) {
        if (aura == null || !aura.isAura()) {
            return false;
        }
        for (final forge.game.staticability.StaticAbility st : aura.getStaticAbilities()) {
            if (st.getParamOrDefault("AddKeyword", "").contains("Prevent all combat damage that would be dealt to and dealt by")) {
                return true;
            }
        }
        return false;
    }

    /** The opponent's creature with the most power to put such an aura on; when there is none, nothing (or any, mandatory). */
    public static Card creatureToBlank(final Player ai, final java.util.List<Card> list, final boolean mandatory) {
        Card best = null;
        for (final Card c : list) {
            if (c.isCreature() && c.getController().isOpponentOf(ai) && c.getNetPower() > 0
                    && (best == null || c.getNetPower() > best.getNetPower())) {
                best = c;
            }
        }
        return best != null || !mandatory ? best : leastValued(ai, list);
    }

    /** Final review M7: a forced attach with no good choice goes on its least valuable creature, else the least valuable card. */
    static Card leastValued(final Player ai, final java.util.List<Card> list) {
        Card least = null;
        for (final Card c : list) {
            final boolean mine = c.getController() == ai;
            final boolean leastMine = least != null && least.getController() == ai;
            if (least == null || mine && !leastMine || mine == leastMine && worth(c) < worth(least)) {
                least = c;
            }
        }
        return least;
    }

    /**
     * ai-cards 10i (final round 4): equipment that gives defender (Peregrine Mask: defender, flying and first strike).
     * Forge's pump logic skipped a creature that already had defender and would have stopped an attacker; it belongs only
     * on a creature that already has defender, where the flying and first strike make a better blocker.
     */
    public static boolean givesDefender(final Card equipment) {
        if (equipment == null || !equipment.isEquipment()) {
            return false;
        }
        boolean defender = false;
        for (final forge.game.staticability.StaticAbility st : equipment.getStaticAbilities()) {
            // final review M8: equipment that also grants an ability (Dragon Throne of Tarkir) stays Forge's
            if (st.hasParam("AddAbility") || st.hasParam("AddTrigger") || st.hasParam("AddStaticAbility")) {
                return false;
            }
            if (java.util.Arrays.asList(st.getParamOrDefault("AddKeyword", "").split(" & ")).contains("Defender")) {
                defender = true;
            }
        }
        return defender;
    }

    /** Its creature that already has defender, the one with the most toughness; when there is none, nothing (or any, mandatory). */
    public static Card defenderToEquip(final Player ai, final java.util.List<Card> list, final boolean mandatory) {
        Card best = null;
        for (final Card c : list) {
            if (c.isCreature() && c.getController() == ai && c.hasKeyword(forge.game.keyword.Keyword.DEFENDER)
                    && (best == null || c.getNetToughness() > best.getNetToughness())) {
                best = c;
            }
        }
        return best != null || !mandatory ? best : leastValued(ai, list);
    }

    /**
     * ai-cards 10j (final round 4): "{0}: remove target attacking creature you control from combat and untap it"
     * (Reconnaissance). Forge's AI never used it. After combat damage on its own turn, a free use untaps its tapped
     * attacker, the best one, to block on the opponents' turns; before damage it changes nothing, since a creature removed
     * before damage deals none. Null for other abilities.
     */
    public static AiAbilityDecision untapsAttackerAfterDamage(final Player ai, final SpellAbility sa) {
        final SpellAbility untap = sa.getSubAbility();
        if (sa.getApi() != ApiType.RemoveFromCombat || !sa.usesTargeting() || untap == null || untap.getApi() != ApiType.Untap
                || sa.getPayCosts() == null || sa.getPayCosts().getTotalMana().getCMC() > 0 || !sa.getPayCosts().isReusuableResource()) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        final forge.game.combat.Combat combat = ai.getGame().getCombat();
        if (!ph.isPlayerTurn(ai) || combat == null || ph.getPhase() != forge.game.phase.PhaseType.COMBAT_DAMAGE
                && ph.getPhase() != forge.game.phase.PhaseType.COMBAT_END) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        Card best = null;
        for (final Card c : combat.getAttackers()) {
            if (c.getController() == ai && c.isTapped() && sa.canTarget(c) && (best == null || worth(c) > worth(best))) {
                best = c;
            }
        }
        if (best == null) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        sa.resetTargets();
        sa.getTargets().add(best);
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    /**
     * ai-cards 10g (final round 4): "double target creature's power X times" (Exponential Growth). Forge's repeat AI
     * assumed a player target, so it never cast a spell aimed at a creature. Before combat on its own turn, when no
     * opponent has an untapped creature or a planeswalker, it picks a creature that can attack and the least X that makes
     * its power at least the most life among the opponents (lethal whichever one the attack goes to), when X can be
     * paid. Null for other spells.
     */
    public static AiAbilityDecision doublesForLethal(final Player ai, final SpellAbility sa) {
        final SpellAbility pump = sa.getAdditionalAbility("RepeatSubAbility");
        if (!sa.isSpell() || sa.getApi() != ApiType.Repeat || !sa.usesTargeting() || pump == null
                || pump.getApi() != ApiType.Pump || !"Double".equals(pump.getParam("NumAtt")) || !sa.costHasManaX()) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(ai) || ph.getPhase() != forge.game.phase.PhaseType.MAIN1) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        // final review I2: Forge's attack chooses its own defender (or a planeswalker), so the doubled power must be
        // lethal against whichever opponent it attacks: every opponent without untapped blockers or planeswalkers, and
        // the power at least the most life among them
        int life = 0;
        for (final Player p : ai.getOpponents()) {
            if (!CardLists.filter(p.getCreaturesInPlay(), c -> c.isUntapped()).isEmpty() || !p.getPlaneswalkersInPlay().isEmpty()
                    || !p.canLoseLife()) {
                return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            }
            life = Math.max(life, p.getLife());
        }
        final int most = forge.ai.ComputerUtilCost.setMaxXValue(sa, ai, false);
        for (final Card c : ai.getCreaturesInPlay()) {
            if (!sa.canTarget(c) || !forge.game.combat.CombatUtil.canAttack(c) || c.getNetPower() <= 0) {
                continue;
            }
            int x = 0;
            for (long power = c.getNetPower(); power < life; power *= 2) {
                x++;
            }
            if (x >= 1 && x <= most) {
                sa.setXManaCostPaid(x);
                sa.resetTargets();
                sa.getTargets().add(c);
                return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
            }
        }
        sa.setXManaCostPaid(null);
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** How much more each creature it would reveal must be worth, on average, than one it exiles. */
    static final int POLYMORPH_GAIN = 50;

    /**
     * ai-cards 10f (final round 4): "exile all creatures you control, then reveal until that many creature cards and put
     * them onto the battlefield" (Mass Polymorph). Forge's AI had no logic for it. Cast when its library holds at least
     * as many creature cards as it controls creatures and those creature cards are worth, on average, clearly more than
     * the creatures it exiles (tokens become real creatures; good creatures are kept). Its deck's contents, not their
     * order, are what a player knows. Null for other spells.
     */
    public static AiAbilityDecision polymorphsCreatures(final Player ai, final SpellAbility sa) {
        final SpellAbility dig = sa.getSubAbility();
        if (!sa.isSpell() || sa.getApi() != ApiType.ChangeZoneAll || !"Exile".equals(sa.getParam("Destination"))
                || !"Creature.YouCtrl".equals(sa.getParam("ChangeType")) || dig == null || dig.getApi() != ApiType.DigUntil
                || !"Battlefield".equals(dig.getParam("FoundDestination"))) {
            return null;
        }
        final CardCollection mine = CardLists.filter(ai.getCardsIn(ZoneType.Battlefield), Card::isCreature);
        final CardCollection library = CardLists.filter(ai.getCardsIn(ZoneType.Library), Card::isCreature);
        // final review M6: after combat only, so attackers are not traded for summoning sick ones; and never its own
        // commander (back to the command zone, taxed) or a creature it controls but does not own (exiled for good)
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (mine.isEmpty() || library.size() < mine.size() || !ph.isPlayerTurn(ai)
                || ph.getPhase() != forge.game.phase.PhaseType.MAIN2
                || mine.anyMatch(c -> c.isCommander() || c.getOwner() != ai)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        int exiled = 0;
        for (final Card c : mine) {
            exiled += worth(c);
        }
        long revealed = 0;
        for (final Card c : library) {
            revealed += worth(c);
        }
        final long expected = revealed * mine.size() / library.size();
        return expected > exiled + (long) POLYMORPH_GAIN * mine.size()
                ? new AiAbilityDecision(100, AiPlayDecision.WillPlay) : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** The basic land type retypesLandsFor chose for each decision, for the type choice to make. */
    private static final java.util.Map<SpellAbility, String> LAND_TYPE = new java.util.WeakHashMap<>();

    /**
     * ai-cards 10d (final round 4): "sacrifice this: choose a basic land type; each land you control becomes that
     * type" (Elsewhere Flask). Forge's AI has no logic for a type choice without AILogic, so it never used it. In its
     * own main phase it does when a spell in its hand cannot be paid now but needs only one color, and its untapped lands,
     * all made that color's basic type, would pay for it; the type is kept for the choice (landTypeFor). Null for others.
     */
    public static AiAbilityDecision retypesLandsFor(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.ChooseType || !"Basic Land".equals(sa.getParam("Type"))) {
            return null;
        }
        final SpellAbility sub = sa.getSubAbility();
        if (sub == null || sub.getApi() != ApiType.AnimateAll || !"ChosenType".equals(sub.getParam("Types"))
                || !sub.hasParam("RemoveLandTypes")) {
            return null;
        }
        // final review M5: an activation that costs mana (Terraformer) stays Forge's; no type kept from an earlier decision
        LAND_TYPE.remove(sa.getRootAbility());
        if (sa.getPayCosts() != null && sa.getPayCosts().hasManaCost()) {
            return null;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(ai) || !ph.getPhase().isMain()) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
        // final review C1: while any spell in its hand can be paid now, it casts that first; retyping every land could
        // make it unpayable
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            for (final SpellAbility spell : c.isLand() ? java.util.List.<SpellAbility>of() : c.getSpells()) {
                spell.setActivatingPlayer(ai);
                if (forge.ai.ComputerUtilMana.canPayManaCost(spell, ai, 0, false)) {
                    return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
                }
            }
        }
        final int lands = CardLists.filter(ai.getCardsIn(ZoneType.Battlefield), c -> c.isLand() && c.isUntapped()).size();
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            // final review C1: only a permanent it casts at sorcery speed (a creature it wants on the battlefield), not
            // an instant or a flash card it has no use for now
            if (c.isLand() || !c.isPermanent() || c.hasKeyword(forge.game.keyword.Keyword.FLASH)) {
                continue;
            }
            final forge.card.mana.ManaCost cost = c.getManaCost();
            final byte colors = cost.getColorProfile();
            if (Integer.bitCount(colors & 0xFF) != 1 || cost.countX() > 0 || cost.hasHybrid() || cost.hasPhyrexian()) {
                continue;
            }
            for (final SpellAbility spell : c.getSpells()) {
                spell.setActivatingPlayer(ai);
                // final review C1: the full cost with taxes (Thalia) must fit the lands, not only the printed one
                if (spell.getPayCosts() == null || forge.ai.ComputerUtilMana.calculateManaCost(spell.getPayCosts(), spell, ai,
                        true, 0, false).getConvertedManaCost() > lands) {
                    continue;
                }
                for (int i = 0; i < forge.card.MagicColor.WUBRG.length; i++) {
                    if (forge.card.MagicColor.WUBRG[i] == colors) {
                        LAND_TYPE.put(sa.getRootAbility(), forge.card.MagicColor.Constant.BASIC_LANDS.get(i));
                        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
                    }
                }
            }
        }
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    /** The basic land type retypesLandsFor chose for this ability, or null. */
    public static String landTypeFor(final SpellAbility sa) {
        return sa == null ? null : LAND_TYPE.get(sa.getRootAbility());
    }

    /**
     * ai-cards 10c (final round 4): "{1}{R}, {T}: put an Elemental from your hand onto the battlefield; it gains haste;
     * sacrifice it at end of turn" (Incandescent Soulstoke). Forge's AI waited for blockers before using it, so the
     * creature always came in too late to attack. True on the AI's own turn, up to the beginning of combat, when its hand
     * holds a creature the ability can put in with haste.
     */
    public static boolean putsInToAttack(final Player ai, final SpellAbility sa) {
        if (sa.getApi() != ApiType.ChangeZone || !"Hand".equals(sa.getParam("Origin"))
                || !"Battlefield".equals(sa.getParam("Destination")) || !sa.hasParam("ChangeType")) {
            return false;
        }
        final SpellAbility sub = sa.getSubAbility();
        if (sub == null || sub.getApi() != ApiType.Animate || !sub.getParamOrDefault("Keywords", "").contains("Haste")) {
            return false;
        }
        final forge.game.phase.PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.isPlayerTurn(ai) || ph.getPhase().isAfter(forge.game.phase.PhaseType.COMBAT_BEGIN)) {
            return false;
        }
        return CardLists.getValidCards(ai.getCardsIn(ZoneType.Hand), sa.getParam("ChangeType").split(","), ai,
                sa.getHostCard(), sa).anyMatch(Card::isCreature);
    }

    /**
     * ai-cards 10a (final round 4, mana sources): "{2}, {T}, sacrifice this: add two mana of different colors" (Guild
     * Globe, Terrarion, Barbed Sextant). Forge's AI pays with a mana ability that costs mana only when it makes more
     * than it costs (a filter, ComputerUtilMana.isFilterManaAbility), so a color converter that sacrifices itself was
     * never used, and a spell it alone could pay for was never cast. True for a mana ability whose only costs are mana
     * with no X, a tap and sacrificing itself, that makes at least as much as it costs in a choice of colors; and (final
     * round 5) for a land whose only costs are mana and a tap that makes exactly what it costs in a choice of colors
     * (Hidden Grotto). Forge's planner lists a converter after every reusable source and spends it only when they fall
     * short.
     */
    public static boolean convertsColors(final SpellAbility ma) {
        if (ma.getApi() != ApiType.Mana || ma.getPayCosts() == null || !ma.getPayCosts().hasManaCost()) {
            return false;
        }
        if (convertsOneForX(ma)) {
            return true;
        }
        final forge.card.mana.ManaCost cost = ma.getPayCosts().getCostMana().getMana();
        if (cost.countX() > 0 || cost.getCMC() <= 0) {
            return false;
        }
        boolean sacrificesItself = false;
        for (final forge.game.cost.CostPart part : ma.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostSacrifice && part.payCostFromSource()) {
                sacrificesItself = true;
            } else if (!(part instanceof forge.game.cost.CostPartMana) && !(part instanceof forge.game.cost.CostTap)) {
                return false;
            }
        }
        final forge.game.spellability.AbilityManaPart mp = ma.getManaPart();
        // final review M4: a tap too, so a creature that sacrifices itself for mana (Verdant Eidolon) is not reached
        // final round 5, group 2: or a land that converts every turn (Hidden Grotto: {1}, {T}: one mana of any color)
        final boolean landConverts = ma.getHostCard() != null && ma.getHostCard().isLand();
        if (!(sacrificesItself || landConverts) || !ma.getPayCosts().hasTapCost() || mp == null || mp.isSpecialMana()
                || !(mp.isAnyMana() || mp.isComboMana())) {
            return false;
        }
        final int amount = forge.game.ability.AbilityUtils.calculateAmount(ma.getHostCard(),
                ma.getParamOrDefault("Amount", "1"), ma);
        // 0.44.0 review C1: a land only as a true converter, making exactly what it costs (Hidden Grotto, Painted
        // Bluffs); a land that makes more (Wooded Bastion and the other filter lands) stays a filter, paid first
        return sacrificesItself ? amount >= cost.getCMC() : amount == cost.getCMC();
    }

    /**
     * ai-cards 13e (final round 5, Kevin: dig further): "X, {T}, sacrifice this: add X mana in any combination of
     * colors" (Wizard's Rockets). Forge's planner reads an X cost as nothing and the X mana as none, so the ability was
     * never used. It is planned with X as one, a color converter that sacrifices itself, for an AI player only
     * ({@link forge.ai.ComputerUtilMana} sets X where the AI pays with it): one mana in, one of any color out. True
     * for a mana
     * ability whose mana cost is exactly X, paid for X mana (Count$xPaid), whose other costs are a tap and sacrificing
     * itself, that makes any color or a combination.
     */
    public static boolean convertsOneForX(final SpellAbility ma) {
        if (ma.getApi() != ApiType.Mana || ma.getPayCosts() == null || !ma.getPayCosts().hasManaCost()
                || !"X".equals(ma.getParam("Amount")) || !"Count$xPaid".equals(ma.getSVar("X"))) {
            return false;
        }
        final forge.card.mana.ManaCost cost = ma.getPayCosts().getCostMana().getMana();
        if (cost.countX() != 1 || cost.getCMC() != 0) {
            return false;
        }
        boolean sacrificesItself = false;
        for (final forge.game.cost.CostPart part : ma.getPayCosts().getCostParts()) {
            if (part instanceof forge.game.cost.CostSacrifice && part.payCostFromSource()) {
                sacrificesItself = true;
            } else if (!(part instanceof forge.game.cost.CostPartMana) && !(part instanceof forge.game.cost.CostTap)) {
                return false;
            }
        }
        final forge.game.spellability.AbilityManaPart mp = ma.getManaPart();
        return sacrificesItself && ma.getPayCosts().hasTapCost() && mp != null && !mp.isSpecialMana()
                && (mp.isAnyMana() || mp.isComboMana());
    }
}
