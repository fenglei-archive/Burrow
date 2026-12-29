package org.securechat.desktop.ui;

import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLightLaf;

import javax.swing.Icon;
import javax.swing.ImageIcon;
import javax.swing.UIManager;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Palette, fonts and small programmatically drawn icons. */
public final class Theme {
    private Theme() {}

    public static boolean dark;
    public static Font base, small, tiny, bold, medium, title, brand, mono;

    public static Color sidebar, content, panel, border, text, subtext, accent, accentHover,
            ownBubble, ownText, otherBubble, otherText, inputBg, hover, selected, danger,
            warn, good, ownMeta, otherMeta, overlay;

    private static final String[] FAMILIES = {
            "Microsoft YaHei UI", "Microsoft YaHei", "PingFang SC", "Noto Sans CJK SC",
            "Noto Sans SC", "Source Han Sans SC", "WenQuanYi Micro Hei", "Segoe UI", "SansSerif"
    };
    private static final String[] MONO_FAMILIES = {"Cascadia Mono", "Consolas", "DejaVu Sans Mono", "Monospaced"};

    public static void install(boolean darkMode) {
        dark = darkMode;
        if (dark) FlatDarkLaf.setup(); else FlatLightLaf.setup();

        if (dark) {
            sidebar = new Color(0x151A1F);
            content = new Color(0x0E1216);
            panel = new Color(0x1A2027);
            border = new Color(0x2A333D);
            text = new Color(0xE6EDF3);
            subtext = new Color(0x8B98A5);
            accent = new Color(0x35B98C);
            accentHover = new Color(0x2AA37A);
            ownBubble = new Color(0x1E5845);
            ownText = new Color(0xF0FFF9);
            otherBubble = new Color(0x1E262E);
            otherText = new Color(0xE6EDF3);
            inputBg = new Color(0x1B222A);
            hover = new Color(0x202830);
            selected = new Color(0x1D3A30);
            ownMeta = new Color(0xB8E6D3);
            otherMeta = new Color(0x8B98A5);
            overlay = new Color(0, 0, 0, 110);
        } else {
            sidebar = new Color(0xFFFFFF);
            content = new Color(0xF1F4F7);
            panel = new Color(0xFFFFFF);
            border = new Color(0xE3E8EE);
            text = new Color(0x111827);
            subtext = new Color(0x687386);
            accent = new Color(0x17976F);
            accentHover = new Color(0x107E5C);
            ownBubble = new Color(0xD7F5E7);
            ownText = new Color(0x0B2A20);
            otherBubble = new Color(0xFFFFFF);
            otherText = new Color(0x17202A);
            inputBg = new Color(0xFFFFFF);
            hover = new Color(0xF3F6F9);
            selected = new Color(0xE7F5EF);
            ownMeta = new Color(0x447566);
            otherMeta = new Color(0x7A8697);
            overlay = new Color(0, 0, 0, 80);
        }

        base = new Font(family(FAMILIES), Font.PLAIN, 13);
        small = base.deriveFont(12f);
        tiny = base.deriveFont(11f);
        bold = base.deriveFont(Font.BOLD, 14f);
        medium = base.deriveFont(Font.BOLD, 13f);
        title = base.deriveFont(Font.BOLD, 17f);
        brand = base.deriveFont(Font.BOLD, 22f);
        mono = new Font(family(MONO_FAMILIES), Font.PLAIN, 12);

        UIManager.put("defaultFont", base);
        UIManager.put("Component.arc", 12);
        UIManager.put("Button.arc", 10);
        UIManager.put("TextComponent.arc", 10);
        UIManager.put("CheckBox.arc", 6);
        UIManager.put("ProgressBar.arc", 8);
        UIManager.put("Component.focusWidth", 1);
        UIManager.put("Component.innerFocusWidth", 1);
        UIManager.put("Component.accentColor", accent);
        UIManager.put("Component.focusColor", accent);
        UIManager.put("Component.focusedBorderColor", accent);
        UIManager.put("Component.borderColor", border);
        UIManager.put("Component.disabledBorderColor", border);
        UIManager.put("Panel.background", content);
        UIManager.put("OptionPane.background", panel);
        UIManager.put("OptionPane.messageForeground", text);
        UIManager.put("Label.foreground", text);
        UIManager.put("Button.background", panel);
        UIManager.put("Button.foreground", text);
        UIManager.put("Button.hoverBackground", hover);
        UIManager.put("Button.default.background", accent);
        UIManager.put("Button.default.foreground", Color.WHITE);
        UIManager.put("Button.default.hoverBackground", accentHover);
        UIManager.put("TextField.background", inputBg);
        UIManager.put("TextField.foreground", text);
        UIManager.put("TextArea.background", inputBg);
        UIManager.put("TextArea.foreground", text);
        UIManager.put("PasswordField.background", inputBg);
        UIManager.put("ComboBox.background", inputBg);
        UIManager.put("ComboBox.foreground", text);
        UIManager.put("PopupMenu.background", panel);
        UIManager.put("PopupMenu.foreground", text);
        UIManager.put("MenuItem.background", panel);
        UIManager.put("MenuItem.foreground", text);
        UIManager.put("TabbedPane.background", panel);
        UIManager.put("TabbedPane.foreground", text);
        UIManager.put("TabbedPane.selectedBackground", selected);
        UIManager.put("TabbedPane.underlineColor", accent);
        UIManager.put("TabbedPane.focusColor", accent);
        UIManager.put("ScrollBar.width", 9);
        UIManager.put("ScrollBar.showButtons", false);
        UIManager.put("ScrollBar.thumbArc", 999);
        UIManager.put("ScrollBar.thumbInsets", new java.awt.Insets(2, 2, 2, 2));
        UIManager.put("ScrollBar.track", content);
        UIManager.put("ScrollBar.thumb", new Color(dark ? 0x3A4652 : 0xC9D1DB));
        UIManager.put("List.background", sidebar);
        UIManager.put("List.foreground", text);
        UIManager.put("List.selectionBackground", selected);
        UIManager.put("List.selectionForeground", text);
        UIManager.put("ToolTip.background", panel);
        UIManager.put("ToolTip.foreground", text);
        UIManager.put("ProgressBar.background", border);
        UIManager.put("ProgressBar.foreground", accent);
    }

