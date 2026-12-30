package org.securechat.mobile;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.ApplicationExitInfo;
import android.app.Dialog;
import android.app.NotificationManager;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.media.ExifInterface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Base64;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * V10 单 Activity IM 界面：底部三 tab（消息/联系人/个人），会话全屏页。
 */
public class MainActivity extends Activity implements GroupController.Listener {
    static final int REQ_PICK_AVATAR = 3002;
    static final int REQ_NOTIF = 3001;
    static final int REQ_SCAN_QR = 3003;
    static final int REQ_PICK_CHAT_IMAGE = 3004;
    static final String EXTRA_OPEN_CHAT = "open_chat";

    private GroupController controller;
    private Theme.Palette p;
    private boolean dark;

    private boolean inChat = false;
    private String chatPeer = "";   // 群聊为空，私聊为对方指纹
    private String tab = "messages";
    private boolean settingsOpen = false;
    private String currentScreenKey = "";
    private int pendingRestoreScrollY = -1;
    private String pendingRestoreKey = "";

    private FrameLayout content;
    private LinearLayout bottomNav;
    private String pendingOpenChat = null;
    private String pendingChatImagePeer = null;

    // 会话页控件（进入会话时创建，刷新消息时不重建）
    private LinearLayout chatMessagesBox;
    private ScrollView chatScroll;
    private boolean chatScrollInitialized = false;
    private EditText chatInput;
    private TextView chatTitleView;
    private AvatarView chatHeaderAvatar;
    private Bitmap selfAvatarCache;
    private String selfAvatarCacheKey = "";
    private final LruCache<String, Bitmap> receivedAvatarCache = new LruCache<>(64);
    private final LruCache<String, Bitmap> chatImageCache =
            new LruCache<String, Bitmap>(12 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value == null ? 0 : value.getByteCount();
                }
            };
    private Updater.PromptListener updatePromptListener;
    private Updater.Info pendingInstallInfo;
    private Updater.Info pendingUpdatePrompt;
    private boolean updateDialogShowing;
    private Updater.Info forceUpdateInfo;
    private boolean updateCheckedWithTor;
    private Dialog forceUpdateDialog;
    private boolean forceUpdateChecking;
    private boolean pendingInstallForced;
    private boolean uiRefreshPending;
    private String lastScreenSignature = "";
    private final Handler uiRefreshHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Diag.log(this, "MainActivity.onCreate start");
        dark = Prefs.isDark(this);
        p = Theme.palette(this);
        controller = GroupController.getInstance(this, this);
        controller.setMyAvatarSpec(buildMyAvatarSpec());
        org.securechat.mobile.core.importing.LegacyImportRunner.runOnceAsync(
                this, controller.getMyFingerprint(), Prefs.nickname(this));
        Notifier.ensureChannel(this);
        Diag.log(this, "ensureChannel ok");
        applySystemBars();
        Diag.log(this, "bars ok");
        buildRoot();
        Diag.log(this, "buildRoot ok");
        showCurrentScreen();
        Diag.log(this, "showCurrentScreen ok");
        if (savedInstanceState == null) {
            showSplashAnimation();
            scheduleFirstRunGuide();
        }
        showDiagnostics();
        Diag.log(this, "showDiagnostics ok");
        if (!controller.isSessionAlive()) {
            controller.resumeIfSaved();
        }
        Diag.log(this, "resumeIfSaved ok");
        handleOpenChatIntent(getIntent());
        boolean notifRequested = maybeRequestNotificationPermission();
        if (!notifRequested) maybeShowBackgroundGuide();
        updatePromptListener = info -> runOnUiThread(() -> onUpdateAvailable(info));
        Updater.setPromptListener(updatePromptListener);
        Updater.startPeriodic(getApplicationContext());
        checkForcedUpdateOnStartup();
        controller.publishMyProfile();
        Diag.log(this, "onCreate end");
        if (savedInstanceState != null) {
            settingsOpen = savedInstanceState.getBoolean("settingsOpen", false);
            String t = savedInstanceState.getString("tab", "messages");
            if (t != null) tab = t;
            showCurrentScreen();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("settingsOpen", settingsOpen);
        outState.putString("tab", tab);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleOpenChatIntent(intent);
    }

    @Override
    public void onChanged() {
        if (isFinishing() || isDestroyed()) return;
        if (uiRefreshPending) return;
        uiRefreshPending = true;
        uiRefreshHandler.postDelayed(() -> {
            uiRefreshPending = false;
            if (isFinishing() || isDestroyed()) return;
            doUiChanged();
        }, 120L);
    }

    private void doUiChanged() {
        attemptPendingOpen();
        if (inChat) {
            lastScreenSignature = "";
            renderChat();
            return;
        }
        String key = targetScreenKey();
        String sig = screenSignature();
        if (!(key.equals(currentScreenKey) && sig.equals(lastScreenSignature))) {
            lastScreenSignature = sig;
            showCurrentScreen();
        }
        maybeShowForceUpdateDialog();
        if (!updateCheckedWithTor && controller != null && controller.isTorChannelReady()) {
            updateCheckedWithTor = true;
            checkForcedUpdateOnStartup();
        }
    }

    private String targetScreenKey() {
        if (inChat) return "chat";
        return settingsOpen ? "settings"
                : ("contacts".equals(tab) ? "contacts"
                : ("profile".equals(tab) ? "profile" : "messages"));
    }

    /** 当前非聊天页面的可见状态摘要；状态没变时不重建整页 ScrollView。 */
    private String screenSignature() {
        StringBuilder sb = new StringBuilder(256);
        sb.append(targetScreenKey()).append('|');
        sb.append(controller.getStatus()).append('|').append(controller.getMode()).append('|');
        sb.append(controller.getError()).append('|');
        sb.append(controller.getMyName()).append('|').append(controller.getMyId()).append('|');
        sb.append(controller.getMyOnion()).append('|').append(controller.getMyI2pB32()).append('|');
        sb.append(controller.getI2pStatus()).append('|');
        sb.append(controller.getTorChannelStatus()).append('|').append(controller.isTorChannelReady()).append('|');
        sb.append(controller.getI2pChannelStatus()).append('|').append(controller.isI2pChannelReady()).append('|');
        sb.append(controller.getInviteOnion()).append('|').append(controller.getInviteFpr()).append('|');
        sb.append(controller.getGroupInviteI2p()).append('|');
        sb.append(controller.getTotalUnread()).append('|');
        sb.append(controller.getMyAvatarSpec()).append('|');
        sb.append(Prefs.i2pEnabled(this)).append('|').append(Prefs.useBridge(this)).append('|');
        sb.append(Prefs.nickname(this)).append('|');
        sb.append(sessionRegistrySummary()).append('|').append(sessionLibrarySummary()).append('|');
        for (GroupController.Conversation c : controller.getConversations()) {
            sb.append(c.key).append(',').append(c.name).append(',').append(c.lastText)
                    .append(',').append(c.lastTime).append(',').append(c.unread)
                    .append(',').append(c.lastFrom).append(';');
        }
        for (GroupController.MemberInfo m : controller.getPeopleList()) {
            sb.append(m.id).append(',').append(m.name).append(',').append(m.onion)
                    .append(',').append(m.avatar).append(';');
        }
        return sb.toString();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (controller != null) {
            controller.setUiState(true, inChat ? currentChatKey() : null);
        }
        processPendingInstall();
        Updater.Info pending = Updater.takePendingUpdate(this);
        if (pending != null) pendingUpdatePrompt = pending;
        maybeShowPendingUpdatePrompt();
        maybeShowForceUpdateDialog();
        if (settingsOpen && !inChat && content != null) showCurrentScreen();
    }

    @Override
    protected void onPause() {
        if (controller != null) controller.setUiState(false, null);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                toast("通知已开启");
            } else {
                toast("通知未开启，可在「设置 → 通知权限」里开启");
            }
            if (settingsOpen && !inChat) showCurrentScreen();
            maybeShowBackgroundGuide();
        }
    }

    @Override
    protected void onDestroy() {
        // 只解除界面的回调，不停止 Tor/节点：从最近任务划掉后进程仍由 Tor 前台服务保持，
        // 再次打开时直接复用当前节点，不用重新引导 Tor。需要停止节点时用设置里的「重置会话」。
        if (controller != null) controller.setListener(null);
        Updater.clearPromptListener(updatePromptListener);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (inChat) {
            closeChat();
            return;
        }
        if (settingsOpen) {
            settingsOpen = false;
            showCurrentScreen();
            return;
        }
        if (!"messages".equals(tab)) {
            tab = "messages";
            showCurrentScreen();
            return;
        }
        // 主界面按返回时退到后台，而不是销毁 Activity：
        // Tor 引导结果、群聊/私聊连接和节点线程都保留，下次点图标直接恢复，无需重新启动 Tor。
        // 需要真正停止节点时用设置里的「重置会话」。
        moveTaskToBack(true);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_AVATAR) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                importAvatar(data.getData());
            }
        } else if (requestCode == REQ_SCAN_QR) {
            if (resultCode == RESULT_OK && data != null) {
                handleQrText(data.getStringExtra(ScanActivity.EXTRA_QR));
            }
        } else if (requestCode == REQ_PICK_CHAT_IMAGE) {
            if (resultCode != RESULT_OK) {
                pendingChatImagePeer = null;
                return;
            }
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                String target = pendingChatImagePeer;
                pendingChatImagePeer = null;
                if (target == null) return;
                if (!inChat || chatPeer == null || !chatPeer.equals(target)) {
                    toast("聊天已切换，已取消发送");
                    return;
                }
                importChatImage(data.getData(), target);
            } else if (resultCode == RESULT_OK && data != null
                    && data.getClipData() != null && data.getClipData().getItemCount() > 0
                    && pendingChatImagePeer != null) {
                // 部分系统照片选择器把单张图片放在 ClipData 中。
                String target = pendingChatImagePeer;
                pendingChatImagePeer = null;
                if (!inChat || chatPeer == null || !chatPeer.equals(target)) {
                    toast("聊天已切换，已取消发送");
                    return;
                }
                importChatImage(data.getClipData().getItemAt(0).getUri(), target);
            }
        }
    }

    // ======================= 基础工具 =======================

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private LinearLayout.LayoutParams matchWrap(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(top);
        return lp;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radiusDp));
        return bg;
    }

    private GradientDrawable roundedStroke(int fill, int stroke, int radiusDp) {
        GradientDrawable bg = rounded(fill, radiusDp);
        bg.setStroke(dp(1), stroke);
        return bg;
    }

    private void applySystemBars() {
        getWindow().setStatusBarColor(p.bg);
        getWindow().setNavigationBarColor(p.navBar);
        View decor = getWindow().getDecorView();
        int flags = decor.getSystemUiVisibility();
        if (dark) {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        } else {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        decor.setSystemUiVisibility(flags);
    }

    private void toggleTheme() {
        dark = !dark;
        Prefs.setDark(this, dark);
        p = Theme.palette(this);
        applySystemBars();
        showCurrentScreen();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private TextView barButton(String glyph, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextSize(21);
        tv.setTextColor(p.text);
        tv.setGravity(Gravity.CENTER);
        tv.setClickable(true);
        tv.setFocusable(true);
        TypedValue out = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true);
        if (out.resourceId != 0) tv.setBackgroundResource(out.resourceId);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private LinearLayout topBar(String title) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(p.bg);
        bar.setPadding(dp(16), 0, dp(6), 0);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(23);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(p.text);
        bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return bar;
    }

    private LinearLayout screenTopBar(String title) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(p.bg);
        bar.setPadding(dp(4), 0, dp(8), 0);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        bar.addView(barButton("‹", v -> onBackPressed()),
                new LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(19);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(p.text);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(2);
        bar.addView(t, tlp);
        return bar;
    }

    private TextView filledButton(String label, int bg, int fg) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(fg);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setBackground(rounded(bg, 12));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private TextView outlineButton(String label, int fg, View.OnClickListener l) {
        TextView b = filledButton(label, p.field, fg);
        b.setBackground(roundedStroke(p.field, p.border, 12));
        b.setOnClickListener(l);
        return b;
    }

    private TextView textButton(String label, int fg, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(fg);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(roundedStroke(p.card, p.border, 16));
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        return c;
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(p.accent);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLetterSpacing(0.03f);
        return tv;
    }

    private TextView settingsSectionLabel(String text) {
        TextView tv = sectionLabel(text);
        tv.setPadding(dp(4), dp(16), dp(4), dp(2));
        return tv;
    }

    private TextView hintText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(p.dim);
        tv.setLineSpacing(dp(2), 1f);
        return tv;
    }

    private TextView emptyHint(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(p.dim);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(16), dp(28), dp(16), dp(28));
        return tv;
    }

    private EditText editField(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextColor(p.text);
        e.setHintTextColor(p.dim);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        e.setBackground(roundedStroke(p.field, p.border, 10));
        return e;
    }

    // ======================= 根布局与导航 =======================

    private void buildRoot() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(p.bg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        content = new FrameLayout(this);
        content.setBackgroundColor(p.bg);
        col.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(p.navBar);
        bottomNav.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));
        col.addView(bottomNav);
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    /** 启动时用应用图标做一张全屏过渡图：淡入 + 轻微放大，随后淡出。 */
    private void showSplashAnimation() {
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(p.bg);
        overlay.setClickable(true);

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);

        ImageView logo = new ImageView(this);
        int logoId = getResources().getIdentifier("ic_launcher", "mipmap", getPackageName());
        if (logoId != 0) logo.setImageResource(logoId);
        int logoSize = dp(116);
        center.addView(logo, new LinearLayout.LayoutParams(logoSize, logoSize));

        TextView brand = new TextView(this);
        brand.setText("Burrow");
        brand.setTextSize(30);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setTextColor(p.text);
        brand.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams brandLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brandLp.topMargin = dp(14);
        center.addView(brand, brandLp);

        TextView tagline = new TextView(this);
        tagline.setText("私密聊天 · 群聊 · 自动选择更稳的连接");
        tagline.setTextSize(13);
        tagline.setTextColor(p.dim);
        tagline.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tagLp.topMargin = dp(6);
        center.addView(tagline, tagLp);

        overlay.addView(center, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addContentView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        center.setAlpha(0f);
        logo.setAlpha(0f);
        logo.setScaleX(0.82f);
        logo.setScaleY(0.82f);
        center.animate().alpha(1f).setDuration(450).start();
        logo.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(700).start();
        overlay.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            overlay.animate().alpha(0f).setDuration(300).withEndAction(() -> {
                ViewGroup parent = (ViewGroup) overlay.getParent();
                if (parent != null) parent.removeView(overlay);
            }).start();
        }, 1150L);
    }

    private void scheduleFirstRunGuide() {
        if (Prefs.onboardingSeen(this)) return;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            Prefs.setOnboardingSeen(this);
            if (!"idle".equals(controller.getStatus()) || controller.isSessionAlive()) return;
            showOnboardingDialog();
        }, 1600L);
    }

    /** 第一次使用的极简引导，也作为设置里的“新手指引”重复打开。 */
    private void showOnboardingDialog() {
        Dlg d = createDialog("第一次使用 Burrow",
                "不用注册账号。先选一种方式开始：\n\n"
                        + "私聊：开启私聊节点 → 复制名片或二维码发给朋友 → 对方扫码添加 → 在消息里点联系人聊天。\n\n"
                        + "群聊：创建群聊并当群主，把群邀请码发给成员；或者加入别人的群聊，扫群主的邀请码。\n\n"
                        + "连接会在 Tor 和 I2P 之间自动选择先连通的一条，不需要手动切换。");
        d.box.addView(actionRow("先开私聊（加好友）", "一对一聊天，先复制自己的名片",
                v -> {
                    d.dialog.dismiss();
                    confirmSwitchToSolo();
                }), matchWrap(8));
        d.box.addView(actionRow("创建群聊（我来当群主）", "生成群邀请二维码，邀请成员加入",
                v -> {
                    d.dialog.dismiss();
                    confirmSwitchToGroup(true);
                }), matchWrap(8));
        d.box.addView(actionRow("加入别人的群聊", "扫群主的二维码，或粘贴群邀请",
                v -> {
                    d.dialog.dismiss();
                    confirmSwitchToGroup(false);
                }), matchWrap(8));
        addDialogButtons(d, "知道了", null, null);
    }

    private void rebuildBottomNav() {
        bottomNav.removeAllViews();
        View divider = new View(this);
        divider.setBackgroundColor(p.divider);
        // 顶部 1dp 分隔：用 padding trick 保持 58dp 总高度
        bottomNav.setPadding(0, dp(1), 0, 0);
        bottomNav.setBackgroundColor(p.divider);
        // navItem() 内部已经把自己以权重布局加到 bottomNav，这里不能再 addView 一次
        navItem("messages", "消息", "ic_nav_chat");
        navItem("contacts", "联系人", "ic_nav_contacts");
        navItem("profile", "个人", "ic_nav_profile");
    }

    private View navItem(String id, String label, String glyph) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER);
        item.setBackgroundColor(p.navBar);
        item.setClickable(true);
        item.setFocusable(true);
        boolean active = id.equals(tab) && !settingsOpen;
        int color = active ? p.accent : p.muted;
        FrameLayout iconWrap = new FrameLayout(this);
        ImageView icon = new ImageView(this);
        int resId = getResources().getIdentifier(glyph, "drawable", getPackageName());
        if (resId != 0) {
            icon.setImageResource(resId);
        }
        icon.setColorFilter(color);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(
                dp(24), dp(24), Gravity.CENTER);
        iconWrap.addView(icon, iconLp);
        if ("messages".equals(id)) {
            int total = controller.getTotalUnread();
            if (total > 0) {
                TextView badge = new TextView(this);
                badge.setText(total > 99 ? "99+" : String.valueOf(total));
                badge.setTextSize(9);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                badge.setTextColor(p.badgeText);
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(rounded(p.badge, 8));
                badge.setPadding(dp(4), 0, dp(4), 0);
                badge.setMinimumWidth(dp(16));
                badge.setMinimumHeight(dp(16));
                FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.END);
                iconWrap.addView(badge, blp);
            }
        }
        item.addView(iconWrap, new LinearLayout.LayoutParams(dp(34), dp(26)));
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextSize(10);
        text.setGravity(Gravity.CENTER);
        text.setTextColor(color);
        text.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(1);
        item.addView(text, tlp);
        item.setOnClickListener(v -> {
            if (settingsOpen) settingsOpen = false;
            tab = id;
            inChat = false;
            showCurrentScreen();
        });
        bottomNav.addView(item, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        return item;
    }

    private void showCurrentScreen() {
        if (content == null || bottomNav == null) return;
        if (inChat) {
            currentScreenKey = "chat";
            lastScreenSignature = "";
            pendingRestoreScrollY = -1;
            pendingRestoreKey = "";
            bottomNav.setVisibility(View.GONE);
            content.removeAllViews();
            View v = buildChatScreen();
            content.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            renderChat();
            return;
        }
        bottomNav.setVisibility(View.VISIBLE);
        String targetKey = targetScreenKey();
        int savedScrollY = 0;
        View old = content.getChildAt(0);
        if (targetKey.equals(currentScreenKey) && old instanceof ScrollView) {
            savedScrollY = targetKey.equals(pendingRestoreKey) && pendingRestoreScrollY >= 0
                    ? pendingRestoreScrollY : old.getScrollY();
        } else {
            pendingRestoreScrollY = -1;
            pendingRestoreKey = "";
        }
        currentScreenKey = targetKey;
        content.removeAllViews();
        View v;
        if (settingsOpen) {
            v = buildSettingsScreen();
        } else if ("contacts".equals(tab)) {
            v = buildContactsTab();
        } else if ("profile".equals(tab)) {
            v = buildProfileTab();
        } else {
            v = buildMessagesTab();
        }
        content.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (v instanceof ScrollView && savedScrollY > 0) {
            final ScrollView sv = (ScrollView) v;
            final int y = savedScrollY;
            final String key = targetKey;
            pendingRestoreScrollY = y;
            pendingRestoreKey = key;
            sv.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    sv.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (key.equals(currentScreenKey)) {
                        sv.scrollTo(0, y);
                        if (key.equals(pendingRestoreKey) && pendingRestoreScrollY == y) {
                            pendingRestoreScrollY = -1;
                            pendingRestoreKey = "";
                        }
                    }
                    return true;
                }
            });
        } else if (savedScrollY == 0) {
            pendingRestoreScrollY = -1;
            pendingRestoreKey = "";
        }
        lastScreenSignature = screenSignature();
        rebuildBottomNav();
        if (!settingsOpen && "messages".equals(tab)) maybeShowPendingUpdatePrompt();
    }

    // ======================= 消息 tab =======================

    private ScrollView buildMessagesTab() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(p.bg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = topBar("Burrow");
        bar.addView(barButton("?", v -> showOnboardingDialog()),
                new LinearLayout.LayoutParams(dp(40), dp(40)));
        bar.addView(barButton("☾", v -> toggleTheme()),
                new LinearLayout.LayoutParams(dp(40), dp(40)));
        bar.addView(barButton("＋", v -> showMainActions()),
                new LinearLayout.LayoutParams(dp(40), dp(40)));
        col.addView(bar);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(12), dp(4), dp(12), dp(16));

        String status = controller.getStatus();
        if ("idle".equals(status)) {
            inner.addView(buildSetupCard(), matchWrap(4));
        } else {
            inner.addView(buildStatusCard(), matchWrap(4));
        }
        inner.addView(actionRow("会话中心", sessionRegistrySummary(),
                v -> showSessionRegistry()), matchWrap(10));

        List<GroupController.Conversation> convs = controller.getConversations();
        if (convs.isEmpty()) {
            if (!"idle".equals(status)) inner.addView(emptyHint("暂无会话"));
        } else {
            TextView label = new TextView(this);
            label.setText("当前节点的会话");
            label.setTextSize(13);
            label.setTextColor(p.dim);
            label.setPadding(dp(4), dp(14), dp(4), dp(2));
            inner.addView(label);
            for (GroupController.Conversation c : convs) {
                View row = conversationRow(c);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(8);
                inner.addView(row, lp);
            }
        }
        col.addView(inner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sv.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private LinearLayout buildSetupCard() {
        LinearLayout c = card();
        c.addView(sectionLabel("开始使用 Burrow"));
        TextView sub = hintText("不用注册。想和一个人聊，就开启私聊；想和一群人聊，就创建或加入群聊。");
        c.addView(sub, matchWrap(6));
        TextView create = filledButton("创建群聊（我来当群主）", p.accent, p.onAccent);
        create.setOnClickListener(v -> showCreateGroupDialog());
        c.addView(create, matchWrap(12));
        TextView join = outlineButton("加入别人的群聊", p.text, v -> showJoinDialog());
        c.addView(join, matchWrap(8));
        TextView solo = outlineButton("开启私聊（加好友一对一聊天）", p.text, v -> showSoloDialog());
        c.addView(solo, matchWrap(8));
        TextView guide = outlineButton("查看新手指引", p.accent, v -> showOnboardingDialog());
        c.addView(guide, matchWrap(8));
        String err = controller.getError();
        if (err != null && !err.isEmpty()) {
            TextView e = new TextView(this);
            e.setText(err);
            e.setTextSize(13);
            e.setTextColor(p.err);
            c.addView(e, matchWrap(10));
        }
        return c;
    }

    private int statusPillColor() {
        switch (controller.getStatus()) {
            case "connected": return p.pillOk;
            case "error": return p.pillErr;
            case "tor":
            case "connecting":
            case "reconnecting": return p.pillWarn;
            case "waiting": return p.pillOk;
            default: return p.pillIdle;
        }
    }

    private String statusText() {
        String status = controller.getStatus();
        String mode = controller.getMode();
        boolean solo = "solo".equals(mode);
        switch (status) {
            case "tor": return "正在启动节点，等待 Tor / I2P 任一通道就绪…";
            case "waiting":
                if (solo) return "个人私聊已在线，等待消息…";
                return "host".equals(mode) ? "群组已开启，等待成员加入…" : "群聊已就绪";
            case "connecting": return "正在连接群聊…";
            case "reconnecting": return "连接中断，正在自动重连…";
            case "connected": return "已连接";
            case "error": return "出错";
            default: return "空闲";
        }
    }

    private LinearLayout.LayoutParams channelLp(boolean right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (right) lp.leftMargin = dp(4);
        else lp.rightMargin = dp(4);
        return lp;
    }

    private TextView channelPill(String name, String status, boolean ready, int readyColor) {
        String s = status == null ? "" : status;
        int color;
        if (ready) color = readyColor;
        else if (s.contains("失败") || s.contains("出错")) color = p.pillErr;
        else if (s.contains("启动") || s.contains("重试") || s.contains("连接中")) color = p.pillWarn;
        else color = p.pillIdle;
        TextView tv = new TextView(this);
        tv.setText(name + "  " + (s.isEmpty() ? "未启动" : s));
        tv.setTextSize(12);
        tv.setTextColor(p.text);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(rounded(color, 18));
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        return tv;
    }

    private LinearLayout buildStatusCard() {
        LinearLayout c = card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView pill = new TextView(this);
        pill.setText(statusText());
        pill.setTextSize(13);
        pill.setTextColor(p.text);
        pill.setTypeface(Typeface.DEFAULT_BOLD);
        pill.setBackground(rounded(statusPillColor(), 18));
        pill.setPadding(dp(12), dp(6), dp(12), dp(6));
        row.addView(pill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView reset = textButton("重置", p.dim, v -> confirmReset());
        row.addView(reset, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        c.addView(row);

        LinearLayout channels = new LinearLayout(this);
        channels.setOrientation(LinearLayout.HORIZONTAL);
        channels.setGravity(Gravity.CENTER_VERTICAL);
        channels.addView(channelPill("Tor", controller.getTorChannelStatus(),
                controller.isTorChannelReady(), p.pillOk), channelLp(false));
        channels.addView(channelPill("I2P", controller.getI2pChannelStatus(),
                controller.isI2pChannelReady(), p.pillOk), channelLp(true));
        c.addView(channels, matchWrap(10));
        c.addView(hintText("Tor / I2P 平级并行，谁先连通就用谁；两者互为回退。"), matchWrap(6));

        String mode = controller.getMode();
        String modeText;
        if ("host".equals(mode)) modeText = "群主节点";
        else if ("join".equals(mode)) modeText = "群成员";
        else if ("solo".equals(mode)) modeText = "个人私聊节点";
        else modeText = "";
        if (!modeText.isEmpty()) {
            TextView mt = hintText(modeText + " · " + modeHint(mode));
            c.addView(mt, matchWrap(10));
        }
        if ("solo".equals(mode)) {
            c.addView(hintText("现在是私聊节点。需要群聊时可以先切换；切换会停止当前私聊，聊天记录和联系人会保留。"),
                    matchWrap(8));
            TextView createGroup = filledButton("创建群聊", p.accent, p.onAccent);
            createGroup.setOnClickListener(v -> confirmSwitchToGroup(true));
            c.addView(createGroup, matchWrap(8));
            TextView joinGroup = outlineButton("加入别人的群聊", p.text,
                    v -> confirmSwitchToGroup(false));
            c.addView(joinGroup, matchWrap(6));
        }
        String torOnion = controller.getMyOnion();
        if (torOnion != null && !torOnion.isEmpty()) {
            c.addView(hintText("Tor 地址：" + torOnion), matchWrap(6));
        }
        String i2pB32 = controller.getMyI2pB32();
        if (i2pB32 != null && !i2pB32.isEmpty()) {
            c.addView(hintText("I2P 地址：" + i2pB32), matchWrap(6));
        } else if (Prefs.i2pEnabled(this)) {
            c.addView(hintText("I2P：" + controller.getI2pStatus()), matchWrap(6));
        }
        String inviteOnion = controller.getInviteOnion();
        String inviteFpr = controller.getInviteFpr();
        if (("host".equals(mode) || "join".equals(mode))
                && inviteOnion != null && !inviteOnion.isEmpty()
                && inviteFpr != null && !inviteFpr.isEmpty()) {
            TextView groupQr = filledButton("群邀请二维码", p.accent, p.onAccent);
            groupQr.setOnClickListener(v -> showQrDialog("群邀请二维码",
                    groupQrPayload(inviteOnion, inviteFpr, controller.getGroupTitle(),
                            controller.getGroupInviteI2p())));
            c.addView(groupQr, matchWrap(10));
            final String inviteI2p = controller.getGroupInviteI2p();
            TextView copyInvite = outlineButton("复制群邀请", p.text,
                    v -> copyGroupInvite(inviteOnion, inviteFpr, controller.getGroupTitle(),
                            inviteI2p));
            c.addView(copyInvite, matchWrap(8));
        }
        String err = controller.getError();
        if (err != null && !err.isEmpty()) {
            TextView e = new TextView(this);
            e.setText(err);
            e.setTextSize(13);
            e.setTextColor(p.err);
            c.addView(e, matchWrap(8));
        }
        return c;
    }

    private String modeHint(String mode) {
        if ("host".equals(mode)) return "成员凭邀请加入，消息保存在群主本机。";
        if ("join".equals(mode)) return "连接中断会自动重连。";
        if ("solo".equals(mode)) return "在联系人页添加对方名片即可一对一私聊。";
        return "";
    }

    private View conversationRow(final GroupController.Conversation c) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(rounded(p.card, 14));
        row.setClickable(true);

        AvatarView av = new AvatarView(this);
        if (c.group) {
            av.setSeed(c.key, "群", true);
        } else {
            String peer = (c.peerId == null || c.peerId.isEmpty()) ? c.key : c.peerId;
            applyAvatarSpec(av, controller.getAvatarFor(peer), peer, c.name, false);
        }
        row.addView(av, new LinearLayout.LayoutParams(dp(48), dp(48)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.leftMargin = dp(12);
        row.addView(col, colLp);

        TextView name = new TextView(this);
        name.setText(c.name);
        name.setTextSize(16);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(p.text);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(name);

        TextView prev = new TextView(this);
        String preview = c.lastText == null ? "" : c.lastText.replace('\n', ' ');
        prev.setText(preview.isEmpty() ? "暂无消息" : preview);
        prev.setTextSize(13);
        prev.setTextColor(p.muted);
        prev.setSingleLine(true);
        prev.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(prev, matchWrap(3));

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.END);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rightLp.leftMargin = dp(8);
        row.addView(right, rightLp);

        TextView time = new TextView(this);
        String timeText = formatConvTime(c.lastTime);
        time.setText(timeText);
        time.setTextSize(11);
        time.setTextColor(p.dim);
        time.setSingleLine(true);
        time.setVisibility(timeText.isEmpty() ? View.GONE : View.VISIBLE);
        right.addView(time);

        boolean muted = Prefs.isMuted(this, c.key);
        if (muted || c.unread > 0) {
            LinearLayout badges = new LinearLayout(this);
            badges.setOrientation(LinearLayout.HORIZONTAL);
            badges.setGravity(Gravity.CENTER_VERTICAL);
            if (muted) {
                TextView muteIcon = new TextView(this);
                muteIcon.setText("🔕");
                muteIcon.setTextSize(11);
                muteIcon.setTextColor(p.dim);
                badges.addView(muteIcon);
            }
            if (c.unread > 0) {
                TextView badge = new TextView(this);
                badge.setText(c.unread > 99 ? "99+" : String.valueOf(c.unread));
                badge.setTextSize(11);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                badge.setTextColor(p.badgeText);
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(rounded(p.badge, 10));
                badge.setPadding(dp(6), dp(1), dp(6), dp(1));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (muted) blp.leftMargin = dp(4);
                badges.addView(badge, blp);
            }
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(5);
            right.addView(badges, blp);
        }

        if (c.unread > 0) {
            name.setTextColor(p.text);
        }

        row.setOnClickListener(v -> openChat(c.peerId));
        row.setOnLongClickListener(v -> {
            showConversationMenu(c.name, c.key);
            return true;
        });
        return row;
    }

    private static long startOfDay(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ts);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static String formatConvTime(long ts) {
        if (ts <= 0) return "";
        try {
            long now = System.currentTimeMillis();
            long diffDays = (startOfDay(now) - startOfDay(ts)) / 86400000L;
            Calendar a = Calendar.getInstance();
            Calendar b = Calendar.getInstance();
            a.setTimeInMillis(now);
            b.setTimeInMillis(ts);
            if (diffDays == 0) {
                return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(ts));
            }
            if (diffDays == 1) return "昨天";
            if (a.get(Calendar.YEAR) == b.get(Calendar.YEAR)) {
                return new SimpleDateFormat("M/d", Locale.getDefault()).format(new Date(ts));
            }
            return new SimpleDateFormat("yyyy/M/d", Locale.getDefault()).format(new Date(ts));
        } catch (Throwable e) {
            return "";
        }
    }

    private static String formatChatTime(long ts) {
        try {
            long diffDays = (startOfDay(System.currentTimeMillis()) - startOfDay(ts)) / 86400000L;
            Calendar a = Calendar.getInstance();
            Calendar b = Calendar.getInstance();
            a.setTimeInMillis(System.currentTimeMillis());
            b.setTimeInMillis(ts);
            String hm = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(ts));
            if (diffDays == 0) return hm;
            if (diffDays == 1) return "昨天 " + hm;
            if (a.get(Calendar.YEAR) == b.get(Calendar.YEAR)) {
                return new SimpleDateFormat("M-d ", Locale.getDefault()).format(new Date(ts)) + hm;
            }
            return new SimpleDateFormat("yyyy-M-d ", Locale.getDefault()).format(new Date(ts)) + hm;
        } catch (Throwable e) {
            return "";
        }
    }

    // ======================= 联系人 tab =======================

    private ScrollView buildContactsTab() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(p.bg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = topBar("联系人");
        bar.addView(barButton("＋", v -> {
            String mode = controller.getMode();
            if ("solo".equals(mode) || "host".equals(mode) || "join".equals(mode)) {
                showAddContactDialog();
            } else {
                showMainActions();
            }
        }), new LinearLayout.LayoutParams(dp(40), dp(40)));
        col.addView(bar);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(12), dp(4), dp(12), dp(16));

        TextView scanQr = outlineButton("扫一扫（加好友 / 进群）", p.accent, v -> startQrScan());
        inner.addView(scanQr, matchWrap(4));

        String mode = controller.getMode();
        if ("solo".equals(mode) || "host".equals(mode) || "join".equals(mode)) {
            TextView add = filledButton("添加私聊联系人", p.accent, p.onAccent);
            add.setOnClickListener(v -> showAddContactDialog());
            inner.addView(add, matchWrap(4));
            if (!"solo".equals(mode)) {
                inner.addView(hintText("群聊和独立私聊可以同时使用；这里添加的是不进入群名册的私聊联系人。"),
                        matchWrap(6));
            }
        } else if ("idle".equals(controller.getStatus())) {
            LinearLayout c = card();
            c.addView(sectionLabel("还没有联系人"));
            c.addView(hintText("开启个人私聊节点后，把对方的名片（洋葱地址 + 指纹）添加为联系人即可一对一私聊。"), matchWrap(6));
            TextView solo = filledButton("开启个人私聊节点", p.accent, p.onAccent);
            solo.setOnClickListener(v -> showSoloDialog());
            c.addView(solo, matchWrap(12));
            inner.addView(c, matchWrap(4));
        }

        String myId = controller.getMyId();
        List<GroupController.MemberInfo> members = controller.getPeopleList();
        List<GroupController.MemberInfo> others = new ArrayList<>();
        for (GroupController.MemberInfo m : members) {
            if (m.id == null || m.id.equals(myId)) continue;
            others.add(m);
        }
        if (others.isEmpty()) {
            if (!"solo".equals(mode)) inner.addView(emptyHint("暂无联系人"));
            else inner.addView(emptyHint("还没有联系人，点上方按钮添加"));
        } else {
            TextView label = new TextView(this);
            label.setText("solo".equals(mode) ? "我的联系人" : "联系人与群成员（点击私聊）");
            label.setTextSize(13);
            label.setTextColor(p.dim);
            label.setPadding(dp(4), dp(14), dp(4), dp(2));
            inner.addView(label);
            for (GroupController.MemberInfo m : others) {
                View row = contactRow(m);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(8);
                inner.addView(row, lp);
            }
        }
        col.addView(inner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sv.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private View contactRow(final GroupController.MemberInfo m) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(rounded(p.card, 14));
        row.setClickable(true);

        AvatarView av = new AvatarView(this);
        applyAvatarSpec(av, m.avatar, m.id, m.name, false);
        row.addView(av, new LinearLayout.LayoutParams(dp(46), dp(46)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.leftMargin = dp(12);
        row.addView(col, colLp);

        TextView name = new TextView(this);
        name.setText(m.name);
        name.setTextSize(16);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(p.text);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(name);

        TextView sub = new TextView(this);
        sub.setText(m.onion.isEmpty() ? m.id : m.onion);
        sub.setTextSize(12);
        sub.setTextColor(p.muted);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        col.addView(sub, matchWrap(3));

        row.setOnClickListener(v -> openChat(m.id));
        return row;
    }

    // ======================= 个人 tab =======================

    private void bindMyAvatar(AvatarView v) {
        try {
            if ("image".equals(Prefs.avatarKind(this))) {
                String path = Prefs.avatarPath(this);
                if (!path.isEmpty() && new File(path).exists()) {
                    Bitmap b = AvatarView.decode(path, dp(160));
                    if (b != null) {
                        v.setBitmap(b);
                        return;
                    }
                }
            }
            int idx = Prefs.avatarBuiltin(this);
            if (idx >= 0 && idx < AvatarView.GLYPHS.length) {
                v.setEmoji(AvatarView.GLYPHS[idx], AvatarView.COLORS[idx]);
                return;
            }
            String nm = Prefs.nickname(this);
            v.setSeed(nm.isEmpty() ? "我" : nm, nm.isEmpty() ? "我" : nm, false);
        } catch (Throwable ignored) {}
    }

    /** 聊天气泡用的本人头像：图片头像做一次缓存，避免每条消息都重复解码。 */
    private void bindSelfAvatarForMessage(AvatarView v) {
        try {
            String kind = Prefs.avatarKind(this);
            if ("image".equals(kind)) {
                String path = Prefs.avatarPath(this);
                File f = new File(path);
                String key = "image|" + path + "|" + (f.exists() ? f.lastModified() : 0L);
                if (!key.equals(selfAvatarCacheKey)) {
                    selfAvatarCacheKey = key;
                    selfAvatarCache = (!path.isEmpty() && f.exists())
                            ? AvatarView.decode(path, dp(144)) : null;
                }
                if (selfAvatarCache != null) {
                    v.setBitmap(selfAvatarCache);
                    return;
                }
            } else {
                int idx = Prefs.avatarBuiltin(this);
                if (idx >= 0 && idx < AvatarView.GLYPHS.length) {
                    v.setEmoji(AvatarView.GLYPHS[idx], AvatarView.COLORS[idx]);
                    return;
                }
            }
            String nm = Prefs.nickname(this);
            String name = (nm == null || nm.isEmpty()) ? "我" : nm;
            v.setSeed(controller == null || controller.getMyId().isEmpty()
                    ? "me" : controller.getMyId(), name, false);
        } catch (Throwable e) {
            v.setSeed("me", "我", false);
        }
    }

    /** 收到对方共享的头像 spec：e:内置表情 / i:base64 jpeg；其他回退到首字头像。 */
    private void applyAvatarSpec(AvatarView v, String spec, String seed, String name, boolean group) {
        try {
            if (!group && spec != null && spec.startsWith("i:")) {
                Bitmap b = receivedAvatarCache.get(spec);
                if (b == null) {
                    byte[] data = Base64.decode(spec.substring(2), Base64.DEFAULT);
                    b = BitmapFactory.decodeByteArray(data, 0, data.length);
                    if (b != null) receivedAvatarCache.put(spec, b);
                }
                if (b != null) {
                    v.setBitmap(b);
                    return;
                }
            } else if (!group && spec != null && spec.startsWith("e:")) {
                int idx = Integer.parseInt(spec.substring(2));
                if (idx >= 0 && idx < AvatarView.GLYPHS.length) {
                    v.setEmoji(AvatarView.GLYPHS[idx], AvatarView.COLORS[idx]);
                    return;
                }
            }
        } catch (Throwable ignored) {}
        v.setSeed(seed, name, group);
    }

    /** 把本机头像转成可发送的小缩略图 spec；图片 96×96 JPEG，内置头像用序号。 */
    private String buildMyAvatarSpec() {
        try {
            if ("image".equals(Prefs.avatarKind(this))) {
                String path = Prefs.avatarPath(this);
                File f = new File(path);
                if (path.isEmpty() || !f.exists()) return "";
                Bitmap b = AvatarView.decode(path, 256);
                if (b == null) return "";
                int side = Math.min(b.getWidth(), b.getHeight());
                Bitmap sq = Bitmap.createBitmap(b, (b.getWidth() - side) / 2,
                        (b.getHeight() - side) / 2, side, side);
                Bitmap small = Bitmap.createScaledBitmap(sq, 96, 96, true);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG, 62, bos);
                byte[] bytes = bos.toByteArray();
                if (bytes.length > 0 && bytes.length <= 20000) {
                    return "i:" + Base64.encodeToString(bytes, Base64.NO_WRAP);
                }
            } else {
                int idx = Prefs.avatarBuiltin(this);
                if (idx >= 0 && idx < AvatarView.GLYPHS.length) return "e:" + idx;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private void onMyAvatarChanged() {
        if (controller == null) return;
        controller.setMyAvatarSpec(buildMyAvatarSpec());
        controller.publishMyProfile();
    }

    private ScrollView buildProfileTab() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(p.bg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = topBar("个人");
        bar.addView(barButton(dark ? "☀" : "☾", v -> toggleTheme()),
                new LinearLayout.LayoutParams(dp(40), dp(40)));
        col.addView(bar);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(12), dp(4), dp(12), dp(20));

        // 头像 + 昵称
        LinearLayout card1 = card();
        card1.addView(sectionLabel("头像与昵称"));
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        AvatarView av = new AvatarView(this);
        bindMyAvatar(av);
        top.addView(av, new LinearLayout.LayoutParams(dp(72), dp(72)));
        LinearLayout nickCol = new LinearLayout(this);
        nickCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams nclp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nclp.leftMargin = dp(14);
        top.addView(nickCol, nclp);
        TextView nl = new TextView(this);
        nl.setText("昵称（用于群聊和名片显示）");
        nl.setTextSize(12);
        nl.setTextColor(p.dim);
        nickCol.addView(nl);
        final EditText nickInput = editField("输入昵称", Prefs.nickname(this));
        nickCol.addView(nickInput, matchWrap(6));
        card1.addView(top, matchWrap(10));

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView changeAvatar = outlineButton("更换头像", p.text, v -> showAvatarDialog());
        btnRow.addView(changeAvatar, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView saveNick = filledButton("保存昵称", p.accent, p.onAccent);
        saveNick.setOnClickListener(v -> {
            String nm = nickInput.getText().toString().trim().replaceAll("[\\r\\n\\t]+", " ");
            if (nm.isEmpty()) {
                toast("昵称不能为空");
                return;
            }
            if (nm.length() > 24) nm = nm.substring(0, 24);
            Prefs.setNickname(this, nm);
            onMyAvatarChanged();
            toast("昵称已保存");
            showCurrentScreen();
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = dp(8);
        btnRow.addView(saveNick, slp);
        card1.addView(btnRow, matchWrap(12));
        inner.addView(card1, matchWrap(4));

        // 我的名片
        LinearLayout card2 = card();
        card2.addView(sectionLabel("我的名片"));
        String onion = controller.getMyOnion();
        if (onion == null || onion.isEmpty()) onion = controller.getInviteOnion();
        if (onion == null) onion = "";
        String fpr = controller.getMyFingerprint();
        if (fpr == null) fpr = "";

        TextView onionLabel = new TextView(this);
        onionLabel.setText("洋葱地址");
        onionLabel.setTextSize(12);
        onionLabel.setTextColor(p.dim);
        card2.addView(onionLabel, matchWrap(10));
        TextView onionView = new TextView(this);
        onionView.setText(onion.isEmpty()
                ? ("idle".equals(controller.getStatus()) ? "未生成（开启节点后生成）" : "生成中…")
                : onion);
        onionView.setTextSize(13);
        onionView.setTextColor(onion.isEmpty() ? p.dim : p.text);
        onionView.setTypeface(Typeface.MONOSPACE);
        onionView.setTextIsSelectable(true);
        onionView.setBackground(rounded(p.field, 10));
        onionView.setPadding(dp(10), dp(8), dp(10), dp(8));
        card2.addView(onionView, matchWrap(4));

        TextView fprLabel = new TextView(this);
        fprLabel.setText("身份指纹");
        fprLabel.setTextSize(12);
        fprLabel.setTextColor(p.dim);
        card2.addView(fprLabel, matchWrap(10));
        TextView fprView = new TextView(this);
        fprView.setText(fpr.isEmpty() ? "—" : fpr);
        fprView.setTextSize(13);
        fprView.setTextColor(p.text);
        fprView.setTypeface(Typeface.MONOSPACE);
        fprView.setTextIsSelectable(true);
        fprView.setBackground(rounded(p.field, 10));
        fprView.setPadding(dp(10), dp(8), dp(10), dp(8));
        card2.addView(fprView, matchWrap(4));
        String i2pB32 = controller.getMyI2pB32();
        TextView i2pLabel = new TextView(this);
        i2pLabel.setText("I2P 地址（B32）");
        i2pLabel.setTextSize(12);
        i2pLabel.setTextColor(p.dim);
        card2.addView(i2pLabel, matchWrap(10));
        TextView i2pView = new TextView(this);
        boolean hasI2pAddress = i2pB32 != null && !i2pB32.isEmpty();
        if (hasI2pAddress) {
            i2pView.setText(i2pB32);
            i2pView.setTextColor(p.text);
            i2pView.setTypeface(Typeface.MONOSPACE);
        } else if (Prefs.i2pEnabled(this)) {
            i2pView.setText(controller.getI2pStatus());
            i2pView.setTextColor(p.dim);
        } else {
            i2pView.setText("未启用（可在设置中开启）");
            i2pView.setTextColor(p.dim);
        }
        i2pView.setTextSize(13);
        i2pView.setTextIsSelectable(true);
        i2pView.setBackground(rounded(p.field, 10));
        i2pView.setPadding(dp(10), dp(8), dp(10), dp(8));
        card2.addView(i2pView, matchWrap(4));
        if (hasI2pAddress) {
            final String b32Copy = i2pB32;
            TextView copyI2p = outlineButton("复制 I2P 地址", p.text, v -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(
                            Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(
                            ClipData.newPlainText("Burrow I2P", b32Copy));
                    toast("I2P 地址已复制");
                } catch (Throwable e) {
                    toast("复制失败");
                }
            });
            card2.addView(copyI2p, matchWrap(8));
        }

        LinearLayout cardBtns = new LinearLayout(this);
        cardBtns.setOrientation(LinearLayout.HORIZONTAL);
        final String onionFinal = onion;
        final String fprFinal = fpr;
        TextView copyCard = outlineButton("复制名片", p.text, v -> copyMyCard(onionFinal, fprFinal));
        cardBtns.addView(copyCard, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView shareCard = filledButton("分享名片", p.accent, p.onAccent);
        shareCard.setOnClickListener(v -> showCardPreview(onionFinal, fprFinal));
        LinearLayout.LayoutParams shlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        shlp.leftMargin = dp(8);
        cardBtns.addView(shareCard, shlp);
        card2.addView(cardBtns, matchWrap(12));
        TextView myQr = outlineButton("我的二维码", p.text, v -> {
            if (onionFinal.isEmpty() || fprFinal.isEmpty()) {
                toast("名片尚未生成，请先开启个人私聊节点或加入群组");
                return;
            }
            showQrDialog("我的私聊二维码", contactQrPayload(onionFinal, fprFinal));
        });
        card2.addView(myQr, matchWrap(8));
        if (onion.isEmpty()) {
            card2.addView(hintText("开启个人私聊节点或创建群组后，这里会显示你的洋葱地址；对方用「洋葱地址 + 指纹」即可添加你私聊。"), matchWrap(8));
            if ("idle".equals(controller.getStatus())) {
                TextView startSolo = outlineButton("开启个人私聊节点", p.accent, v -> showSoloDialog());
                card2.addView(startSolo, matchWrap(8));
            }
        }
        inner.addView(card2, matchWrap(12));

        TextView featureLine = hintText(
                "功能：Tor / I2P 自动双通道 · Snowflake 桥 · SQLCipher 全库加密 · 群密钥鉴权副本同步");
        featureLine.setTextColor(p.accent);
        inner.addView(featureLine, matchWrap(14));

        // 设置入口
        LinearLayout settingsRow = new LinearLayout(this);
        settingsRow.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow.setGravity(Gravity.CENTER_VERTICAL);
        settingsRow.setPadding(dp(16), dp(14), dp(16), dp(14));
        settingsRow.setBackground(roundedStroke(p.card, p.border, 14));
        TextView st = new TextView(this);
        st.setText("设置");
        st.setTextSize(16);
        st.setTextColor(p.text);
        settingsRow.addView(st, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextSize(20);
        chevron.setTextColor(p.dim);
        settingsRow.addView(chevron);
        settingsRow.setClickable(true);
        settingsRow.setOnClickListener(v -> {
            settingsOpen = true;
            showCurrentScreen();
        });
        inner.addView(settingsRow, matchWrap(12));

        TextView footer = new TextView(this);
        footer.setText("Burrow · 端到端加密 · Tor / I2P / Snowflake");
        footer.setTextSize(11);
        footer.setTextColor(p.dim);
        footer.setGravity(Gravity.CENTER);
        inner.addView(footer, matchWrap(20));

        col.addView(inner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sv.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private void copyMyCard(String onion, String fpr) {
        try {
            String text = buildCardText(onion, fpr);
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Burrow card", text));
            toast("名片已复制");
        } catch (Throwable e) {
            toast("复制失败");
        }
    }

    private void copyGroupInvite(String onion, String fpr, String title, String i2p) {
        if (onion == null || onion.isEmpty() || fpr == null || fpr.isEmpty()) {
            toast("群邀请尚未生成");
            return;
        }
        try {
            StringBuilder sb = new StringBuilder("Burrow 群邀请\n");
            sb.append("onion=").append(onion).append('\n');
            sb.append("fpr=").append(fpr).append('\n');
            if (i2p != null && !i2p.isEmpty()) sb.append("i2p=").append(i2p).append('\n');
            if (title != null && !title.isEmpty()) sb.append("name=").append(title).append('\n');
            sb.append("打开 Burrow，扫一扫或粘贴这段内容加入群组。");
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(
                    ClipData.newPlainText("Burrow group invite", sb.toString()));
            toast("群邀请已复制");
        } catch (Throwable e) {
            toast("复制失败");
        }
    }

    private String buildCardText(String onion, String fpr) {
        StringBuilder sb = new StringBuilder("Burrow 名片\n");
        if (onion != null && !onion.isEmpty()) sb.append("onion=").append(onion).append('\n');
        sb.append("fpr=").append(fpr == null ? "" : fpr).append('\n');
        String i2p = controller.getMyI2pDest();
        if (i2p != null && !i2p.isEmpty()) sb.append("i2p=").append(i2p).append('\n');
        sb.append("安装 Burrow 后用洋葱地址/指纹或 I2P 地址添加我，可以一对一私聊。");
        return sb.toString();
    }

    private void shareMyCard(String onion, String fpr) {
        if ((onion == null || onion.isEmpty()) && (fpr == null || fpr.isEmpty())) {
            toast("名片尚未生成");
            return;
        }
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, buildCardText(onion, fpr));
            startActivity(Intent.createChooser(send, "分享名片"));
        } catch (Throwable e) {
            toast("没有可用的分享应用");
        }
    }

    // ======================= 二维码 / 名片图片 =======================

    private void startQrScan() {
        try {
            startActivityForResult(new Intent(this, ScanActivity.class), REQ_SCAN_QR);
        } catch (Throwable e) {
            toast("无法打开扫码页面");
        }
    }

    private String contactQrPayload(String onion, String fpr) {
        String name = Prefs.nickname(this);
        if (name == null || name.isEmpty()) name = controller.getMyName();
        Uri.Builder b = new Uri.Builder().scheme("burrow").authority("contact")
                .appendQueryParameter("onion", onion)
                .appendQueryParameter("fpr", fpr)
                .appendQueryParameter("name", name == null ? "" : name);
        String i2p = controller.getMyI2pDest();
        if (i2p != null && !i2p.isEmpty()) b.appendQueryParameter("i2p", i2p);
        return b.build().toString();
    }

    private String groupQrPayload(String onion, String fpr, String title, String i2p) {
        Uri.Builder b = new Uri.Builder().scheme("burrow").authority("group")
                .appendQueryParameter("onion", onion)
                .appendQueryParameter("fpr", fpr)
                .appendQueryParameter("name", title == null ? "" : title);
        if (i2p != null && !i2p.isEmpty()) b.appendQueryParameter("i2p", i2p);
        return b.build().toString();
    }

    private void handleQrText(String text) {
        if (text == null || text.trim().isEmpty()) {
            toast("二维码内容为空");
            return;
        }
        String t = text.trim();
        String action = null;
        String onion = "";
        String fpr = "";
        String name = "";
        String i2p = "";
        try {
            Uri u = Uri.parse(t);
            if ("burrow".equalsIgnoreCase(u.getScheme())) {
                action = u.getAuthority();
                onion = u.getQueryParameter("onion");
                fpr = u.getQueryParameter("fpr");
                name = u.getQueryParameter("name");
                i2p = u.getQueryParameter("i2p");
            }
        } catch (Throwable ignored) {}
        if (action == null) {
            String[] parsed = InviteParser.parse(t);
            if (parsed[0].isEmpty() || parsed[1].isEmpty()) {
                toast("二维码里没有识别到 Burrow 邀请");
                return;
            }
            showScannedChoice(parsed[0], parsed[1], "", InviteParser.parseI2p(t));
            return;
        }
        onion = onion == null ? "" : onion.trim().toLowerCase(Locale.ROOT);
        String norm = InviteParser.normalizeFpr(fpr == null ? "" : fpr);
        if (!onion.endsWith(".onion") || onion.length() != 62 || norm == null) {
            toast("二维码里的邀请格式无效");
            return;
        }
        if ("group".equalsIgnoreCase(action)) {
            String mode = controller.getMode();
            if ("host".equals(mode) || "join".equals(mode)) {
                String current = controller.getInviteFpr();
                if (current != null && norm.equalsIgnoreCase(current)) {
                    toast("你已经在这个群里了");
                    return;
                }
            }
            String joinOnion = onion;
            String joinFpr = norm;
            String joinI2p = I2pSam.sanitizeDestination(i2p);
            confirmSwitchSession("加入群聊", () -> {
                tab = "messages";
                settingsOpen = false;
                showJoinDialog(joinOnion, joinFpr, joinI2p);
            });
        } else if ("contact".equalsIgnoreCase(action)) {
            if ("idle".equals(controller.getStatus())) {
                toast("请先开启个人私聊节点或加入群组，再添加联系人");
                return;
            }
            tab = "contacts";
            showAddContactDialog(name == null ? "" : name, onion, norm,
                    I2pSam.sanitizeDestination(i2p));
        } else {
            toast("无法识别的二维码");
        }
    }

    private void showScannedChoice(String onion, String fpr, String name, String i2p) {
        Dlg d = createDialog("识别到 Burrow 邀请", "二维码里没有类型标记，请选择要执行的操作。");
        d.box.addView(actionRow("加为私聊联系人", "添加后可直接一对一私聊", v -> {
            d.dialog.dismiss();
            if ("idle".equals(controller.getStatus())) {
                toast("请先开启个人私聊节点或加入群组");
                return;
            }
            showAddContactDialog(name == null ? "" : name, onion, fpr, i2p);
        }), matchWrap(10));
        d.box.addView(actionRow("加入群组", "使用该洋葱地址和指纹作为群主邀请", v -> {
            d.dialog.dismiss();
            final String go = onion, gf = fpr, gi = i2p;
            confirmSwitchSession("加入群聊", () -> showJoinDialog(go, gf, gi));
        }), matchWrap(8));
        addDialogButtons(d, "取消", null, null);
    }

    private Bitmap loadMyAvatarBitmap() {
        int size = 256;
        AvatarView av = new AvatarView(this);
        bindMyAvatar(av);
        av.measure(View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY));
        av.layout(0, 0, size, size);
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        av.draw(new Canvas(b));
        return b;
    }

    private Uri saveBitmapToDownloads(Bitmap bmp, String filename) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new Exception("需要 Android 10 以上才能自动保存图片");
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Burrow");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("无法创建图片文件");
        try {
            OutputStream os = getContentResolver().openOutputStream(uri);
            if (os == null) throw new Exception("无法写入图片");
            try {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
            } finally {
                os.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            getContentResolver().update(uri, done, null, null);
            return uri;
        } catch (Throwable e) {
            try { getContentResolver().delete(uri, null, null); } catch (Throwable ignored) {}
            throw e;
        }
    }

    private void showCardPreview(final String onion, final String fpr) {
        if (onion == null || onion.isEmpty() || fpr == null || fpr.isEmpty()) {
            toast("名片尚未生成，请先开启个人私聊节点或加入群组");
            return;
        }
        final String nickPref = Prefs.nickname(this);
        final String nick = (nickPref == null || nickPref.isEmpty()) ? controller.getMyName() : nickPref;
        final String payload = contactQrPayload(onion, fpr);
        final String i2pB32 = controller.getMyI2pB32();
        final Bitmap avatar = loadMyAvatarBitmap();
        final int[] style = {ShareCardGenerator.STYLE_DARK};
        final Bitmap[] card = {null};

        final Dlg d = createDialog("我的名片", "这张图片就是分享出去的名片；对方扫图片里的二维码即可添加你。");
        final ImageView preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int imgW = Math.min(screenW - dp(80), dp(330));
        int imgH = (int) (imgW * 1500f / 1080f);
        int maxH = (int) (screenH * 0.42f);
        if (imgH > maxH) {
            imgH = maxH;
            imgW = (int) (imgH * 1080f / 1500f);
        }
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(imgW, imgH);
        ilp.gravity = Gravity.CENTER_HORIZONTAL;
        ilp.topMargin = dp(8);
        d.box.addView(preview, ilp);

        final String[] styleNames = {"墨绿", "极简", "深夜", "暖色"};
        final TextView[] chips = new TextView[styleNames.length];
        LinearLayout styleRow = new LinearLayout(this);
        styleRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < styleNames.length; i++) {
            final int idx = i;
            final TextView chip = textButton(styleNames[i], p.text, v -> {
                if (style[0] == idx) return;
                style[0] = idx;
                regenerateCard(card, preview, avatar, nick, onion, fpr, payload, style[0], i2pB32);
                for (int j = 0; j < chips.length; j++) {
                    boolean active = j == idx;
                    chips[j].setTextColor(active ? p.onAccent : p.text);
                    chips[j].setBackground(rounded(active ? p.accent : p.field, 10));
                }
            });
            chip.setPadding(dp(6), dp(8), dp(6), dp(8));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) clp.leftMargin = dp(6);
            styleRow.addView(chip, clp);
            chips[i] = chip;
        }
        for (int j = 0; j < chips.length; j++) {
            boolean active = j == 0;
            chips[j].setTextColor(active ? p.onAccent : p.text);
            chips[j].setBackground(rounded(active ? p.accent : p.field, 10));
        }
        d.box.addView(styleRow, matchWrap(10));
        regenerateCard(card, preview, avatar, nick, onion, fpr, payload, 0, i2pB32);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView saveBtn = filledButton("保存图片", p.accent, p.onAccent);
        saveBtn.setOnClickListener(v -> {
            if (card[0] == null) return;
            try {
                saveBitmapToDownloads(card[0], "Burrow-card-" + System.currentTimeMillis() + ".png");
                toast("已保存到下载目录 Burrow");
            } catch (Throwable e) {
                toast("保存失败: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        });
        TextView shareBtn = outlineButton("分享", p.text, v -> {
            if (card[0] == null) return;
            try {
                Uri uri = saveBitmapToDownloads(card[0], "Burrow-card-" + System.currentTimeMillis() + ".png");
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("image/png");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(send, "分享名片图片"));
            } catch (Throwable e) {
                toast("分享失败: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams shlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        shlp.leftMargin = dp(8);
        btnRow.addView(shareBtn, shlp);
        d.box.addView(btnRow, matchWrap(12));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        TextView scan = textButton("只看二维码", p.accent, v -> showQrDialog("我的私聊二维码", payload));
        TextView close = textButton("关闭", p.muted, v -> d.dialog.dismiss());
        row2.addView(scan, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row2.addView(close, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        d.box.addView(row2, matchWrap(4));

        d.dialog.setOnDismissListener(x -> {
            if (card[0] != null) {
                card[0].recycle();
                card[0] = null;
            }
            if (avatar != null) avatar.recycle();
        });
    }

    private void regenerateCard(Bitmap[] card, ImageView preview, Bitmap avatar, String nick,
                                String onion, String fpr, String payload, int style, String i2pB32) {
        try {
            Bitmap next = ShareCardGenerator.generate(avatar, nick, onion, fpr, payload, style, i2pB32);
            Bitmap old = card[0];
            card[0] = next;
            preview.setImageBitmap(next);
            if (old != null) old.recycle();
        } catch (Throwable e) {
            toast("生成名片失败");
        }
    }

    private void showQrDialog(String title, String payload) {
        try {
            Bitmap qr = QrUtils.encode(payload, 720);
            Dlg d = createDialog(title, null);
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(qr);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int size = Math.min(getResources().getDisplayMetrics().widthPixels - dp(72), dp(320));
            d.box.addView(iv, new LinearLayout.LayoutParams(size, size));
            TextView save = filledButton("保存二维码图片", p.accent, p.onAccent);
            save.setOnClickListener(v -> {
                try {
                    saveBitmapToDownloads(qr, "Burrow-qr-" + System.currentTimeMillis() + ".png");
                    toast("二维码已保存到下载目录 Burrow");
                } catch (Throwable e) {
                    toast("保存失败: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
                }
            });
            d.box.addView(save, matchWrap(10));
            addDialogButtons(d, "关闭", null, null);
        } catch (Throwable e) {
            toast("生成二维码失败");
        }
    }

    // ======================= 头像选择 =======================

    private void showAvatarDialog() {
        final Dlg d = createDialog("更换头像", "选择内置头像，或从相册选择一张图片（会复制到应用私有目录）。");
        LinearLayout row = null;
        for (int i = 0; i < AvatarView.GLYPHS.length; i++) {
            if (i % 4 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                d.box.addView(row, matchWrap(10));
            }
            final int idx = i;
            AvatarView av = new AvatarView(this);
            av.setEmoji(AvatarView.GLYPHS[i], AvatarView.COLORS[i]);
            av.setClickable(true);
            av.setOnClickListener(v -> {
                Prefs.setAvatarBuiltin(this, idx);
                onMyAvatarChanged();
                d.dialog.dismiss();
                toast("头像已更换");
                showCurrentScreen();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(58), 1f);
            lp.leftMargin = dp(4);
            lp.rightMargin = dp(4);
            row.addView(av, lp);
        }
        TextView gallery = outlineButton("从相册选择图片", p.accent, v -> {
            d.dialog.dismiss();
            pickAvatarImage();
        });
        d.box.addView(gallery, matchWrap(14));
        addDialogButtons(d, "取消", null, null);
    }

    private void pickAvatarImage() {
        try {
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
            pick.setType("image/*");
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(pick, "选择头像图片"), REQ_PICK_AVATAR);
        } catch (Throwable e) {
            toast("没有可用的图片选择器");
        }
    }

    private void importAvatar(Uri uri) {
        File tmp = new File(getFilesDir(), "avatar.tmp");
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in == null) throw new Exception("no stream");
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 12L * 1024 * 1024) throw new Exception("too large");
                out.write(buf, 0, n);
            }
            out.close();
            out = null;
            in.close();
            in = null;
            Bitmap bmp = decodeAvatarSource(tmp);
            if (bmp == null) throw new Exception("bad image");
            showCropDialog(bmp, tmp);
        } catch (Throwable e) {
            toast("图片读取失败");
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { tmp.delete(); } catch (Throwable ignored) {}
        }
    }

    /** 解码相册图片，先按 EXIF 修正方向，再缩到适合裁剪的尺寸。 */
    private Bitmap decodeAvatarSource(File f) {
        try {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b == null) return null;
            try {
                ExifInterface exif = new ExifInterface(f.getAbsolutePath());
                int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL);
                Matrix m = new Matrix();
                switch (o) {
                    case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90); break;
                    case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); break;
                    case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); break;
                    case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1, 1); break;
                    case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.postScale(1, -1); break;
                    case ExifInterface.ORIENTATION_TRANSPOSE:
                        m.postRotate(90); m.postScale(-1, 1); break;
                    case ExifInterface.ORIENTATION_TRANSVERSE:
                        m.postRotate(270); m.postScale(-1, 1); break;
                    default: break;
                }
                if (!m.isIdentity()) {
                    Bitmap c = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                    if (c != b) b.recycle();
                    b = c;
                }
            } catch (Throwable ignored) {}
            int w = b.getWidth();
            int h = b.getHeight();
            int maxSide = Math.max(w, h);
            if (maxSide > 1024) {
                float sc = 1024f / maxSide;
                Bitmap c = Bitmap.createScaledBitmap(b,
                        Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
                if (c != b) b.recycle();
                b = c;
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    private void showCropDialog(final Bitmap bmp, final File tmp) {
        final AvatarCropView cropView = new AvatarCropView(this);
        cropView.setBitmap(bmp);
        int size = Math.min(getResources().getDisplayMetrics().widthPixels - dp(48), dp(320));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        TextView hint = new TextView(this);
        hint.setText("拖动调整位置，双指缩放；圆形区域就是最终头像");
        hint.setTextSize(12);
        hint.setTextColor(p.muted);
        box.addView(hint);
        box.addView(cropView, new LinearLayout.LayoutParams(size, size));
        new AlertDialog.Builder(this)
                .setTitle("裁剪头像")
                .setView(box)
                .setNegativeButton("取消", (d, w) -> {
                    tmp.delete();
                    bmp.recycle();
                })
                .setPositiveButton("确定", (d, w) -> {
                    Bitmap out = cropView.crop(512);
                    if (out == null) {
                        toast("裁剪失败");
                        return;
                    }
                    try {
                        File dst = new File(getFilesDir(), "avatar.png");
                        FileOutputStream fos = new FileOutputStream(dst);
                        try {
                            out.compress(Bitmap.CompressFormat.PNG, 100, fos);
                        } finally {
                            fos.close();
                        }
                        exportAvatarDebug(out, cropView.debugInfo());
                        Prefs.setAvatarPath(this, dst.getAbsolutePath());
                        onMyAvatarChanged();
                        toast("头像已更新");
                        showCurrentScreen();
                    } catch (Throwable e) {
                        toast("保存头像失败");
                    } finally {
                        out.recycle();
                        bmp.recycle();
                        tmp.delete();
                    }
                })
                .show();
    }

    /** 头像裁剪排查副本，写到公共下载目录，便于核对预览和实际输出是否一致。 */
    private void exportAvatarDebug(Bitmap out, String info) {
        if (Build.VERSION.SDK_INT < 29) return;
        long ts = System.currentTimeMillis();
        Diag.log(this, "avatar crop " + info);
        // 文本先写，避免图片写入失败连带丢掉参数
        try {
            ContentValues tv = new ContentValues();
            tv.put(MediaStore.MediaColumns.DISPLAY_NAME,
                    "securechat-avatar-debug-" + ts + ".txt");
            tv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            tv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/DSH-Go");
            Uri turi = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, tv);
            if (turi != null) {
                OutputStream tos = getContentResolver().openOutputStream(turi);
                if (tos != null) {
                    try {
                        tos.write((info + "\n").getBytes(StandardCharsets.UTF_8));
                    } finally {
                        tos.close();
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME,
                    "securechat-avatar-debug-" + ts + ".png");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/DSH-Go");
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri != null) {
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os != null) {
                    try {
                        out.compress(Bitmap.CompressFormat.PNG, 100, os);
                    } finally {
                        os.close();
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    // ======================= 设置页 =======================

    private ScrollView buildSettingsScreen() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(p.bg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(screenTopBar("设置"));

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(12), dp(4), dp(12), dp(24));

        inner.addView(actionRow("新手指引", "一分钟了解私聊、群聊、邀请和自动连接",
                v -> showOnboardingDialog()), matchWrap(10));

        inner.addView(settingsSectionLabel("外观"));
        inner.addView(switchRow("深色模式", "一键切换深色 / 浅色界面", dark, (buttonView, isChecked) -> {
            if (isChecked != dark) toggleTheme();
        }), matchWrap(4));

        inner.addView(settingsSectionLabel("网络与传输"));
        inner.addView(switchRow("Snowflake 桥", "使用 Snowflake 桥绕行网络封锁；下次启动节点或重置会话后生效",
                Prefs.useBridge(this), (buttonView, isChecked) -> {
                    Prefs.setUseBridge(this, isChecked);
                    String st = controller.getStatus();
                    if (!"idle".equals(st)) {
                        toast("已保存，重置会话或下次启动节点后生效");
                    }
                }), matchWrap(10));

        inner.addView(switchRow("Tor / I2P 自动双通道",
                "群聊和私聊同时尝试 Tor 和 I2P，先连通的通道生效，失败自动切换",
                Prefs.i2pEnabled(this), (buttonView, isChecked) -> {
                    Prefs.setI2pEnabled(this, isChecked);
                    if (isChecked) {
                        if (!"idle".equals(controller.getStatus())) {
                            I2pRouterService.start(this);
                        }
                        controller.enableI2pIfRunning();
                        if ("idle".equals(controller.getStatus())) {
                            toast("I2P 已开启，启动节点后连接 SAM 桥");
                        } else {
                            toast("I2P 已开启，正在连接 SAM 桥");
                        }
                    } else {
                        controller.disableI2pIfRunning();
                        toast("I2P 已关闭");
                    }
                    buttonView.postDelayed(this::showCurrentScreen, 80L);
                }), matchWrap(10));
        inner.addView(actionRow("I2P 通道状态", i2pStatusSummary(), v -> showI2pInfoDialog()),
                matchWrap(10));
        inner.addView(actionRow("重启 I2P 路由", "重新启动内置 i2pd 并重建 I2P 会话",
                v -> {
                    if (!Prefs.i2pEnabled(this)) {
                        toast("请先开启 Tor / I2P 自动双通道");
                        return;
                    }
                    if ("idle".equals(controller.getStatus())) {
                        toast("节点未启动，启动会话后会自动连接 I2P");
                        return;
                    }
                    controller.restartI2pIfRunning();
                    toast("正在重启 I2P 路由…");
                    v.postDelayed(this::showCurrentScreen, 100L);
                }), matchWrap(10));

        inner.addView(settingsSectionLabel("会话与同步"));
        inner.addView(actionRow("会话中心", sessionRegistrySummary(),
                v -> showSessionRegistry()), matchWrap(10));
        inner.addView(actionRow("本地会话总览", sessionLibrarySummary(),
                v -> showSessionLibrary()), matchWrap(10));
        inner.addView(actionRow("副本同步", "群密钥双向鉴权已开启 · 保存的加入群每 60 秒后台拉取",
                v -> showSyncInfoDialog()), matchWrap(10));

        inner.addView(settingsSectionLabel("通知与后台"));
        boolean notifOn = notificationsEnabled();
        inner.addView(actionRow("通知权限", notifOn ? "已开启" : "未开启（点击开启）",
                notifOn ? p.text : p.accent, v -> openNotificationSettings()), matchWrap(10));
        inner.addView(actionRow("后台运行权限", backgroundStatusSummary(),
                v -> showBackgroundGuideDialog()), matchWrap(10));
        inner.addView(switchRow("隐藏通知内容", "通知只显示“你收到一条新消息”，不显示消息正文",
                Prefs.hideContent(this), (buttonView, isChecked) -> {
                    Prefs.setHideContent(this, isChecked);
                }), matchWrap(10));

        inner.addView(settingsSectionLabel("数据与安全"));
        inner.addView(actionRow("本地数据库加密", "SQLCipher 全库加密 · Keystore 口令保护",
                v -> showSecurityInfoDialog()), matchWrap(10));
        inner.addView(actionRow("数据迁移", legacyImportSummary(),
                v -> showLegacyImportDialog()), matchWrap(10));
        inner.addView(actionRow("存储与加密自检", "只读查看 schema、加密表与会话计数",
                v -> showDatabaseDiagnostics()), matchWrap(10));
        inner.addView(actionRow("清理缓存", "清除临时文件与 Tor 日志（不影响身份、消息与头像）",
                v -> cleanCache()), matchWrap(10));

        inner.addView(settingsSectionLabel("更新与关于"));
        inner.addView(actionRow("检查更新", "当前 V" + installedVersionName()
                + " · 从 GitHub Releases 获取更新", v -> showUpdateDialog()), matchWrap(10));
        inner.addView(actionRow("关于 Burrow", "版本信息与加密说明", v -> showAboutDialog()), matchWrap(10));
        inner.addView(actionRow("重置会话", "停止当前节点并清除当前会话记录", p.danger,
                v -> confirmReset()), matchWrap(10));

        TextView hint = hintText("会话免打扰：在会话列表长按会话，或在聊天页右上角「⋮」菜单里开启。"
                + "开启后仍正常接收消息和未读计数，只是不弹出系统通知。");
        inner.addView(hint, matchWrap(14));

        col.addView(inner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sv.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private String i2pStatusSummary() {
        if (!Prefs.i2pEnabled(this)) return "未启用";
        String st = controller.getI2pStatus();
        if (st == null || st.isEmpty() || "未启用".equals(st)) return "已启用，启动节点后连接 SAM 桥";
        String b32 = controller.getMyI2pB32();
        return (b32 == null || b32.isEmpty()) ? st : st + " · " + b32;
    }

    private String legacyImportSummary() {
        File f = new File(getFilesDir(), "legacy_import_summary.txt");
        if (!f.exists()) return "等待后台迁移";
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1024];
            int n = in.read(b);
            if (n <= 0) return "已完成";
            String s = new String(b, 0, n, StandardCharsets.UTF_8).trim();
            if (s.startsWith("completed\n")) return s.substring("completed\n".length());
            if (s.startsWith("skipped")) return "已完成（跳过重复迁移）";
            return s;
        } catch (Throwable e) {
            return "读取迁移状态失败";
        }
    }

    private void showLegacyImportDialog() {
        Dlg d = createDialog("旧数据迁移",
                "App 启动时会把旧 JSON 迁移到加密的本地数据库；旧 JSON 状态会加密保存。"
                        + "旧消息先进入 legacy_* 暂存表，不会在缺少迁移密钥时伪造成加密事件。");
        d.box.addView(hintText("状态：" + legacyImportSummary()), matchWrap(8));
        d.box.addView(hintText("会话切换与后台副本同步在「会话中心」和「副本同步」里查看。"), matchWrap(6));
        addDialogButtons(d, "关闭", null, null);
    }

    private void showSyncInfoDialog() {
        Dlg d = createDialog("副本同步",
                "已启用的同步能力：\n"
                        + "· 群消息生成主机签名事件，并使用群密钥加密\n"
                        + "· 成员与副本之间使用群密钥做双向 HMAC 握手\n"
                        + "· 拉取事件后先做 Ed25519 验签，再解密和合并\n"
                        + "· 已保存的加入群在后台同步副本，主机离线时可从其他在线成员副本拉取\n"
                        + "· 来源游标按副本持久化，重复拉取不会重复入库\n\n"
                        + "同步目前以后台副本同步和会话切换配合使用。");
        addDialogButtons(d, "关闭", null, null);
    }

    private void showSecurityInfoDialog() {
        Dlg d = createDialog("本地数据库加密",
                "本地数据保护：\n"
                        + "· 社区数据库使用 SQLCipher 全库加密\n"
                        + "· 数据库口令为随机 32 字节，使用 Android Keystore AES-GCM 包装后保存\n"
                        + "· 群密钥和群聊/私聊状态 JSON 也使用 Keystore 包装加密\n"
                        + "· 旧明文数据库迁移成功并再次打开后自动清理\n\n"
                        + "可在「存储与加密自检」里查看表、会话和同步游标计数。");
        addDialogButtons(d, "关闭", null, null);
    }

    private String sessionLibrarySummary() {
        org.securechat.mobile.core.SessionCatalog catalog = null;
        try {
            catalog = new org.securechat.mobile.core.SessionCatalog(this);
            int n = catalog.listSessions().size();
            return n == 0 ? "暂无本地会话" : n + " 个本地会话 · 只读";
        } catch (Throwable e) {
            return "读取会话库失败";
        } finally {
            if (catalog != null) catalog.close();
        }
    }

    private String sessionRegistrySummary() {
        org.securechat.mobile.core.session.SessionRegistry registry = null;
        try {
            registry = new org.securechat.mobile.core.session.SessionRegistry(this);
            int n = registry.count();
            if (n == 0) return "暂无注册会话";
            org.securechat.mobile.core.session.SessionRecord active = registry.getActive();
            if (active == null) return n + " 个会话 · 当前无活动";
            String kind = sessionKindLabel(active.kind);
            return "当前 " + kind + " · 共 " + n + " 个";
        } catch (Throwable e) {
            return "读取会话注册表失败";
        } finally {
            if (registry != null) registry.close();
        }
    }

    private void showDatabaseDiagnostics() {
        String text;
        try {
            text = org.securechat.mobile.core.DatabaseDiagnostics.format(
                    org.securechat.mobile.core.DatabaseDiagnostics.collect(this));
        } catch (Throwable e) {
            text = "数据库自检失败：" + e.getClass().getSimpleName();
        }
        Dlg d = createDialog("本地数据库自检", null);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTextColor(p.text);
        tv.setLineSpacing(dp(3), 1f);
        d.box.addView(tv, matchWrap(8));
        addDialogButtons(d, "关闭", null, null);
    }

    private void showSessionRegistry() {
        java.util.List<org.securechat.mobile.core.session.SessionRecord> list =
                new java.util.ArrayList<>();
        org.securechat.mobile.core.session.SessionRegistry registry = null;
        try {
            registry = new org.securechat.mobile.core.session.SessionRegistry(this);
            list.addAll(registry.listAll());
        } catch (Throwable e) {
            toast("读取会话注册表失败");
            return;
        } finally {
            if (registry != null) registry.close();
        }
        Dlg d = createDialog("会话中心", "点击会话切换；切换会先停止当前节点，当前群成员会暂时离线。"
                + "同一时间只有一个活动会话联网，其他已保存加入群在后台同步副本。");
        if (list.isEmpty()) {
            d.box.addView(hintText("还没有注册会话。启动一次群主、加入或私聊节点后会登记。"), matchWrap(8));
        } else {
            ScrollView sv = new ScrollView(this);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            int limit = Math.min(list.size(), 50);
            for (int i = 0; i < limit; i++) {
                org.securechat.mobile.core.session.SessionRecord s = list.get(i);
                String title = s.title.isEmpty() ? s.id : s.title;
                String subtitle = sessionKindLabel(s.kind) + (s.active ? " · 当前活动" : " · 非活动")
                        + (s.lastActiveAt > 0
                        ? " · " + android.text.format.DateFormat.format("MM-dd HH:mm", s.lastActiveAt) : "");
                box.addView(actionRow(title, subtitle, v -> confirmSwitchSession(s, d)),
                        matchWrap(6));
            }
            sv.addView(box);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(300));
            slp.topMargin = dp(8);
            d.box.addView(sv, slp);
        }
        d.box.addView(actionRow("全部本地会话", "查看本地数据库中的所有群聊、私聊与历史消息",
                v -> {
                    d.dialog.dismiss();
                    showSessionLibrary();
                }), matchWrap(10));
        addDialogButtons(d, "关闭", null, null);
    }

    private String sessionKindLabel(String kind) {
        if ("host".equals(kind)) return "群主节点";
        if ("join".equals(kind)) return "群成员";
        if ("solo".equals(kind)) return "私聊节点";
        if ("community".equals(kind)) return "社区";
        return kind == null ? "" : kind;
    }

    private void confirmSwitchSession(org.securechat.mobile.core.session.SessionRecord s, Dlg registryDialog) {
        if (s.active && controller.isSessionAlive()) {
            toast("当前已是活动会话");
            return;
        }
        String sessionTitle = s.title.isEmpty() ? s.id : s.title;
        Dlg d = createDialog("切换会话", "会先停止当前节点，再启动“" + sessionTitle
                + "”。当前群成员会暂时离线，确认切换？");
        addDialogButtons(d, "取消", "切换", () -> {
            String err = controller.switchToSession(s.id);
            if (err != null) {
                toast(err);
                return false;
            }
            if (registryDialog != null) registryDialog.dialog.dismiss();
            settingsOpen = false;
            inChat = false;
            tab = "messages";
            chatPeer = "";
            chatInput = null;
            chatMessagesBox = null;
            toast("正在切换到 " + sessionTitle);
            showCurrentScreen();
            return true;
        });
    }

    private void showSessionLibrary() {
        java.util.List<org.securechat.mobile.core.SessionCatalog.SessionSummary> list =
                new java.util.ArrayList<>();
        org.securechat.mobile.core.SessionCatalog catalog = null;
        try {
            catalog = new org.securechat.mobile.core.SessionCatalog(this);
            list.addAll(catalog.listSessions());
        } catch (Throwable e) {
            toast("读取会话库失败");
            return;
        } finally {
            if (catalog != null) catalog.close();
        }
        Dlg d = createDialog("本地会话总览",
                "查看本地数据库中的所有群聊、私聊与历史消息；要切换网络会话请进入「会话中心」。");
        if (list.isEmpty()) {
            d.box.addView(hintText("还没有可显示的迁移会话。"), matchWrap(8));
        } else {
            ScrollView sv = new ScrollView(this);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            int limit = Math.min(list.size(), 100);
            for (int i = 0; i < limit; i++) {
                final org.securechat.mobile.core.SessionCatalog.SessionSummary s = list.get(i);
                String title = s.title == null || s.title.trim().isEmpty() ? s.id : s.title.trim();
                String type = "group".equals(s.type) ? "群" : ("dm".equals(s.type) ? "私聊" : s.type);
                String subtitle = type + " · " + s.messageCount + " 条"
                        + (s.lastTimestamp > 0
                        ? " · " + android.text.format.DateFormat.format("MM-dd HH:mm", s.lastTimestamp)
                        : "");
                box.addView(actionRow(title, subtitle, v -> showSessionMessages(s.id, title)), matchWrap(6));
            }
            if (list.size() > limit) box.addView(hintText("仅显示前 " + limit + " 个会话"), matchWrap(6));
            sv.addView(box);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(340));
            slp.topMargin = dp(8);
            d.box.addView(sv, slp);
        }
        addDialogButtons(d, "关闭", null, null);
    }

    private void showSessionMessages(String key, String title) {
        java.util.List<org.securechat.mobile.core.SessionCatalog.SessionMessage> messages =
                new java.util.ArrayList<>();
        org.securechat.mobile.core.SessionCatalog catalog = null;
        try {
            catalog = new org.securechat.mobile.core.SessionCatalog(this);
            messages.addAll(catalog.listMessages(key, 120));
        } catch (Throwable e) {
            toast("读取消息失败");
            return;
        } finally {
            if (catalog != null) catalog.close();
        }
        Dlg d = createDialog("历史消息 · " + title, "这里只读查看；要收发消息请回到对应的活动会话。");
        if (messages.isEmpty()) {
            d.box.addView(hintText("没有消息。"), matchWrap(8));
        } else {
            ScrollView sv = new ScrollView(this);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            for (org.securechat.mobile.core.SessionCatalog.SessionMessage m : messages) {
                String who;
                if ("out".equals(m.direction)) who = "我";
                else if ("sys".equals(m.direction)) who = "系统";
                else if (m.authorName != null && !m.authorName.isEmpty()) who = m.authorName;
                else who = "对方";
                String time = m.timestamp > 0
                        ? android.text.format.DateFormat.format("MM-dd HH:mm", m.timestamp).toString() : "";
                TextView tv = new TextView(this);
                tv.setText(who + "  " + time + "\n" + m.text);
                tv.setTextSize(14);
                tv.setTextColor(p.text);
                tv.setLineSpacing(dp(2), 1f);
                tv.setBackground(rounded(p.field, 10));
                tv.setPadding(dp(10), dp(8), dp(10), dp(8));
                box.addView(tv, matchWrap(6));
            }
            sv.addView(box);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(360));
            slp.topMargin = dp(8);
            d.box.addView(sv, slp);
        }
        addDialogButtons(d, "关闭", null, null);
    }

    private void showI2pInfoDialog() {
        Dlg d = createDialog("Tor / I2P 自动双通道",
                "群聊和私聊都会同时尝试 Tor 和 I2P，哪条先连通就用哪条，另一条自动关闭；一路失败时自动改走另一条。"
                        + "内置 i2pd 在独立进程运行并只监听本机内部 SAM（127.0.0.1:17656），"
                        + "不需要额外安装 i2pd / Java I2P。群主开启 I2P 后，群邀请会带上群主的 I2P 地址；"
                        + "首次启动需要等待 I2P 网络引导。");
        d.box.addView(hintText("当前状态：" + i2pStatusSummary()), matchWrap(8));
        String routerStatus = I2pRouterService.readStatus(this);
        if (routerStatus != null && !routerStatus.isEmpty()) {
            d.box.addView(hintText("内置路由状态：" + routerStatus), matchWrap(6));
        }
        String b32 = controller.getMyI2pB32();
        if (b32 != null && !b32.isEmpty()) {
            d.box.addView(hintText("I2P 地址：" + b32), matchWrap(6));
        } else if (Prefs.i2pEnabled(this)) {
            d.box.addView(hintText("节点运行中时会立即尝试连接；如果节点未启动，先启动/重置会话；"
                    + "SAM 桥可用后这里会显示 I2P 地址。"), matchWrap(6));
        }
        addDialogButtons(d, "关闭", null, null);
    }

    private interface SwitchListener {
        void onChanged(android.widget.CompoundButton buttonView, boolean isChecked);
    }

    private View switchRow(String title, String subtitle, boolean checked, SwitchListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(12), dp(12));
        row.setBackground(roundedStroke(p.card, p.border, 14));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTextColor(p.text);
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(subtitle);
        s.setTextSize(12);
        s.setTextColor(p.dim);
        col.addView(s, matchWrap(2));
        row.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setThumbTintList(ColorStateList.valueOf(p.accent));
        sw.setTrackTintList(ColorStateList.valueOf(p.border));
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> l.onChanged(buttonView, isChecked));
        row.addView(sw);
        return row;
    }

    private View actionRow(String title, String subtitle, View.OnClickListener l) {
        return actionRow(title, subtitle, p.text, l);
    }

    private View actionRow(String title, String subtitle, int titleColor, View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(12), dp(14));
        row.setBackground(roundedStroke(p.card, p.border, 14));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTextColor(titleColor);
        col.addView(t);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(this);
            s.setText(subtitle);
            s.setTextSize(12);
            s.setTextColor(p.dim);
            col.addView(s, matchWrap(2));
        }
        row.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextSize(20);
        chevron.setTextColor(p.dim);
        row.addView(chevron);
        row.setClickable(true);
        row.setOnClickListener(l);
        return row;
    }

    private void cleanCache() {
        try {
            File torLog = new File(getFilesDir(), "tor.log");
            if (torLog.exists()) torLog.delete();
            deleteTree(getCacheDir());
            toast("已清理缓存");
        } catch (Throwable e) {
            toast("已清理缓存");
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    private String installedVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable e) {
            return "";
        }
    }

    private void showUpdateDialog() {
        showUpdateDialog(null, false);
    }

    private void showFoundInfo(Updater.Info info, TextView status, TextView install) {
        String notes = info.notes == null || info.notes.trim().isEmpty()
                ? "（无更新说明）" : info.notes.trim();
        status.setText("发现新版本 V" + info.versionName + "（" + info.versionCode + "）\n\n"
                + notes + "\n\n点击“下载并安装”，下载完成后由系统安装器确认。");
        install.setAlpha(1f);
    }

    private void showUpdateDialog(final Updater.Info preloaded, final boolean autoDownload) {
        if (updateDialogShowing) return;
        updateDialogShowing = true;
        final Dlg d = createDialog("检查更新", null);
        final TextView status = new TextView(this);
        status.setTextSize(13);
        status.setTextColor(p.muted);
        status.setLineSpacing(dp(2), 1f);
        status.setText("当前版本 V" + installedVersionName()
                + "\n更新源：github.com/fenglei-archive/Burrow Releases");
        d.box.addView(status, matchWrap(8));
        final ProgressBar progress = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        d.box.addView(progress, matchWrap(8));
        final Updater.Info[] found = new Updater.Info[]{preloaded};
        final boolean[] downloading = new boolean[]{false};
        final TextView install = filledButton("下载并安装", p.accent, p.onAccent);
        install.setAlpha(preloaded == null ? 0.5f : 1f);
        final Runnable doCheck = () -> {
            if (downloading[0]) return;
            status.setText("正在检查更新…");
            install.setAlpha(0.5f);
            found[0] = null;
            Updater.check(this, (info, hasUpdate, error) -> {
                if (error != null) {
                    status.setText("检查失败：" + error);
                    return;
                }
                if (!hasUpdate || info == null) {
                    status.setText("当前已是最新版本（V" + installedVersionName() + "）");
                    return;
                }
                found[0] = info;
                showFoundInfo(info, status, install);
            });
        };
        TextView check = outlineButton("立即检查", p.text, v -> doCheck.run());
        d.box.addView(check, matchWrap(12));
        d.box.addView(install, matchWrap(10));
        install.setOnClickListener(v -> {
            Updater.Info info = found[0];
            if (info == null) {
                toast("请先点“立即检查”");
                return;
            }
            if (downloading[0]) return;
            if (!Updater.canRequestPackageInstalls(this)) {
                // 下载前先索取“安装未知应用”权限；返回应用后 onResume 自动继续下载
                pendingInstallInfo = info;
                status.setText("需要允许 Burrow 安装未知应用，返回后会自动开始下载");
                d.dialog.dismiss();
                openInstallPermissionSettings();
                return;
            }
            startUpdateDownload(info, status, progress, install, downloading);
        });
        addDialogButtons(d, "关闭", null, null);
        d.dialog.setOnDismissListener(x -> updateDialogShowing = false);
        if (preloaded != null) {
            showFoundInfo(preloaded, status, install);
            if (autoDownload) install.postDelayed(install::performClick, 250L);
        } else {
            check.postDelayed(doCheck, 250L);
        }
    }

    private void openInstallPermissionSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable e) {
            pendingInstallInfo = null;
            toast("请在系统设置中允许 Burrow 安装未知应用");
        }
    }

    private void processPendingInstall() {
        Updater.Info info = pendingInstallInfo;
        if (info == null) return;
        pendingInstallInfo = null;
        boolean forced = pendingInstallForced;
        pendingInstallForced = false;
        if (Updater.canRequestPackageInstalls(this)) {
            if (forced) showForceUpdateDialog(info, true);
            else showUpdateDialog(info, true);
        } else {
            toast("未开启安装权限，无法更新");
            if (forced) {
                forceUpdateInfo = info;
                maybeShowForceUpdateDialog();
            }
        }
    }

    private void startUpdateDownload(final Updater.Info info, final TextView status,
                                     final ProgressBar progress, final TextView install,
                                     final boolean[] downloading) {
        downloading[0] = true;
        install.setAlpha(0.5f);
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(true);
        progress.setProgress(0);
        status.setText("正在下载 V" + info.versionName + "…");
        Updater.downloadAndInstall(this, info, percent -> {
            if (percent < 0) {
                progress.setIndeterminate(true);
                return;
            }
            progress.setIndeterminate(false);
            progress.setProgress(percent);
            status.setText("正在下载 V" + info.versionName + "… " + percent + "%");
        }, (file, error) -> {
            downloading[0] = false;
            if (error != null) {
                install.setAlpha(1f);
                progress.setIndeterminate(false);
                status.setText(error);
            } else {
                progress.setIndeterminate(false);
                progress.setProgress(100);
                status.setText("下载完成，已打开系统安装器");
            }
        });
    }

    /** 后台发现新稳定版时：如果在主页就立即弹窗，否则等回到主页再弹。 */
    private void onUpdateAvailable(Updater.Info info) {
        if (info == null || isFinishing() || isDestroyed()) return;
        if (info.versionCode <= Updater.installedVersionCode(this)) return;
        forceUpdateInfo = info;
        if (!inChat && "messages".equals(tab) && !settingsOpen) {
            maybeShowForceUpdateDialog();
        } else {
            pendingUpdatePrompt = info;
        }
    }

    private void maybeShowPendingUpdatePrompt() {
        Updater.Info info = pendingUpdatePrompt;
        if (info == null || isFinishing() || isDestroyed()) return;
        if (inChat || settingsOpen || !"messages".equals(tab)) return;
        pendingUpdatePrompt = null;
        if (info.versionCode <= Updater.installedVersionCode(this)) return;
        forceUpdateInfo = info;
        maybeShowForceUpdateDialog();
    }

    /** 启动时立即查一次稳定版；失败不阻塞离线使用，发现新版本则进入强制更新。 */
    private void checkForcedUpdateOnStartup() {
        if (forceUpdateChecking) return;
        forceUpdateChecking = true;
        Updater.check(this, (info, hasUpdate, error) -> {
            forceUpdateChecking = false;
            if (isFinishing() || isDestroyed()) return;
            if (error != null || !hasUpdate || info == null) return;
            if (info.versionCode <= Updater.installedVersionCode(this)) return;
            forceUpdateInfo = info;
            pendingUpdatePrompt = info;
            maybeShowForceUpdateDialog();
        });
    }

    private void maybeShowForceUpdateDialog() {
        Updater.Info info = forceUpdateInfo;
        if (info == null || isFinishing() || isDestroyed()) return;
        if (info.versionCode <= Updater.installedVersionCode(this)) {
            forceUpdateInfo = null;
            return;
        }
        if (inChat || settingsOpen || !"messages".equals(tab)) return;
        if (forceUpdateDialog != null && forceUpdateDialog.isShowing()) return;
        showForceUpdateDialog(info, false);
    }

    private void showForceUpdateDialog(final Updater.Info info, final boolean autoDownload) {
        if (info == null || isFinishing() || isDestroyed()) return;
        if (forceUpdateDialog != null && forceUpdateDialog.isShowing()) return;
        final Dlg d = createDialog("必须更新", null);
        forceUpdateDialog = d.dialog;
        d.dialog.setCancelable(false);
        d.dialog.setCanceledOnTouchOutside(false);

        final TextView status = new TextView(this);
        status.setTextSize(13);
        status.setTextColor(p.muted);
        status.setLineSpacing(dp(2), 1f);
        status.setPadding(0, 0, 0, dp(4));
        String notes = info.notes == null || info.notes.trim().isEmpty()
                ? "（无更新说明）" : info.notes.trim();
        if (notes.length() > 500) {
            notes = notes.substring(0, 500) + "\n…";
        }
        status.setText("当前版本 V" + installedVersionName()
                + "，最新稳定版 V" + info.versionName + " 已发布。\n\n"
                + notes + "\n\n此版本要求更新后才能继续使用。");
        int maxNoteHeight = Math.max(dp(120),
                getResources().getDisplayMetrics().heightPixels * 38 / 100);
        MaxHeightScrollView noteScroll = new MaxHeightScrollView(this, maxNoteHeight);
        noteScroll.setFillViewport(false);
        noteScroll.setVerticalScrollBarEnabled(true);
        noteScroll.addView(status, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        d.box.addView(noteScroll, matchWrap(8));

        final ProgressBar progress = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        d.box.addView(progress, matchWrap(8));

        final boolean[] downloading = new boolean[]{false};
        final TextView install = filledButton("立即更新", p.accent, p.onAccent);
        install.setMinWidth(dp(96));
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView exit = outlineButton("退出应用", p.text,
                v -> finishAndRemoveTask());
        buttons.addView(exit);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.leftMargin = dp(8);
        buttons.addView(install, ilp);
        d.box.addView(buttons, matchWrap(12));

        install.setOnClickListener(v -> {
            if (downloading[0]) return;
            if (!Updater.canRequestPackageInstalls(this)) {
                pendingInstallInfo = info;
                pendingInstallForced = true;
                status.setText("需要允许 Burrow 安装未知应用；授权返回后会自动继续更新。");
                d.dialog.dismiss();
                openInstallPermissionSettings();
                return;
            }
            startUpdateDownload(info, status, progress, install, downloading);
        });
        d.dialog.setOnDismissListener(x -> {
            if (forceUpdateDialog == d.dialog) forceUpdateDialog = null;
        });
        if (autoDownload) install.postDelayed(install::performClick, 300L);
    }

    private void showAboutDialog() {
        String version = "10.0.0";
        String code = "";
        try {
            android.content.pm.PackageInfo pi =
                    getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi.versionName != null) version = pi.versionName;
            code = Build.VERSION.SDK_INT >= 28
                    ? String.valueOf(pi.getLongVersionCode()) : String.valueOf(pi.versionCode);
        } catch (Throwable ignored) {}
        Dlg d = createDialog("关于 Burrow", null);
        TextView msg = new TextView(this);
        msg.setText("Burrow V" + version + (code.isEmpty() ? "" : " (" + code + ")")
                + "\n\n无账号 · 本地密钥身份（X3DH + Double Ratchet）"
                + "\n群聊与私聊支持 Tor / I2P 双通道和 Snowflake 桥，先连通的通道生效。"
                + "\n群主作为中转可读取群消息，群消息逐成员端到端加密。"
                + "\n本地数据库使用 SQLCipher 全库加密，口令由 Keystore 保护；"
                + "\n已保存的加入群在后台同步签名副本事件。");
        msg.setTextSize(14);
        msg.setTextColor(p.muted);
        msg.setLineSpacing(dp(3), 1f);
        d.box.addView(msg, matchWrap(10));
        addDialogButtons(d, "关闭", null, null);
    }

    private void confirmReset() {
        Dlg d = createDialog("重置会话", "将停止当前群聊/私聊节点并清除内存中的会话记录；身份、联系人与偏好会保留。");
        addDialogButtons(d, "取消", "重置", () -> {
            controller.reset();
            settingsOpen = false;
            inChat = false;
            tab = "messages";
            chatPeer = "";
            chatInput = null;
            chatMessagesBox = null;
            toast("已重置");
            showCurrentScreen();
            return true;
        });
    }

    /** 私聊节点在线时，允许用户带着确认停止私聊并切换到群聊。 */
    private void confirmSwitchToGroup(boolean create) {
        confirmSwitchSession(create ? "创建群聊" : "加入群聊",
                create ? this::showCreateGroupDialog : this::showJoinDialog);
    }

    private void confirmSwitchToSolo() {
        confirmSwitchSession("开启私聊", this::showSoloDialog);
    }

    /** 当前有节点时，确认停止后切换到新会话；聊天记录和联系人保留，不再要求用户先重置。 */
    private void confirmSwitchSession(String title, Runnable next) {
        if ("idle".equals(controller.getStatus())) {
            next.run();
            return;
        }
        Dlg d = createDialog(title,
                "当前已有节点在运行。Burrow 同一时间只运行一个活动节点；继续会先停止当前节点，"
                        + "聊天记录和联系人会保留，然后打开新的" + title + "。");
        addDialogButtons(d, "取消", "停止当前并继续", () -> {
            controller.reset();
            settingsOpen = false;
            inChat = false;
            tab = "messages";
            chatPeer = "";
            chatInput = null;
            chatMessagesBox = null;
            showCurrentScreen();
            next.run();
            return true;
        });
    }

    // ======================= 开始/加入/添加 对话框 =======================

    private void showMainActions() {
        final Dlg d = createDialog("操作", null);
        boolean idle = "idle".equals(controller.getStatus());
        d.box.addView(menuItem(idle ? "创建群聊（我来当群主）" : "创建群聊（切换会话）", p.text, v -> {
            d.dialog.dismiss();
            confirmSwitchToGroup(true);
        }));
        d.box.addView(menuItem(idle ? "加入别人的群聊" : "加入别人的群聊（切换会话）", p.text, v -> {
            d.dialog.dismiss();
            confirmSwitchToGroup(false);
        }));
        d.box.addView(menuItem(idle ? "开启私聊（加好友）" : "开启私聊（切换会话）", p.text, v -> {
            d.dialog.dismiss();
            confirmSwitchToSolo();
        }));
        if (!idle) {
            d.box.addView(menuItem("分享我的名片", p.text, v -> {
                d.dialog.dismiss();
                String onion = controller.getMyOnion();
                if (onion == null || onion.isEmpty()) onion = controller.getInviteOnion();
                showCardPreview(onion == null ? "" : onion, controller.getMyFingerprint());
            }));
            d.box.addView(menuItem("重置会话", p.danger, v -> {
                d.dialog.dismiss();
                confirmReset();
            }));
        }
        d.box.addView(menuItem("新手指引", p.accent, v -> {
            d.dialog.dismiss();
            showOnboardingDialog();
        }));
        d.box.addView(menuItem("取消", p.muted, v -> d.dialog.dismiss()));
    }

    private TextView menuItem(String label, int color, View.OnClickListener l) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(16);
        tv.setTextColor(color);
        tv.setPadding(dp(10), dp(13), dp(10), dp(13));
        tv.setBackground(rounded(p.field, 10));
        tv.setClickable(true);
        tv.setLayoutParams(matchWrap(8));
        tv.setOnClickListener(l);
        return tv;
    }

    private EditText dialogEdit(String hint, String value, LinearLayout box) {
        EditText e = editField(hint, value);
        box.addView(e, matchWrap(10));
        return e;
    }

    private android.widget.CheckBox dialogCheck(String label, boolean checked, LinearLayout box) {
        android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setText(label);
        cb.setTextSize(14);
        cb.setTextColor(p.text);
        cb.setChecked(checked);
        cb.setButtonTintList(ColorStateList.valueOf(p.accent));
        box.addView(cb, matchWrap(8));
        return cb;
    }

    private void showCreateGroupDialog() {
        Dlg d = createDialog("创建群组（群主节点）", "群主手机会作为常驻节点保持在线，成员用邀请加入。");
        EditText name = dialogEdit("你的昵称（群内显示）", Prefs.nickname(this), d.box);
        android.widget.CheckBox bridge = dialogCheck("使用 Snowflake 桥（穿越网络封锁）", Prefs.useBridge(this), d.box);
        addDialogButtons(d, "取消", "创建", () -> {
            String nm = name.getText().toString().trim();
            if (nm.isEmpty()) {
                toast("请填写昵称");
                return false;
            }
            Prefs.setNickname(this, nm);
            Prefs.setUseBridge(this, bridge.isChecked());
            String err = controller.startHost(nm, bridge.isChecked());
            if (err != null) {
                toast(err);
                return false;
            }
            tab = "messages";
            settingsOpen = false;
            showCurrentScreen();
            return true;
        });
    }

    private void showJoinDialog() {
        showJoinDialog("", "", "");
    }

    private void showJoinDialog(String preOnion, String preFpr) {
        showJoinDialog(preOnion, preFpr, "");
    }

    private void showJoinDialog(String preOnion, String preFpr, String preI2p) {
        Dlg d = createDialog("加入群组",
                "打开对话框时会自动识别剪贴板里的群邀请：Tor 洋葱地址、身份指纹和 I2P 地址（完整地址或 B32）。");
        EditText name = dialogEdit("你的昵称（群内显示）", Prefs.nickname(this), d.box);
        EditText onion = dialogEdit("群主邀请里的洋葱地址 xxxx.onion", "", d.box);
        onion.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText fpr = dialogEdit("群主邀请里的身份指纹", "", d.box);
        EditText groupI2p = dialogEdit("群主 I2P 地址（完整地址或 B32，可选）", "", d.box);
        groupI2p.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        android.widget.CheckBox bridge = dialogCheck("使用 Snowflake 桥（穿越网络封锁）", Prefs.useBridge(this), d.box);

        boolean fromQr = false;
        if (preOnion != null && !preOnion.isEmpty()) {
            onion.setText(preOnion);
            fromQr = true;
        }
        if (preFpr != null && !preFpr.isEmpty()) {
            fpr.setText(preFpr);
            fromQr = true;
        }
        if (preI2p != null && !preI2p.isEmpty()) {
            groupI2p.setText(preI2p);
            fromQr = true;
        }
        boolean found = fromQr;
        if (!fromQr) {
            String clip = clipboardText();
            String[] parsed = InviteParser.parse(clip);
            if (!parsed[0].isEmpty()) {
                onion.setText(parsed[0]);
                found = true;
            }
            if (!parsed[1].isEmpty()) {
                fpr.setText(parsed[1]);
                found = true;
            }
            String clipI2p = InviteParser.parseI2p(clip);
            if (!clipI2p.isEmpty()) {
                groupI2p.setText(clipI2p);
                found = true;
            }
        }
        if (found) {
            TextView hint = new TextView(this);
            hint.setText(fromQr ? "已从二维码识别群邀请，可直接检查后加入" : "已从剪贴板识别邀请，可直接检查后加入");
            hint.setTextSize(12);
            hint.setTextColor(p.accent);
            d.box.addView(hint, matchWrap(4));
        }

        addDialogButtons(d, "取消", "加入", () -> {
            String nm = name.getText().toString().trim();
            if (nm.isEmpty()) {
                toast("请填写昵称");
                return false;
            }
            String on = onion.getText().toString().trim().toLowerCase(Locale.ROOT);
            if (!on.endsWith(".onion") || on.length() != 62) {
                toast("请填写完整的 v3 .onion 地址");
                return false;
            }
            String fp = InviteParser.normalizeFpr(fpr.getText().toString());
            if (fp == null) {
                toast("身份指纹格式：xxxx-xxxx-xxxx-xxxx");
                return false;
            }
            String i2pRaw = groupI2p.getText().toString().trim();
            String i2pDest = I2pSam.sanitizeDestination(i2pRaw);
            if (!i2pRaw.isEmpty() && i2pDest.isEmpty()) {
                toast("I2P 地址格式无效");
                return false;
            }
            Prefs.setNickname(this, nm);
            Prefs.setUseBridge(this, bridge.isChecked());
            String err = controller.startJoin(on, fp, nm, bridge.isChecked(), i2pDest);
            if (err != null) {
                toast(err);
                return false;
            }
            tab = "messages";
            settingsOpen = false;
            showCurrentScreen();
            return true;
        });
    }

    private void showSoloDialog() {
        Dlg d = createDialog("开启个人私聊节点", "开启后生成你的名片（洋葱地址 + 指纹）；双方互相添加名片即可一对一私聊。");
        EditText name = dialogEdit("你的昵称（名片显示）", Prefs.nickname(this), d.box);
        android.widget.CheckBox bridge = dialogCheck("使用 Snowflake 桥（穿越网络封锁）", Prefs.useBridge(this), d.box);
        addDialogButtons(d, "取消", "开启", () -> {
            String nm = name.getText().toString().trim();
            if (nm.isEmpty()) {
                toast("请填写昵称");
                return false;
            }
            Prefs.setNickname(this, nm);
            Prefs.setUseBridge(this, bridge.isChecked());
            String err = controller.startSolo(nm, bridge.isChecked());
            if (err != null) {
                toast(err);
                return false;
            }
            tab = "messages";
            settingsOpen = false;
            showCurrentScreen();
            return true;
        });
    }

    private void showAddContactDialog() {
        showAddContactDialog("", "", "", "");
    }

    private void showAddContactDialog(String preName, String preOnion, String preFpr, String preI2p) {
        Dlg d = createDialog("添加私聊联系人",
                "打开对话框时会自动识别剪贴板里的 Tor 洋葱地址、身份指纹和 I2P 地址（完整目的地址或 .b32.i2p）。"
                        + "添加后直接发一条消息即可；对方在线收到后会自动把你加入联系人，不需要对方先扫你的码。");
        EditText name = dialogEdit("对方昵称", "", d.box);
        EditText onion = dialogEdit("对方的洋葱地址 xxxx.onion", "", d.box);
        onion.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText fpr = dialogEdit("对方的身份指纹", "", d.box);
        EditText i2p = dialogEdit("对方的 I2P 地址（完整地址或 B32，可选）", "", d.box);
        i2p.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

        boolean fromQr = false;
        if (preName != null && !preName.isEmpty()) {
            name.setText(preName);
            fromQr = true;
        }
        if (preOnion != null && !preOnion.isEmpty()) {
            onion.setText(preOnion);
            fromQr = true;
        }
        if (preFpr != null && !preFpr.isEmpty()) {
            fpr.setText(preFpr);
            fromQr = true;
        }
        if (preI2p != null && !preI2p.isEmpty()) {
            i2p.setText(preI2p);
            fromQr = true;
        }
        boolean found = fromQr;
        if (!fromQr) {
            String clip = clipboardText();
            String[] parsed = InviteParser.parse(clip);
            if (!parsed[0].isEmpty()) {
                onion.setText(parsed[0]);
                found = true;
            }
            if (!parsed[1].isEmpty()) {
                fpr.setText(parsed[1]);
                found = true;
            }
            String clipI2p = InviteParser.parseI2p(clip);
            if (!clipI2p.isEmpty()) {
                i2p.setText(clipI2p);
                found = true;
            }
        }
        if (found) {
            TextView hint = new TextView(this);
            hint.setText(fromQr ? "已从二维码识别私聊名片，可检查后添加" : "已从剪贴板识别邀请，可检查后添加");
            hint.setTextSize(12);
            hint.setTextColor(p.accent);
            d.box.addView(hint, matchWrap(4));
        }

        addDialogButtons(d, "取消", "添加并握手", () -> {
            String err = controller.addContact(name.getText().toString(),
                    onion.getText().toString(), fpr.getText().toString(),
                    i2p.getText().toString());
            if (err != null) {
                toast(err);
                return false;
            }
            String id = InviteParser.normalizeFpr(fpr.getText().toString());
            if (id != null) {
                openChat(id);
                String hs = controller.send(GroupController.HANDSHAKE_PREFIX);
                if (hs != null) {
                    toast("已添加联系人；握手申请暂未发出：" + hs);
                } else {
                    toast("已添加联系人，握手申请已发送");
                }
            } else {
                toast("已添加联系人");
                showCurrentScreen();
            }
            return true;
        });
    }

    private String clipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return null;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            CharSequence cs = clip.getItemAt(0).coerceToText(this);
            return cs == null ? null : cs.toString();
        } catch (Throwable e) {
            return null;
        }
    }

    // ======================= 通用对话框 =======================

    private interface DialogAction {
        boolean run();
    }

    /** 限制最大高度的 ScrollView，用于更新说明，保证底部按钮始终可见。 */
    private static class MaxHeightScrollView extends ScrollView {
        final int maxHeight;
        MaxHeightScrollView(Context context, int maxHeight) {
            super(context);
            this.maxHeight = maxHeight;
        }
        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int limit = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, limit);
        }
    }

    private static class Dlg {
        Dialog dialog;
        LinearLayout box;
    }

    private Dlg createDialog(String title, String message) {
        Dialog dialog = new Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(p.card);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), p.border);
        box.setBackground(bg);
        if (title != null) {
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextSize(18);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(p.text);
            box.addView(t);
        }
        if (message != null && !message.isEmpty()) {
            TextView m = new TextView(this);
            m.setText(message);
            m.setTextSize(13);
            m.setTextColor(p.muted);
            m.setLineSpacing(dp(2), 1f);
            box.addView(m, matchWrap(8));
        }
        dialog.setContentView(box);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            DisplayMetrics dm = getResources().getDisplayMetrics();
            dialog.getWindow().setLayout((int) (dm.widthPixels - dp(32)),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        Dlg d = new Dlg();
        d.dialog = dialog;
        d.box = box;
        return d;
    }

    private void addDialogButtons(Dlg d, String cancelLabel, String okLabel, DialogAction onOk) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        if (okLabel != null && onOk != null) {
            TextView ok = filledButton(okLabel, p.accent, p.onAccent);
            ok.setOnClickListener(v -> {
                if (onOk.run()) d.dialog.dismiss();
            });
            row.addView(ok);
        }
        TextView cancel = textButton(cancelLabel == null ? "关闭" : cancelLabel, p.muted,
                v -> d.dialog.dismiss());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(8);
        row.addView(cancel, clp);
        d.box.addView(row, matchWrap(12));
    }

    // ======================= 会话全屏页 =======================

    private void openChat(String peerId) {
        if (peerId == null) peerId = "";
        if (peerId.isEmpty()) {
            controller.openGroupChat();
        } else {
            String err = controller.openDm(peerId);
            if (err != null) {
                toast(err);
                return;
            }
        }
        chatPeer = peerId;
        inChat = true;
        settingsOpen = false;
        chatInput = null;
        chatMessagesBox = null;
        chatScroll = null;
        chatTitleView = null;
        showCurrentScreen();
        controller.setUiState(true, currentChatKey());
    }

    private void closeChat() {
        inChat = false;
        chatPeer = "";
        chatInput = null;
        chatMessagesBox = null;
        chatScroll = null;
        chatTitleView = null;
        controller.setUiState(true, null);
        showCurrentScreen();
    }

    private void handleOpenChatIntent(Intent intent) {
        if (intent == null) return;
        if (intent.getBooleanExtra(Updater.EXTRA_OPEN_UPDATE, false)) {
            intent.removeExtra(Updater.EXTRA_OPEN_UPDATE);
            Updater.Info pending = Updater.takePendingUpdate(this);
            if (pending != null) {
                forceUpdateInfo = pending;
                pendingUpdatePrompt = pending;
                maybeShowForceUpdateDialog();
            } else {
                checkForcedUpdateOnStartup();
            }
        }
        String key = intent.getStringExtra(EXTRA_OPEN_CHAT);
        if (key == null || key.isEmpty()) return;
        intent.removeExtra(EXTRA_OPEN_CHAT);
        pendingOpenChat = key;
        attemptPendingOpen();
    }

    /** 通知点击可能在会话/成员加载完成前到达，等数据就绪后再打开对应会话。 */
    private void attemptPendingOpen() {
        if (pendingOpenChat == null) return;
        String key = pendingOpenChat;
        if (key.startsWith("group:")) {
            String mode = controller.getMode();
            if ("host".equals(mode) || "join".equals(mode)) {
                pendingOpenChat = null;
                openChat("");
            }
        } else {
            if (findMember(key) != null) {
                pendingOpenChat = null;
                openChat(key);
            } else if ("idle".equals(controller.getStatus())) {
                pendingOpenChat = null;
            }
        }
    }

    private String currentChatKey() {
        return chatPeer.isEmpty() ? controller.getGroupKey() : chatPeer;
    }

    private String chatTitle() {
        String title;
        if (chatPeer.isEmpty()) {
            title = controller.getGroupTitle();
        } else {
            String n = null;
            for (GroupController.MemberInfo m : controller.getPeopleList()) {
                if (m.id.equals(chatPeer)) {
                    n = m.name;
                    break;
                }
            }
            title = (n == null || n.isEmpty()) ? "私聊" : n;
        }
        if (Prefs.isMuted(this, currentChatKey())) title = title + " 🔕";
        return title;
    }

    private View buildChatScreen() {
        chatScrollInitialized = false;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(p.bg);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(p.bg);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.addView(barButton("‹", v -> closeChat()),
                new LinearLayout.LayoutParams(dp(44), dp(44)));
        chatHeaderAvatar = new AvatarView(this);
        LinearLayout.LayoutParams halp = new LinearLayout.LayoutParams(dp(34), dp(34));
        halp.leftMargin = dp(2);
        halp.rightMargin = dp(6);
        bar.addView(chatHeaderAvatar, halp);
        chatTitleView = new TextView(this);
        chatTitleView.setTextSize(17);
        chatTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        chatTitleView.setTextColor(p.text);
        chatTitleView.setSingleLine(true);
        chatTitleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(2);
        bar.addView(chatTitleView, tlp);
        bar.addView(barButton("⋮", v -> showChatMenu()),
                new LinearLayout.LayoutParams(dp(44), dp(44)));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        View divider = new View(this);
        divider.setBackgroundColor(p.divider);
        root.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        chatScroll = new ScrollView(this);
        chatScroll.setBackgroundColor(p.bg);
        chatScroll.setFillViewport(true);
        chatMessagesBox = new LinearLayout(this);
        chatMessagesBox.setOrientation(LinearLayout.VERTICAL);
        chatMessagesBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        chatScroll.addView(chatMessagesBox, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(chatScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        View inputDivider = new View(this);
        inputDivider.setBackgroundColor(p.divider);
        root.addView(inputDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout inputBar = new LinearLayout(this);
        inputBar.setOrientation(LinearLayout.HORIZONTAL);
        inputBar.setGravity(Gravity.CENTER_VERTICAL);
        inputBar.setBackgroundColor(p.topBar);
        inputBar.setPadding(dp(10), dp(8), dp(10), dp(8));

        TextView attach = barButton("＋", v -> pickChatImage());
        attach.setContentDescription("发送图片");
        inputBar.addView(attach, new LinearLayout.LayoutParams(dp(40), dp(40)));

        chatInput = new EditText(this);
        chatInput.setHint("输入消息，或点＋发图片");
        chatInput.setTextColor(p.text);
        chatInput.setHintTextColor(p.dim);
        chatInput.setTextSize(15);
        chatInput.setSingleLine(true);
        chatInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        chatInput.setInputType(InputType.TYPE_CLASS_TEXT);
        chatInput.setPadding(dp(14), dp(10), dp(14), dp(10));
        chatInput.setBackground(rounded(p.field, 20));
        chatInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                doSend();
                return true;
            }
            return false;
        });
        chatInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) scrollChatToBottomSoon();
        });
        chatInput.setOnClickListener(v -> scrollChatToBottomSoon());
        chatScroll.addOnLayoutChangeListener((v, left, top, right, bottom,
                                              oldLeft, oldTop, oldRight, oldBottom) -> {
            // 软键盘以 adjustResize 缩短滚动区时，保持输入框和最新消息可见。
            if (chatInput != null && chatInput.hasFocus()
                    && (bottom - top) < (oldBottom - oldTop)) {
                scrollChatToBottomSoon();
            }
        });
        inputBar.addView(chatInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView send = filledButton("发送", p.accent, p.onAccent);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        send.setOnClickListener(v -> doSend());
        inputBar.addView(send, slp);
        root.addView(inputBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private void scrollChatToBottomSoon() {
        final ScrollView scroll = chatScroll;
        if (scroll == null) return;
        scroll.postDelayed(() -> {
            if (chatScroll != scroll) return;
            scroll.fullScroll(View.FOCUS_DOWN);
            scroll.postDelayed(() -> {
                if (chatScroll == scroll) scroll.fullScroll(View.FOCUS_DOWN);
            }, 300L);
            scroll.postDelayed(() -> {
                if (chatScroll == scroll) scroll.fullScroll(View.FOCUS_DOWN);
            }, 650L);
        }, 60L);
    }

    private void doSend() {
        if (chatInput == null) return;
        String text = chatInput.getText().toString();
        if (text.trim().isEmpty()) return;
        String err = controller.send(text);
        if (err != null) {
            toast(err);
            return;
        }
        chatInput.setText("");
    }

    private void pickChatImage() {
        if (!inChat) return;
        pendingChatImagePeer = chatPeer;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                Intent pick = new Intent(MediaStore.ACTION_PICK_IMAGES);
                pick.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 1);
                startActivityForResult(pick, REQ_PICK_CHAT_IMAGE);
            } else {
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.setType("image/*");
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(Intent.createChooser(pick, "选择图片"),
                        REQ_PICK_CHAT_IMAGE);
            }
        } catch (Throwable e) {
            try {
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.setType("image/*");
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(Intent.createChooser(pick, "选择图片"),
                        REQ_PICK_CHAT_IMAGE);
            } catch (Throwable e2) {
                pendingChatImagePeer = null;
                toast("没有可用的图片选择器");
            }
        }
    }

    /** 在后台把相册图片压成适合文本分块传输的 JPEG，再交给当前聊天发送。 */
    private void importChatImage(final Uri uri, final String targetPeer) {
        toast("正在处理图片…");
        new Thread(() -> {
            try {
                byte[] raw = readUriBytes(uri, 30 * 1024 * 1024);
                Bitmap bmp = decodeChatBitmap(raw);
                if (bmp == null) throw new Exception("图片解码失败");
                byte[] jpeg = compressChatImage(bmp);
                if (jpeg == null || jpeg.length == 0) throw new Exception("图片压缩失败");
                final String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!inChat || chatPeer == null || !chatPeer.equals(targetPeer)) {
                        toast("聊天已切换，已取消发送");
                        return;
                    }
                    sendChatImageBase64(b64);
                });
            } catch (Throwable e) {
                runOnUiThread(() -> toast("图片读取失败"));
            }
        }, "sc-chat-image").start();
    }

    private byte[] readUriBytes(Uri uri, int maxBytes) throws Exception {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("无法打开图片");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) throw new Exception("图片过大");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private Bitmap decodeChatBitmap(byte[] raw) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxSide / sample > 1800) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (b == null) return null;
            try {
                ExifInterface exif = new ExifInterface(new ByteArrayInputStream(raw));
                int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL);
                Matrix m = new Matrix();
                switch (o) {
                    case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90); break;
                    case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); break;
                    case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); break;
                    case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1, 1); break;
                    case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.postScale(1, -1); break;
                    case ExifInterface.ORIENTATION_TRANSPOSE:
                        m.postRotate(90); m.postScale(-1, 1); break;
                    case ExifInterface.ORIENTATION_TRANSVERSE:
                        m.postRotate(270); m.postScale(-1, 1); break;
                    default: break;
                }
                if (!m.isIdentity()) {
                    Bitmap rotated = Bitmap.createBitmap(b, 0, 0, b.getWidth(),
                            b.getHeight(), m, true);
                    if (rotated != b) b.recycle();
                    b = rotated;
                }
            } catch (Throwable ignored) {}
            int w = b.getWidth();
            int h = b.getHeight();
            int side = Math.max(w, h);
            if (side > 1280) {
                float sc = 1280f / side;
                Bitmap scaled = Bitmap.createScaledBitmap(b,
                        Math.max(1, Math.round(w * sc)),
                        Math.max(1, Math.round(h * sc)), true);
                if (scaled != b) b.recycle();
                b = scaled;
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    private byte[] compressChatImage(Bitmap source) {
        if (source == null) return null;
        Bitmap b = source;
        int quality = 82;
        byte[] data = null;
        for (int i = 0; i < 8; i++) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, quality, out);
            data = out.toByteArray();
            if (data.length <= 150 * 1024) break;
            if (quality > 55) {
                quality -= 10;
                continue;
            }
            int w = b.getWidth();
            int h = b.getHeight();
            if (Math.max(w, h) <= 320) break;
            int nw = Math.max(1, Math.round(w * 0.8f));
            int nh = Math.max(1, Math.round(h * 0.8f));
            Bitmap scaled = Bitmap.createScaledBitmap(b, nw, nh, true);
            if (scaled != b) b.recycle();
            b = scaled;
            quality = 72;
        }
        return data;
    }

    private void sendChatImageBase64(String b64) {
        if (b64 == null || b64.isEmpty()) return;
        int chunkSize = GroupController.IMAGE_CHUNK_SIZE;
        int total = (b64.length() + chunkSize - 1) / chunkSize;
        if (total < 1 || total > 32) {
            toast("图片过大，请选择更小的图片");
            return;
        }
        final String id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final String targetActive = controller.getActiveChatId();
        final String targetMode = controller.getMode();
        final String source = b64;
        // 分块发送会连续加密/落库；放到后台线程，避免点击发图后主界面卡住。
        new Thread(() -> {
            for (int i = 1; i <= total; i++) {
                if (!targetActive.equals(controller.getActiveChatId())
                        || !targetMode.equals(controller.getMode())) {
                    runOnUiThread(() -> toast("聊天已切换，图片发送已取消"));
                    return;
                }
                int from = (i - 1) * chunkSize;
                int to = Math.min(source.length(), from + chunkSize);
                String chunk = source.substring(from, to);
                String text = GroupController.IMAGE_CHUNK_PREFIX + id + ":" + i + ":"
                        + total + "]]" + chunk;
                String err = controller.send(text);
                if (err != null) {
                    final String message = err;
                    runOnUiThread(() -> toast("发送图片失败：" + message));
                    return;
                }
            }
            runOnUiThread(() -> toast("图片已发送"));
        }, "sc-image-send").start();
    }

    private void renderChat() {
        if (chatMessagesBox == null || chatTitleView == null) return;
        boolean wasNearBottom = !chatScrollInitialized || isChatNearBottom();
        final int oldScrollY = chatScroll == null ? 0 : chatScroll.getScrollY();
        controller.markRead(chatPeer);
        chatTitleView.setText(chatTitle());
        if (chatHeaderAvatar != null) {
            if (chatPeer == null || chatPeer.isEmpty()) {
                chatHeaderAvatar.setSeed(controller.getGroupKey(), "群", true);
            } else {
                GroupController.MemberInfo mi = findMember(chatPeer);
                if (mi != null) {
                    applyAvatarSpec(chatHeaderAvatar, mi.avatar, mi.id, mi.name, false);
                }
                else chatHeaderAvatar.setSeed(chatPeer, "联系人", false);
            }
        }
        chatMessagesBox.removeAllViews();
        List<GroupController.Message> rawMessages = controller.getMessages();
        List<GroupController.Message> msgs = collapseImageMessages(rawMessages);
        if (msgs.isEmpty()) {
            chatMessagesBox.addView(emptyHint(chatPeer.isEmpty()
                    ? "还没有群消息，发送第一条消息吧"
                    : "还没有消息，发送第一条消息吧"));
        }
        long lastLabelTs = 0;
        for (GroupController.Message m : msgs) {
            if (!"sys".equals(m.dir) && m.ts > 0) {
                if (lastLabelTs == 0 || m.ts - lastLabelTs > 5 * 60 * 1000L) {
                    TextView tl = new TextView(this);
                    tl.setText(formatChatTime(m.ts));
                    tl.setTextSize(11);
                    tl.setTextColor(p.dim);
                    tl.setGravity(Gravity.CENTER);
                    tl.setPadding(0, dp(8), 0, dp(4));
                    chatMessagesBox.addView(tl, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    lastLabelTs = m.ts;
                }
            }
            chatMessagesBox.addView(messageView(m));
        }
        chatScrollInitialized = true;
        final ScrollView scroll = chatScroll;
        if (scroll != null) {
            scroll.post(() -> {
                if (wasNearBottom) scroll.fullScroll(View.FOCUS_DOWN);
                else scroll.scrollTo(0, oldScrollY);
            });
        }
    }

    private boolean isChatNearBottom() {
        if (chatScroll == null) return true;
        View child = chatScroll.getChildAt(0);
        if (child == null) return true;
        int viewport = chatScroll.getHeight()
                - chatScroll.getPaddingTop() - chatScroll.getPaddingBottom();
        if (viewport <= 0) return true;
        int maxScroll = Math.max(0, child.getHeight() - viewport);
        return chatScroll.getScrollY() >= maxScroll - dp(64);
    }

    /** 把同一张图片的多个传输分块合并成一条图片消息；缺块时先显示接收占位。 */
    private List<GroupController.Message> collapseImageMessages(
            List<GroupController.Message> raw) {
        Map<String, List<GroupController.Message>> byImage = new LinkedHashMap<>();
        if (raw != null) {
            for (GroupController.Message m : raw) {
                String[] c = GroupController.parseImageChunk(m.text);
                if (c == null) continue;
                List<GroupController.Message> list = byImage.get(c[0]);
                if (list == null) {
                    list = new ArrayList<>();
                    byImage.put(c[0], list);
                }
                list.add(m);
            }
        }
        List<GroupController.Message> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (raw != null) {
            for (GroupController.Message m : raw) {
                String[] c = GroupController.parseImageChunk(m.text);
                if (c == null) {
                    out.add(m);
                    continue;
                }
                String id = c[0];
                if (!seen.add(id)) continue;
                List<GroupController.Message> parts = byImage.get(id);
                int total = 0;
                if (parts != null) {
                    for (GroupController.Message p : parts) {
                        String[] pc = GroupController.parseImageChunk(p.text);
                        if (pc != null) {
                            try { total = Math.max(total, Integer.parseInt(pc[2])); }
                            catch (Exception ignored) {}
                        }
                    }
                }
                String[] data = new String[Math.max(0, total) + 1];
                int have = 0;
                if (parts != null && total > 0) {
                    for (GroupController.Message p : parts) {
                        String[] pc = GroupController.parseImageChunk(p.text);
                        if (pc == null) continue;
                        try {
                            int idx = Integer.parseInt(pc[1]);
                            if (idx > 0 && idx <= total && data[idx] == null) {
                                data[idx] = pc[3];
                                have++;
                            }
                        } catch (Exception ignored) {}
                    }
                }
                boolean complete = total > 0 && have == total;
                String syntheticText;
                if (complete) {
                    StringBuilder sb = new StringBuilder(GroupController.IMAGE_PREFIX);
                    for (int i = 1; i <= total; i++) sb.append(data[i]);
                    syntheticText = sb.toString();
                } else {
                    syntheticText = GroupController.IMAGE_PENDING_PREFIX
                            + "图片接收中（" + have + "/" + total + "）";
                }
                String syntheticId = m.id;
                if ("out".equals(m.dir) && parts != null) {
                    for (GroupController.Message part : parts) {
                        if (controller.isOutboxPending(part.id)) {
                            syntheticId = part.id;
                            break;
                        }
                    }
                }
                out.add(new GroupController.Message(m.dir, m.from, m.fromId,
                        syntheticText, m.ts, syntheticId, m.read));
            }
        }
        return out;
    }

    private View messageView(GroupController.Message m) {
        if ("sys".equals(m.dir)) {
            TextView sys = new TextView(this);
            sys.setText(m.text);
            sys.setTextSize(12);
            sys.setTextColor(p.dim);
            sys.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(8);
            slp.bottomMargin = dp(8);
            sys.setLayoutParams(slp);
            return sys;
        }
        boolean out = "out".equals(m.dir);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity((out ? Gravity.END : Gravity.START) | Gravity.BOTTOM);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(6);
        rowLp.bottomMargin = dp(3);
        row.setLayoutParams(rowLp);

        String senderName = m.from == null ? "" : m.from;
        if (!out && senderName.isEmpty()) {
            if (!chatPeer.isEmpty()) {
                GroupController.MemberInfo mi = findMember(chatPeer);
                if (mi != null) senderName = mi.name;
            } else if (m.fromId != null && !m.fromId.isEmpty()) {
                GroupController.MemberInfo mi = findMember(m.fromId);
                if (mi != null) senderName = mi.name;
            }
        }
        if (out) {
            String mine = controller.getMyName();
            senderName = (mine == null || mine.isEmpty()) ? "我" : mine;
        } else if (senderName.isEmpty()) {
            senderName = "联系人";
        }

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(senderName);
        name.setTextSize(11);
        name.setTextColor(out ? p.dim : p.accent);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setPadding(dp(4), 0, dp(4), dp(2));
        if (out) name.setGravity(Gravity.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (out) nameLp.gravity = Gravity.END;
        col.addView(name, nameLp);

        View bubble = buildMessageBubble(m, out);
        LinearLayout.LayoutParams bubbleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (out) bubbleLp.gravity = Gravity.END;
        col.addView(bubble, bubbleLp);
        if (out && controller.isOutboxPending(m.id)) {
            TextView pending = new TextView(this);
            pending.setText("发送中…");
            pending.setTextSize(10);
            pending.setTextColor(p.dim);
            pending.setGravity(Gravity.END);
            pending.setPadding(dp(4), dp(2), dp(4), 0);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.gravity = Gravity.END;
            col.addView(pending, plp);
        }

        AvatarView av = new AvatarView(this);
        if (out) {
            bindSelfAvatarForMessage(av);
        } else {
            String aid = (m.fromId != null && !m.fromId.isEmpty())
                    ? m.fromId : (chatPeer == null ? "" : chatPeer);
            String seed = aid.isEmpty()
                    ? (m.from != null && !m.from.isEmpty() ? m.from : senderName) : aid;
            applyAvatarSpec(av, controller.getAvatarFor(aid), seed, senderName, false);
        }
        LinearLayout.LayoutParams avlp = new LinearLayout.LayoutParams(dp(34), dp(34));
        if (out) {
            row.addView(col);
            avlp.leftMargin = dp(8);
            row.addView(av, avlp);
        } else {
            avlp.rightMargin = dp(8);
            row.addView(av, avlp);
            row.addView(col);
        }
        return row;
    }

    private View buildMessageBubble(GroupController.Message m, boolean out) {
        String text = m.text == null ? "" : m.text;
        if (text.startsWith(GroupController.HANDSHAKE_PREFIX)) {
            TextView tv = new TextView(this);
            tv.setText(out ? "已发送握手申请" : "对方请求建立私聊");
            tv.setTextSize(13);
            tv.setTextColor(p.dim);
            tv.setPadding(dp(12), dp(8), dp(12), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(16));
            bg.setColor(p.card);
            tv.setBackground(bg);
            return tv;
        }
        if (text.startsWith(GroupController.IMAGE_PENDING_PREFIX)) {
            TextView tv = new TextView(this);
            tv.setText(text.substring(GroupController.IMAGE_PENDING_PREFIX.length()));
            tv.setTextSize(14);
            tv.setTextColor(p.dim);
            tv.setPadding(dp(12), dp(9), dp(12), dp(9));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(16));
            bg.setColor(out ? p.outBubble : p.inBubble);
            tv.setBackground(bg);
            return tv;
        }
        if (text.startsWith(GroupController.IMAGE_PREFIX)) {
            String key = text.length() + ":" + text.hashCode();
            Bitmap bmp = chatImageCache.get(key);
            if (bmp == null) {
                try {
                    byte[] bytes = Base64.decode(
                            text.substring(GroupController.IMAGE_PREFIX.length()),
                            Base64.DEFAULT);
                    bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                } catch (Throwable ignored) {}
                if (bmp != null) chatImageCache.put(key, bmp);
            }
            if (bmp != null) {
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(bmp);
                iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setMaxWidth(dp(240));
                iv.setMaxHeight(dp(320));
                iv.setPadding(dp(3), dp(3), dp(3), dp(3));
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(16));
                bg.setColor(out ? p.outBubble : p.inBubble);
                iv.setBackground(bg);
                final Bitmap shown = bmp;
                iv.setOnClickListener(v -> showImageViewer(shown));
                return iv;
            }
            text = "[图片损坏]";
        }
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15);
        tv.setTextColor(out ? p.outText : p.inText);
        tv.setPadding(dp(12), dp(9), dp(12), dp(9));
        int maxW = Math.max(dp(120),
                getResources().getDisplayMetrics().widthPixels - dp(136));
        tv.setMaxWidth(maxW);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(out ? p.outBubble : p.inBubble);
        tv.setBackground(bg);
        return tv;
    }

    private void showImageViewer(Bitmap bmp) {
        if (bmp == null) return;
        Dlg d = createDialog("图片", null);
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(bmp);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int maxH = Math.min(dp(520),
                getResources().getDisplayMetrics().heightPixels - dp(220));
        iv.setMaxHeight(Math.max(dp(180), maxH));
        d.box.addView(iv, matchWrap(4));
        addDialogButtons(d, "关闭", null, null);
    }

    private void showChatMenu() {
        Dlg d = createDialog(chatTitle(), null);
        GroupController.MemberInfo info = chatPeer.isEmpty() ? null : findMember(chatPeer);
        if (info != null) {
            TextView msg = new TextView(this);
            msg.setText("指纹：" + info.id + "\n洋葱地址：" + (info.onion.isEmpty() ? "未公开" : info.onion));
            msg.setTextSize(13);
            msg.setTextColor(p.muted);
            msg.setTypeface(Typeface.MONOSPACE);
            msg.setTextIsSelectable(true);
            msg.setLineSpacing(dp(3), 1f);
            d.box.addView(msg, matchWrap(10));
        } else if (chatPeer.isEmpty()) {
            TextView msg = new TextView(this);
            msg.setText("群聊 · 群主作为中转，消息逐成员端到端加密。");
            msg.setTextSize(13);
            msg.setTextColor(p.muted);
            d.box.addView(msg, matchWrap(10));
        }
        final String muteKey = currentChatKey();
        final boolean muted = Prefs.isMuted(this, muteKey);
        if (!chatPeer.isEmpty()) {
            d.box.addView(menuItem("重新发送握手申请", p.text, v -> {
                d.dialog.dismiss();
                String err = controller.send(GroupController.HANDSHAKE_PREFIX);
                if (err != null) toast("握手申请未发出：" + err);
                else toast("握手申请已发送");
            }));
        }
        d.box.addView(menuItem(muted ? "关闭消息免打扰" : "开启消息免打扰", p.text, v -> {
            Prefs.setMuted(this, muteKey, !muted);
            d.dialog.dismiss();
            toast(muted ? "已关闭免打扰" : "已开启免打扰：仍会收消息和未读，但不弹通知");
            if (inChat) renderChat();
            else showCurrentScreen();
        }));
        d.box.addView(menuItem("重置会话", p.danger, v -> {
            d.dialog.dismiss();
            confirmReset();
        }));
        d.box.addView(menuItem("关闭", p.muted, v -> d.dialog.dismiss()));
    }

    /** 会话列表长按菜单：免打扰开关（按会话 key 持久化）。 */
    private void showConversationMenu(String title, final String key) {
        Dlg d = createDialog(title, "消息免打扰：仍正常接收消息和未读计数，只是不弹出系统通知。");
        final boolean muted = Prefs.isMuted(this, key);
        d.box.addView(menuItem(muted ? "关闭消息免打扰" : "开启消息免打扰", p.text, v -> {
            Prefs.setMuted(this, key, !muted);
            d.dialog.dismiss();
            toast(muted ? "已关闭免打扰" : "已开启免打扰");
            showCurrentScreen();
        }));
        d.box.addView(menuItem("取消", p.muted, v -> d.dialog.dismiss()));
    }

    // ======================= 通知权限与状态 =======================

    private boolean maybeRequestNotificationPermission() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED
                    && !Prefs.notifAsked(this)) {
                Prefs.setNotifAsked(this);
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // ---- 后台运行权限：首次启动引导 + 设置页状态 ----

    private void maybeShowBackgroundGuide() {
        try {
            if (Prefs.bgGuideShown(this)) return;
            Prefs.setBgGuideShown(this);
            showBackgroundGuideDialog();
        } catch (Throwable ignored) {}
    }

    private boolean isIgnoringBatteryOptimizations() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private String backgroundStatusSummary() {
        String power = isIgnoringBatteryOptimizations() ? "电池优化：已忽略" : "电池优化：未忽略";
        return "自启动：系统不提供查询 · " + power;
    }

    private void showBackgroundGuideDialog() {
        Dlg d = createDialog("让 Burrow 在后台保持在线",
                "Burrow 的 Tor 和消息节点在本机运行。\n\n"
                        + "1）自启动：打开系统自启动管理，把 Burrow 加入允许列表。"
                        + "系统不提供状态查询接口，需要你在页面里确认。\n"
                        + "2）后台高耗电：点击后由系统弹出“忽略电池优化”授权框"
                        + (isIgnoringBatteryOptimizations() ? "（当前已忽略）" : "（当前未忽略）")
                        + "。\n\n"
                        + "Vivo 如果仍有单独的“后台高耗电”开关，可再去手动路径："
                        + "设置 → 电池 → 后台耗电管理；自启动：设置 → 应用与权限 → 权限管理 → 自启动。");
        d.box.addView(actionRow("自启动设置",
                "打开 Vivo 自启动管理，允许 Burrow 后台启动", v -> openAutoStartSettings()), matchWrap(12));
        d.box.addView(actionRow("后台高耗电设置",
                "弹出系统“忽略电池优化”授权框", v -> openHighPowerSettings()), matchWrap(8));
        addDialogButtons(d, "关闭", null, null);
    }

    private boolean tryStartComponent(String pkg, String cls) {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(pkg, cls));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private void openAppDetailsSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable e) {
            toast("请在系统设置中手动允许 Burrow");
        }
    }

    private void openAutoStartSettings() {
        String m = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.ROOT);
        if (m.contains("vivo") || m.contains("iqoo")) {
            // 优先用 Vivo 权限管理器的自启动页；旧的 iqoo.secure 白名单页在当前 OriginOS 上可能不显示全部应用
            if (tryStartComponent("com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")) return;
            if (tryStartComponent("com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")) return;
        }
        openAppDetailsSettings();
    }

    private void openHighPowerSettings() {
        try {
            // 走 Android 标准授权框，不再直接跳到手机管家
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                    return;
                }
            }
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            return;
        } catch (Throwable ignored) {}
        openAppDetailsSettings();
    }

    private boolean notificationsEnabled() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.areNotificationsEnabled();
        } catch (Throwable e) {
            return false;
        }
    }

    private void openNotificationSettings() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                if (Prefs.notifAsked(this)
                        && !shouldShowRequestPermissionRationale(
                        "android.permission.POST_NOTIFICATIONS")) {
                    openSystemNotificationSettings();
                } else {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
                }
                return;
            }
            openSystemNotificationSettings();
        } catch (Throwable e) {
            toast("无法打开系统通知设置");
        }
    }

    private void openSystemNotificationSettings() {
        try {
            Intent i = new Intent("android.settings.APP_NOTIFICATION_SETTINGS");
            i.putExtra("android.provider.extra.APP_PACKAGE", getPackageName());
            startActivity(i);
        } catch (Throwable e) {
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Throwable ignored) {}
        }
    }

    private GroupController.MemberInfo findMember(String id) {
        for (GroupController.MemberInfo m : controller.getPeopleList()) {
            if (m.id.equals(id)) return m;
        }
        return null;
    }

    // ======================= 诊断（保留原有行为） =======================

    private void showDiagnostics() {
        StringBuilder sb = new StringBuilder();
        boolean hadExitIssue = false;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    List<ApplicationExitInfo> list =
                            am.getHistoricalProcessExitReasons(getPackageName(), 0, 6);
                    long now = System.currentTimeMillis();
                    for (ApplicationExitInfo info : list) {
                        int reason = info.getReason();
                        if (reason != ApplicationExitInfo.REASON_CRASH
                                && reason != ApplicationExitInfo.REASON_CRASH_NATIVE
                                && reason != ApplicationExitInfo.REASON_ANR) continue;
                        if (now - info.getTimestamp() > 30 * 60 * 1000L) continue;
                        hadExitIssue = true;
                        sb.append("上次退出：").append(exitReasonName(reason))
                                .append(" status=").append(info.getStatus());
                        if (info.getDescription() != null) {
                            sb.append(" ").append(info.getDescription());
                        }
                        sb.append(" @")
                                .append(new SimpleDateFormat("HH:mm:ss", Locale.US)
                                        .format(new Date(info.getTimestamp())))
                                .append('\n');
                    }
                }
            } catch (Throwable ignored) {}
        }
        String d = Diag.read(this, 1400);
        if (hadExitIssue || d.contains("UNCAUGHT")) {
            if (!d.isEmpty()) sb.append(d);
        }
        exportDiagnostics(sb.toString().trim());
    }

    /** 把诊断信息和 Tor 日志尾部导出到公共下载目录，方便排查问题。 */
    private void exportDiagnostics(String text) {
        StringBuilder sb = new StringBuilder(text);
        try {
            File torLog = new File(getFilesDir(), "tor.log");
            if (torLog.exists()) {
                FileInputStream in = new FileInputStream(torLog);
                try {
                    byte[] buf = new byte[(int) Math.min(torLog.length(), 12000)];
                    long skip = torLog.length() - buf.length;
                    while (skip > 0) {
                        long s = in.skip(skip);
                        if (s <= 0) break;
                        skip -= s;
                    }
                    int off = 0;
                    int n;
                    while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) {
                        off += n;
                    }
                    sb.append("\n--- tor.log tail ---\n")
                            .append(new String(buf, 0, off, StandardCharsets.UTF_8));
                } finally {
                    in.close();
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME,
                        "securechat-diag-" + System.currentTimeMillis() + ".txt");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/DSH-Go");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        try {
                            os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                        } finally {
                            os.close();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static String exitReasonName(int r) {
        switch (r) {
            case ApplicationExitInfo.REASON_SIGNALED: return "signal-killed";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "low-memory";
            case ApplicationExitInfo.REASON_CRASH: return "java-crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "native-crash";
            case ApplicationExitInfo.REASON_ANR: return "anr";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "dependency-died";
            case ApplicationExitInfo.REASON_OTHER: return "other";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "user-requested";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "user-stopped";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "init-failure";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "permission-change";
            default: return "reason-" + r;
        }
    }
}
