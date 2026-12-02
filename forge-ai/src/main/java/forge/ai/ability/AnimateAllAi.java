package forge.ai.ability;

import forge.ai.AiAbilityDecision;
import forge.ai.AiPlayDecision;
import forge.ai.ComputerUtilCard;
import forge.ai.SpellAbilityAi;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

public class AnimateAllAi extends SpellAbilityAi {

    @Override
    protected AiAbilityDecision canPlay(Player aiPlayer, SpellAbility sa) {
        // commander-agents ai-cards: open a hexproof creature to removal in hand (Arcane Lighthouse)
        final AiAbilityDecision open = CommanderCardsAi.openHexproof(aiPlayer, sa);
        if (open != null) {
            return open;
        }
        // commander-agents ai-cards 4: blank an opponent's lethal attack (Sudden Spoiling)
        final AiAbilityDecision answer = CommanderCardsAi.answerLethalAttack(aiPlayer, sa);
        if (answer != null) {
            return answer;
        }
        // commander-agents ai-cards 2: "X: creatures you control become X/X" after blockers (Mirror Entity)
        final AiAbilityDecision pump = CommanderCardsAi.mirrorPump(aiPlayer, sa);
        if (pump != null) {
            return pump;
        }
        String logic = sa.getParamOrDefault("AILogic", "");

        if ("CreatureAdvantage".equals(logic) && !aiPlayer.getCreaturesInPlay().isEmpty()) {
            // TODO: improve this or implement a better logic for abilities like Oko, the Trickster ultimate
            for (Card c : aiPlayer.getCreaturesInPlay()) {
                if (ComputerUtilCard.doesCreatureAttackAI(aiPlayer, c)) {
                    return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
                }
            }
        }

        if ("Always".equals(logic)) {
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    @Override
    protected AiAbilityDecision doTriggerNoCost(Player aiPlayer, SpellAbility sa, boolean mandatory) {
        if (mandatory) {
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        return canPlay(aiPlayer, sa);
    }

}