    private static String family(String[] wanted) {
        try {
            Set<String> have = new HashSet<>(Arrays.asList(
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
            for (String w : wanted) if (have.contains(w)) return w;
        } catch (Throwable ignored) {}
        return "SansSerif";
    }

    // ------------------------------------------------------------------ drawn icons

    public static ImageIcon appIcon(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        int pad = Math.max(1, size / 16);
        g.setPaint(new GradientPaint(0, 0, new Color(0x34C998), size, size, new Color(0x117A5B)));
        g.fillRoundRect(pad, pad, size - 2 * pad, size - 2 * pad, size / 3, size / 3);
        g.setColor(new Color(255, 255, 255, 235));
        g.setFont(new Font("SansSerif", Font.BOLD, (int) (size * 0.56)));
        java.awt.FontMetrics fm = g.getFontMetrics();
        String s = "b";
        int tx = (size - fm.stringWidth(s)) / 2;
        int ty = (size - fm.getHeight()) / 2 + fm.getAscent() - size / 16;
        g.drawString(s, tx, ty);
        g.setColor(new Color(255, 255, 255, 190));
        int dot = Math.max(2, size / 10);
        g.fillOval(size - dot - size / 5, size - dot - size / 5, dot, dot);
        g.dispose();
        return new ImageIcon(img);
    }

    private static final Color[] AVATAR_COLORS = {
            new Color(0x2F9E82), new Color(0x3D7FD1), new Color(0x9A6AD6), new Color(0xD9823B),
            new Color(0xC95C7B), new Color(0x4B8F5A), new Color(0x2F8FA6), new Color(0xB0653A)
    };

    public static Icon avatar(String name, String seed, int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int h = seed == null ? 0 : seed.hashCode();
        Color c = AVATAR_COLORS[Math.floorMod(h, AVATAR_COLORS.length)];
        g.setPaint(new GradientPaint(0, 0, c.brighter(), size, size, c.darker()));
        g.fillOval(0, 0, size, size);
        String ch = displayChar(name);
        g.setColor(Color.WHITE);
        g.setFont(new Font(family(FAMILIES), Font.BOLD, (int) (size * 0.42)));
        java.awt.FontMetrics fm = g.getFontMetrics();
        int tx = (size - fm.stringWidth(ch)) / 2;
        int ty = (size - fm.getHeight()) / 2 + fm.getAscent();
        g.drawString(ch, tx, ty);
        g.dispose();
        return new ImageIcon(img);
    }

    private static String displayChar(String name) {
        if (name == null) return "?";
        String n = name.trim();
        if (n.isEmpty()) return "?";
        int cp = n.codePointAt(0);
        return new String(Character.toChars(cp)).toUpperCase();
    }

    /** Small dot icon used for online / connecting / error states. */
    public static Icon dot(Color color, int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(color);
        int pad = Math.max(1, size / 5);
        g.fillOval(pad, pad, size - 2 * pad, size - 2 * pad);
        g.dispose();
        return new ImageIcon(img);
    }

    public static String withAlpha(Color c, int alpha) {
        return "rgba(" + c.getRed() + "," + c.getGreen() + "," + c.getBlue() + "," + (alpha / 255f) + ")";
    }
}
