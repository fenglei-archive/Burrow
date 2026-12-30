package org.securechat.desktop.ui;

import org.securechat.desktop.core.BurrowCore;
import org.securechat.desktop.core.ImageCodec;
import org.securechat.desktop.core.I2pSam;
import org.securechat.desktop.core.Invites;
import org.securechat.desktop.core.Models.Contact;
import org.securechat.desktop.core.Models.Conversation;
import org.securechat.desktop.core.Models.GroupMember;
import org.securechat.desktop.core.Models.Message;
import org.securechat.desktop.core.Models.Settings;
import org.securechat.desktop.core.Updater;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.ImageIcon;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Image;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.Window;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.StringSelection;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** The only application window: conversation sidebar + chat surface + dialogs + tray. */
public final class MainFrame {
    private final BurrowCore core;
    private final JFrame frame;
    private final AtomicBoolean refreshScheduled = new AtomicBoolean(false);

    private TrayIcon trayIcon;
    private boolean trayNotified;
    private volatile boolean exiting;

    private JPanel root;
    private JPanel rightHost;
    private JPanel chatView;
    private JPanel messagesPanel;
    private JScrollPane messagesScroll;
    private JPanel homeView;
    private JPanel sidebar;
    private JList<Conversation> convList;
    private DefaultListModel<Conversation> convModel;
    private JTextField searchField;
    private JLabel statusLabel;
    private JLabel statusDot;
    private JLabel homeDirty;

    private JLabel headerAvatar;
    private JLabel headerName;
    private JLabel headerSub;
    private JLabel banner;
    private JButton membersButton;
    private JButton infoButton;
    private JTextArea input;
    private JButton sendButton;
    private JLabel inputHint;
    private Ui.RoundedPanel inputBox;

    private JDialog membersDialog;
    private JDialog settingsDialog;
    private JDialog updateProgressDialog;
    private boolean updateChecking;
    private boolean updateCheckedWithTor;

    private final Map<String, Conversation> conversations = new LinkedHashMap<>();
    private String currentKey = null;   // null until first refresh; "" is the home/card view
    private String currentSignature = "";
    private String searchText = "";
    private boolean updatingList;
    private boolean trayAvailable;

