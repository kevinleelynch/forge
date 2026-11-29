package forge.gui.framework;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;

import javax.swing.border.EmptyBorder;

import forge.toolbox.FSkin;
import forge.toolbox.FSkin.SkinnedLabel;

/**
 * The tab label object in drag layout.
 * No modification should be necessary to this object.
 * Simply call the constructor with a title string argument.
 */
@SuppressWarnings("serial")
public final class DragTab extends SkinnedLabel implements ILocalRepaint {
    private boolean selected = false;
    private int priority = 10;
    private float flashIntensity = 0f;
    // commander-agents tab-highlight.patch: colors the app sets for a selected tab (fill and label) and for the line
    // under a tab the pointer is on. All null: Forge's own look.
    private static Color highlightFill, highlightLabel, highlightLine;
    private boolean hovered = false;

    /**
     * The tab label object in drag layout.
     * No modification should be necessary to this object.
     * Simply call the constructor with a title string argument.
     * 
     * @param title0 &emsp; {java.lang.String}
     */
    public DragTab(final String title0) {
        super(title0);
        setToolTipText(title0);
        setOpaque(false);
        setSelected(false);
        setBorder(new EmptyBorder(2, 5, 2, 5));
        this.setForeground(FSkin.getColor(FSkin.Colors.CLR_TEXT));

        this.addMouseListener(SRearrangingUtil.getRearrangeClickEvent());
        this.addMouseMotionListener(SRearrangingUtil.getRearrangeDragEvent());
        this.addMouseListener(new MouseAdapter() {
            @Override public void mouseEntered(final MouseEvent e) { setHovered(true); }
            @Override public void mouseExited(final MouseEvent e) { setHovered(false); }
        });
    }

    /**
     * commander-agents tab-highlight.patch: the app's selected fill and label and its hover line, or all null for
     * Forge's own look. Takes effect at each tab's next paint.
     */
    public static void setHighlight(final Color fill, final Color label, final Color line) {
        highlightFill = fill;
        highlightLabel = label;
        highlightLine = line;
    }

    /** True while the pointer is on this tab. */
    public boolean isHovered() {
        return hovered;
    }

    private void setHovered(final boolean hovered0) {
        if (hovered != hovered0) {
            hovered = hovered0;
            repaintSelf();
        }
    }

    /** @param isSelected0 &emsp; boolean */
    public void setSelected(final boolean isSelected0) {
        selected = isSelected0;
        repaintSelf();
    }

    /** commander-agents tab-highlight.patch: a selected tab's label takes the app's label color, decided at paint time. */
    @Override
    public Color getForeground() {
        if (selected && highlightLabel != null) {
            return highlightLabel;
        }
        return super.getForeground();
    }

    /** commander-agents tab-highlight.patch: a tab taken off the screen under the pointer gets no exit, so the hover goes. */
    @Override
    public void removeNotify() {
        hovered = false;
        super.removeNotify();
    }

    /** True when this is the active tab in its DragCell. */
    public boolean isSelected() {
        return selected;
    }

    /** Decreases display priority of this tab in relation to its siblings in an overflow case. */
    public void priorityDecrease() {
        priority++;
    }

    /** Sets this tab as first to be displayed if siblings overflow. */
    public void priorityOne() {
        priority = 1;
    }

    /**
     * Returns display priority of this tab in relation to its siblings in an overflow case.
     * @return int
     */
    public int getPriority() {
        return priority;
    }

    // There should be no need for this method.
    @SuppressWarnings("unused")
    private void setPriority() {
        // Intentionally empty.
    }

    /** Sets the red flash overlay intensity (0..1) and repaints. */
    public void setFlashIntensity(final float intensity) {
        flashIntensity = Math.max(0f, Math.min(1f, intensity));
        repaintSelf();
    }

    @Override
    public void repaintSelf() {
        final Dimension d = DragTab.this.getSize();
        repaint(0, 0, d.width, d.height);
    }

    @Override
    public void paintComponent(final Graphics g) {
        if (!selected) {
            FSkin.setGraphicsColor(g, FSkin.getColor(FSkin.Colors.CLR_INACTIVE));
            g.fillRoundRect(0, 0, getWidth() - 1, getHeight() * 2, 6, 6);
            FSkin.setGraphicsColor(g, FSkin.getColor(FSkin.Colors.CLR_BORDERS));
            g.drawRoundRect(0, 0, getWidth() - 1, getHeight() * 2, 6, 6);
        }
        else {
            if (highlightFill != null) {
                g.setColor(highlightFill);
            } else {
                FSkin.setGraphicsColor(g, FSkin.getColor(FSkin.Colors.CLR_ACTIVE));
            }
            g.fillRoundRect(0, 0, getWidth() - 1, getHeight() * 2, 6, 6);
            FSkin.setGraphicsColor(g, FSkin.getColor(FSkin.Colors.CLR_BORDERS));
            g.drawRoundRect(0, 0, getWidth() - 1, getHeight() * 2, 6, 6);
        }
        if (!selected && hovered && highlightLine != null) {
            g.setColor(highlightLine);
            g.fillRect(4, getHeight() - 2, getWidth() - 9, 2);
        }

        if (flashIntensity > 0f) {
            g.setColor(new Color(1f, 0f, 0f, flashIntensity));
            g.fillRoundRect(0, 0, getWidth() - 1, getHeight() * 2, 6, 6);
        }

        super.paintComponent(g);
    }
}
