import org.securechat.desktop.core.Invites;
import org.securechat.desktop.core.ImageCodec;
import org.securechat.desktop.core.Models.Message;
import org.securechat.desktop.ui.Theme;
import org.securechat.desktop.ui.Ui;

import javax.swing.JLabel;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Base64;
import javax.imageio.ImageIO;

/** Headless component smoke test: theme, HTML bubbles, avatars, invite parsing. */
public class UiSmokeTest {
    static int checks = 0;

    static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("CHECK FAILED: " + label);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            Theme.install(dark);
            check(Theme.base != null && Theme.accent != null, "theme install " + dark);
            check(Theme.appIcon(64).getIconWidth() == 64, "app icon size");
            check(Theme.avatar("小安", "abcd-1234", 42).getIconWidth() == 42, "avatar size");

            Message m = new Message();
            m.dir = "in";
            m.from = "小安";
            m.text = "你好 <b>不是标签</b> & 换行\n第二行 " + "长文本 ".repeat(40);
            m.ts = System.currentTimeMillis();
            Ui.BubblePanel bubble = new Ui.BubblePanel(m, false, true, "小安");
            bubble.setSize(bubble.getPreferredSize());
            check(bubble.getWidth() > 40 && bubble.getHeight() > 30, "bubble has size " + dark);

            BufferedImage img = new BufferedImage(bubble.getWidth(), bubble.getHeight(), BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            bubble.paint(g);
            g.dispose();
            int painted = 0;
            for (int y = 0; y < img.getHeight(); y++) {
                for (int x = 0; x < img.getWidth(); x++) {
                    if (img.getRGB(x, y) != 0) painted++;
                }
            }
            check(painted > 500, "bubble paints pixels " + dark + " (" + painted + ")");

            JLabel sys = Ui.systemLabel("小安 加入群组");
            check(sys.getText().contains("小安"), "system label");
            check(Ui.dateDivider(System.currentTimeMillis()).equals("今天"), "date divider");
            check(Ui.ellipsis("abcdefghijk", 5).equals("abcd…"), "ellipsis");
        }

        String onion = "a".repeat(56) + ".onion";
        String card = Invites.card(onion, "abcd-efgh-ijkl-mnop");
        check(card.startsWith("burrowin 名片"), "card product name");
        Invites.Invite inv = Invites.parse(card);
        check(inv.onion.equals(onion) && inv.fpr.equals("abcd-efgh-ijkl-mnop"), "card parse");
        Invites.Invite json = Invites.parse("{\"onion\":\"" + onion + "\",\"fpr\":\"abcdefghijklmnop\",\"name\":\"朋友\"}");
        check(json.complete() && json.fpr.equals("abcd-efgh-ijkl-mnop") && json.name.equals("朋友"), "json invite parse");
        Invites.Invite bad = Invites.parse("no invite here");
        check(!bad.complete(), "bad invite incomplete");
        check(Invites.sanitizeName("  a\nb\t" + "长".repeat(50), "x").length() <= 24, "name length limit");

        String i2p = "A".repeat(516);
        Invites.Invite cardI2p = Invites.parse(Invites.card("", "abcd-efgh-ijkl-mnop", i2p));
        check(cardI2p.complete() && cardI2p.i2p.equals(i2p), "I2P card parse");
        String chunk = ImageCodec.CHUNK_PREFIX + "img12345:1:2]]AAAA";
        String[] parsed = ImageCodec.parseChunk(chunk);
        check(parsed != null && parsed[0].equals("img12345") && parsed[1].equals("1"), "image chunk parse");
        check(ImageCodec.displayText(chunk).contains("[图片]"), "image placeholder");
        BufferedImage sample = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        File tmp = File.createTempFile("burrowin-img-", ".png");
        try {
            ImageIO.write(sample, "png", tmp);
            String b64 = ImageCodec.encode(tmp);
            check(b64 != null && Base64.getDecoder().decode(b64).length > 50, "image encode");
        } finally {
            tmp.delete();
        }
        System.out.println("UI SMOKE TESTS OK: " + checks);
    }
}