    public MainFrame(BurrowCore core) {
        this.core = core;
        this.frame = new JFrame("burrowin");
        this.trayAvailable = installTrayInternal();
        frame.setIconImage(Theme.appIcon(64).getImage());
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.setMinimumSize(new Dimension(960, 620));
        frame.setSize(1180, 760);
        frame.setLocationRelativeTo(null);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (trayIcon != null && core.getSettings().closeToTray) {
                    frame.setVisible(false);
                    if (!trayNotified) {
                        trayNotified = true;
                        try {
                            trayIcon.displayMessage("burrowin", "burrowin 仍在后台运行，私聊节点保持在线。双击托盘图标可重新打开。",
                                    TrayIcon.MessageType.INFO);
                        } catch (Exception ignored) {}
                    }
                } else {
                    exitApp();
                }
            }
        });
        core.setListener(this::scheduleRefresh);
        root = buildRoot();
        frame.setContentPane(root);
        refreshNow();
    }

    public JFrame frame() { return frame; }

    public void show() {
        frame.setVisible(true);
        frame.toFront();
        frame.requestFocus();
        Timer t = new Timer(6000, e -> checkForUpdates(true));
        t.setRepeats(false);
        t.start();
    }

    public void exitApp() {
        if (exiting) return;
        exiting = true;
        try { if (trayIcon != null) java.awt.SystemTray.getSystemTray().remove(trayIcon); } catch (Exception ignored) {}
        try { core.shutdown(); } catch (Exception ignored) {}
        frame.dispose();
        System.exit(0);
    }

    private void showWindow() {
        SwingUtilities.invokeLater(() -> {
            frame.setVisible(true);
            frame.setState(JFrame.NORMAL);
            frame.toFront();
            frame.requestFocus();
        });
    }

    /** 启动 6 秒后静默检查 Windows 发行版；手动检查时给出结果提示。 */
    private void checkForUpdates(boolean startup) {
        if (updateChecking) return;
        updateChecking = true;
        Updater.checkAsync((state, info, error) -> SwingUtilities.invokeLater(() -> {
            updateChecking = false;
            if (state == Updater.State.UPDATE && info != null) {
                showUpdateAvailable(info);
            } else if (!startup) {
                if (state == Updater.State.OK) {
                    toast("当前已是最新 Windows 版本 " + BurrowCore.VERSION);
                } else {
                    toast("检查更新失败：" + (error == null ? "未知错误" : error));
                }
            }
        }));
    }

    private void showUpdateAvailable(Updater.Info info) {
        String notes = info.notes == null ? "" : info.notes.trim();
        if (notes.length() > 700) notes = notes.substring(0, 700) + "…";
        Object[] options = new Object[]{"下载并更新", "稍后"};
        int choice = JOptionPane.showOptionDialog(frame,
                "<html><body style='width:460px'><b>发现新版本 burrowin " + info.version + "</b><br><br>"
                        + esc(notes).replace("\n", "<br>")
                        + "<br><br>下载完成后会校验 SHA-256，并自动替换当前程序目录。</body></html>",
                "检查更新", JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE,
                null, options, options[0]);
        if (choice == 0) downloadUpdate(info);
    }

    private void downloadUpdate(final Updater.Info info) {
        if (updateProgressDialog != null && updateProgressDialog.isShowing()) return;
        final JDialog d = new JDialog(frame, "正在下载 burrowin " + info.version, true);
        d.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
        JPanel p = new JPanel(new BorderLayout(10, 10));
        p.setBorder(BorderFactory.createEmptyBorder(18, 20, 18, 20));
        JLabel label = new JLabel("正在准备更新…");
        JProgressBar bar = new JProgressBar(0, 100);
        bar.setStringPainted(true);
        p.add(label, BorderLayout.NORTH);
        p.add(bar, BorderLayout.CENTER);
        d.setContentPane(p);
        d.setSize(420, 120);
        d.setLocationRelativeTo(frame);
        updateProgressDialog = d;
        Thread t = new Thread(() -> {
            try {
                File root = Updater.downloadAndExtract(info, core.getDataDir(), pct -> SwingUtilities.invokeLater(() -> {
                    if (pct < 0) {
                        bar.setIndeterminate(true);
                        label.setText("正在下载更新包…");
                    } else {
                        bar.setIndeterminate(false);
                        bar.setValue(pct);
                        label.setText("正在下载更新包… " + pct + "%");
                    }
                }));
                SwingUtilities.invokeLater(() -> {
                    d.dispose();
                    updateProgressDialog = null;
                    int r = JOptionPane.showConfirmDialog(frame,
                            "更新包已下载并校验。\n点击“立即更新”后程序会退出并替换文件，然后自动重启。",
                            "安装更新", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
                    if (r == JOptionPane.OK_OPTION) {
                        try {
                            core.shutdown();
                            Updater.launchApply(root, core.getDataDir());
                        } catch (Exception e) {
                            JOptionPane.showMessageDialog(frame, "启动更新失败：" + e.getMessage(),
                                    "更新失败", JOptionPane.ERROR_MESSAGE);
                        }
                    }
                });
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> {
                    d.dispose();
                    updateProgressDialog = null;
                    JOptionPane.showMessageDialog(frame, "下载更新失败：" + e.getMessage(),
                            "更新失败", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "burrowin-update-download");
        t.setDaemon(true);
        t.start();
        d.setVisible(true);
    }

    // ------------------------------------------------------------------ tray

    private boolean installTrayInternal() {
        try {
            if (!java.awt.SystemTray.isSupported()) return false;
            java.awt.SystemTray tray = java.awt.SystemTray.getSystemTray();
            java.awt.PopupMenu popup = new java.awt.PopupMenu();
            java.awt.MenuItem open = new java.awt.MenuItem("打开 burrowin");
            open.addActionListener(e -> showWindow());
            java.awt.MenuItem exit = new java.awt.MenuItem("退出 burrowin");
            exit.addActionListener(e -> exitApp());
            popup.add(open);
            popup.addSeparator();
            popup.add(exit);
            trayIcon = new TrayIcon(Theme.appIcon(32).getImage(), "burrowin · 加密聊天", popup);
            trayIcon.setImageAutoSize(true);
            trayIcon.addActionListener(e -> showWindow());
            tray.add(trayIcon);
            return true;
        } catch (Throwable t) {
            trayIcon = null;
            return false;
        }
    }

    // ------------------------------------------------------------------ refresh

    private void scheduleRefresh() {
        if (!SwingUtilities.isEventDispatchThread()) {
            if (refreshScheduled.compareAndSet(false, true)) {
                SwingUtilities.invokeLater(() -> {
                    refreshScheduled.set(false);
                    refreshNow();
                });
            }
        } else {
            if (refreshScheduled.compareAndSet(false, true)) {
                SwingUtilities.invokeLater(() -> {
                    refreshScheduled.set(false);
                    refreshNow();
                });
            }
        }
    }

    private void refreshNow() {
        if (exiting || root == null) return;
        if (!updateCheckedWithTor && core.isTorReady()) {
            updateCheckedWithTor = true;
            Timer timer = new Timer(1500, e -> checkForUpdates(true));
            timer.setRepeats(false);
            timer.start();
        }
        List<Conversation> fresh = core.getConversations();
        conversations.clear();
        for (Conversation c : fresh) conversations.put(c.key, c);

        if (currentKey == null) {
            if (conversations.containsKey("group")) currentKey = "group";
            else if (!conversations.isEmpty()) currentKey = conversations.keySet().iterator().next();
            else currentKey = "";
            core.setActiveConversation(currentKey);
            if (!currentKey.isEmpty()) core.markRead(currentKey);
        } else if (!currentKey.isEmpty() && !conversations.containsKey(currentKey)) {
            currentKey = "";
            currentSignature = "";
            core.setActiveConversation("");
        }

        if (statusLabel != null) {
            String st = core.getNodeStatus();
            statusLabel.setText("<html><body style='width:246px'>" + esc(st) + "</body></html>");
            statusLabel.setToolTipText(st);
            Color dotColor = Theme.warn;
            if (st.contains("在线") || core.isTorReady()) dotColor = Theme.good;
            if (st.contains("失败") || st.contains("停止") || st.contains("占用") || st.contains("错误")) dotColor = Theme.danger;
            statusDot.setIcon(Theme.dot(dotColor, 9));
        }

        refreshConversationList();

        if (currentKey == null || currentKey.isEmpty()) {
            showHome();
        } else {
            showChat();
        }
    }

    private void refreshConversationList() {
        if (convList == null) return;
        List<Conversation> visible = new ArrayList<>();
        String needle = searchText == null ? "" : searchText.toLowerCase(Locale.ROOT);
        for (Conversation c : conversations.values()) {
            if (needle.isEmpty() || (c.name + " " + c.preview + " " + c.subtitle).toLowerCase(Locale.ROOT).contains(needle)) {
                visible.add(c);
            }
        }
        updatingList = true;
        convModel.clear();
        int selected = -1;
        for (int i = 0; i < visible.size(); i++) {
            convModel.addElement(visible.get(i));
            if (visible.get(i).key.equals(currentKey)) selected = i;
        }
        if (selected >= 0) convList.setSelectedIndex(selected);
        else convList.clearSelection();
        updatingList = false;
    }

    private void selectConversation(String key) {
        if (key == null) key = "";
        currentKey = key;
        currentSignature = "";
        core.setActiveConversation(key);
        if (!key.isEmpty()) core.markRead(key);
        refreshNow();
        if (!key.isEmpty() && input != null) {
            SwingUtilities.invokeLater(() -> input.requestFocusInWindow());
        }
    }

    // ------------------------------------------------------------------ root / sidebar

    private JPanel buildRoot() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(Theme.content);
        root.add(buildSidebar(), BorderLayout.WEST);
        rightHost = new JPanel(new BorderLayout());
        rightHost.setBackground(Theme.content);
        root.add(rightHost, BorderLayout.CENTER);
        chatView = null;
        homeView = null;
        currentSignature = "";
        return root;
    }

    private JPanel buildSidebar() {
        JPanel side = new JPanel(new BorderLayout());
        side.setBackground(Theme.sidebar);
        side.setPreferredSize(new Dimension(316, 0));
        side.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, Theme.border));

        // ---- brand + node status
        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        top.setOpaque(false);
        top.setBorder(BorderFactory.createEmptyBorder(18, 16, 6, 16));

        JPanel brandRow = new JPanel(new BorderLayout());
        brandRow.setOpaque(false);
        JPanel leftBrand = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        leftBrand.setOpaque(false);
        JLabel logo = new JLabel(Theme.appIcon(28));
        JLabel brand = new JLabel("burrowin");
        brand.setFont(Theme.brand);
        brand.setForeground(Theme.text);
        leftBrand.add(logo);
        leftBrand.add(brand);
        brandRow.add(leftBrand, BorderLayout.WEST);
        JLabel ver = new JLabel("v" + BurrowCore.VERSION);
        ver.setFont(Theme.tiny);
        ver.setForeground(Theme.subtext);
        brandRow.add(ver, BorderLayout.EAST);
        brandRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        brandRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));
        top.add(brandRow);

        JLabel tagline = new JLabel("端到端加密聊天 · 无账号 · 洋葱网络");
        tagline.setFont(Theme.small);
        tagline.setForeground(Theme.subtext);
        tagline.setBorder(BorderFactory.createEmptyBorder(3, 0, 12, 0));
        tagline.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(tagline);

        Ui.RoundedPanel statusPanel = new Ui.RoundedPanel(Theme.content, Theme.border, 14);
        statusPanel.setLayout(new BorderLayout(8, 0));
        statusPanel.setBorder(BorderFactory.createEmptyBorder(9, 11, 9, 11));
        statusDot = new JLabel(Theme.dot(Theme.warn, 9));
        statusPanel.add(statusDot, BorderLayout.WEST);
        statusLabel = new JLabel("");
        statusLabel.setFont(Theme.small);
        statusLabel.setForeground(Theme.text);
        statusPanel.add(statusLabel, BorderLayout.CENTER);
        statusPanel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        statusPanel.setToolTipText("点击打开设置");
        statusPanel.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { showSettingsDialog(); }
        });
        statusPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        statusPanel.setMaximumSize(new Dimension(Integer.MAX_VALUE, 64));
        top.add(statusPanel);
        top.add(Box.createVerticalStrut(12));

        searchField = new JTextField();
        searchField.setFont(Theme.base);
        searchField.putClientProperty("JTextField.placeholderText", "搜索会话或联系人");
        searchField.putClientProperty("JTextField.showClearButton", true);
        searchField.putClientProperty("JComponent.roundRect", true);
        searchField.setAlignmentX(Component.LEFT_ALIGNMENT);
        searchField.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        searchField.setPreferredSize(new Dimension(280, 36));
        searchField.setBorder(BorderFactory.createEmptyBorder(6, 12, 6, 12));
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { onSearch(); }
            @Override public void removeUpdate(DocumentEvent e) { onSearch(); }
            @Override public void changedUpdate(DocumentEvent e) { onSearch(); }
        });
        top.add(searchField);
        side.add(top, BorderLayout.NORTH);

        // ---- conversation list
        convModel = new DefaultListModel<>();
        convList = new JList<>(convModel);
        convList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        convList.setFixedCellHeight(74);
        convList.setBackground(Theme.sidebar);
        convList.setForeground(Theme.text);
        convList.setCellRenderer(new ConversationRenderer());
        convList.setBorder(BorderFactory.createEmptyBorder(0, 6, 0, 6));
        convList.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting() || updatingList) return;
            Conversation c = convList.getSelectedValue();
            if (c == null || c.key.equals(currentKey)) return;
            selectConversation(c.key);
        });
        JScrollPane scroll = new JScrollPane(convList);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getViewport().setBackground(Theme.sidebar);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.getVerticalScrollBar().setUnitIncrement(14);
        side.add(scroll, BorderLayout.CENTER);

        // ---- bottom actions
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBackground(Theme.sidebar);
        bottom.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.border),
                BorderFactory.createEmptyBorder(6, 6, 6, 6)));
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        actions.setOpaque(false);
        JButton add = sidebarButton("＋ 联系人");
        add.setToolTipText("用洋葱地址和指纹添加私聊联系人");
        add.addActionListener(e -> showContactDialog());
        JButton grp = sidebarButton("＋ 群组");
        grp.setToolTipText("加入 Android 群组，或创建自己的群组");
        grp.addActionListener(e -> showGroupDialog());
        JButton set = sidebarButton("设置");
        set.addActionListener(e -> showSettingsDialog());
        actions.add(add); actions.add(grp); actions.add(set);
        bottom.add(actions, BorderLayout.WEST);
        JButton quickTheme = sidebarButton("◐");
        quickTheme.setToolTipText("切换深色 / 浅色");
        quickTheme.addActionListener(e -> quickToggleTheme());
        bottom.add(quickTheme, BorderLayout.EAST);
        side.add(bottom, BorderLayout.SOUTH);
        return side;
    }

    private JButton sidebarButton(String text) {
        JButton b = new JButton(text);
        b.setFont(Theme.small);
        b.setForeground(Theme.text);
        b.setContentAreaFilled(false);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.putClientProperty("JButton.buttonType", "borderless");
        return b;
    }

    private void onSearch() {
        searchText = searchField.getText() == null ? "" : searchField.getText().trim();
        refreshConversationList();
    }

    private void quickToggleTheme() {
        Settings s = core.getSettings();
        s.theme = "dark".equals(s.theme) ? "light" : "dark";
        core.updateSettings(s);
        applyTheme("dark".equals(s.theme));
    }

    private void applyTheme(boolean dark) {
        closeAuxDialogs();
        Theme.install(dark);
        root = buildRoot();
        frame.setContentPane(root);
        frame.revalidate();
        frame.repaint();
        refreshNow();
    }

    private void closeAuxDialogs() {
        if (membersDialog != null) { try { membersDialog.dispose(); } catch (Exception ignored) {} membersDialog = null; }
        if (settingsDialog != null) { try { settingsDialog.dispose(); } catch (Exception ignored) {} settingsDialog = null; }
    }

    // ------------------------------------------------------------------ conversation renderer

    private static class Badge extends JLabel {
        Badge(int count) {
            super(count > 99 ? "99+" : String.valueOf(count), SwingConstants.CENTER);
            setFont(Theme.tiny.deriveFont(Font.BOLD));
            setForeground(Color.WHITE);
            setOpaque(false);
            int w = 20;
            if (count > 99) w = 32; else if (count > 9) w = 26;
            setPreferredSize(new Dimension(w, 20));
            setMaximumSize(new Dimension(w, 20));
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(Theme.accent);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
            g2.dispose();
            super.paintComponent(g);
        }
    }

    private class ConversationRenderer extends JPanel implements ListCellRenderer<Conversation> {
        private final JLabel avatar = new JLabel();
        private final JLabel name = new JLabel();
        private final JLabel preview = new JLabel();
        private final JLabel time = new JLabel();
        private final JLabel unreadHost = new JLabel();
        private final JPanel badgeHost = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 0));
        private boolean selected;

        ConversationRenderer() {
            super(new BorderLayout(10, 0));
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder(9, 10, 9, 10));
            add(avatar, BorderLayout.WEST);
            JPanel center = new JPanel(new BorderLayout(6, 0));
            center.setOpaque(false);
            JPanel top = new JPanel(new BorderLayout(8, 0));
            top.setOpaque(false);
            name.setFont(Theme.bold);
            name.setForeground(Theme.text);
            time.setFont(Theme.tiny);
            time.setForeground(Theme.subtext);
            time.setHorizontalAlignment(SwingConstants.RIGHT);
            top.add(name, BorderLayout.CENTER);
            top.add(time, BorderLayout.EAST);
            preview.setFont(Theme.small);
            preview.setForeground(Theme.subtext);
            center.add(top, BorderLayout.NORTH);
            center.add(preview, BorderLayout.CENTER);
            add(center, BorderLayout.CENTER);
            badgeHost.setOpaque(false);
            badgeHost.add(unreadHost);
            badgeHost.setPreferredSize(new Dimension(36, 20));
            add(badgeHost, BorderLayout.EAST);
        }

        @Override public Component getListCellRendererComponent(JList<? extends Conversation> list, Conversation c,
                                                                int index, boolean isSelected, boolean cellHasFocus) {
            selected = isSelected;
            avatar.setIcon(Theme.avatar(c.group ? "群" : c.name, c.group ? "group" : c.peerId, 42));
            name.setText(c.name);
            preview.setText(Ui.ellipsis(c.preview, 30));
            time.setText(Ui.listTime(c.lastTime));
            unreadHost.setText("");
            if (c.unread > 0) {
                badgeHost.removeAll();
                Badge b = new Badge(c.unread);
                badgeHost.add(b);
                b.setToolTipText(c.unread + " 条未读");
            } else {
                badgeHost.removeAll();
            }
            setToolTipText("<html><b>" + esc(c.name) + "</b><br>" + esc(Ui.ellipsis(c.preview, 90)) + "</html>");
            return this;
        }

        @Override protected void paintComponent(Graphics g) {
            if (selected) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(Theme.selected);
                g2.fillRoundRect(2, 2, getWidth() - 4, getHeight() - 4, 14, 14);
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }

    // ------------------------------------------------------------------ home / own card

    private void showHome() {
        if (homeView == null) {
            homeView = buildHomeView();
            rightHost.removeAll();
            rightHost.add(homeView, BorderLayout.CENTER);
            rightHost.revalidate();
            rightHost.repaint();
        } else {
            // Refresh dynamic content (onion address, Tor progress) without rebuilding the whole view.
            JComponent fresh = buildHomeView();
            rightHost.removeAll();
            rightHost.add(fresh, BorderLayout.CENTER);
            homeView = (JPanel) fresh;
            rightHost.revalidate();
            rightHost.repaint();
        }
    }

    private JPanel buildHomeView() {
        JPanel outer = new JPanel(new GridBagLayout());
        outer.setBackground(Theme.content);
        JPanel col = new JPanel();
        col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));
        col.setOpaque(false);
        col.setBorder(BorderFactory.createEmptyBorder(24, 24, 24, 24));

        JLabel bigAvatar = new JLabel(Theme.avatar(core.getMyNickname(), core.getMyFpr(), 88));
        bigAvatar.setAlignmentX(Component.CENTER_ALIGNMENT);
        col.add(bigAvatar);
        col.add(Box.createVerticalStrut(14));

        JLabel title = new JLabel("这是你的私聊名片");
        title.setFont(Theme.title.deriveFont(Font.BOLD, 22f));
        title.setForeground(Theme.text);
        title.setAlignmentX(Component.CENTER_ALIGNMENT);
        col.add(title);
        col.add(Box.createVerticalStrut(8));

        JLabel desc = new JLabel("<html><body style='width:430px; text-align:center'>"
                + "没有账号，也没有手机号。把下面的洋葱地址和身份指纹发给朋友，"
                + "对方添加后即可发起端到端加密私聊。</body></html>", SwingConstants.CENTER);
        desc.setFont(Theme.base);
        desc.setForeground(Theme.subtext);
        desc.setAlignmentX(Component.CENTER_ALIGNMENT);
        col.add(desc);
        col.add(Box.createVerticalStrut(16));

        String status = core.getNodeStatus();
        boolean ready = core.isTorReady() && !core.getSelfOnion().isEmpty();
        if (!ready) {
            Ui.RoundedPanel pill = new Ui.RoundedPanel(Theme.panel, Theme.border, 14);
            pill.setLayout(new BorderLayout(10, 0));
            pill.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));
            pill.setAlignmentX(Component.CENTER_ALIGNMENT);
            pill.setMaximumSize(new Dimension(540, 74));
            JLabel info = new JLabel("<html><body style='width:470px'>" + esc(status) + "</body></html>");
            info.setFont(Theme.small);
            info.setForeground(status.contains("失败") || status.contains("占用") ? Theme.danger : Theme.subtext);
            pill.add(info, BorderLayout.CENTER);
            if (status.contains("Tor 网络") || status.contains("启动 Tor")) {
                JProgressBar bar = new JProgressBar(0, 100);
                bar.setValue(core.getTorManager() == null ? 0 : core.getTorManager().percent());
                bar.setPreferredSize(new Dimension(80, 6));
                bar.setBorderPainted(false);
                pill.add(bar, BorderLayout.SOUTH);
            }
            col.add(pill);
            col.add(Box.createVerticalStrut(14));
        }

        // ---- identity panel (single clean panel, not a stack of cards)
        Ui.RoundedPanel card = new Ui.RoundedPanel(Theme.panel, Theme.border, 18);
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBorder(BorderFactory.createEmptyBorder(16, 18, 14, 18));
        card.setAlignmentX(Component.CENTER_ALIGNMENT);
        card.setMaximumSize(new Dimension(600, 340));
        card.setPreferredSize(new Dimension(560, 272));

        String onion = core.getSelfOnion();
        String onionShown = ready && !onion.isEmpty() ? onion : "等待 Tor 分配洋葱地址…";
        card.add(makeCredentialRow("私聊地址 · onion", onionShown, ready && !onion.isEmpty() ? onion : ""));
        String i2p = core.getSelfI2p();
        String i2pShown = i2p.isEmpty()
                ? (core.getI2pStatus().isEmpty() ? "等待 I2P 启动…" : core.getI2pStatus())
                : I2pSam.b32(i2p);
        card.add(Box.createVerticalStrut(8));
        card.add(makeCredentialRow("私聊地址 · I2P（B32）", i2pShown, i2p));
        card.add(Box.createVerticalStrut(10));
        card.add(makeCredentialRow("身份指纹 · fingerprint", core.getMyFpr(), core.getMyFpr()));
        card.add(Box.createVerticalStrut(10));

        JPanel quick = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        quick.setOpaque(false);
        quick.setAlignmentX(Component.LEFT_ALIGNMENT);
        JButton copyCard = primaryButton("复制我的名片");
        copyCard.setEnabled((ready && !onion.isEmpty()) || !i2p.isEmpty());
        copyCard.addActionListener(e -> {
            copyToClipboard(core.getMyCardText());
            toast("名片已复制，可以发给朋友了");
        });
        JButton addBtn = secondaryButton("添加联系人");
        addBtn.addActionListener(e -> showContactDialog());
        JButton joinBtn = secondaryButton("加入群组");
        joinBtn.addActionListener(e -> showGroupDialog());
        quick.add(copyCard);
        quick.add(addBtn);
        quick.add(joinBtn);
        quick.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        card.add(quick);
        col.add(card);

        col.add(Box.createVerticalStrut(14));
        JLabel foot = new JLabel("关闭窗口会最小化到系统托盘，burrowin 节点继续在线");
        foot.setFont(Theme.tiny);
        foot.setForeground(Theme.subtext);
        foot.setAlignmentX(Component.CENTER_ALIGNMENT);
        col.add(foot);
        outer.add(col);
        return outer;
    }

    private JPanel makeCredentialRow(String caption, String value, String copyValue) {
        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        JPanel texts = new JPanel();
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        texts.setOpaque(false);
        JLabel cap = new JLabel(caption);
        cap.setFont(Theme.tiny);
        cap.setForeground(Theme.subtext);
        cap.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextField field = new JTextField(value == null ? "" : value);
        field.setEditable(false);
        String shown = value == null ? "" : value;
        boolean ascii = true;
        for (int i = 0; i < shown.length(); i++) {
            if (shown.charAt(i) > 0x7f) {
                ascii = false;
                break;
            }
        }
        // 技术字段用等宽字体；中文占位提示 / 路径必须回退到 CJK 字体，否则会显示成方块
        field.setFont(ascii ? Theme.mono : Theme.base);
        field.setForeground(Theme.text);
        field.setOpaque(false);
        field.setBorder(BorderFactory.createEmptyBorder(3, 0, 3, 0));
        field.setCaretColor(Theme.text);
        field.setAlignmentX(Component.LEFT_ALIGNMENT);
        field.setToolTipText(value);
        texts.add(cap);
        texts.add(field);
        row.add(texts, BorderLayout.CENTER);
        if (copyValue != null && !copyValue.isEmpty()) {
            JButton copy = smallButton("复制");
            copy.addActionListener(e -> { copyToClipboard(copyValue); toast("已复制"); });
            row.add(copy, BorderLayout.EAST);
        }
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 58));
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        return row;
    }

    // ------------------------------------------------------------------ chat view

    private void buildChatView() {
        chatView = new JPanel(new BorderLayout());
        chatView.setBackground(Theme.content);

        JPanel header = new JPanel(new BorderLayout(10, 0));
        header.setBackground(Theme.sidebar);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.border),
                BorderFactory.createEmptyBorder(12, 18, 12, 16)));
        JPanel who = new JPanel(new BorderLayout(10, 0));
        who.setOpaque(false);
        headerAvatar = new JLabel();
        who.add(headerAvatar, BorderLayout.WEST);
        JPanel names = new JPanel();
        names.setLayout(new BoxLayout(names, BoxLayout.Y_AXIS));
        names.setOpaque(false);
        headerName = new JLabel(" ");
        headerName.setFont(Theme.title);
        headerName.setForeground(Theme.text);
        headerSub = new JLabel(" ");
        headerSub.setFont(Theme.small);
        headerSub.setForeground(Theme.subtext);
        names.add(headerName);
        names.add(Box.createVerticalStrut(2));
        names.add(headerSub);
        who.add(names, BorderLayout.CENTER);
        header.add(who, BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.setOpaque(false);
        membersButton = secondaryButton("成员");
        membersButton.addActionListener(e -> showMembersDialog());
        infoButton = secondaryButton("资料");
        infoButton.addActionListener(e -> {
            if (currentKey != null && currentKey.startsWith("dm:")) {
                Contact c = findContact(currentKey.substring(3));
                if (c != null) showContactInfoDialog(c);
            }
        });
        actions.add(infoButton);
        actions.add(membersButton);
        header.add(actions, BorderLayout.EAST);

        banner = new JLabel("", SwingConstants.CENTER);
        banner.setFont(Theme.small);
        banner.setForeground(Color.WHITE);
        banner.setBackground(new Color(0xB4691A));
        banner.setOpaque(true);
        banner.setBorder(BorderFactory.createEmptyBorder(6, 12, 6, 12));
        banner.setVisible(false);

        JPanel north = new JPanel(new BorderLayout());
        north.add(header, BorderLayout.NORTH);
        north.add(banner, BorderLayout.SOUTH);
        chatView.add(north, BorderLayout.NORTH);

        messagesPanel = new JPanel();
        messagesPanel.setLayout(new BoxLayout(messagesPanel, BoxLayout.Y_AXIS));
        messagesPanel.setBackground(Theme.content);
        messagesPanel.setBorder(BorderFactory.createEmptyBorder(10, 2, 10, 2));
        messagesScroll = new JScrollPane(messagesPanel);
        messagesScroll.setBorder(BorderFactory.createEmptyBorder());
        messagesScroll.getViewport().setBackground(Theme.content);
        messagesScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        messagesScroll.getVerticalScrollBar().setUnitIncrement(18);
        chatView.add(messagesScroll, BorderLayout.CENTER);

        JPanel inputOuter = new JPanel(new BorderLayout());
        inputOuter.setBackground(Theme.content);
        inputOuter.setBorder(BorderFactory.createEmptyBorder(8, 16, 10, 16));

        inputBox = new Ui.RoundedPanel(Theme.inputBg, Theme.border, 18);
        inputBox.setLayout(new BorderLayout(6, 0));
        inputBox.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        input = new JTextArea(1, 20);
        input.setFont(Theme.base.deriveFont(14f));
        input.setLineWrap(true);
        input.setWrapStyleWord(true);
        input.setBackground(Theme.inputBg);
        input.setForeground(Theme.text);
        input.setCaretColor(Theme.text);
        input.setSelectionColor(Theme.selected);
        input.setSelectedTextColor(Theme.text);
        input.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 6));
        input.setOpaque(false);
        input.putClientProperty("JTextField.placeholderText", "输入消息…");
        input.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) { inputBox.setOutline(Theme.accent); }
            @Override public void focusLost(FocusEvent e) { inputBox.setOutline(Theme.border); }
        });
        installInputKeys();
        input.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { inputChanged(); }
            @Override public void removeUpdate(DocumentEvent e) { inputChanged(); }
            @Override public void changedUpdate(DocumentEvent e) { inputChanged(); }
        });
        inputBox.add(input, BorderLayout.CENTER);

        sendButton = primaryButton("发送");
        sendButton.setFont(Theme.bold.deriveFont(Font.BOLD, 13f));
        sendButton.setBorder(BorderFactory.createEmptyBorder(9, 22, 9, 22));
        sendButton.addActionListener(e -> sendCurrent());
        JButton imageButton = secondaryButton("图片");
        imageButton.addActionListener(e -> chooseAndSendImage());
        JPanel sendWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        sendWrap.setOpaque(false);
        sendWrap.setBorder(BorderFactory.createEmptyBorder(4, 0, 4, 6));
        sendWrap.add(imageButton);
        sendWrap.add(sendButton);
        inputBox.add(sendWrap, BorderLayout.EAST);
        inputOuter.add(inputBox, BorderLayout.CENTER);

        inputHint = new JLabel("Enter 发送 · Shift+Enter 换行");
        inputHint.setFont(Theme.tiny);
        inputHint.setForeground(Theme.subtext);
        inputHint.setBorder(BorderFactory.createEmptyBorder(5, 12, 0, 0));
        inputOuter.add(inputHint, BorderLayout.SOUTH);
        chatView.add(inputOuter, BorderLayout.SOUTH);
    }

    private void installInputKeys() {
        input.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "burrowin-send");
        input.getActionMap().put("burrowin-send", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) { sendCurrent(); }
        });
        input.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK), "burrowin-newline");
        input.getActionMap().put("burrowin-newline", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) {
                input.replaceSelection("\n");
            }
        });
    }

    private void inputChanged() {
        if (input == null) return;
        int lines = 1;
        String text = input.getText();
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == '\n') lines++;
        int rows = Math.max(1, Math.min(5, lines));
        if (input.getRows() != rows) {
            input.setRows(rows);
            input.revalidate();
        }
        if (inputHint != null && inputHint.getForeground().equals(Theme.danger)) {
            resetInputHint();
        }
    }

    private void resetInputHint() {
        inputHint.setForeground(Theme.subtext);
        inputHint.setText("Enter 发送 · Shift+Enter 换行");
    }

    private void showChat() {
        if (chatView == null) buildChatView();
        if (rightHost.getComponentCount() == 0 || rightHost.getComponent(0) != chatView) {
            rightHost.removeAll();
            rightHost.add(chatView, BorderLayout.CENTER);
            rightHost.revalidate();
            rightHost.repaint();
        }
        updateChatView();
    }

    private void updateChatView() {
        Conversation c = conversations.get(currentKey);
        if (c == null) { showHome(); return; }
        boolean group = "group".equals(currentKey);
        String title = group ? core.getGroupTitle() : c.name;
        headerName.setText(title);
        headerAvatar.setIcon(Theme.avatar(group ? "群" : c.name, group ? "group" : c.peerId, 40));
        String sub;
        if (group) {
            int n = core.getGroupMembers().size();
            String role = core.getGroupRole();
            if (BurrowCore.ROLE_HOST.equals(role)) {
                sub = "群主 · " + n + " 人 · " + (core.isTorReady() ? "节点在线" : "节点未就绪");
            } else if (core.isGroupConnected()) {
                sub = "群聊 · " + n + " 人 · 已连接";
            } else if ("reconnecting".equals(core.getGroupStatus())) {
                sub = "群聊 · " + n + " 人 · 正在重连…";
            } else {
                sub = "群聊 · " + n + " 人 · 正在连接…";
            }
            headerSub.setText(sub);
            headerSub.setToolTipText(core.getGroupError());
            membersButton.setVisible(true);
            membersButton.setText("成员 " + n);
            infoButton.setVisible(false);
            boolean showBanner = !BurrowCore.ROLE_HOST.equals(role) && !core.isGroupConnected();
            if (showBanner) {
                String err = core.getGroupError();
                String text = "reconnecting".equals(core.getGroupStatus())
                        ? "群组连接中断，正在自动重连…" : "正在连接群组…";
                if (err != null && !err.isEmpty()) {
                    banner.setText(text + "  " + Ui.ellipsis(err, 60));
                    banner.setToolTipText(err);
                } else {
                    banner.setText(text);
                    banner.setToolTipText(null);
                }
            }
            banner.setVisible(showBanner);
        } else {
            Contact ct = findContact(c.peerId);
            int pending = 0;
            List<Message> list = core.getMessages(currentKey);
            for (Message m : list) if (m.pending) pending++;
            sub = "私聊 · 指纹 " + c.peerId + (pending > 0 ? " · " + pending + " 条发送中" : "");
            headerSub.setText(sub);
            headerSub.setToolTipText("<html>洋葱地址：" + esc(ct == null ? "" : ct.onion)
                    + "<br>身份指纹：" + esc(c.peerId) + "</html>");
            membersButton.setVisible(false);
            infoButton.setVisible(true);
            banner.setVisible(false);
        }

        List<Message> msgs = collapseImages(core.getMessages(currentKey));
        int pending = 0;
        Message last = msgs.isEmpty() ? null : msgs.get(msgs.size() - 1);
        for (Message m : msgs) if (m.pending) pending++;
        String sig = currentKey + "|" + msgs.size() + "|" + (last == null ? "none" : last.id + ":" + last.pending)
                + "|" + pending + "|" + (group ? core.isGroupConnected() + ":" + core.getGroupMembers().size() : "");
        if (!sig.equals(currentSignature)) {
            currentSignature = sig;
            rebuildMessages(msgs, group, c.name);
        }
        if (sendButton != null) sendButton.setEnabled(true);
    }

    private void rebuildMessages(List<Message> msgs, boolean group, String peerName) {
        messagesPanel.removeAll();
        String lastDate = "";
        if (msgs.isEmpty()) {
            JLabel empty = new JLabel("<html><div style='text-align:center; color:" + hex(Theme.subtext) + "'>"
                    + (group ? "群聊刚刚建立，发第一条消息吧" : "还没有消息，打个招呼吧") + "</div></html>", SwingConstants.CENTER);
            empty.setFont(Theme.base);
            empty.setAlignmentX(Component.CENTER_ALIGNMENT);
            empty.setBorder(BorderFactory.createEmptyBorder(60, 20, 20, 20));
            messagesPanel.add(empty);
        }
        for (Message m : msgs) {
            String d = Ui.dateDivider(m.ts);
            if (!d.isEmpty() && !d.equals(lastDate)) {
                lastDate = d;
                JLabel dl = Ui.dateLabel(d);
                dl.setAlignmentX(Component.CENTER_ALIGNMENT);
                messagesPanel.add(dl);
            }
            if ("sys".equals(m.dir)) {
                JLabel l = Ui.systemLabel(m.text);
                l.setAlignmentX(Component.CENTER_ALIGNMENT);
                messagesPanel.add(l);
                continue;
            }
            boolean own = "out".equals(m.dir);
            messagesPanel.add(buildMessageRow(m, own, group, own ? null : m.from));
        }
        messagesPanel.add(Box.createVerticalStrut(4));
        messagesPanel.revalidate();
        messagesPanel.repaint();
        SwingUtilities.invokeLater(() -> {
            JScrollBar bar = messagesScroll.getVerticalScrollBar();
            bar.setValue(bar.getMaximum());
        });
    }

    private JPanel buildMessageRow(Message m, boolean own, boolean group, String senderName) {
        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        row.setBorder(BorderFactory.createEmptyBorder(2, 14, 2, 14));
        JComponent bubble = (m.text != null && m.text.startsWith(ImageCodec.PREFIX))
                ? imageBubble(m, own) : new Ui.BubblePanel(m, own, group, senderName);
        JPanel bubbleCol = new JPanel();
        bubbleCol.setLayout(new BoxLayout(bubbleCol, BoxLayout.Y_AXIS));
        bubbleCol.setOpaque(false);
        bubbleCol.add(bubble);
        if (own && m.pending) {
            JLabel pending = new JLabel("发送中…");
            pending.setFont(Theme.tiny);
            pending.setForeground(Theme.subtext);
            pending.setAlignmentX(Component.RIGHT_ALIGNMENT);
            bubbleCol.add(Box.createVerticalStrut(2));
            bubbleCol.add(pending);
        }
        if (own) {
            row.add(bubbleCol, BorderLayout.EAST);
        } else if (group) {
            JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            left.setOpaque(false);
            JLabel av = new JLabel(Theme.avatar(m.from == null ? "?" : m.from, m.fromId, 28));
            av.setVerticalAlignment(SwingConstants.TOP);
            left.add(av);
            left.add(bubbleCol);
            row.add(left, BorderLayout.WEST);
        } else {
            row.add(bubbleCol, BorderLayout.WEST);
        }
        Dimension pref = row.getPreferredSize();
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, pref.height));
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        return row;
    }

    private JComponent imageBubble(Message m, boolean own) {
        JLabel label = new JLabel();
        label.setOpaque(true);
        label.setBackground(own ? Theme.ownBubble : Theme.otherBubble);
        label.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        try {
            byte[] bytes = Base64.getDecoder().decode(
                    m.text.substring(ImageCodec.PREFIX.length()));
            ImageIcon icon = new ImageIcon(bytes);
            int w = icon.getIconWidth();
            int h = icon.getIconHeight();
            if (w > 0 && h > 0) {
                double s = Math.min(1.0, Math.min(240.0 / w, 320.0 / h));
                Image scaled = icon.getImage().getScaledInstance(
                        Math.max(1, (int) Math.round(w * s)),
                        Math.max(1, (int) Math.round(h * s)), Image.SCALE_SMOOTH);
                label.setIcon(new ImageIcon(scaled));
            } else {
                label.setText("[图片损坏]");
            }
        } catch (Throwable e) {
            label.setText("[图片损坏]");
        }
        return label;
    }

    private void chooseAndSendImage() {
        if (currentKey == null || currentKey.isEmpty()) return;
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("选择要发送的图片");
        if (fc.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        File file = fc.getSelectedFile();
        if (file == null || !file.isFile()) return;
        final String key = currentKey;
        inputHint.setForeground(Theme.subtext);
        inputHint.setText("正在压缩图片…");
        Thread t = new Thread(() -> {
            String b64 = ImageCodec.encode(file);
            if (b64 == null || b64.isEmpty()) {
                SwingUtilities.invokeLater(() -> {
                    inputHint.setForeground(Theme.danger);
                    inputHint.setText("图片读取失败，请选择常见格式的图片");
                });
                return;
            }
            int total = (b64.length() + ImageCodec.CHUNK_SIZE - 1) / ImageCodec.CHUNK_SIZE;
            if (total < 1 || total > 32) {
                SwingUtilities.invokeLater(() -> {
                    inputHint.setForeground(Theme.danger);
                    inputHint.setText("图片过大，请选择更小的图片");
                });
                return;
            }
            String imageId = ImageCodec.newImageId();
            for (int i = 1; i <= total; i++) {
                int from = (i - 1) * ImageCodec.CHUNK_SIZE;
                int to = Math.min(b64.length(), from + ImageCodec.CHUNK_SIZE);
                String text = ImageCodec.CHUNK_PREFIX + imageId + ":" + i + ":" + total
                        + "]]" + b64.substring(from, to);
                String err = "group".equals(key)
                        ? core.sendGroup(text)
                        : core.sendDirect(key.substring(3), text);
                if (err != null) {
                    final String msg = err;
                    SwingUtilities.invokeLater(() -> {
                        inputHint.setForeground(Theme.danger);
                        inputHint.setText("发送图片失败：" + msg);
                    });
                    return;
                }
            }
            SwingUtilities.invokeLater(() -> {
                inputHint.setForeground(Theme.subtext);
                inputHint.setText("图片已发送");
            });
        }, "burrowin-image-send");
        t.setDaemon(true);
        t.start();
    }

    /** 把同一张图片的多个文本分块合并成一个可显示的消息；缺块时显示占位。 */
    private List<Message> collapseImages(List<Message> raw) {
        Map<String, List<Message>> byImage = new LinkedHashMap<>();
        for (Message m : raw) {
            String[] c = ImageCodec.parseChunk(m.text);
            if (c == null) continue;
            byImage.computeIfAbsent(c[0], k -> new ArrayList<>()).add(m);
        }
        List<Message> out = new ArrayList<>();
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (Message m : raw) {
            String[] c = ImageCodec.parseChunk(m.text);
            if (c == null) {
                out.add(m);
                continue;
            }
            String id = c[0];
            if (seen.put(id, Boolean.TRUE) != null) continue;
            List<Message> parts = byImage.get(id);
            int total = 0;
            for (Message p : parts) {
                String[] pc = ImageCodec.parseChunk(p.text);
                if (pc == null) continue;
                try { total = Math.max(total, Integer.parseInt(pc[2])); } catch (Exception ignored) {}
            }
            String[] data = new String[Math.max(0, total) + 1];
            int have = 0;
            boolean pending = false;
            for (Message p : parts) {
                if (p.pending) pending = true;
                String[] pc = ImageCodec.parseChunk(p.text);
                if (pc == null) continue;
                try {
                    int idx = Integer.parseInt(pc[1]);
                    if (idx > 0 && idx <= total && data[idx] == null) {
                        data[idx] = pc[3];
                        have++;
                    }
                } catch (Exception ignored) {}
            }
            boolean complete = total > 0 && have == total;
            Message syn = m.copy();
            if (complete) {
                StringBuilder sb = new StringBuilder(ImageCodec.PREFIX);
                for (int i = 1; i <= total; i++) sb.append(data[i]);
                syn.text = sb.toString();
            } else {
                syn.text = ImageCodec.PENDING_PREFIX + "图片接收中（" + have + "/" + total + "）";
            }
            syn.pending = pending;
            out.add(syn);
        }
        return out;
    }

    private void sendCurrent() {
        if (input == null || currentKey == null || currentKey.isEmpty()) return;
        String text = input.getText();
        if (text == null || text.trim().isEmpty()) return;
        String err;
        if ("group".equals(currentKey)) err = core.sendGroup(text);
        else if (currentKey.startsWith("dm:")) err = core.sendDirect(currentKey.substring(3), text);
        else err = "请选择一个会话";
        if (err != null) {
            inputHint.setForeground(Theme.danger);
            inputHint.setText(Ui.ellipsis(err, 58));
            inputHint.setToolTipText(err);
            return;
        }
        input.setText("");
        resetInputHint();
        input.requestFocusInWindow();
    }

    // ------------------------------------------------------------------ contacts

    private Contact findContact(String id) {
        for (Contact c : core.getContacts()) if (c.id.equals(id)) return c;
        return null;
    }

    private void showContactInfoDialog(Contact c) {
        JDialog d = new JDialog(frame, "联系人资料", true);
        JPanel rootP = dialogRoot();
        rootP.add(dialogTitle("联系人资料", "私聊通过对方的洋葱地址 9001 收件箱端到端加密传输。"), BorderLayout.NORTH);
        JPanel body = vertical();
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        top.setOpaque(false);
        top.add(new JLabel(Theme.avatar(c.name, c.id, 48)));
        JPanel names = new JPanel();
        names.setLayout(new BoxLayout(names, BoxLayout.Y_AXIS));
        names.setOpaque(false);
        JLabel nm = new JLabel(c.name);
        nm.setFont(Theme.title);
        nm.setForeground(Theme.text);
        JLabel type = new JLabel("私聊联系人");
        type.setFont(Theme.small);
        type.setForeground(Theme.subtext);
        names.add(nm); names.add(type);
        top.add(names);
        top.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(top);
        body.add(Box.createVerticalStrut(16));
        Ui.RoundedPanel info = new Ui.RoundedPanel(Theme.content, Theme.border, 14);
        info.setLayout(new BoxLayout(info, BoxLayout.Y_AXIS));
        info.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));
        info.setAlignmentX(Component.LEFT_ALIGNMENT);
        info.add(makeCredentialRow("洋葱地址 · onion", c.onion == null || c.onion.isEmpty() ? "未公开" : c.onion,
                c.onion == null ? "" : c.onion));
        info.add(Box.createVerticalStrut(8));
        info.add(makeCredentialRow("I2P 地址",
                c.i2p == null || c.i2p.isEmpty() ? "未公开" : I2pSam.b32(c.i2p),
                c.i2p == null ? "" : c.i2p));
        info.add(Box.createVerticalStrut(8));
        info.add(makeCredentialRow("身份指纹 · fingerprint", c.id, c.id));
        body.add(info);
        rootP.add(body, BorderLayout.CENTER);
        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        footer.setOpaque(false);
        JButton close = secondaryButton("关闭");
        close.addActionListener(e -> d.dispose());
        footer.add(close);
        rootP.add(footer, BorderLayout.SOUTH);
        d.setContentPane(rootP);
        d.pack();
        d.setMinimumSize(new Dimension(560, d.getHeight()));
        d.setLocationRelativeTo(frame);
        d.setVisible(true);
    }

    private void showContactDialog() {
        JDialog d = new JDialog(frame, "添加联系人", true);
        JPanel rootP = dialogRoot();
        rootP.add(dialogTitle("添加私聊联系人", "输入对方的 onion 地址和身份指纹，或者直接粘贴对方发来的名片。"), BorderLayout.NORTH);
        JPanel form = vertical();
        JTextField name = field("给对方的备注名（可选）");
        JTextField onion = field("xxxx…xxxx.onion");
        JTextField i2p = field("I2P 完整地址（可选）");
        JTextField fpr = field("xxxx-xxxx-xxxx-xxxx");
        JLabel hint = new JLabel(" ");
        hint.setFont(Theme.small);
        hint.setForeground(Theme.accent);
        hint.setAlignmentX(Component.LEFT_ALIGNMENT);
        JButton paste = secondaryButton("从剪贴板识别名片");
        paste.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(paste);
        form.add(Box.createVerticalStrut(12));
        form.add(block("备注名", name));
        form.add(Box.createVerticalStrut(10));
        form.add(block("洋葱地址", onion));
        form.add(Box.createVerticalStrut(10));
        form.add(block("I2P 地址", i2p));
        form.add(Box.createVerticalStrut(10));
        form.add(block("身份指纹", fpr));
        form.add(Box.createVerticalStrut(8));
        form.add(hint);
        JLabel error = errorLabel();
        form.add(Box.createVerticalStrut(4));
        form.add(error);
        rootP.add(form, BorderLayout.CENTER);

        autoFillFromClipboard(name, onion, i2p, fpr, hint);
        paste.addActionListener(e -> {
            hint.setText(" ");
            Invites.Invite inv = Invites.parse(readClipboard());
            boolean any = false;
            if (!inv.name.isEmpty()) { name.setText(inv.name); any = true; }
            if (!inv.onion.isEmpty()) { onion.setText(inv.onion); any = true; }
            if (!inv.i2p.isEmpty()) { i2p.setText(inv.i2p); any = true; }
            if (!inv.fpr.isEmpty()) { fpr.setText(inv.fpr); any = true; }
            hint.setText(any ? "已从剪贴板识别，请核对后添加" : "剪贴板里没有找到 onion / I2P / fpr");
            hint.setForeground(any ? Theme.accent : Theme.subtext);
        });

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        footer.setOpaque(false);
        JButton cancel = secondaryButton("取消");
        cancel.addActionListener(e -> d.dispose());
        JButton add = primaryButton("添加联系人");
        add.addActionListener(e -> {
            String err = core.addContact(name.getText(), onion.getText(), fpr.getText(), i2p.getText());
            if (err != null) {
                error.setText(err);
                return;
            }
            String id = Invites.normalizeFpr(fpr.getText());
            d.dispose();
            selectConversation("dm:" + id);
            toast("联系人已添加");
        });
        footer.add(cancel);
        footer.add(add);
        rootP.add(footer, BorderLayout.SOUTH);
        d.setContentPane(rootP);
        d.getRootPane().setDefaultButton(add);
        d.pack();
        d.setMinimumSize(new Dimension(540, d.getHeight()));
        d.setLocationRelativeTo(frame);
        SwingUtilities.invokeLater(add::requestFocusInWindow);
        d.setVisible(true);
    }

    private void autoFillFromClipboard(JTextField name, JTextField onion, JTextField i2p,
                                      JTextField fpr, JLabel hint) {
        Invites.Invite inv = Invites.parse(readClipboard());
        boolean any = false;
        if (!inv.name.isEmpty()) { name.setText(inv.name); any = true; }
        if (!inv.onion.isEmpty()) { onion.setText(inv.onion); any = true; }
        if (!inv.i2p.isEmpty()) { i2p.setText(inv.i2p); any = true; }
        if (!inv.fpr.isEmpty()) { fpr.setText(inv.fpr); any = true; }
        if (any) {
            hint.setText("已从剪贴板识别邀请，请检查后继续");
            hint.setForeground(Theme.accent);
        }
    }

    // ------------------------------------------------------------------ groups

    private void showGroupDialog() {
        JDialog d = new JDialog(frame, "群组", true);
        JPanel rootP = dialogRoot();
        rootP.add(dialogTitle("群组", "加入 Burrow Android 群组，或把这台电脑变成常驻群主节点。"), BorderLayout.NORTH);

        JTabbedPane tabs = new JTabbedPane();
        tabs.setFont(Theme.medium);
        tabs.setBorder(BorderFactory.createEmptyBorder(10, 0, 0, 0));

        // ---- join
        JPanel join = vertical();
        join.setBorder(BorderFactory.createEmptyBorder(14, 4, 4, 4));
        JTextField myName = field("你在群里显示的昵称");
        myName.setText(currentGroupNameOrDefault());
        JTextField hostOnion = field("群主邀请里的 onion 地址");
        JTextField hostI2p = field("群主邀请里的 I2P 地址（可选）");
        JTextField hostFpr = field("群主邀请里的身份指纹");
        JLabel hint = new JLabel(" ");
        hint.setFont(Theme.small);
        hint.setForeground(Theme.subtext);
        JButton paste = secondaryButton("从剪贴板识别群组邀请");
        paste.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel error = errorLabel();
        join.add(paste);
        join.add(Box.createVerticalStrut(12));
        join.add(block("群内昵称", myName));
        join.add(Box.createVerticalStrut(10));
        join.add(block("群主洋葱地址", hostOnion));
        join.add(Box.createVerticalStrut(10));
        join.add(block("群主 I2P 地址", hostI2p));
        join.add(Box.createVerticalStrut(10));
        join.add(block("群主身份指纹", hostFpr));
        join.add(Box.createVerticalStrut(8));
        join.add(hint);
        join.add(Box.createVerticalStrut(4));
        join.add(error);
        join.add(Box.createVerticalStrut(12));
        JButton joinBtn = primaryButton("加入群组");
        joinBtn.setAlignmentX(Component.LEFT_ALIGNMENT);
        join.add(joinBtn);
        if (core.getGroupRole() != null && !core.getGroupRole().isEmpty()) {
            JLabel replaceNote = new JLabel("加入新群组会离开当前群组（私聊不受影响）。");
            replaceNote.setFont(Theme.tiny);
            replaceNote.setForeground(Theme.subtext);
            replaceNote.setAlignmentX(Component.LEFT_ALIGNMENT);
            replaceNote.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
            join.add(replaceNote);
        }
        tabs.addTab("加入群组", join);

        // ---- host
        JPanel host = vertical();
        host.setBorder(BorderFactory.createEmptyBorder(14, 4, 4, 4));
        JLabel hostIntro = new JLabel("<html><body style='width:430px'>群主节点必须保持在线："
                + "成员凭你的 onion 地址和指纹加入，消息由本机中转并保存在本机。"
                + "创建后可在“成员”窗口里复制群组邀请。</body></html>");
        hostIntro.setFont(Theme.base);
        hostIntro.setForeground(Theme.subtext);
        hostIntro.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextField hostName = field("群主昵称");
        hostName.setText(currentNickname());
        JButton hostBtn = primaryButton("创建群组并成为群主");
        hostBtn.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel hostError = errorLabel();
        host.add(hostIntro);
        host.add(Box.createVerticalStrut(14));
        host.add(block("群主昵称", hostName));
        host.add(Box.createVerticalStrut(10));
        host.add(hostError);
        host.add(Box.createVerticalStrut(12));
        host.add(hostBtn);
        tabs.addTab("创建群组", host);
        rootP.add(tabs, BorderLayout.CENTER);

        autoFillGroupClipboard(hostOnion, hostI2p, hostFpr, hint);
        paste.addActionListener(e -> {
            Invites.Invite inv = Invites.parse(readClipboard());
            boolean any = false;
            if (!inv.onion.isEmpty()) { hostOnion.setText(inv.onion); any = true; }
            if (!inv.i2p.isEmpty()) { hostI2p.setText(inv.i2p); any = true; }
            if (!inv.fpr.isEmpty()) { hostFpr.setText(inv.fpr); any = true; }
            hint.setText(any ? "已从剪贴板识别，请核对后加入" : "剪贴板里没有找到群组邀请");
            hint.setForeground(any ? Theme.accent : Theme.subtext);
        });
        joinBtn.addActionListener(e -> {
            error.setText("");
            String err = core.startJoinGroup(hostOnion.getText(), hostI2p.getText(),
                    hostFpr.getText(), myName.getText());
            if (err != null) { error.setText(err); return; }
            d.dispose();
            selectConversation("group");
            toast("正在加入群组…");
        });
        hostBtn.addActionListener(e -> {
            hostError.setText("");
            String err = core.startHostGroup(hostName.getText());
            if (err != null) { hostError.setText(err); return; }
            d.dispose();
            selectConversation("group");
            toast("群组已创建，可在“成员”里复制邀请");
            showMembersDialog();
        });

        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        footer.setBorder(BorderFactory.createEmptyBorder(10, 0, 0, 0));
        boolean hasGroup = core.getGroupRole() != null && !core.getGroupRole().isEmpty();
        if (hasGroup) {
            JButton leave = sidebarButton("退出当前群组");
            leave.setForeground(Theme.danger);
            leave.addActionListener(e -> {
                int r = JOptionPane.showConfirmDialog(d, "退出当前群组？\n群聊记录会从本机移除，私聊和联系人保留。",
                        "退出群组", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
                if (r == JOptionPane.OK_OPTION) {
                    core.leaveGroup();
                    d.dispose();
                    selectConversation("");
                    toast("已退出群组");
                }
            });
            footer.add(leave, BorderLayout.WEST);
        }
        JButton close = secondaryButton("取消");
        close.addActionListener(e -> d.dispose());
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.setOpaque(false);
        right.add(close);
        footer.add(right, BorderLayout.EAST);
        rootP.add(footer, BorderLayout.SOUTH);

        d.setContentPane(rootP);
        d.pack();
        d.setMinimumSize(new Dimension(580, d.getHeight()));
        d.setLocationRelativeTo(frame);
        d.setVisible(true);
    }

    private void autoFillGroupClipboard(JTextField onion, JTextField i2p, JTextField fpr, JLabel hint) {
        Invites.Invite inv = Invites.parse(readClipboard());
        boolean any = false;
        if (!inv.onion.isEmpty()) { onion.setText(inv.onion); any = true; }
        if (!inv.i2p.isEmpty()) { i2p.setText(inv.i2p); any = true; }
        if (!inv.fpr.isEmpty()) { fpr.setText(inv.fpr); any = true; }
        if (any) {
            hint.setText("已从剪贴板识别群组邀请，请检查后加入");
            hint.setForeground(Theme.accent);
        }
    }

    private String currentNickname() {
        String n = core.getMyNickname();
        return n == null || n.isEmpty() ? "群主" : n;
    }

    private String currentGroupNameOrDefault() {
        String g = core.getMyGroupName();
        return g == null || g.isEmpty() ? currentNickname() : g;
    }

    private void showMembersDialog() {
        if (core.getGroupRole() == null || core.getGroupRole().isEmpty()) return;
        if (membersDialog != null) { try { membersDialog.dispose(); } catch (Exception ignored) {} }
        final JDialog d = new JDialog(frame, "群成员", false);
        membersDialog = d;
        d.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        JPanel rootP = dialogRoot();
        String title = core.getGroupTitle();
        JLabel heading = new JLabel(title);
        heading.setFont(Theme.title);
        heading.setForeground(Theme.text);
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        head.add(heading, BorderLayout.NORTH);
        JLabel sub = new JLabel("成员列表 · " + core.getGroupMembers().size() + " 人 · 点击“发私聊”通过各自 9001 收件箱直接加密对话");
        sub.setFont(Theme.small);
        sub.setForeground(Theme.subtext);
        sub.setBorder(BorderFactory.createEmptyBorder(4, 0, 0, 0));
        head.add(sub, BorderLayout.SOUTH);
        rootP.add(head, BorderLayout.NORTH);

        JPanel list = vertical();
        list.setBorder(BorderFactory.createEmptyBorder(12, 0, 6, 0));
        String role = core.getGroupRole();
        boolean host = BurrowCore.ROLE_HOST.equals(role);
        if (host) {
            Ui.RoundedPanel invite = new Ui.RoundedPanel(Theme.content, Theme.border, 12);
            invite.setLayout(new BoxLayout(invite, BoxLayout.Y_AXIS));
            invite.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
            invite.setAlignmentX(Component.LEFT_ALIGNMENT);
            JLabel il = new JLabel("群组邀请");
            il.setFont(Theme.small.deriveFont(Font.BOLD));
            il.setForeground(Theme.text);
            il.setAlignmentX(Component.LEFT_ALIGNMENT);
            JLabel inv = new JLabel("<html><body style='width:400px'>onion=" + esc(core.getSelfOnion())
                    + (core.getSelfI2p().isEmpty() ? ""
                    : "<br>i2p=" + esc(I2pSam.b32(core.getSelfI2p())))
                    + "<br>fpr=" + esc(core.getMyFpr()) + "</body></html>");
            inv.setFont(Theme.mono);
            inv.setForeground(Theme.subtext);
            inv.setAlignmentX(Component.LEFT_ALIGNMENT);
            JButton copyInv = secondaryButton("复制群组邀请");
            copyInv.setAlignmentX(Component.LEFT_ALIGNMENT);
            copyInv.addActionListener(e -> { copyToClipboard(core.getGroupInviteText()); toast("群组邀请已复制"); });
            invite.add(il); invite.add(Box.createVerticalStrut(4)); invite.add(inv);
            invite.add(Box.createVerticalStrut(8)); invite.add(copyInv);
            invite.setMaximumSize(new Dimension(Integer.MAX_VALUE, 150));
            list.add(invite);
            list.add(Box.createVerticalStrut(10));
        }
        String myFpr = core.getMyFpr();
        for (GroupMember m : core.getGroupMembers()) {
            JPanel row = new JPanel(new BorderLayout(10, 0));
            row.setOpaque(false);
            row.setBorder(BorderFactory.createEmptyBorder(8, 4, 8, 4));
            row.add(new JLabel(Theme.avatar(m.name, m.id, 38)), BorderLayout.WEST);
            JPanel texts = new JPanel();
            texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
            texts.setOpaque(false);
            boolean self = m.id.equals(myFpr);
            boolean isHost = m.id.equals(core.getGroupHostFpr());
            String suffix = self ? "（我）" : (isHost ? "（群主）" : "");
            JLabel nm = new JLabel(m.name + suffix);
            nm.setFont(Theme.bold);
            nm.setForeground(Theme.text);
            JLabel meta = new JLabel(m.id + (m.onion == null || m.onion.isEmpty() ? " · 未公开私聊地址" : ""));
            meta.setFont(Theme.tiny);
            meta.setForeground(Theme.subtext);
            meta.setToolTipText(m.onion);
            texts.add(nm);
            texts.add(Box.createVerticalStrut(2));
            texts.add(meta);
            row.add(texts, BorderLayout.CENTER);
            JButton dm = secondaryButton("发私聊");
            dm.setFont(Theme.small);
            boolean hasDm = (m.onion != null && !m.onion.isEmpty())
                    || (m.i2p != null && !m.i2p.isEmpty());
            dm.setEnabled(!self && hasDm);
            if (self) dm.setToolTipText("这是你自己");
            if (!self && !hasDm) dm.setToolTipText("对方没有公开私聊地址");
            dm.addActionListener(e -> {
                String err = core.ensureContact(m.id);
                if (err != null) { toast(err); return; }
                d.dispose();
                selectConversation("dm:" + m.id);
            });
            row.add(dm, BorderLayout.EAST);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 62));
            row.setAlignmentX(Component.LEFT_ALIGNMENT);
            list.add(row);
            if (!self && !(host && isHost)) {
                // no-op; kept for readability of the member list layout
            }
        }
        JScrollPane scroll = new JScrollPane(list);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getViewport().setBackground(Theme.panel);
        scroll.getVerticalScrollBar().setUnitIncrement(14);
        scroll.setPreferredSize(new Dimension(520, Math.min(430, Math.max(180, core.getGroupMembers().size() * 64 + (host ? 180 : 30)))));
        rootP.add(scroll, BorderLayout.CENTER);

        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        footer.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
        JButton leave = sidebarButton("退出群组");
        leave.setForeground(Theme.danger);
        leave.addActionListener(e -> {
            int r = JOptionPane.showConfirmDialog(d, "退出当前群组？\n群聊记录会从本机移除，私聊和联系人保留。",
                    "退出群组", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
            if (r == JOptionPane.OK_OPTION) {
                core.leaveGroup();
                d.dispose();
                selectConversation("");
                toast("已退出群组");
            }
        });
        footer.add(leave, BorderLayout.WEST);
        JButton close = secondaryButton("关闭");
        close.addActionListener(e -> d.dispose());
        footer.add(close, BorderLayout.EAST);
        rootP.add(footer, BorderLayout.SOUTH);

        d.setContentPane(rootP);
        d.pack();
        d.setLocationRelativeTo(frame);
        d.setVisible(true);
    }

    // ------------------------------------------------------------------ settings

    private void showSettingsDialog() {
        if (settingsDialog != null) { try { settingsDialog.dispose(); } catch (Exception ignored) {} }
        final boolean[] themeChanged = {false};
        final Settings s = core.getSettings();
        JDialog d = new JDialog(frame, "设置", true);
        settingsDialog = d;
        JPanel rootP = dialogRoot();
        rootP.add(dialogTitle("设置", "所有设置保存在本机数据目录，随 burrowin 配置一起持久化。"), BorderLayout.NORTH);

        JTabbedPane tabs = new JTabbedPane();
        tabs.setFont(Theme.medium);
        tabs.setBorder(BorderFactory.createEmptyBorder(10, 0, 0, 0));

        // ---- General
        JPanel general = vertical();
        general.setBorder(BorderFactory.createEmptyBorder(16, 4, 4, 4));
        JTextField nickname = field("你的昵称");
        nickname.setText(s.nickname);
        JComboBox<String> themeBox = new JComboBox<>(new String[]{"浅色", "深色"});
        themeBox.setSelectedIndex("dark".equals(s.theme) ? 1 : 0);
        themeBox.setFont(Theme.base);
        themeBox.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        themeBox.setAlignmentX(Component.LEFT_ALIGNMENT);
        JCheckBox tray = new JCheckBox("关闭窗口时最小化到系统托盘，节点保持在线");
        tray.setOpaque(false);
        tray.setFont(Theme.base);
        tray.setForeground(Theme.text);
        tray.setSelected(s.closeToTray);
        tray.setEnabled(trayIcon != null);
        tray.setAlignmentX(Component.LEFT_ALIGNMENT);
        if (trayIcon == null) {
            JLabel noTray = new JLabel("当前桌面环境不支持系统托盘；关闭窗口会退出 burrowin。");
            noTray.setFont(Theme.tiny);
            noTray.setForeground(Theme.warn);
            noTray.setAlignmentX(Component.LEFT_ALIGNMENT);
            general.add(noTray);
            general.add(Box.createVerticalStrut(6));
        }
        JLabel nickNote = new JLabel("私聊消息里显示的昵称；群昵称在加入/创建群组时单独设置。");
        nickNote.setFont(Theme.tiny);
        nickNote.setForeground(Theme.subtext);
        nickNote.setAlignmentX(Component.LEFT_ALIGNMENT);
        general.add(block("我的昵称", nickname));
        general.add(Box.createVerticalStrut(4));
        general.add(nickNote);
        general.add(Box.createVerticalStrut(14));
        general.add(block("外观主题", themeBox));
        general.add(Box.createVerticalStrut(14));
        general.add(tray);
        tabs.addTab("通用", general);

        // ---- Tor
        JPanel torPanel = vertical();
        torPanel.setBorder(BorderFactory.createEmptyBorder(16, 4, 4, 4));
        JLabel torStatus = new JLabel("<html><body style='width:480px'>" + esc(core.getNodeStatus()) + "</body></html>");
        torStatus.setFont(Theme.small);
        torStatus.setForeground(Theme.subtext);
        torStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextField torExe = field("tor 或 tor.exe 的完整路径（留空则使用 PATH）");
        torExe.setText(s.torExecutable);
        JButton browse = secondaryButton("浏览…");
        browse.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setDialogTitle("选择 Tor 可执行文件");
            File cur = torExe.getText() == null || torExe.getText().trim().isEmpty()
                    ? null : new File(torExe.getText().trim());
            if (cur != null) fc.setSelectedFile(cur);
            if (fc.showOpenDialog(d) == JFileChooser.APPROVE_OPTION) {
                torExe.setText(fc.getSelectedFile().getAbsolutePath());
            }
        });
        JPanel torRow = new JPanel(new BorderLayout(8, 0));
        torRow.setOpaque(false);
        torRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        torRow.add(torExe, BorderLayout.CENTER);
        torRow.add(browse, BorderLayout.EAST);
        torRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        JLabel torHelp = new JLabel("<html><body style='width:470px'>"
                + "Windows 10/11：选择 Tor Browser 或 Tor Expert Bundle 里的 <b>tor.exe</b>。"
                + "Linux：系统装了 tor 可留空。<br>"
                + "若网络封锁 Tor 直连，可在下方附加 torrc 配置桥接（例如 obfs4 / Snowflake）。"
                + "保存修改后 Tor 会自动重启。</body></html>");
        torHelp.setFont(Theme.small);
        torHelp.setForeground(Theme.subtext);
        torHelp.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextArea extra = new JTextArea(s.extraTorrc == null ? "" : s.extraTorrc);
        extra.setFont(Theme.base);
        extra.setLineWrap(true);
        extra.setWrapStyleWord(true);
        extra.setRows(4);
        extra.setBackground(Theme.inputBg);
        extra.setForeground(Theme.text);
        extra.setCaretColor(Theme.text);
        extra.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        extra.setToolTipText("例如：UseBridges 1 / Bridge ... / ClientTransportPlugin ...");
        JScrollPane extraScroll = new JScrollPane(extra);
        extraScroll.setBorder(BorderFactory.createLineBorder(Theme.border));
        extraScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        extraScroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, 110));
        JLabel extraCap = new JLabel("高级：附加 torrc 行（可选）");
        extraCap.setFont(Theme.small.deriveFont(Font.BOLD));
        extraCap.setForeground(Theme.text);
        extraCap.setAlignmentX(Component.LEFT_ALIGNMENT);
        torPanel.add(torStatus);
        torPanel.add(Box.createVerticalStrut(14));
        torPanel.add(block("Tor 可执行文件", torRow));
        torPanel.add(Box.createVerticalStrut(10));
        torPanel.add(torHelp);
        torPanel.add(Box.createVerticalStrut(14));
        torPanel.add(extraCap);
        torPanel.add(Box.createVerticalStrut(5));
        torPanel.add(extraScroll);
        tabs.addTab("网络与 Tor", torPanel);

        // ---- I2P
        JPanel i2pPanel = vertical();
        i2pPanel.setBorder(BorderFactory.createEmptyBorder(16, 4, 4, 4));
        JCheckBox i2pEnabled = new JCheckBox("启用 I2P 自动双通道");
        i2pEnabled.setOpaque(false);
        i2pEnabled.setFont(Theme.base);
        i2pEnabled.setForeground(Theme.text);
        i2pEnabled.setSelected(s.i2pEnabled);
        i2pEnabled.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel i2pStatus = new JLabel("<html><body style='width:480px'>"
                + esc(core.getI2pStatus().isEmpty() ? "等待 I2P 启动" : core.getI2pStatus())
                + "</body></html>");
        i2pStatus.setFont(Theme.small);
        i2pStatus.setForeground(Theme.subtext);
        i2pStatus.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextField i2pExe = field("i2pd 或 i2pd.exe 的完整路径（留空使用内置/外部 SAM）");
        i2pExe.setText(s.i2pExecutable);
        JButton i2pBrowse = secondaryButton("浏览…");
        i2pBrowse.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setDialogTitle("选择 i2pd 可执行文件");
            if (fc.showOpenDialog(d) == JFileChooser.APPROVE_OPTION) {
                i2pExe.setText(fc.getSelectedFile().getAbsolutePath());
            }
        });
        JPanel i2pRow = new JPanel(new BorderLayout(8, 0));
        i2pRow.setOpaque(false);
        i2pRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        i2pRow.add(i2pExe, BorderLayout.CENTER);
        i2pRow.add(i2pBrowse, BorderLayout.EAST);
        i2pRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        JTextField samHost = field("127.0.0.1");
        samHost.setText(s.i2pSamHost);
        JTextField samPort = field("17656");
        samPort.setText(String.valueOf(s.i2pSamPort));
        JButton i2pRestart = secondaryButton("重启 I2P 路由");
        i2pRestart.setAlignmentX(Component.LEFT_ALIGNMENT);
        i2pRestart.addActionListener(e -> {
            core.restartI2p();
            toast("正在重启 I2P 路由…");
            i2pStatus.setText("正在重启 I2P 路由…");
        });
        i2pPanel.add(i2pStatus);
        i2pPanel.add(Box.createVerticalStrut(12));
        i2pPanel.add(i2pEnabled);
        i2pPanel.add(Box.createVerticalStrut(12));
        i2pPanel.add(block("I2P 可执行文件", i2pRow));
        i2pPanel.add(Box.createVerticalStrut(10));
        i2pPanel.add(block("SAM 地址", samHost));
        i2pPanel.add(Box.createVerticalStrut(10));
        i2pPanel.add(block("SAM 端口", samPort));
        i2pPanel.add(Box.createVerticalStrut(10));
        JLabel i2pHelp = new JLabel("<html><body style='width:480px'>"
                + "Windows 包内自带 i2pd；Linux 可安装 i2pd 或使用已有 SAM。"
                + "I2P 不可用时自动继续走 Tor，不影响私聊和群聊。</body></html>");
        i2pHelp.setFont(Theme.small);
        i2pHelp.setForeground(Theme.subtext);
        i2pHelp.setAlignmentX(Component.LEFT_ALIGNMENT);
        i2pPanel.add(i2pHelp);
        i2pPanel.add(Box.createVerticalStrut(12));
        i2pPanel.add(i2pRestart);
        tabs.addTab("I2P", i2pPanel);

        // ---- About
        JPanel about = vertical();
        about.setBorder(BorderFactory.createEmptyBorder(18, 4, 4, 4));
        JPanel brandRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        brandRow.setOpaque(false);
        brandRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        brandRow.add(new JLabel(Theme.appIcon(56)));
        JPanel btext = new JPanel();
        btext.setLayout(new BoxLayout(btext, BoxLayout.Y_AXIS));
        btext.setOpaque(false);
        JLabel bname = new JLabel("burrowin");
        bname.setFont(Theme.brand);
        bname.setForeground(Theme.text);
        JLabel bver = new JLabel("桌面版 " + BurrowCore.VERSION + " · Windows 10/11 x64 / Linux");
        bver.setFont(Theme.small);
        bver.setForeground(Theme.subtext);
        btext.add(bname); btext.add(bver);
        brandRow.add(btext);
        about.add(brandRow);
        about.add(Box.createVerticalStrut(14));
        JLabel aboutText = new JLabel("<html><body style='width:480px'>"
                + "burrowin 是 Burrow 加密聊天软件的独立桌面客户端，与 Android 11.2.0 用户互通。<br><br>"
                + "• X3DH 握手 + Double Ratchet 前向保密<br>"
                + "• Ed25519 身份指纹钉死与预密钥包验签<br>"
                + "• Tor v3 + I2P 自动双通道；Tor 9001/9000 与 I2P SAM 收件箱<br>"
                + "• 私聊长连接复用、并行 outbox、图片消息和发送状态<br>"
                + "• 无账号、无手机号；身份和聊天记录只保存在本机<br><br>"
                + "协议为原型实现，尚未经过独立安全审计，请勿用于高风险场景。"
                + "</body></html>");
        aboutText.setFont(Theme.base);
        aboutText.setForeground(Theme.text);
        aboutText.setAlignmentX(Component.LEFT_ALIGNMENT);
        about.add(aboutText);
        about.add(Box.createVerticalStrut(14));
        JLabel updCap = new JLabel("更新地址");
        updCap.setFont(Theme.small.deriveFont(Font.BOLD));
        updCap.setForeground(Theme.text);
        updCap.setAlignmentX(Component.LEFT_ALIGNMENT);
        about.add(updCap);
        about.add(Box.createVerticalStrut(4));
        JLabel updUrl = new JLabel(s.updateUrl);
        updUrl.setFont(Theme.mono);
        updUrl.setForeground(Theme.subtext);
        updUrl.setAlignmentX(Component.LEFT_ALIGNMENT);
        about.add(updUrl);
        about.add(Box.createVerticalStrut(6));
        JButton checkUpdate = secondaryButton("检查更新");
        checkUpdate.setAlignmentX(Component.LEFT_ALIGNMENT);
        checkUpdate.addActionListener(e -> checkForUpdates(false));
        about.add(checkUpdate);
        about.add(Box.createVerticalStrut(14));
        JLabel dataCap = new JLabel("本机数据目录");
        dataCap.setFont(Theme.small.deriveFont(Font.BOLD));
        dataCap.setForeground(Theme.text);
        dataCap.setAlignmentX(Component.LEFT_ALIGNMENT);
        about.add(dataCap);
        about.add(Box.createVerticalStrut(4));
        JTextField dataPath = field("");
        dataPath.setText(core.getDataDir().getAbsolutePath());
        dataPath.setEditable(false);
        dataPath.setFont(Theme.base);
        dataPath.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));
        about.add(dataPath);
        tabs.addTab("关于", about);
        rootP.add(tabs, BorderLayout.CENTER);

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        footer.setOpaque(false);
        footer.setBorder(BorderFactory.createEmptyBorder(10, 0, 0, 0));
        JButton cancel = secondaryButton("取消");
        cancel.addActionListener(e -> d.dispose());
        JButton save = primaryButton("保存并应用");
        save.addActionListener(e -> {
            boolean oldDark = "dark".equals(s.theme);
            boolean newDark = themeBox.getSelectedIndex() == 1;
            boolean torChanged = !safe(torExe.getText()).trim().equals(safe(s.torExecutable).trim())
                    || !safe(extra.getText()).equals(safe(s.extraTorrc));
            boolean i2pChanged = i2pEnabled.isSelected() != s.i2pEnabled
                    || !safe(i2pExe.getText()).trim().equals(safe(s.i2pExecutable).trim())
                    || !safe(samHost.getText()).trim().equals(safe(s.i2pSamHost).trim())
                    || !safe(samPort.getText()).trim().equals(String.valueOf(s.i2pSamPort));
            Settings ns = core.getSettings();
            ns.nickname = nickname.getText();
            ns.theme = newDark ? "dark" : "light";
            ns.closeToTray = tray.isSelected();
            ns.torExecutable = safe(torExe.getText()).trim();
            ns.extraTorrc = safe(extra.getText());
            ns.i2pEnabled = i2pEnabled.isSelected();
            ns.i2pExecutable = safe(i2pExe.getText()).trim();
            ns.i2pSamHost = safe(samHost.getText()).trim();
            try { ns.i2pSamPort = Integer.parseInt(safe(samPort.getText()).trim()); }
            catch (Exception ignored) { ns.i2pSamPort = 17656; }
            String err = core.updateSettings(ns);
            if (err != null) {
                JOptionPane.showMessageDialog(d, err, "设置", JOptionPane.WARNING_MESSAGE);
                return;
            }
            boolean finalThemeChanged = oldDark != newDark;
            d.dispose();
            settingsDialog = null;
            if (torChanged) {
                core.restartTor();
                toast("正在应用 Tor 设置并重启节点…");
            }
            if (i2pChanged) {
                core.restartI2p();
                toast("正在应用 I2P 设置并重启路由…");
            }
            if (finalThemeChanged) {
                SwingUtilities.invokeLater(() -> applyTheme(newDark));
            } else {
                scheduleRefresh();
                toast("设置已保存");
            }
        });
        footer.add(cancel);
        footer.add(save);
        rootP.add(footer, BorderLayout.SOUTH);

        d.setContentPane(rootP);
        d.getRootPane().setDefaultButton(save);
        d.pack();
        d.setMinimumSize(new Dimension(620, Math.max(470, d.getHeight())));
        d.setLocationRelativeTo(frame);
        d.setVisible(true);
    }

    private String safe(String s) { return s == null ? "" : s; }

    private void openUrl(String url) {
        try {
            if (url == null || url.trim().isEmpty()) throw new Exception("更新地址为空");
            Desktop.getDesktop().browse(new URI(url.trim()));
        } catch (Exception e) {
            copyToClipboard(url == null ? "" : url);
            toast("无法打开浏览器，更新地址已复制到剪贴板");
        }
    }

    // ------------------------------------------------------------------ small UI helpers

    private JPanel dialogRoot() {
        JPanel p = new JPanel(new BorderLayout(0, 0));
        p.setBackground(Theme.panel);
        p.setBorder(BorderFactory.createEmptyBorder(20, 22, 16, 22));
        return p;
    }

    private JPanel dialogTitle(String title, String subtitle) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        JLabel t = new JLabel(title);
        t.setFont(Theme.title.deriveFont(Font.BOLD, 19f));
        t.setForeground(Theme.text);
        t.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel s = new JLabel("<html><body style='width:490px'>" + esc(subtitle) + "</body></html>");
        s.setFont(Theme.small);
        s.setForeground(Theme.subtext);
        s.setAlignmentX(Component.LEFT_ALIGNMENT);
        s.setBorder(BorderFactory.createEmptyBorder(5, 0, 0, 0));
        p.add(t);
        p.add(s);
        return p;
    }

    private JPanel vertical() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        return p;
    }

    private JPanel block(String caption, JComponent component) {
        JPanel p = vertical();
        JLabel l = new JLabel(caption);
        l.setFont(Theme.small.deriveFont(Font.BOLD));
        l.setForeground(Theme.subtext);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        l.setBorder(BorderFactory.createEmptyBorder(0, 0, 4, 0));
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.add(l);
        p.add(component);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, component.getPreferredSize().height + 28));
        return p;
    }

    private JTextField field(String placeholder) {
        JTextField f = new JTextField();
        f.setFont(Theme.base);
        f.setForeground(Theme.text);
        f.setBackground(Theme.inputBg);
        f.setCaretColor(Theme.text);
        f.setPreferredSize(new Dimension(460, 36));
        f.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        f.setBorder(BorderFactory.createEmptyBorder(7, 11, 7, 11));
        if (placeholder != null && !placeholder.isEmpty()) {
            f.putClientProperty("JTextField.placeholderText", placeholder);
        }
        return f;
    }

    private JLabel errorLabel() {
        JLabel l = new JLabel(" ");
        l.setFont(Theme.small);
        l.setForeground(Theme.danger);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private JButton primaryButton(String text) {
        JButton b = new JButton(text);
        b.setFont(Theme.medium);
        b.setForeground(Color.WHITE);
        b.setBackground(Theme.accent);
        b.setFocusPainted(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setBorder(BorderFactory.createEmptyBorder(9, 18, 9, 18));
        b.putClientProperty("JButton.buttonType", "default");
        b.putClientProperty("JComponent.roundRect", true);
        return b;
    }

    private JButton secondaryButton(String text) {
        JButton b = new JButton(text);
        b.setFont(Theme.medium);
        b.setForeground(Theme.text);
        b.setBackground(Theme.panel);
        b.setFocusPainted(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setBorder(BorderFactory.createEmptyBorder(8, 16, 8, 16));
        b.putClientProperty("JButton.buttonType", "roundRect");
        return b;
    }

    private JButton smallButton(String text) {
        JButton b = secondaryButton(text);
        b.setFont(Theme.small);
        b.setBorder(BorderFactory.createEmptyBorder(5, 11, 5, 11));
        return b;
    }

    private JLabel plainError(String text) {
        JLabel l = new JLabel(text);
        l.setFont(Theme.small);
        l.setForeground(Theme.danger);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private String readClipboard() {
        try {
            Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
            if (cb.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.stringFlavor)) {
                Object o = cb.getData(java.awt.datatransfer.DataFlavor.stringFlavor);
                return o == null ? "" : o.toString();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private void copyToClipboard(String text) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text == null ? "" : text), null);
        } catch (Throwable ignored) {}
    }

    /** Small overlay toast near the bottom of the window. */
    private void toast(String text) {
        if (frame == null || !frame.isVisible()) return;
        JLabel toast = new JLabel("  " + text + "  ", SwingConstants.CENTER);
        toast.setOpaque(true);
        toast.setBackground(Theme.accent);
        toast.setForeground(Color.WHITE);
        toast.setFont(Theme.medium);
        toast.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        Dimension pref = toast.getPreferredSize();
        int x = Math.max(10, (frame.getWidth() - pref.width) / 2);
        int y = Math.max(10, frame.getHeight() - 108);
        toast.setBounds(x, y, Math.min(pref.width, frame.getWidth() - 20), pref.height);
        frame.getLayeredPane().add(toast, javax.swing.JLayeredPane.POPUP_LAYER);
        frame.getLayeredPane().repaint();
        Timer timer = new Timer(1900, e -> {
            frame.getLayeredPane().remove(toast);
            frame.getLayeredPane().repaint();
        });
        timer.setRepeats(false);
        timer.start();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String hex(Color c) {
        return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }
}
