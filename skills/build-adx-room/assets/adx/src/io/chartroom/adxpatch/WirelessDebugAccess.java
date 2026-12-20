package io.chartroom.adxpatch;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.widget.EditText;
import android.widget.Toast;
import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbAuthenticationFailedException;
import io.github.muntashirakon.adb.AdbPairingRequiredException;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.android.AdbMdns;
import java.io.IOException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class WirelessDebugAccess implements AutoCloseable {
    static final String PAIR_ACTION = "io.chartroom.adxpatch.PAIR_LOCAL_DEBUG";
    static final String CODE = "code";
    private static final String LOOPBACK = "127.0.0.1";
    private static final String CHANNEL = "adx-official-pairing";
    private static final int NOTICE = 8530;
    private static final int NOTIFICATION_PERMISSION = 8531;
    private static final int THEME = android.R.style.Theme_Material_Dialog_Alert;
    private static final String TAG = "AdxOfficialAccess";

    private final Activity activity;
    private final SharedPreferences preferences;
    private final NotificationManager notifications;
    private final ExecutorService pairingWorker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable pairingTimeout = this::clearPairing;
    private volatile boolean closed;
    private volatile int pairingPort;
    private AdbMdns pairingDiscovery;
    private boolean pairing;
    private boolean waitingForNotificationPermission;
    private static WirelessDebugAccess notificationOwner;

    WirelessDebugAccess(Activity activity) {
        this.activity = activity;
        preferences = activity.getSharedPreferences("adx.official.debug", Context.MODE_PRIVATE);
        notifications = activity.getSystemService(NotificationManager.class);
    }

    OfficialFiles open() throws Exception {
        if (Build.VERSION.SDK_INT < 30) return new OfficialFiles.Legacy();
        if (!preferences.getBoolean("paired", false)) throw new NeedsSetup("请先为此设备配对");
        int port = findConnectPort();
        Client client = new Client(LocalDebugIdentity.load(activity));
        try {
            if (!client.connect(LOOPBACK, port)) throw new IOException("系统未建立无线调试连接");
            AdbStream stream = client.openStream("sync:");
            return new DebugFileSync(stream, client::disconnect);
        } catch (AdbPairingRequiredException | AdbAuthenticationFailedException error) {
            try { client.disconnect(); }
            catch (IOException cleanup) { error.addSuppressed(cleanup); }
            preferences.edit().remove("paired").apply();
            throw new NeedsSetup("系统已撤销配对，请重新配对");
        } catch (Exception error) {
            try { client.disconnect(); }
            catch (IOException cleanup) { error.addSuppressed(cleanup); }
            Log.w(TAG, "Cannot open local ADB file transport", error);
            throw new NeedsSetup("连不上本机无线调试，请确认无线调试已开启或更新连接端口", error);
        }
    }

    private int findConnectPort() throws InterruptedException, NeedsSetup {
        int selected = preferences.getInt("manualConnectPort", 0);
        AtomicInteger discovered = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(1);
        AdbMdns discovery = discovery(AdbMdns.SERVICE_TYPE_TLS_CONNECT, port -> {
            discovered.set(port);
            if (port > 0) ready.countDown();
        });
        try {
            discovery.start();
            if (ready.await(selected > 0 ? 1 : 5, TimeUnit.SECONDS) && discovered.get() > 0) {
                return discovered.get();
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "Local debugging discovery failed", error);
        } finally {
            stop(discovery);
        }
        if (selected > 0) return selected;
        throw new NeedsSetup("找不到本机无线调试，请开启无线调试或填写系统显示的连接端口");
    }

    void showSetup(String status) {
        if (closed || activity.isFinishing()) return;
        if (Build.VERSION.SDK_INT < 30) {
            new AlertDialog.Builder(activity, THEME).setTitle("官方版数据")
                    .setMessage("当前 Android 可直接读取已授权的存储。请先启动一次官方版。")
                    .setPositiveButton("返回", null).show();
            return;
        }
        boolean paired = preferences.getBoolean("paired", false);
        new AlertDialog.Builder(activity, THEME).setTitle("本机无线调试")
                .setMessage(status + "\n系统需要你确认配对。连接仅用于读取此设备上的 AstroDX 官方版数据。")
                .setPositiveButton("开始配对", (dialog, which) -> beginPairing())
                .setNeutralButton("填写连接端口", (dialog, which) -> editConnectPort())
                .setNegativeButton(paired ? "开发者选项" : "返回", (dialog, which) -> {
                    if (paired) openSettings();
                }).show();
    }

    private void editConnectPort() {
        EditText port = new EditText(activity);
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        int stored = preferences.getInt("manualConnectPort", 0);
        if (stored > 0) port.setText(Integer.toString(stored));
        port.setHint("留空使用自动发现");
        AlertDialog dialog = new AlertDialog.Builder(activity, THEME).setTitle("连接端口")
                .setMessage("在系统「无线调试」主页面查看「IP 地址和端口」。填入冒号后的数字。")
                .setView(port).setPositiveButton("保存", null)
                .setNeutralButton("打开开发者选项", (d, n) -> openSettings())
                .setNegativeButton("返回", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = port.getText().toString().trim();
            int number = parsePort(value);
            if (!value.isEmpty() && number == 0) {
                port.setError("请输入 1 到 65535 之间的端口");
                return;
            }
            preferences.edit().putInt("manualConnectPort", number).apply();
            dialog.dismiss();
            toast("已保存端口，请重新选择要读取的官方数据");
        }));
        dialog.show();
    }

    private void beginPairing() {
        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && Build.VERSION.SDK_INT >= 33) {
            waitingForNotificationPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
            return;
        }
        startPairingNotice();
    }

    boolean permissionResult(int request) {
        if (request != NOTIFICATION_PERMISSION || !waitingForNotificationPermission) return false;
        waitingForNotificationPermission = false;
        startPairingNotice();
        return true;
    }

    private void startPairingNotice() {
        if (closed || pairing) return;
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "ADX 系统调试配对",
                NotificationManager.IMPORTANCE_HIGH));
        NotificationChannel channel = notifications.getNotificationChannel(CHANNEL);
        if (!notifications.areNotificationsEnabled() || channel == null
                || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
            new AlertDialog.Builder(activity, THEME).setTitle("允许配对通知")
                    .setMessage("配对码需要在系统配对窗口打开时回填。允许 ADX 通知后，可以在下拉通知中输入配对码。")
                    .setPositiveButton("通知设置", (d, n) -> activity.startActivity(
                            new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())))
                    .setNegativeButton("返回", null).show();
            return;
        }
        clearPairing();
        pairingDiscovery = discovery(AdbMdns.SERVICE_TYPE_TLS_PAIRING, port -> {
            pairingPort = port;
            if (port > 0) main.post(() -> {
                if (notificationOwner == this && !pairing) {
                    sendPairingNotice("已找到系统配对窗口。点「回复」并输入弹窗里的六位配对码。");
                }
            });
        });
        try { pairingDiscovery.start(); }
        catch (RuntimeException error) { Log.w(TAG, "Pairing port discovery unavailable", error); }
        notificationOwner = this;
        sendPairingNotice("打开系统的「使用配对码配对设备」，再展开这条通知并点「回复」。");
        main.postDelayed(pairingTimeout, TimeUnit.MINUTES.toMillis(5));
        openSettings();
    }

    private void openSettings() {
        activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
    }

    private void sendPairingNotice(String description) {
        Intent receive = new Intent(activity, DebugPairingReply.class).setAction(PAIR_ACTION);
        PendingIntent target = PendingIntent.getBroadcast(activity, NOTICE, receive,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
        Notification.Action action = new Notification.Action.Builder(null, "回复", target)
                .addRemoteInput(new RemoteInput.Builder(CODE).setLabel("六位配对码，也可加空格和端口").build())
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .setAllowGeneratedReplies(false)
                .build();
        Person label = new Person.Builder().setName("ADX 官方版数据配对").setKey("adx-pairing").build();
        Notification.MessagingStyle style = new Notification.MessagingStyle(
                new Person.Builder().setName("本机").setKey("device").build())
                .setConversationTitle("ADX 官方版数据配对")
                .setGroupConversation(false)
                .addMessage(description, System.currentTimeMillis(), label);
        Notification notice = new Notification.Builder(activity, CHANNEL)
                .setContentTitle("ADX 官方版数据配对").setContentText(description)
                .setStyle(style).setCategory(Notification.CATEGORY_MESSAGE)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setTimeoutAfter(TimeUnit.MINUTES.toMillis(5))
                .addAction(action).build();
        notifications.notify(NOTICE, notice);
    }

    static boolean acceptReply(String value, Runnable done) {
        if (notificationOwner == null) return false;
        return notificationOwner.pair(value, done);
    }

    private boolean pair(String value, Runnable done) {
        if (closed || pairing) return false;
        // A manual port fallback avoids waiting on mDNS on vendor builds that suppress loopback discovery.
        String[] fields = value.trim().split("\\s+");
        if (fields.length > 2 || !fields[0].matches("[0-9]{6}")) {
            sendPairingNotice("请输入六位配对码。也可在数字后加空格和配对窗口显示的端口。");
            return false;
        }
        int manualPort = fields.length == 2 ? parsePort(fields[1]) : 0;
        if (fields.length == 2 && manualPort == 0) {
            sendPairingNotice("配对端口无效。请输入六位配对码，或六位配对码加空格及配对端口。");
            return false;
        }
        pairing = true;
        Log.i(TAG, "Wireless debugging pairing input received");
        pairingWorker.execute(() -> {
            boolean paired = false;
            String message = null;
            try {
                int port = manualPort > 0 ? manualPort : pairingPort;
                for (int retry = 0; retry < 12 && port <= 0; retry++) {
                    Thread.sleep(250);
                    port = pairingPort;
                }
                if (port <= 0) message = "找不到配对端口。输入「配对码 空格 端口」，端口取配对弹窗中的数字。";
                else {
                    Client client = new Client(LocalDebugIdentity.load(activity));
                    paired = client.pair(LOOPBACK, port, fields[0]);
                    if (paired) preferences.edit().putBoolean("paired", true).apply();
                }
            } catch (Exception | LinkageError error) {
                Log.w(TAG, "Local wireless pairing failed", error);
            } finally {
                done.run();
            }
            boolean success = paired;
            String tip = message;
            activity.runOnUiThread(() -> {
                pairing = false;
                if (closed) return;
                if (success) {
                    clearPairing();
                    Log.i(TAG, "Local wireless debugging paired");
                    toast("配对成功。返回 ADX，重新选择要读取的官方数据");
                } else sendPairingNotice(tip != null ? tip : "配对失败，请在系统中获取新的配对码后再试。");
            });
        });
        return true;
    }

    private AdbMdns discovery(String service, Port result) {
        return new AdbMdns(activity.getApplicationContext(), service, (host, port) -> result.found(port));
    }

    private static void stop(AdbMdns discovery) {
        if (discovery == null) return;
        try { discovery.stop(); }
        catch (IllegalArgumentException | IllegalStateException ignored) {}
    }

    private static int parsePort(String text) {
        if (!text.matches("[0-9]{1,5}")) return 0;
        int port = Integer.parseInt(text);
        return port <= 65535 ? port : 0;
    }

    private void clearPairing() {
        main.removeCallbacks(pairingTimeout);
        if (notificationOwner == this) notificationOwner = null;
        notifications.cancel(NOTICE);
        stop(pairingDiscovery);
        pairingDiscovery = null;
        pairingPort = 0;
    }

    @Override public void close() {
        closed = true;
        clearPairing();
        pairingWorker.shutdownNow();
    }

    private void toast(String message) { Toast.makeText(activity, message, Toast.LENGTH_LONG).show(); }

    private interface Port { void found(int port); }

    static final class NeedsSetup extends IOException {
        NeedsSetup(String message) { super(message); }
        NeedsSetup(String message, Throwable cause) { super(message, cause); }
    }

    private static final class Client extends AbsAdbConnectionManager {
        private final PrivateKey key;
        private final Certificate certificate;

        Client(LocalDebugIdentity identity) {
            key = identity.key;
            certificate = identity.certificate;
            setApi(Build.VERSION.SDK_INT);
            setTimeout(8, TimeUnit.SECONDS);
            setThrowOnUnauthorised(true);
        }

        @Override protected PrivateKey getPrivateKey() { return key; }
        @Override protected Certificate getCertificate() { return certificate; }
        @Override protected String getDeviceName() { return "AstroDX@local"; }
    }
}
