package forge.gamemodes.match.input;

import forge.util.IHasForgeLog;
import forge.gamemodes.match.Selection;
import forge.gui.FThreads;
import forge.gui.error.BugReporter;
import forge.player.PlayerControllerHuman;

import java.util.concurrent.CountDownLatch;

public abstract class InputSyncronizedBase extends InputBase implements InputSynchronized, IHasForgeLog {

    private static final long serialVersionUID = 8756177361251703052L;
    private final CountDownLatch cdlDone;

    public InputSyncronizedBase(final PlayerControllerHuman controller) {
        super(controller);
        cdlDone = new CountDownLatch(1);
    }

    @Override
    public void awaitLatchRelease() {
        FThreads.assertExecutedByEdt(false);
        netLog.trace("awaitLatchRelease() starting on {}, thread = {}", this.getClass().getSimpleName(), Thread.currentThread().getName());
        try {
            getController().getGui().awaitInput(cdlDone);
        } catch (final InterruptedException e) {
            BugReporter.reportException(e);
        }
        netLog.trace("awaitLatchRelease() UNBLOCKED on {}, thread = {}", this.getClass().getSimpleName(), Thread.currentThread().getName());
    }

    @Override
    public final void relaseLatchWhenGameIsOver() {
        cdlDone.countDown();
    }

    public void showAndWait() {
        // A player who has lost is not asked anything (commander-agents 0.20.4): the question would wait forever.
        final forge.game.player.Player p = getController().getPlayer();
        if (p != null && p.hasLost()) {
            return;
        }
        getController().getInputQueue().setInput(this);
        if (p != null && p.hasLost()) {
            // A concede between the check above and setting the question (commander-agents 0.20.9, Codex review):
            // the concede already released the queue, so this question is released here instead of waiting forever.
            // Taken off the queue too (0.20.10, Codex review), so no screen can still show it or send clicks to it.
            getController().getInputQueue().removeInput(this);
            relaseLatchWhenGameIsOver();
        }
        awaitLatchRelease();
    }

    @Override
    public final void stop() {
        onStop();
        getController().getGui().setSelection(Selection.ofChosen(getController().getKeptMarks()));

        // ensure input won't accept any user actions.
        FThreads.invokeInEdtNowOrLater(this::setFinished);

        // thread irrelevant
        if (getController().getInputQueue().getInput() != null) {
            getController().getInputQueue().removeInput(InputSyncronizedBase.this);
        }
        cdlDone.countDown();
    }

    protected void onStop() { }
}
