package org.securechat.desktop.ui;

import org.securechat.desktop.core.Models.Message;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Small custom-painted widgets used by the chat surface. */
public final class Ui {
    private Ui() {}

    public static class RoundedPanel extends JPanel {
        private Color fill;
        private Color outline;
        private int arc;

        public RoundedPanel(Color fill, int arc) {
            this(fill, null, arc);
        }

        public RoundedPanel(Color fill, Color outline, int arc) {
            this.fill = fill;
            this.outline = outline;
            this.arc = arc;
            setOpaque(false);
        }

        public void setFill(Color c) { this.fill = c; repaint(); }
        public void setOutline(Color c) { this.outline = c; repaint(); }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            if (fill != null) {
                g2.setColor(fill);
                g2.fillRoundRect(0, 0, w, h, arc, arc);
            }
            if (outline != null) {
                g2.setColor(outline);
                g2.setStroke(new BasicStroke(1f));
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc);
            }
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** One chat bubble.  Own messages use the accent-tinted bubble on the right. */
    public static class BubblePanel extends JPanel {
        private final boolean own;
        private final Color fill;
        private final Color outline;

        public BubblePanel(Message m, boolean own, boolean group, String senderName) {
            this.own = own;
            this.fill = own ? Theme.ownBubble : Theme.otherBubble;
            this.outline = own ? null : Theme.border;
            setOpaque(false);
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setBorder(BorderFactory.createEmptyBorder(8, 12, 6, 12));

            if (!own && group && senderName != null && !senderName.isEmpty()) {
                JLabel who = new JLabel(senderName);
                who.setFont(Theme.small.deriveFont(Font.BOLD));
                who.setForeground(Theme.accent);
                who.setAlignmentX(LEFT_ALIGNMENT);
                add(who);
                add(Box.createVerticalStrut(2));
            }
            JLabel body = new JLabel(toHtml(m.text));
            body.setFont(Theme.base.deriveFont(14f));
            body.setForeground(own ? Theme.ownText : Theme.otherText);
            body.setAlignmentX(LEFT_ALIGNMENT);
            add(body);
            add(Box.createVerticalStrut(3));

            String meta = time(m.ts);
            if (own) meta += m.pending ? " · 发送中…" : " · 已发送";
            JLabel metaLabel = new JLabel(meta);
            metaLabel.setFont(Theme.tiny);
            metaLabel.setForeground(own ? Theme.ownMeta : Theme.otherMeta);
            metaLabel.setHorizontalAlignment(SwingConstants.RIGHT);
            metaLabel.setAlignmentX(RIGHT_ALIGNMENT);
            add(metaLabel);
        }

        private static String toHtml(String raw) {
            if (raw == null) raw = "";
            String[] lines = raw.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
            int width = 36;
            FontMetrics fm = null;
            try {
                java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = img.createGraphics();
                g.setFont(Theme.base.deriveFont(14f));
                fm = g.getFontMetrics();
                g.dispose();
            } catch (Throwable ignored) {}
            if (fm != null) {
                for (String line : lines) {
                    int w = fm.stringWidth(line) + 10;
                    if (w > width) width = w;
                }
            }
            width = Math.max(36, Math.min(470, width));
            StringBuilder sb = new StringBuilder();
            sb.append("<html><body style='width:").append(width).append("px; margin:0;'>");
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) sb.append("<br>");
                String line = escape(lines[i]);
                // preserve repeated spaces that HTML would otherwise collapse
                line = line.replace("\t", "&nbsp;&nbsp;&nbsp;&nbsp;");
                sb.append(line);
            }
            sb.append("</body></html>");
            return sb.toString();
        }

        private static String escape(String s) {
            StringBuilder sb = new StringBuilder(s.length() + 16);
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '&': sb.append("&amp;"); break;
                    case '<': sb.append("&lt;"); break;
                    case '>': sb.append("&gt;"); break;
                    case '"': sb.append("&quot;"); break;
                    default: sb.append(c);
                }
            }
            return sb.toString();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight(), arc = 16;
            g2.setColor(fill);
            g2.fillRoundRect(0, 0, w, h, arc, arc);
            if (outline != null) {
                g2.setColor(outline);
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc);
            }
            g2.dispose();
            super.paintComponent(g);
        }
    }

    public static JLabel systemLabel(String text) {
        JLabel l = new JLabel(text, SwingConstants.CENTER);
        l.setFont(Theme.tiny);
        l.setForeground(Theme.subtext);
        l.setBorder(BorderFactory.createEmptyBorder(4, 12, 4, 12));
        l.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        return l;
    }

    public static JLabel dateLabel(String text) {
        JLabel l = new JLabel(text, SwingConstants.CENTER);
        l.setFont(Theme.tiny.deriveFont(Font.BOLD));
        l.setForeground(Theme.subtext);
        l.setBorder(BorderFactory.createEmptyBorder(10, 12, 6, 12));
        l.setAlignmentX(java.awt.Component.CENTER_ALIGNMENT);
        return l;
    }

    public static String time(long ts) {
        if (ts <= 0) return "";
        return DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(ts));
    }

    public static String listTime(long ts) {
        if (ts <= 0) return "";
        LocalDate d = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate today = LocalDate.now();
        if (d.equals(today)) return time(ts);
        if (d.equals(today.minusDays(1))) return "昨天";
        if (d.getYear() == today.getYear()) return d.getMonthValue() + "/" + d.getDayOfMonth();
        return d.getYear() + "/" + d.getMonthValue() + "/" + d.getDayOfMonth();
    }

    public static String dateDivider(long ts) {
        if (ts <= 0) return "";
        LocalDate d = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate today = LocalDate.now();
        if (d.equals(today)) return "今天";
        if (d.equals(today.minusDays(1))) return "昨天";
        return String.format(Locale.ROOT, "%d年%d月%d日", d.getYear(), d.getMonthValue(), d.getDayOfMonth());
    }

    public static String ellipsis(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        if (s.length() <= max) return s;
        return s.substring(0, Math.max(0, max - 1)) + "…";
    }

    public static JPanel hbox(int gap) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.X_AXIS));
        p.setOpaque(false);
        if (gap > 0) p.add(Box.createHorizontalStrut(gap));
        return p;
    }
}
