package forge.ai.ability;


import forge.ai.AiAbilityDecision;
import forge.ai.AiPlayDecision;
import forge.ai.SpellAbilityAi;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/** 
 * TODO: Write javadoc for this type.
 *
 */
public class EndTurnAi extends SpellAbilityAi  {

    @Override
    protected AiAbilityDecision doTriggerNoCost(Player aiPlayer, SpellAbility sa, boolean mandatory) {
        if (mandatory) {
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        } else {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
        }
    }

    @Override
    public AiAbilityDecision chkDrawback(Player aiPlayer, SpellAbility sa) {
        // commander-agents ai-cards 4: ending a combat its spell was cast to stop (Merciful Mandate)
        if (endsLethalAttack(aiPlayer, sa)) {
            return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
        }
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    @Override
    public boolean confirmAction(Player player, SpellAbility sa, forge.game.player.PlayerActionConfirmMode mode, String message,
            java.util.Map<String, Object> params) {
        // commander-agents ai-cards 4: "you may end the combat phase" when the attack would kill it (Merciful Mandate)
        return endsLethalAttack(player, sa) || super.confirmAction(player, sa, mode, message, params);
    }

    private static boolean endsLethalAttack(Player ai, SpellAbility sa) {
        final SpellAbility root = sa.getRootAbility();
        if (root == sa) {
            return false;
        }
        final AiAbilityDecision answer = CommanderCardsAi.answerLethalAttack(ai, root);
        return answer != null && answer.willingToPlay();
    }

    /* (non-Javadoc)
     * @see forge.card.abilityfactory.SpellAiLogic#canPlayAI(forge.game.player.Player, java.util.Map, forge.card.spellability.SpellAbility)
     */
    @Override
    protected AiAbilityDecision canPlay(Player aiPlayer, SpellAbility sa) {
        return new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }
}
