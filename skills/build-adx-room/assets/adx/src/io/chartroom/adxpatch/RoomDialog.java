package io.chartroom.adxpatch;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.net.ssl.SSLException;
import org.json.JSONArray;
import org.json.JSONObject;

final class RoomDialog {
    private static final int THEME = android.R.style.Theme_Material_Dialog_Alert;
    private static final long POLL_INTERVAL = 3000;

    private final PatchActivity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService transferWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService coverWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService uiWorker = Executors.newSingleThreadExecutor();
    private final SharedPreferences preferences;
    private final RoomServerProfiles profiles;
    private final RoomCountdown countdown;
    private final RoomScoreboard scoreboard;
    private final RoomChat chat;
    private final RoomLibrary library;
    private final RoomUiUpdates uiUpdates;
    private RoomServerProfiles.Profile server;
    private RoomUi roomUi;
    private long nextUiCheckAt;
    private RoomServerProfiles.Profile checkingUi;
    private boolean reportUiCheck;
    private LobbyIdentity identity;
    private RoomDiscovery.Listing discovered;
    private final Runnable poll = this::refresh;
    private AlertDialog dialog;
    private AlertDialog roomMenu;
    private boolean wideDialog;
    private LinearLayout body;
    private TextView status;
    private Button chatButton;
    private TextView chatPreview;
    private final Map<String, TextView> chatBadges = new HashMap<>();
    private final List<Button> actions = new ArrayList<>();
    private RoomClient client;
    private JSONObject room;
    // Keep the room's wire chartId unchanged. This value only controls our Unity selection.
    private int personalSlot;

    private int playSlot(JSONObject song) {
        JSONObject slots = song.optJSONObject("options");
        return personalSlot > 0 && slots != null && slots.has(Integer.toString(personalSlot))
                ? personalSlot : song.optInt("difficulty", -1);
    }

    private static String slotText(int slot, String value) {
        String[] names = { "", "Easy", "Basic", "Advanced", "Expert", "Master", "Re:Master", "宴", "自定义" };
        return (slot > 0 && slot < names.length ? names[slot] : "档位 " + slot) + " · " + value;
    }

    private void chooseDifficulty(String id) {
        if (!lobby() || randomRoom() || ready() || busy || preparing || !id.equals(room.optString("chartId"))) return;
        JSONObject song = room.optJSONObject("song");
        JSONObject opts = song.optJSONObject("options");
        List<Integer> available = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        int selected = -1;
        for (int i = 1; i <= (client.isCloud() ? 7 : 8); i++) {
            String value = opts.optString(Integer.toString(i), "").trim();
            if (value.isEmpty()) continue;
            if (i == playSlot(song)) selected = available.size();
            available.add(i);
            labels.add(slotText(i, value) + (i == song.optInt("difficulty") ? "（默认）" : ""));
        }
        RoomClient owner = client;
        new AlertDialog.Builder(activity, THEME).setTitle("我的难度 · 仅对自己生效")
                .setSingleChoiceItems(labels.toArray(new String[0]), selected, (picker, index) -> {
                    picker.dismiss();
                    if (owner != client || !lobby() || busy || preparing || ready() || !id.equals(room.optString("chartId"))) return;
                    int next = available.get(index);
                    JSONObject current = room.optJSONObject("song");
                    if (playSlot(current) == next || !current.optJSONObject("options").has(Integer.toString(next))) return;
                    personalSlot = next;
                    readyAfterPrepare = false;
                    setStatus("已选择 " + labels.get(index));
                    render();
                    if (current.optString("id").equals(downloadedHash) && downloadedDirectory != null) {
                        prepareDownloadedSelection();
                    }
                }).setNegativeButton("取消", null).show();
    }
    private String code;
    private String token;
    private String key;
    private String downloadedHash;
    private String downloadedDirectory;
    private String publishedSelection;
    private String publishedHash;
    private String prefetchedChart;
    private String coverHash;
    private Bitmap cover;
    private boolean loadingCover;
    private int coverAttempts;
    private long retryCoverAt;
    private String message = "";
    private boolean busy;
    private boolean publishing;
    private boolean readyQueued;
    private Publication publication;
    private DownloadProgress receiving;
    private TextView publishTitle;
    private TextView publishDetail;
    private ProgressBar publishBar;
    private final Runnable publishTick = this::updatePublishProgress;
    private Future<?> transfer;
    private int operationId;
    private boolean polling;
    private boolean closed;
    private boolean resumed;
    private long backgroundSince;
    private int awaitingResult;
    private int startedRound;
    private int observedIntroMs;
    private int introSamples;
    private int timingChecks;
    private boolean skipCalibration;
    private long lastSampleTime;
    private double lastSongTime;

    // Estimate only the device intro in the first few seconds of actual, unpaused 1x playback.
    private void learnIntro(OriginalTelemetry sample, long now) {
        if (skipCalibration || client == null || !client.isCloud() || startedAt <= 0 || introSamples >= 3) return;
        if (timingChecks++ < 3) Log.d("AdxRoomSync", "progressMs=" + sample.elapsedSeconds * 1000
                + " elapsedMs=" + (now - startedAt) + " paused=" + sample.paused);
        if (sample.paused && introSamples == 0) return;
        if (sample.finished || sample.paused || !resumed || now - startedAt > 14000L) {
            skipCalibration = true;
            return;
        }
        double position = sample.elapsedSeconds;
        if (!Double.isFinite(position) || position < 0.1 || position > 9.0 || now - lastSampleTime < 200) return;
        int delay = (int)(now - startedAt - Math.round(position * 1000.0));
        if (introSamples == 0) Log.i("AdxRoomSync", "firstClockMs=" + Math.round(position * 1000.0)
                + " sinceLaunchMs=" + (now - startedAt) + " estimateMs=" + delay);
        if (delay < 2000 || delay > 6500) {
            skipCalibration = true;
            return;
        }
        if (introSamples > 0) {
            double drift = (position - lastSongTime) * 1000.0 - (now - lastSampleTime);
            if (Math.abs(drift) > 120 || Math.abs(delay - observedIntroMs) > 130) {
                skipCalibration = true;
                return;
            }
        }
        lastSampleTime = now;
        lastSongTime = position;
        observedIntroMs = (observedIntroMs * introSamples + delay) / (introSamples + 1);
        if (++introSamples == 3) {
            int prior = preferences.getInt("cloudIntroMs", 4050);
            int next = Math.max(2400, Math.min(6000, prior + Math.max(-650,
                    Math.min(650, (observedIntroMs - prior) * 2 / 3))));
            preferences.edit().putInt("cloudIntroMs", next).apply();
            Log.i("AdxRoomSync", "measuredIntroMs=" + observedIntroMs + " nextIntroMs=" + next);
        }
    }
    private int loadedRound;
    private int shownDrawRound;
    private int drawUploadAttempt;
    private int drawDownloadAttempt;
    private int drawPrepareAttempt;
    private int shownDrawError;
    private int scoreSequence;
    private long startedAt;
    private boolean observedGameplay;
    private boolean postedTerminal;
    private long telemetryBaseline;
    private long activeGeneration;
    private long lastGameplayAt;
    private long terminalAt;
    private String lastScore;
    private boolean preparing;
    private boolean readyAfterPrepare;
    private boolean selectionPending;
    private int selectionAttempts;
    private int selectionGeneration;
    private boolean reopenAfterPrepare;
    private long prepareUntil;
    private String preparingChart;
    private final Runnable preparePoll = this::checkPreparation;

    RoomDialog(PatchActivity activity) {
        this.activity = activity;
        preferences = activity.getSharedPreferences("adx.rooms.v1", Context.MODE_PRIVATE);
        library = new RoomLibrary(activity);
        profiles = new RoomServerProfiles(activity, readDefaults());
        String previous = preferences.getString("address", RoomServerProfiles.SELF_HOST);
        server = profiles.current(previous, preferences.getString("pin", ""));
        uiUpdates = new RoomUiUpdates(activity);
        roomUi = uiUpdates.cached(uiSource(server));
        scoreboard = new RoomScoreboard(activity, this::canReturn, this::returnToRoom);
        chat = new RoomChat(activity, this::sendChat);
        countdown = new RoomCountdown(main, new RoomCountdown.Listener() {
            @Override public void onScheduled() {
                if (roomMenu != null) roomMenu.dismiss();
                if (dialog != null) dialog.dismiss();
                chat.close();
                scoreboard.dismiss();
                if (readySelection() == null) prepareDownloadedSelection();
            }
            @Override public void onTick(int seconds) {
                activity.showRoomCountdown(seconds);
            }
            @Override public void onStart(boolean inForeground) {
                startGame(inForeground);
            }
        });
    }

    private JSONObject readDefaults() {
        try (InputStream input = activity.getAssets().open("adx-room.json")) {
            return new JSONObject(new String(RoomClient.read(input, 4096), StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    void show() {
        if (closed || dialog != null && dialog.isShowing()) return;
        ScrollView scroll = new ScrollView(activity);
        scroll.setClipToPadding(false);
        body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            body.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        }
        scroll.addView(body);
        render();
        dialog = new AlertDialog.Builder(activity, THEME)
                .setView(scroll)
                .setNegativeButton("返回游戏", null)
                .setOnDismissListener(ignored -> {
                    dialog = null;
                    body = null;
                    status = null;
                    clearChatViews();
                    actions.clear();
                    clearPublishViews();
                })
                .show();
        wideDialog = room != null;
        resizeRoomWindow();
        if (client != null) schedulePoll(0);
        else if (preferences.contains("room")) recoverRoom();
        else { nextUiCheckAt = 0; checkRoomUi(false); }
    }

    void close() {
        closed = true;
        if (client != null) client.close();
        countdown.reset();
        scoreboard.reset();
        chat.reset();
        if (roomMenu != null) roomMenu.dismiss();
        OriginalSelection.blockRoundRestart(false);
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        transferWorker.shutdownNow();
        coverWorker.shutdownNow();
        uiWorker.shutdownNow();
        library.close();
        profiles.close();
        if (dialog != null) dialog.dismiss();
    }

    void setResumed(boolean resumed) {
        if (this.resumed && !resumed) backgroundSince = SystemClock.elapsedRealtime();
        if (resumed) backgroundSince = 0;
        this.resumed = resumed;
        countdown.setForeground(resumed);
        if (resumed && chat.isShowing() && chat.markRead()) updateChatNotice();
        if (resumed && client != null) schedulePoll(0);
    }

    private void render() {
        if (body == null) return;
        if (dialog != null && (room == null || !wideDialog)) {
            wideDialog = room != null;
            resizeRoomWindow();
        }
        int padding = room != null ? roomUi.padding : 22;
        body.setPadding(dp(padding), dp(20), dp(padding), dp(12));
        clearPublishViews();
        clearChatViews();
        body.removeAllViews();
        actions.clear();
        if (room != null) renderRoom();
        else if (identity == null) renderEntrance();
        else renderLobby();
        status = label(message, 13, RoomStyle.ACCENT);
        status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        RoomStyle.add(body, status, 6);
    }

    private void resizeRoomWindow() {
        if (wideDialog) RoomStyle.window(dialog, roomUi.width, roomUi);
        else RoomStyle.window(dialog, identity == null ? 440 : 760);
    }

    private static String uiSource(RoomServerProfiles.Profile server) {
        return server.address + "|" + server.pin;
    }

    private void useServer(RoomServerProfiles.Profile profile) {
        if (!uiSource(server).equals(uiSource(profile))) {
            roomUi = uiUpdates.cached(uiSource(profile));
            nextUiCheckAt = 0;
        }
        server = profile;
    }

    private void checkRoomUi(boolean manual) {
        if (closed || client != null || room != null || preferences.contains("room")) return;
        RoomServerProfiles.Profile selected = server;
        if (checkingUi == selected) {
            reportUiCheck |= manual;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!manual && now < nextUiCheckAt) return;
        nextUiCheckAt = now + 30_000;
        checkingUi = selected;
        reportUiCheck = manual;
        if (manual) setStatus("正在检查房间界面更新…");
        uiWorker.execute(() -> {
            RoomUiUpdates.Update update = null;
            String failure = null;
            try { update = uiUpdates.fetch(selected); }
            catch (RoomClient.HttpError error) {
                failure = error.status == 404 ? "此服务器还没有发布界面更新包" : error.getMessage();
            } catch (Exception error) {
                failure = error instanceof java.io.IOException ? error.getMessage() : "暂时无法读取界面更新包";
            }
            RoomUiUpdates.Update downloaded = update;
            String error = failure;
            main.post(() -> {
                if (closed || checkingUi != selected) return;
                checkingUi = null;
                boolean report = reportUiCheck;
                reportUiCheck = false;
                if (server != selected || client != null || room != null || preferences.contains("room")) return;
                if (downloaded != null && downloaded.ui.version > roomUi.version) {
                    uiUpdates.remember(uiSource(selected), downloaded);
                    roomUi = downloaded.ui;
                    if (report) setStatus("房间界面已更新到第 " + roomUi.version + " 版");
                } else if (report) {
                    setStatus(error != null ? error + "。继续使用当前界面。"
                            : roomUi.version == 0 ? "正在使用内置房间界面。"
                            : "正在使用房间界面第 " + roomUi.version + " 版。");
                }
            });
        });
    }

    private void clearChatViews() {
        chatBadges.clear();
        chatButton = null;
        chatPreview = null;
    }

    private Button presetButton(String title, String address) {
        boolean current = server.address.equals(address) && server.pin.isEmpty();
        Button choice = button(current ? title + " · 当前" : title, () -> {
            if (current || busy || client != null || room != null || preferences.contains("room")) return;
            RoomServerProfiles.Profile target = profiles.fromAddress(address, "");
            profiles.remember(target);
            useServer(target);
            backToEntrance();
            checkRoomUi(false);
        }, current);
        choice.setAllCaps(false);
        choice.setTextSize(14);
        return choice;
    }

    private void renderEntrance() {
        RoomLibrary.Session existing = library.session(server.address, server.pin);
        header(existing == null ? "联机登录" : existing.displayName(), existing != null);
        boolean first = profiles.visible(RoomServerProfiles.SELF_HOST);
        boolean second = profiles.visible(RoomServerProfiles.MAJDATA);
        if (first && second) {
            row(presetButton("阿里云", RoomServerProfiles.SELF_HOST),
                    presetButton("Cloudflare", RoomServerProfiles.MAJDATA));
        } else if (first || second) {
            RoomStyle.add(body, first ? presetButton("阿里云", RoomServerProfiles.SELF_HOST)
                    : presetButton("Cloudflare", RoomServerProfiles.MAJDATA), 6);
        }
        if (!((first && RoomServerProfiles.SELF_HOST.equals(server.address)
                || second && RoomServerProfiles.MAJDATA.equals(server.address)) && server.pin.isEmpty())) {
            RoomStyle.add(body, label("当前服务器  " + server.address, 13, RoomStyle.MUTED), 6);
        }
        if (existing == null) {
            EditText username = field("账号", "");
            EditText password = field("密码", "");
            password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            TextView feedback = label("", 13, RoomStyle.ACCENT);
            body.addView(feedback);
            RoomServerProfiles.Profile selected = server;
            Button login = library.accountButton(server.address, server.pin, false, () -> {
                RoomLibrary.Session session = library.session(selected.address, selected.pin);
                if (server == selected && session != null) enterLobby(session.displayName(), true);
            }, username, password, feedback, null);
            RoomStyle.button(login, true);
            RoomStyle.add(body, login, 6);
        } else {
            RoomStyle.add(body, button("进入大厅", this::authenticate, true), 14);
        }
        row(button("注册", () -> library.showAccount(server.address, server.pin, true, () -> {})),
                button("游客进入", this::promptGuest));
        if (existing == null) RoomStyle.add(body, button("忘记密码", library::passwordHelp), 6);
        else row(button("编辑名称", this::editName),
                button("修改密码", () -> library.changePassword(server.address, server.pin, this::backToEntrance)));
    }

    private void editName() {
        RoomServerProfiles.Profile selected = server;
        library.editName(selected.address, selected.pin, () -> {
            if (server != selected) return;
            RoomLibrary.Session user = library.session(selected.address, selected.pin);
            if (user != null && identity != null && identity.account) identity = new LobbyIdentity(user.displayName(), true);
            render();
        });
    }

    private void header(String name, boolean switching) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = RoomStyle.text(activity, name, 19, RoomStyle.TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(title, new LinearLayout.LayoutParams(-2, -2));
        title.setMaxWidth(dp(175));
        if (switching) {
            Button swap = button("切换账号", () -> {
                if (identity != null && !identity.account || library.session(server.address, server.pin) == null) backToEntrance();
                else library.logout(server.address, server.pin, this::backToEntrance);
            });
            swap.setTextSize(12);
            LinearLayout.LayoutParams margin = new LinearLayout.LayoutParams(-2, -2);
            margin.leftMargin = dp(10);
            bar.addView(swap, margin);
        }
        bar.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        Button settings = button("设置", this::settings);
        settings.setTextSize(13);
        bar.addView(settings);
        body.addView(bar);
    }

    private void settings() {
        String[] labels = {"服务器配置", "沿用官方版数据", "导入官方谱面", "扫描导入目录", "查看曲库", "修改密码", "编辑名称"};
        new AlertDialog.Builder(activity, THEME).setTitle(server.name)
                .setItems(labels, (dialog, which) -> {
                    switch (which) {
                        case 0:
                            profiles.edit(server, applied -> {
                                useServer(applied);
                                backToEntrance();
                                nextUiCheckAt = 0;
                                checkRoomUi(false);
                            }, this::render);
                            break;
                        case 1: activity.showOfficialData(); break;
                        case 2: activity.importOfficialCharts(); break;
                        case 3: activity.scanImportedCharts(true); break;
                        case 6: editName(); break;
                        case 5:
                            library.changePassword(server.address, server.pin, this::backToEntrance);
                            break;
                        case 4:
                            if (library.session(server.address, server.pin) != null) library.showCatalog(server.address, server.pin, null);
                            else library.showAccount(server.address, server.pin, false,
                                    () -> library.showCatalog(server.address, server.pin, null));
                            break;
                    }
                }).setNegativeButton("关闭", null).show();
    }

    private void authenticate() {
        RoomLibrary.Session account = library.session(server.address, server.pin);
        if (account == null) {
            showCredentials();
            return;
        }
        RoomServerProfiles.Profile selected = server;
        submit("正在确认账号…", () -> library.confirmName(selected.address, selected.pin, account), name -> {
            if (server == selected) enterLobby(name, true);
        });
    }

    private void showCredentials() {
        RoomServerProfiles.Profile selected = server;
        library.showAccount(selected.address, selected.pin, false, () -> {
            RoomLibrary.Session account = library.session(selected.address, selected.pin);
            if (server == selected && account != null) enterLobby(account.displayName(), true);
        });
    }

    private void promptGuest() {
        EditText guest = new EditText(activity);
        guest.setSingleLine(true);
        guest.setTextColor(RoomStyle.TEXT);
        guest.setHintTextColor(RoomStyle.MUTED);
        guest.setHint("填写游客名称");
        guest.setFilters(new InputFilter[]{new InputFilter.LengthFilter(15)});
        guest.setText(preferences.getString("name", ""));
        AlertDialog name = new AlertDialog.Builder(activity, THEME).setTitle("游客进入")
                .setView(guest).setPositiveButton("进入大厅", null).setNegativeButton("取消", null).show();
        RoomStyle.window(name, 400);
        name.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = input(guest);
            if (value.isEmpty()) { guest.setError("请填写游客名称"); return; }
            preferences.edit().putString("name", value).apply();
            name.dismiss();
            enterLobby("游客-" + value, false);
        });
    }

    private void enterLobby(String name, boolean account) {
        identity = new LobbyIdentity(name, account);
        discovered = null;
        profiles.remember(server);
        setStatus("");
        render();
    }

    private void renderLobby() {
        header(identity.name, true);
        LinearLayout columns = new LinearLayout(activity);
        boolean narrow = activity.getResources().getConfiguration().screenWidthDp < 560;
        columns.setOrientation(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(12), dp(10), dp(12), dp(12));
        list.setBackground(RoomStyle.card(activity, RoomStyle.CARD, RoomStyle.BORDER, 12));
        LinearLayout controls = new LinearLayout(activity);
        controls.setOrientation(LinearLayout.VERTICAL);
        columns.addView(list, narrow ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams side = new LinearLayout.LayoutParams(narrow ? -1 : dp(184), -2);
        if (!narrow) side.leftMargin = dp(14);
        columns.addView(controls, side);
        RoomStyle.add(body, columns, 14);
        Button join = button("加入选中房间", () -> {
            if (discovered != null) enter(null, discovered.code, "");
        }, true);
        RoomStyle.add(controls, join, 0);
        RoomStyle.add(controls, button("输入房间号加入", () -> roomForm(false)), 8);
        RoomStyle.add(controls, button("创建房间", () -> roomForm(true)), 8);
        RoomStyle.add(controls, button("刷新列表", () -> discover(list, join)), 8);
        RoomStyle.add(controls, button("提交当前谱面审核",
                () -> library.reviewSelection(server.address, server.pin)), 12);
        RoomStyle.add(controls, button("我的上传审核",
                () -> library.openReviews(server.address, server.pin)), 6);
        list.post(() -> {
            if (list.isAttachedToWindow() && room == null && !busy) discover(list, join);
        });
    }

    private void roomForm(boolean create) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        EditText code = new EditText(activity);
        if (!create) {
            code.setTextColor(RoomStyle.TEXT);
            code.setHintTextColor(RoomStyle.MUTED);
            code.setHint("四位房间号");
            code.setInputType(InputType.TYPE_CLASS_NUMBER);
            code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
            form.addView(code);
        }
        EditText password = new EditText(activity);
        password.setTextColor(RoomStyle.TEXT);
        password.setHintTextColor(RoomStyle.MUTED);
        password.setHint("房间密码（可选）");
        password.setSingleLine(true);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setFilters(new InputFilter[]{new InputFilter.LengthFilter(48)});
        form.addView(password);
        AlertDialog prompt = new AlertDialog.Builder(activity, THEME).setTitle(create ? "创建房间" : "加入房间")
                .setView(form).setNegativeButton("取消", null).setPositiveButton(create ? "选择类型" : "加入", null).show();
        RoomStyle.window(prompt, 390);
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!create && !input(code).matches("[0-9]{4}")) { code.setError("请输入四位房间号"); return; }
            prompt.dismiss();
            if (create) chooseRoomType(password.getText().toString());
            else enter(null, input(code), password.getText().toString());
        });
    }

    private void backToEntrance() {
        identity = null;
        discovered = null;
        setStatus("");
        render();
    }

    private static String input(EditText field) { return field.getText().toString().trim(); }

    boolean onActivityResult(int request, int result, Intent data) {
        return profiles.onActivityResult(request, result, data) || library.onActivityResult(request, result, data);
    }

    private void chooseRoomType(String password) {
        String[] labels = {"固定房主", "轮流房主", "第一名为房主", "随机选谱"};
        String[] types = {"fixed", "rotation", "winner", "random"};
        AlertDialog picker = new AlertDialog.Builder(activity, THEME).setTitle("选择房间类型")
                .setItems(labels, (ignored, position) -> enter(types[position], "", password))
                .setNegativeButton("取消", null).show();
        RoomStyle.window(picker, 390);
    }

    private void enter(String roomType, String ticket, String password) {
        if (identity == null) return;
        boolean create = roomType != null;
        if (!create && !ticket.matches("[0-9]{4}")) { setStatus("请输入四位数字房间码"); return; }
        RoomServerProfiles.Profile destination = !create && discovered != null && ticket.equals(discovered.code)
                && !server.address.equals(discovered.origin) ? profiles.fromAddress(discovered.origin, server.pin) : server;
        LobbyIdentity entering = identity;
        RoomLibrary.Session account = entering.account ? library.session(destination.address, destination.pin) : null;
        if (entering.account && account == null) { backToEntrance(); setStatus("登录已过期，请重新登录"); return; }
        submit("正在连接房间服务…", () -> {
            RoomClient target = new RoomClient(destination.address, destination.pin);
            JSONObject capabilities = target.rooms();
            if ("random".equals(roomType) && !capabilities.optBoolean("roomTypes")) {
                throw new java.io.IOException("当前服务器需要更新后才能创建随机选谱房");
            }
            String displayName = entering.account ? library.confirmName(destination.address, destination.pin, account) : entering.name;
            JSONObject data = new JSONObject().put("name", displayName).put("code", ticket)
                    .put("client", "adx").put("nativeStart", true).put("nativeScores", true).put("roomControls", true)
                    .put("randomSelection", true);
            if (create) data.put("roomType", roomType);
            if (target.isCloud() && !password.isEmpty()) data.put("password", password);
            if (!target.isCloud() && !password.isEmpty()) throw new java.io.IOException("局域网房间不支持密码");
            JSONObject response = target.json(create ? "/api/create" : "/api/join", null, data);
            String auth = response.getString("token");
            JSONObject snapshot = response.getJSONObject("room");
            if (create && !capabilities.optBoolean("roomTypes") && snapshot.optBoolean("roomControls")) {
                snapshot = callRoom(target, "/api/room/" + snapshot.getString("code") + "/hostPolicy", auth,
                        new JSONObject().put("policy", roomType));
            }
            return new Connection(target, auth, snapshot);
        }, connection -> {
            client = connection.client;
            token = connection.token;
            useServer(destination);
            profiles.remember(server);
            preferences.edit().putString("address", destination.address).putString("pin", destination.pin)
                    .putBoolean("roomAccount", entering.account)
                    .putString("room", connection.room.optString("code")).putString("token", token)
                    .remove("received").remove("receivedDirectory").remove("receivedRefreshPending")
                    .remove("randomSources").apply();
            setStatus(create && !roomType.equals(connection.room.optString("roomType"))
                    && !roomType.equals(connection.room.optString("hostPolicy"))
                    ? "服务器不支持所选房型，已创建普通房间。" : "");
            update(connection.room);
        });
    }

    private void discover(LinearLayout list, Button join) {
        RoomServerProfiles.Profile selected = server;
        discovered = null;
        join.setTag(false);
        join.setEnabled(false);
        list.removeAllViews();
        list.addView(RoomStyle.text(activity, "公开房间", 16, RoomStyle.TEXT, true));
        submit("正在查找房间…", () -> RoomDiscovery.find(selected.address, selected.pin), found -> {
            if (!list.isAttachedToWindow() || server != selected || room != null) return;
            setStatus("");
            if (found.isEmpty()) {
                RoomStyle.add(list, label("暂无可加入的房间", 14, RoomStyle.MUTED), 18);
                return;
            }
            for (RoomDiscovery.Listing item : found) {
                String type = item.type.isEmpty() ? "类型未知" : "random".equals(item.type) ? "随机选谱" : hostPolicyLabel(item.type);
                Button row = new Button(activity);
                row.setText(item.code + "    " + type + "    " + item.players + " 人"
                        + (item.song.isEmpty() ? "" : "\n" + item.song));
                row.setMaxLines(2);
                row.setAllCaps(false);
                row.setOnClickListener(view -> {
                    if (busy) return;
                    discovered = item;
                    for (int i = 1; i < list.getChildCount(); i++) {
                        Button entry = (Button) list.getChildAt(i);
                        RoomStyle.button(entry, entry == row);
                        entry.setSelected(entry == row);
                        entry.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                    }
                    join.setTag(true);
                    join.setEnabled(true);
                });
                RoomStyle.add(list, row, 8);
            }
            list.getChildAt(1).performClick();
        });
    }

    private static final class LobbyIdentity {
        final String name;
        final boolean account;
        LobbyIdentity(String name, boolean account) { this.name = name; this.account = account; }
    }

    private void recoverRoom() {
        String oldCode = preferences.getString("room", "");
        String oldToken = preferences.getString("token", "");
        if (!oldCode.matches("[0-9]{4}") || oldToken.isEmpty()) return;
        String origin = preferences.getString("address", "");
        String pin = preferences.getString("pin", "");
        submit("正在恢复原房间…", () -> {
            RoomClient target = new RoomClient(origin, pin);
            target.rooms();
            return new Connection(target, oldToken,
                    target.json("/api/room/" + oldCode, oldToken, null));
        }, connection -> {
            client = connection.client;
            token = connection.token;
            downloadedHash = preferences.getString("received", "");
            downloadedDirectory = preferences.getString("receivedDirectory", "");
            useServer(profiles.fromAddress(origin, pin));
            String playerName = "游客-" + preferences.getString("name", "玩家");
            JSONArray members = connection.room.optJSONArray("players");
            for (int i = 0; members != null && i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member != null && connection.room.optString("you").equals(member.optString("id"))) {
                    playerName = member.optString("name", playerName);
                    break;
                }
            }
            RoomLibrary.Session session = library.session(origin, pin);
            identity = new LobbyIdentity(playerName, preferences.getBoolean("roomAccount",
                    session != null && playerName.equals(session.displayName())));
            setStatus("");
            update(connection.room);
        });
    }

    private void renderRoom() {
        JSONObject song = room.optJSONObject("song");
        JSONArray members = room.optJSONArray("players");
        int playerCount = 0;
        for (int i = 0; i < members.length(); i++) if (!members.optJSONObject(i).optBoolean("departed")) playerCount++;
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout title = column();
        title.addView(RoomStyle.text(activity, "房间 " + code, 24, RoomStyle.TEXT, true));
        String roomType = room.optString("roomType");
        String typeLabel = roomType.isEmpty() ? "" : " · "
                + (randomRoom() ? "随机选谱" : hostPolicyLabel(roomType));
        title.addView(RoomStyle.text(activity, (client.isCloud() ? "云房间" : "局域网")
                + " · " + playerCount + " 人" + typeLabel, 12, RoomStyle.MUTED, false));
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        headerButton(header, button("复制房间码", this::copyCode), 0);
        headerButton(header, button("更多", this::showRoomMenu), 6);
        body.addView(header);
        if (roomUi.actionsFirst) renderRoomActions();

        LinearLayout grid = new LinearLayout(activity);
        boolean wide = roomUi.columns && roomUi.width >= 600
                && activity.getResources().getDisplayMetrics().widthPixels >= dp(650);
        grid.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout trackPanel = column();
        LinearLayout peoplePanel = column();
        LinearLayout firstPanel = roomUi.playersFirst ? peoplePanel : trackPanel;
        LinearLayout secondPanel = roomUi.playersFirst ? trackPanel : peoplePanel;
        if (wide) {
            LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, -2, 1);
            first.rightMargin = dp(roomUi.gap);
            grid.addView(firstPanel, first);
            grid.addView(secondPanel, new LinearLayout.LayoutParams(0, -2, 1));
        } else {
            grid.addView(firstPanel, new LinearLayout.LayoutParams(-1, -2));
            RoomStyle.add(grid, secondPanel, roomUi.gap);
        }
        RoomStyle.add(body, grid, roomUi.gap);
        trackPanel.addView(RoomStyle.text(activity, roomUi.chartLabel, 12, RoomStyle.MUTED, true));
        JSONObject draw = room.optJSONObject("draw");
        if (draw != null && "drawing".equals(room.optString("phase"))) {
            RoomStyle.add(trackPanel, new RandomChartDraw(activity, draw, countdown.serverNow(room), roomUi), 6);
        } else RoomStyle.add(trackPanel, roomChart(song), 6);
        if (receiving != null) RoomStyle.add(trackPanel, new DownloadProgress.Panel(activity, receiving), 8);
        if (publication != null) addPublishProgress(trackPanel);
        if (randomRoom() && lobby()) {
            JSONObject mine = nomination(room.optString("you"));
            boolean passed = mine != null && mine.optBoolean("abstained");
            roomRow(trackPanel, button("从在线谱库提名", this::pickLibraryChart),
                    button(passed ? "撤销弃票" : "放弃投票", () -> {
                        if (randomRoom() && lobby() && !busy && (passed || checkMods())) roomAction("nominate", "vote", passed ? "undo" : "pass");
                    }));
        }
        if (host() && lobby() && !randomRoom()) {
            Button current = button("使用当前选曲", this::publishSelected);
            if (client.isCloud()) {
                roomRow(trackPanel, current, button("在线谱库选曲", this::pickLibraryChart));
            } else RoomStyle.add(trackPanel, current, 8);
        }
        if (transfer != null || preparing) {
            Button cancel = button("取消传输", this::cancelTransfer);
            cancel.setTag("cancel");
            RoomStyle.add(trackPanel, cancel, 8);
        }

        peoplePanel.addView(RoomStyle.text(activity, roomUi.membersLabel, 12, RoomStyle.MUTED, true));
        LinearLayout roster = column();
        roster.setPadding(dp(4), dp(2), dp(4), dp(2));
        roster.setBackground(RoomStyle.card(activity, roomUi.card, roomUi.border, 12));
        for (int i = 0; i < members.length(); i++) {
            JSONObject player = members.optJSONObject(i);
            if (!player.optBoolean("departed")) roster.addView(roomMember(player, i));
        }
        RoomStyle.add(peoplePanel, roster, 6);
        if (roomControls()) {
            chatPreview = RoomStyle.text(activity, "", 13, RoomStyle.TEXT, false);
            chatPreview.setSingleLine(true);
            chatPreview.setEllipsize(TextUtils.TruncateAt.END);
            chatPreview.setPadding(dp(10), dp(7), dp(10), dp(7));
            chatPreview.setBackground(RoomStyle.card(activity, roomUi.card, roomUi.border, 8));
            chatPreview.setOnClickListener(ignored -> showChat());
            RoomStyle.add(peoplePanel, chatPreview, 6);
        }
        if (!roomUi.actionsFirst) renderRoomActions();
        updateButtons();
        updateChatNotice();
    }

    private LinearLayout column() {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        return panel;
    }

    private void headerButton(LinearLayout header, Button button, int gap) {
        button.setTextSize(12);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-2, -2);
        placement.leftMargin = dp(gap);
        header.addView(button, placement);
    }

    private View roomChart(JSONObject song) {
        JSONObject options = song.optJSONObject("options");
        LinearLayout chart = new LinearLayout(activity);
        chart.setGravity(Gravity.CENTER_VERTICAL);
        chart.setBackground(RoomStyle.card(activity, roomUi.card, roomUi.border, 14));
        chart.setPadding(dp(12), dp(12), dp(12), dp(12));
        boolean hasCover = song.optBoolean("hasCover");
        boolean currentCover = song.optString("id").equals(coverHash);
        if (cover != null && currentCover) {
            android.widget.ImageView picture = new android.widget.ImageView(activity);
            picture.setContentDescription("房间谱面背景");
            picture.setImageBitmap(cover);
            picture.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams thumbnail = new LinearLayout.LayoutParams(dp(88), dp(68));
            thumbnail.rightMargin = dp(10);
            chart.addView(picture, thumbnail);
        } else if (hasCover) {
            boolean exhausted = currentCover && coverAttempts >= 3 && !loadingCover;
            TextView placeholder = RoomStyle.text(activity, exhausted ? "封面暂不可用" : "正在加载封面",
                    12, RoomStyle.MUTED, false);
            placeholder.setGravity(android.view.Gravity.CENTER);
            placeholder.setBackground(RoomStyle.card(activity, RoomStyle.PANEL, 0, 8));
            LinearLayout.LayoutParams thumbnail = new LinearLayout.LayoutParams(dp(88), dp(68));
            thumbnail.rightMargin = dp(10);
            chart.addView(placeholder, thumbnail);
        }
        LinearLayout track = column();
        String waiting = "等待房主选谱";
        if (randomRoom()) {
            String blocker = drawBlocker();
            waiting = blocker == null ? "等待房主抽签" : blocker;
        }
        TextView title = RoomStyle.text(activity, song.optString("title", waiting), 17, RoomStyle.TEXT, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        track.addView(title);
        String artist = song.optString("artist");
        if (!artist.isEmpty()) RoomStyle.add(track, RoomStyle.text(activity, artist, 13, RoomStyle.MUTED, false), 3);
        int slot = playSlot(song);
        String difficulty = options.optString(Integer.toString(slot));
        if (!difficulty.isEmpty()) {
            LinearLayout.LayoutParams tag = new LinearLayout.LayoutParams(-2, -2);
            tag.topMargin = dp(8);
            if (lobby() && !randomRoom() && options.length() > 1 && !ready()) {
                String currentId = room.optString("chartId");
                Button choose = button("我的难度 · " + slotText(slot, difficulty) + " ▾",
                        () -> chooseDifficulty(currentId));
                choose.setTextSize(13);
                choose.setAllCaps(false);
                tag.width = -1;
                track.addView(choose, tag);
            } else {
                track.addView(RoomStyle.badge(activity, "我的难度 · " + slotText(slot, difficulty), RoomStyle.ACCENT), tag);
                if (lobby() && !randomRoom() && options.length() > 1 && ready())
                    RoomStyle.add(track, RoomStyle.text(activity, "取消准备后可切换", 12, RoomStyle.MUTED, false), 3);
            }
        }
        chart.addView(track, new LinearLayout.LayoutParams(0, -2, 1));
        return chart;
    }

    private View roomMember(JSONObject player, int index) {
        String id = player.optString("id");
        String badges = id.equals(room.optString("host")) ? " · 房主" : "";
        if (id.equals(room.optString("you"))) badges += " · 你";
        LinearLayout member = new LinearLayout(activity);
        member.setGravity(Gravity.CENTER_VERTICAL);
        member.setPadding(dp(8), dp(5), dp(6), dp(5));
        int playerColor = RoomStyle.playerColor(index);
        View marker = new View(activity);
        marker.setBackground(RoomStyle.card(activity, playerColor, 0, 6));
        LinearLayout.LayoutParams mark = new LinearLayout.LayoutParams(dp(8), dp(8));
        mark.rightMargin = dp(8);
        member.addView(marker, mark);
        TextView name = RoomStyle.text(activity, player.optString("name") + badges, 14, playerColor, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        member.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        TextView newMessage = RoomStyle.badge(activity, "新消息", RoomStyle.WAITING);
        newMessage.setVisibility(View.GONE);
        LinearLayout.LayoutParams unread = new LinearLayout.LayoutParams(-2, -2);
        unread.rightMargin = dp(4);
        member.addView(newMessage, unread);
        chatBadges.put(id, newMessage);
        boolean ready = player.optBoolean("ready");
        String state = !player.optBoolean("connected", true) ? "断开"
                : !client.isCloud() && !player.optBoolean("canStart") ? "旧版"
                : roomControls() && !lobby() && !player.optBoolean("inRound") ? "旁观"
                : player.optBoolean("returned") ? "已返回"
                : player.optBoolean("finished") ? "已完成" : player.optBoolean("abandoned") ? "未完成"
                : player.optBoolean("loaded") ? "已加载" : ready ? "已准备" : "待准备";
        if (randomRoom() && lobby() && player.optBoolean("connected", true)) {
            JSONObject vote = nomination(id);
            state = vote == null ? "待提名" : vote.optBoolean("abstained") ? "已弃票" : "已提名";
        }
        member.addView(RoomStyle.badge(activity, state, ready ? RoomStyle.ACCENT : RoomStyle.MUTED));
        JSONObject choice = randomRoom() && lobby() ? nomination(id) : null;
        if (choice != null && !choice.optBoolean("abstained")) {
            Bitmap artwork = RandomChartDraw.artwork(choice);
            if (artwork != null) {
                android.widget.ImageView image = new android.widget.ImageView(activity);
                image.setImageBitmap(artwork);
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(44), dp(44));
                size.rightMargin = dp(8);
                member.addView(image, 1, size);
            }
            name.setSingleLine(false);
            name.setMaxLines(2);
            name.append("\n" + choice.optString("title") + " · 档位 " + choice.optString("difficulty"));
        }
        return member;
    }

    private void renderRoomActions() {
        List<Button> mainActions = new ArrayList<>(3);
        if (roomControls()) {
            chatButton = button("聊天", this::showChat);
            chatButton.setTag("view");
            mainActions.add(chatButton);
        }
        if (randomRoom() && lobby()) {
            String ownId = room.optString("you");
            mainActions.add(button(nomination(ownId) == null ? "提名当前选曲" : "更新我的提名",
                    this::nominateSelection, !host()));
            if (host()) {
                Button draw = button("随机开局", this::requestDraw, true);
                draw.setTag(onlineNominations());
                mainActions.add(draw);
            }
        } else if ("drawing".equals(room.optString("phase"))) {
            if (amDrawWinner() && drawUploadAttempt == room.optInt("round") && !busy
                    && room.optString("chartId").isEmpty()) {
                mainActions.add(button("重试发布", this::publishDrawWinner, true));
            }
        } else if (lobby()) {
            String readyLabel = readyQueued ? "取消排队" : ready() && !publishing ? "取消准备" : "准备";
            Button readyButton = button(readyLabel, this::toggleReady, !ready());
            readyButton.setTag(publishing && host() ? "queue"
                    : room.optString("chartId").isEmpty() ? Boolean.FALSE : null);
            mainActions.add(readyButton);
            if (host()) {
                Button start = button("开始本轮", this::startRound, ready());
                start.setTag(everyoneCanStart());
                mainActions.add(start);
            }
        } else if ("loading".equals(room.optString("phase"))) {
            JSONObject mine = localPlayer();
            boolean confirmed = mine != null && mine.optBoolean("loaded");
            String waiting = !inRound() ? "本轮正在加载，请等待下一轮"
                    : confirmed ? "本机已就绪，等待队友加载完成后倒计时"
                    : preparing ? "正在切换到本轮谱面和难度" : "正在确认本机谱面并通知服务器";
            body.addView(label(waiting, 13, RoomStyle.MUTED));
            if (randomRoom() && inRound() && !busy && !preparing && readySelection() == null) {
                mainActions.add(button("重试加载", this::retryDrawLoading));
            }
        } else if ("scheduled".equals(room.optString("phase"))) {
            body.addView(label("即将进入游戏，音乐会按房间时间开始", 13, RoomStyle.MUTED));
        } else if ("results".equals(room.optString("phase"))) {
            mainActions.add(button("本轮排行榜", () -> scoreboard.show(room), true));
            if (client.isCloud() ? canReturn() : host()) {
                mainActions.add(button("返回准备", this::endRound));
            }
        } else {
            body.addView(label("本轮游玩中", 13, RoomStyle.MUTED));
            JSONObject local = localPlayer();
            if ((client.isCloud() || roomControls()) && local != null && !local.optBoolean("returned")
                    && (local.optBoolean("finished") || local.optBoolean("abandoned"))) {
                mainActions.add(button("返回房间", () -> completeRound("again")));
            }
            if ((client.isCloud() || roomControls()) && local != null && !local.optBoolean("finished")
                    && !local.optBoolean("abandoned") && startedRound == room.optInt("round")) {
                mainActions.add(button("退出本局", this::abandonRound));
            }
            if (host()) mainActions.add(button("提前结算", () -> new AlertDialog.Builder(activity, THEME)
                    .setMessage("提早结算时，仍在游玩的成员会被记为未完成。")
                    .setNegativeButton("取消", null).setPositiveButton("结算", (ignored, which) -> endRound()).show()));
        }
        if (!mainActions.isEmpty()) roomRow(body, mainActions.toArray(new Button[0]));
    }

    private void showChat() {
        if (!roomControls()) return;
        chat.show(room.optJSONArray("chat"));
        if (chat.markRead()) updateChatNotice();
    }

    private void updateChatNotice() {
        String count = chat.unreadCount();
        String sender = chat.latestSender();
        activity.showRoomChatNotice(sender, count);
        if (chatButton != null) {
            chatButton.setText(count.isEmpty() ? "聊天" : "聊天 · " + count);
        }
        if (chatPreview != null) {
            chatPreview.setVisibility(count.isEmpty() ? View.GONE : View.VISIBLE);
            chatPreview.setText(sender + " 发来消息 · " + chat.latestText());
        }
        for (Map.Entry<String, TextView> badge : chatBadges.entrySet()) {
            badge.getValue().setVisibility(chat.hasUnread(badge.getKey()) ? View.VISIBLE : View.GONE);
        }
    }

    private void showHistory() {
        if (room == null) return;
        JSONArray history = room.optJSONArray("history");
        if (history == null || history.length() == 0) {
            scoreboard.show(room.optJSONObject("lastResult"));
            return;
        }
        String[] labels = new String[history.length()];
        for (int i = 0; i < labels.length; i++) {
            JSONObject entry = history.optJSONObject(i);
            JSONObject song = entry.optJSONObject("song");
            labels[i] = "第 " + entry.optInt("round") + " 局  ·  " + song.optString("title")
                    + "  ·  Lv." + song.optJSONObject("options").optString(song.optString("difficulty"));
        }
        new AlertDialog.Builder(activity, THEME).setTitle("最近对局")
                .setItems(labels, (dialog, which) -> scoreboard.show(history.optJSONObject(which)))
                .setNegativeButton("关闭", null).show();
    }

    private void showRoomMenu() {
        if (room == null || roomMenu != null) return;
        List<String> labels = new ArrayList<>();
        List<Runnable> commands = new ArrayList<>();
        if (lobby()) {
            labels.add("导入官方谱面");
            commands.add(activity::importOfficialCharts);
            if (host() && roomControls()) {
                labels.add("转让房主");
                commands.add(this::chooseHost);
                if (room.optString("roomType").isEmpty()) {
                    labels.add("房主规则 · " + hostPolicyLabel(room.optString("hostPolicy")));
                    commands.add(this::chooseHostPolicy);
                }
            }
            if (host() && client.isCloud() && otherMembers().size() > 0) {
                labels.add("移除成员");
                commands.add(this::chooseMemberToRemove);
            }
        }
        if (room.optJSONObject("lastResult") != null) {
            labels.add("对局记录 · 最近 10 局");
            commands.add(this::showHistory);
        }
        labels.add("离开房间");
        commands.add(this::leave);
        roomMenu = new AlertDialog.Builder(activity, THEME).setTitle("房间选项")
                .setItems(labels.toArray(new String[0]), (picker, which) -> commands.get(which).run())
                .setNegativeButton("关闭", null)
                .setOnDismissListener(ignored -> roomMenu = null)
                .show();
        RoomStyle.window(roomMenu, 390, roomUi);
    }

    private void chooseMemberToRemove() {
        if (!host() || !lobby()) return;
        List<JSONObject> candidates = otherMembers();
        String[] names = candidates.stream().map(member -> member.optString("name")).toArray(String[]::new);
        if (names.length == 0) return;
        AlertDialog selector = new AlertDialog.Builder(activity, THEME).setTitle("选择要移除的成员")
                .setItems(names, (picker, which) -> confirmKick(candidates.get(which)))
                .setNegativeButton("取消", null).show();
        RoomStyle.window(selector, 390);
    }

    private List<JSONObject> otherMembers() {
        List<JSONObject> others = new ArrayList<>();
        JSONArray members = room.optJSONArray("players");
        String you = room.optString("you");
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.optJSONObject(i);
            if (!member.optBoolean("departed") && !you.equals(member.optString("id"))) others.add(member);
        }
        return others;
    }

    private boolean randomRoom() {
        return room != null && "random".equals(room.optString("roomType"));
    }

    private JSONObject nomination(String playerId) {
        JSONArray nominations = room.optJSONArray("nominations");
        for (int i = 0; nominations != null && i < nominations.length(); i++) {
            JSONObject entry = nominations.optJSONObject(i);
            if (entry != null && playerId.equals(entry.optString("playerId"))) return entry;
        }
        return null;
    }

    private boolean onlineNominations() {
        return drawBlocker() == null;
    }

    private String drawBlocker() {
        boolean hasChart = false;
        JSONArray members = room.optJSONArray("players");
        for (int i = 0; i < members.length(); i++) {
            JSONObject member = members.optJSONObject(i);
            if (member.optBoolean("departed")) continue;
            JSONObject vote = nomination(member.optString("id"));
            if (!member.optBoolean("connected", true)) return "等待玩家重新连接";
            if (vote == null) return "等待玩家选谱或弃票";
            if (!vote.optBoolean("abstained")) hasChart = true;
        }
        return hasChart ? null : "至少需要一人选谱";
    }

    private void nominateSelection() {
        if (!checkMods()) return;
        if (!randomRoom() || !lobby() || busy) return;
        OriginalSelection selection = OriginalSelection.read();
        if (selection == null) {
            setStatus("请先在原版选曲页选中一首曲目和难度");
            return;
        }
        if (client.isCloud() && selection.id > 7) {
            setStatus("云房间仅支持 Simai 的 1 至 7 号难度");
            return;
        }
        RoomClient target = client;
        String route = path("nominate");
        String auth = token;
        submit("正在校验本地谱面…", () -> {
            File folder = OriginalChartPackage.selectedFolder(activity.getExternalFilesDir(null), selection);
            return nominateFolder(target, route, auth, folder, selection.cover, selection.id, selection.title);
        }, this::applyMutation);
    }

    private JSONObject nominateFolder(RoomClient target, String route, String auth, File folder,
            String cover, int difficulty, String title) throws Exception {
        JSONObject payload = new JSONObject();
        String hash = CloudChartPackage.nominationHash(folder, cover, difficulty, payload);
        JSONObject sources = localDrawSources();
        String id = hash + ":" + difficulty;
        sources.remove(id);
        while (sources.length() >= 8) sources.remove(sources.keys().next());
        sources.put(id, new JSONObject().put("folder", folder.getPath()).put("cover", cover));
        preferences.edit().putString("randomSources", sources.toString()).apply();
        return callRoom(target, route, auth, payload.put("chartHash", hash)
                .put("title", title == null || title.isEmpty() ? folder.getName() : title)
                .put("difficulty", difficulty));
    }

    private void nominateOnline(RoomLibrary.Pick pick) {
        if (!checkMods()) return;
        if (busy || !lobby() || !randomRoom()) return;
        if (pick.difficulty > 7 && client.isCloud()) { setStatus("云房支持 1 至 7 号难度"); return; }
        RoomClient target = client;
        String route = path("nominate");
        String auth = token;
        DownloadProgress download = new DownloadProgress();
        String title = pick.song.optString("title");
        download.begin(title, "正在获取在线谱面信息");
        receiving = download;
        submitTransfer("", () -> {
            JSONObject meta = library.nomination(pick);
            String hash = meta.getString("roomHash");
            JSONObject sources = localDrawSources();
            String id = hash + ":" + pick.difficulty;
            sources.remove(id);
            while (sources.length() >= 8) sources.remove(sources.keys().next());
            sources.put(id, new JSONObject().put("librarySource", meta.getString("source")));
            preferences.edit().putString("randomSources", sources.toString()).apply();
            JSONObject payload = new JSONObject().put("chartHash", hash).put("title", title)
                    .put("difficulty", pick.difficulty);
            if (meta.has("thumbnail")) payload.put("thumbnail", meta.get("thumbnail"));
            return callRoom(target, route, auth, payload);
        }, this::applyMutation);
    }

    private JSONObject localDrawSources() {
        try { return new JSONObject(preferences.getString("randomSources", "{}")); }
        catch (org.json.JSONException error) { return new JSONObject(); }
    }

    private void requestDraw() {
        if (!checkMods()) return;
        if (!randomRoom() || !lobby() || !host() || !onlineNominations()) return;
        RoomClient target = client;
        String route = path("draw");
        String auth = token;
        submit("正在抽签…", () -> callRoom(target, route, auth, new JSONObject()), this::applyMutation);
    }

    private boolean amDrawWinner() {
        JSONObject draw = room.optJSONObject("draw");
        return draw != null && room.optString("you").equals(draw.optString("winnerId"));
    }

    private void publishDrawWinner() {
        if (busy || !randomRoom() || !amDrawWinner() || !"drawing".equals(room.optString("phase"))
                || !room.optString("chartId").isEmpty()) return;
        JSONObject draw = room.optJSONObject("draw");
        if (countdown.serverNow(room) < draw.optLong("revealAt")) return;
        JSONObject winner = RandomChartDraw.winner(draw);
        if (winner == null) return;
        int round = room.optInt("round");
        String hash = winner.optString("chartHash");
        int difficulty = winner.optInt("difficulty");
        JSONObject source = localDrawSources().optJSONObject(hash + ":" + difficulty);
        drawUploadAttempt = round;
        if (source == null) {
            setStatus("此设备上没有中签谱面的提名记录，请回到提名时使用的设备。");
            render();
            return;
        }
        if (source.has("librarySource")) {
            RoomClient target = client;
            String roomCode = code;
            String auth = token;
            submitTransfer("服务器正在从谱库取出中签曲目…", () -> target.selectLibrary(roomCode,
                    auth, round, hash, difficulty, source.getString("librarySource")), this::applyMutation);
            return;
        }
        File folder = new File(source.optString("folder"));
        String coverName = source.optString("cover");
        RoomClient target = client;
        String roomCode = code;
        String auth = token;
        Publication progress = new Publication();
        publishing = true;
        publication = progress;
        submitTransfer("正在发布中签谱包…", () -> {
            JSONObject next = target.publishDraw(roomCode, auth, round, hash, difficulty, folder, coverName, progress);
            String local = folder.getCanonicalPath();
            if (progress.snapshot.stage == RoomClient.PublishStage.REUSED) {
                try { if (!hash.equals(CloudChartPackage.nominationHash(folder, coverName, difficulty))) local = null; }
                catch (Exception missing) { local = null; }
            }
            return new LibraryPublication(next, local);
        }, result -> {
            publication = null;
            publishing = false;
            if (room != null && room.optInt("round") == round && !lobby() && result.folder != null) {
                JSONObject song = result.room.optJSONObject("song");
                if (song != null) {
                    downloadedDirectory = result.folder;
                    downloadedHash = song.optString("id");
                    preferences.edit().putString("received", downloadedHash)
                            .putString("receivedDirectory", downloadedDirectory)
                            .remove("receivedRefreshPending").apply();
                }
            }
            applyMutation(result.room);
        });
    }

    private void retryDrawLoading() {
        drawPrepareAttempt = drawDownloadAttempt = 0;
        driveRandomRound();
    }

    private void driveRandomRound() {
        if (!randomRoom() || !resumed || !inRound()) return;
        String phase = room.optString("phase");
        int round = room.optInt("round");
        if ("drawing".equals(phase)) {
            if (shownDrawRound != round) {
                shownDrawRound = round;
                show();
            }
            if (drawUploadAttempt != round) publishDrawWinner();
        } else if ("loading".equals(phase) && !busy && !preparing && readySelection() == null) {
            String hash = room.optJSONObject("song").optString("id");
            if (hash.equals(downloadedHash) && downloadedDirectory != null) {
                if (drawPrepareAttempt != round) {
                    drawPrepareAttempt = round;
                    prepareDownloadedSelection();
                }
            } else if (drawDownloadAttempt != round) {
                drawDownloadAttempt = round;
                download(true);
            }
        }
    }

    private void publishSelected() {
        if (busy || closed || client == null || room == null || !host() || !lobby()) return;
        OriginalSelection selected = OriginalSelection.read();
        if (selected == null) {
            setStatus("请先在原版选曲页选中一首曲目");
            return;
        }
        String selectionKey = selected.key();
        RoomClient target = client;
        String route = path("upload");
        String auth = token;
        String roomCode = code;
        publishing = true;
        Publication progress = new Publication();
        publication = progress;
        submitTransfer("", () -> {
            if (target.isCloud()) {
                CloudChartPackage chart = CloudChartPackage.fromSelection(activity.getExternalFilesDir(null), selected);
                return target.publishCloud(roomCode, auth, chart, selected.id, progress);
            }
            byte[] archive = OriginalChartPackage.publish(activity.getExternalFilesDir(null), selected);
            return target.publish(route, auth, archive, selected.id, selected.cover, progress);
        }, next -> {
            publishedSelection = selectionKey;
            publishedHash = next.optJSONObject("song").optString("id");
            try {
                downloadedDirectory = OriginalChartPackage.selectedFolder(activity.getExternalFilesDir(null),
                        selected).getPath();
                downloadedHash = publishedHash;
                preferences.edit().putString("received", downloadedHash)
                        .putString("receivedDirectory", downloadedDirectory)
                        .remove("receivedRefreshPending").apply();
            } catch (java.io.IOException ignored) { }
            publishing = false;
            publication = null;
            boolean queue = readyQueued;
            readyQueued = false;
            setStatus(progress.snapshot.stage == RoomClient.PublishStage.REUSED
                    ? "已复用服务器上的相同谱包，发布完成" : "谱面发布完成");
            update(next);
            if (queue && readySelection() != null && !ready()) sendReady(true);
        });
    }

    private void pickLibraryChart() {
        if (busy || client == null || !lobby() || (!randomRoom() && (!client.isCloud() || !host()))) return;
        if (library.session(server.address, server.pin) == null) {
            RoomClient current = client;
            library.showAccount(server.address, server.pin, false, () -> {
                if (client == current) pickLibraryChart();
            });
            return;
        }
        RoomClient intendedRoom = client;
        library.showCatalog(server.address, server.pin, pick -> {
            if (client != intendedRoom || !lobby()) return;
            if (randomRoom()) nominateOnline(pick);
            else publishLibraryChart(pick);
        });
    }

    private void publishLibraryChart(RoomLibrary.Pick pick) {
        if (busy || closed || client == null || !client.isCloud() || !host() || !lobby()) return;
        RoomClient target = client;
        String auth = token;
        String roomCode = code;
        DownloadProgress task = new DownloadProgress();
        task.begin(pick.song.optString("title"), "正在核对在线谱面");
        publishing = true;
        receiving = task;
        submitTransfer("", () -> {
            JSONObject meta = library.identity(pick, true);
            task.status("服务器正在从谱库取谱，无需手机上传");
            JSONObject next = target.selectLibrary(roomCode, auth, 0, meta.getString("roomHash"),
                    pick.difficulty, meta.getString("source"));
            JSONObject selected = next.optJSONObject("song");
            String expected = meta.getString("chartSha256") + ":" + meta.getString("musicSha256");
            if (selected == null || !expected.equals(selected.optString("identity"))) {
                throw new java.io.IOException("谱库内容已变化，请刷新后重新选曲");
            }
            return next;
        }, next -> {
            publishedSelection = null;
            publishedHash = null;
            publishing = false;
            boolean queue = readyQueued;
            readyQueued = false;
            applyMutation(next);
            // The room already has the chart. Other players can start fetching immediately.
            if (client != target || !lobby() || !next.optString("chartId").equals(room.optString("chartId"))) return;
            readyAfterPrepare = queue;
            download(queue);
        });
    }

    private static final class LibraryPublication {
        final JSONObject room;
        final String folder;
        LibraryPublication(JSONObject room, String folder) { this.room = room; this.folder = folder; }
    }

    private void addPublishProgress(LinearLayout parent) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(RoomStyle.card(activity, RoomStyle.CARD, RoomStyle.BORDER, 12));
        publishTitle = RoomStyle.text(activity, "", 14, RoomStyle.TEXT, true);
        publishDetail = RoomStyle.text(activity, "", 12, RoomStyle.MUTED, false);
        publishBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        publishBar.setMax(100);
        publishBar.setProgressTintList(ColorStateList.valueOf(RoomStyle.ACCENT));
        publishBar.setIndeterminateTintList(ColorStateList.valueOf(RoomStyle.ACCENT));
        publishBar.setProgressBackgroundTintList(ColorStateList.valueOf(RoomStyle.BORDER));
        card.addView(publishTitle);
        RoomStyle.add(card, publishBar, 3);
        RoomStyle.add(card, publishDetail, 2);
        RoomStyle.add(parent, card, 8);
        updatePublishProgress();
    }

    private void updatePublishProgress() {
        if (publication == null || publishBar == null) return;
        Publication.Snapshot current = publication.snapshot;
        long idle = Math.max(0, SystemClock.elapsedRealtime() - current.updated) / 1000;
        String title;
        String detail = "";
        boolean uploading = current.stage == RoomClient.PublishStage.UPLOADING;
        publishBar.setIndeterminate(!uploading);
        switch (current.stage) {
            case CHECKING:
                title = "正在查询可复用的谱包";
                break;
            case UPLOADING:
                title = "正在上传谱包";
                int percent = current.total == 0 ? 0 : (int) (current.sent * 100L / current.total);
                publishBar.setProgress(percent);
                detail = DownloadProgress.sizeLabel(current.sent) + " / " + DownloadProgress.sizeLabel(current.total)
                        + " · " + percent + "%";
                if (idle >= 5) detail += " · " + idle + " 秒未发送新数据";
                break;
            case CONFIRMING:
                title = "上传完成，等待服务器确认";
                break;
            case REUSED:
                title = "已找到相同谱包";
                break;
            default:
                title = "正在打包谱面";
                break;
        }
        if (detail.isEmpty() && idle >= 1) detail = "已等待 " + idle + " 秒";
        publishTitle.setText(title);
        publishDetail.setText(detail);
        publishDetail.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        main.removeCallbacks(publishTick);
        main.postDelayed(publishTick, 200);
    }

    private void clearPublishViews() {
        main.removeCallbacks(publishTick);
        publishTitle = publishDetail = null;
        publishBar = null;
    }

    private void loadCover() {
        if (client == null || room == null) return;
        JSONObject song = room.optJSONObject("song");
        String hash = song.optString("id");
        if (!hash.equals(coverHash)) {
            cover = null;
            coverHash = hash;
            loadingCover = false;
            coverAttempts = 0;
            retryCoverAt = 0;
        }
        if (!song.optBoolean("hasCover") || cover != null || loadingCover || coverAttempts >= 3
                || SystemClock.elapsedRealtime() < retryCoverAt) return;
        loadingCover = true;
        coverAttempts++;
        RoomClient target = client;
        String route = path("cover");
        String auth = token;
        coverWorker.execute(() -> {
            Bitmap bitmap = null;
            try {
                byte[] data = target.cover(route, auth, hash);
                BitmapFactory.Options size = new BitmapFactory.Options();
                size.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, size);
                if (size.outWidth > 0 && size.outHeight > 0) {
                    size.inSampleSize = 1;
                    while (Math.max(size.outWidth, size.outHeight) / size.inSampleSize > 1200) {
                        size.inSampleSize *= 2;
                    }
                    size.inJustDecodeBounds = false;
                    bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, size);
                }
            } catch (Exception ignored) {
                // Retry transient errors separately from chart and room requests.
            }
            Bitmap result = bitmap;
            main.post(() -> {
                if (closed || client != target || !hash.equals(coverHash)) return;
                cover = result;
                loadingCover = false;
                retryCoverAt = SystemClock.elapsedRealtime() + 2000L * coverAttempts;
                if (result != null || coverAttempts >= 3) render();
            });
        });
    }

    private void toggleReady() {
        if (client == null || room == null || !lobby()) return;
        if (publishing && host()) {
            readyQueued = !readyQueued;
            setStatus(readyQueued ? "谱包就绪后自动准备" : "已取消准备排队");
            render();
            return;
        }
        boolean next = !ready();
        if (next && !checkMods()) return;
        if (next && readySelection() == null) {
            readyAfterPrepare = true;
            if (downloadedHash != null && downloadedHash.equals(room.optJSONObject("song").optString("id"))) {
                prepareDownloadedSelection();
            } else {
                download(true);
            }
            return;
        }
        sendReady(next);
    }

    private static final String MOD_HELP = "联机禁用 MOD。请在原版选曲页关闭全部 MOD（含自动游玩），再回房间准备。";

    private boolean checkMods() {
        if (OriginalSelection.modsOff()) return true;
        setStatus(MOD_HELP);
        return false;
    }

    private void sendReady(boolean next) {
        if (next && !checkMods()) return;
        RoomClient target = client;
        String route = path("ready");
        String chart = room.optString("chartId");
        String auth = token;
        submit("正在更新准备状态…", () -> callRoom(target, route, auth,
                new JSONObject().put("ready", next).put("chartId", chart)), this::applyMutation);
    }

    private OriginalSelection readySelection() {
        OriginalSelection selection = OriginalSelection.read();
        if (selection == null || room == null) return null;
        JSONObject song = room.optJSONObject("song");
        String hash = song.optString("id");
        if (selection.id != playSlot(song)) return null;
        if (hash.equals(publishedHash) && selection.key().equals(publishedSelection)) return selection;
        if (hash.equals(downloadedHash) && downloadedDirectory != null) {
            try {
                File folder = OriginalChartPackage.selectedFolder(activity.getExternalFilesDir(null), selection);
                if (folder.getPath().equals(downloadedDirectory)) return selection;
            } catch (java.io.IOException ignored) {
                return null;
            }
        }
        return null;
    }

    private void startRound() {
        if (!checkMods()) return;
        if (client == null || !lobby() || !host() || !everyoneCanStart()) return;
        RoomClient target = client;
        String route = path("start");
        String chart = room.optString("chartId");
        String auth = token;
        submit("正在发起同步开局…",
                () -> callRoom(target, route, auth, new JSONObject().put("chartId", chart)), this::applyMutation);
    }

    private void endRound() {
        if (client == null) return;
        String phase = room.optString("phase");
        if ("results".equals(phase) && (host() || client.isCloud())) completeRound("again");
        else if ("playing".equals(phase) && host()) completeRound("finish");
    }

    private void completeRound(String action) {
        if (client == null || room == null) return;
        RoomClient target = client;
        String route = path(action);
        String auth = token;
        int round = room.optInt("round");
        submit("正在更新本轮状态…", () -> callRoom(target, route, auth,
                new JSONObject().put("round", round)), next -> {
            if ("again".equals(action) && awaitingResult == round) awaitingResult = 0;
            applyMutation(next);
            if ("again".equals(action)) showPreparationRoom();
        });
    }

    private void returnToRoom() {
        if (room == null) return;
        if (lobby() || roomControls() && room.optInt("round") != scoreboard.displayedRound()) {
            showPreparationRoom();
        } else completeRound("again");
    }

    private void showPreparationRoom() {
        if (!resumed) return;
        if (!OriginalSelection.returnFromResults(moved -> {
            if (resumed && room != null) show();
        })) show();
    }

    private static String hostPolicyLabel(String policy) {
        if ("winner".equals(policy)) return "第一名接任";
        if ("rotation".equals(policy)) return "按加入顺序轮换";
        return "固定房主";
    }

    private void chooseHost() {
        if (!roomControls() || !host() || !lobby()) return;
        List<JSONObject> candidates = otherMembers();
        candidates.removeIf(member -> !member.optBoolean("connected", true));
        List<String> names = new ArrayList<>();
        for (JSONObject member : candidates) names.add(member.optString("name"));
        if (names.isEmpty()) {
            Toast.makeText(activity, "没有在线的成员可以接任", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(activity, THEME).setTitle("选择新房主")
                .setItems(names.toArray(new String[0]), (picker, position) -> {
                    JSONObject member = candidates.get(position);
                    new AlertDialog.Builder(activity, THEME).setMessage("将房主转让给 " + names.get(position) + "？")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("转让", (confirm, which) -> {
                                if (host() && lobby()) roomAction("transferHost", "playerId", member.optString("id"));
                            }).show();
                }).setNegativeButton("取消", null).show();
    }

    private void chooseHostPolicy() {
        if (!roomControls() || !host() || !lobby()) return;
        String[] policies = {"fixed", "winner", "rotation"};
        String[] labels = {hostPolicyLabel(policies[0]), hostPolicyLabel(policies[1]), hostPolicyLabel(policies[2])};
        String current = room.optString("hostPolicy");
        int selected = "winner".equals(current) ? 1 : "rotation".equals(current) ? 2 : 0;
        new AlertDialog.Builder(activity, THEME).setTitle("结算后的房主规则")
                .setSingleChoiceItems(labels, selected, (picker, position) -> {
                    picker.dismiss();
                    if (host() && lobby()) roomAction("hostPolicy", "policy", policies[position]);
                }).setNegativeButton("取消", null).show();
    }

    private boolean sendChat(String text, Runnable sent, Runnable failed) {
        if (!roomControls() || busy) return false;
        RoomClient target = client;
        String route = path("chat");
        String auth = token;
        startOperation("正在发送消息…", () -> callRoom(target, route, auth, new JSONObject().put("text", text)),
                next -> { applyMutation(next); sent.run(); }, false, failed);
        return true;
    }

    private void roomAction(String action, String field, String value) {
        RoomClient target = client;
        String route = path(action);
        String auth = token;
        submit("正在更新房间…", () -> callRoom(target, route, auth, new JSONObject().put(field, value)),
                this::applyMutation);
    }

    private void abandonRound() {
        AlertDialog confirm = new AlertDialog.Builder(activity, THEME)
                .setMessage("本局将记为未完成。可在原版暂停菜单退出游玩。")
                .setNegativeButton("继续游玩", null)
                .setPositiveButton("退出本局", (dialog, which) -> {
                    if (client == null || room == null || startedRound != room.optInt("round")
                            || !"playing".equals(room.optString("phase"))) return;
                    RoomClient target = client;
                    String route = path("score");
                    String auth = token;
                    int round = startedRound;
                    int sequence = ++scoreSequence;
                    submit("正在退出本局…", () -> callRoom(target, route, auth,
                            new JSONObject().put("round", round).put("sequence", sequence)
                                    .put("status", "abandoned")), this::applyMutation);
                }).show();
        RoomStyle.window(confirm, 400);
    }

    private boolean canReturn() {
        if (client == null || room == null) return false;
        String phase = room.optString("phase");
        if (roomControls()) {
            JSONObject previous = room.optJSONObject("lastResult");
            if (previous != null && previous.optInt("round") == scoreboard.displayedRound()) return true;
        } else if (!client.isCloud()) return host() && "results".equals(phase);
        JSONObject local = localPlayer();
        return local != null && !local.optBoolean("returned")
                && ("results".equals(phase) || "playing".equals(phase))
                && (local.optBoolean("finished") || local.optBoolean("abandoned"));
    }

    private void confirmKick(JSONObject player) {
        if (client == null || !client.isCloud() || !host() || !lobby()) return;
        AlertDialog confirm = new AlertDialog.Builder(activity, THEME)
                .setMessage("移除房间成员 " + player.optString("name") + "？")
                .setNegativeButton("取消", null)
                .setPositiveButton("移除", (dialog, which) -> {
                    if (client == null || !host() || !lobby()) return;
                    RoomClient target = client;
                    String route = path("kick");
                    String auth = token;
                    submit("正在移除成员…", () -> callRoom(target, route, auth,
                            new JSONObject().put("playerId", player.optString("id"))), this::applyMutation);
                }).show();
        RoomStyle.window(confirm, 400);
    }

    private void startGame(boolean inForeground) {
        if (!inRound()) return;
        OriginalSelection selection = inForeground && ready() ? readySelection() : null;
        OriginalTelemetry prior = inForeground ? OriginalTelemetry.read() : null;
        telemetryBaseline = prior == null ? 0 : prior.generation;
        activeGeneration = 0;
        startedRound = room.optInt("round");
        scoreSequence = 0;
        terminalAt = lastGameplayAt = 0;
        lastScore = null;
        observedGameplay = postedTerminal = false;
        introSamples = observedIntroMs = timingChecks = 0;
        lastSampleTime = 0;
        skipCalibration = false;
        if (selection != null && selection.startGame()) {
            Log.i("AdxRoomSync", "native launch accepted round=" + startedRound);
            OriginalSelection.blockRoundRestart(true);
            awaitingResult = startedRound;
            startedAt = SystemClock.elapsedRealtime();
            schedulePoll(300);
            setStatus("已调用原版开始");
            return;
        }
        String failure = inForeground && !OriginalSelection.modsOff() ? MOD_HELP : inForeground ? "未能开局，请确认原版停在房间曲目的选曲页。"
                : resumed ? "同步信号到达过晚，已错过开局。建议检查网络，回房重试。"
                : "游戏不在前台，已错过本轮开局。";
        setStatus(failure);
        if (resumed) Toast.makeText(activity, failure, Toast.LENGTH_LONG).show();
        startedAt = 0;
        schedulePoll(500);
    }

    private boolean everyoneCanStart() {
        JSONArray members = room.optJSONArray("players");
        if (room.optString("chartId").isEmpty()) return false;
        if (members == null) return false;
        for (int i = 0; i < members.length(); i++) {
            JSONObject player = members.optJSONObject(i);
            if (player.optBoolean("departed")) continue;
            if (!player.optBoolean("ready") || !player.optBoolean(client.isCloud() ? "connected" : "canStart")) return false;
        }
        return members.length() > 0;
    }

    private boolean lobby() {
        return room != null && "lobby".equals(room.optString("phase"));
    }

    private boolean roomControls() {
        return client != null && room != null && room.optBoolean("roomControls");
    }

    private boolean inRound() {
        if (!roomControls()) return true;
        JSONObject player = localPlayer();
        return player != null && player.optBoolean("inRound");
    }

    private void applyMutation(JSONObject next) {
        setStatus("");
        update(next);
    }

    private void download(boolean selectAfterTransfer) {
        boolean drawLoading = randomRoom() && "loading".equals(room.optString("phase")) && inRound();
        if (busy || closed || client == null || room == null || (!lobby() && !drawLoading)) return;
        RoomClient target = client;
        String auth = token;
        String route = path("package");
        JSONObject song = room.optJSONObject("song");
        String expected = song.optString("id");
        String contentHash = song.optString("chartHash");
        boolean verifyContents = target.isCloud() || drawLoading;
        DownloadProgress progress = new DownloadProgress();
        progress.begin(song.optString("title"), "正在核对本地谱面和音乐，尚未下载");
        java.util.concurrent.atomic.AtomicBoolean reused = new java.util.concurrent.atomic.AtomicBoolean();
        receiving = progress;
        submitTransfer("", () -> {
            File root = activity.getExternalFilesDir(null);
            File cache = activity.getCacheDir();
            if (root == null) throw new java.io.IOException("无法访问本地谱库");
            String core = song.optString("identity", "").toLowerCase(java.util.Locale.ROOT);
            if (!core.matches("[a-f0-9]{64}:[a-f0-9]{64}")) core = "";
            File local = OriginalChartPackage.roomCopy(root, cache, verifyContents ? contentHash : "", core);
            if (local != null) {
                reused.set(true);
                Log.d("AdxSelection", "Local chart verified; skip package request");
                return local.getPath();
            }
            RoomClient.checkCancelled();
            progress.status("本地未找到匹配，正在下载谱包");
            File downloaded = target.download(route, auth, expected, cache, progress);
            try {
                String identity = verifyContents ? CloudChartPackage.verify(downloaded, contentHash) : "";
                if (verifyContents && !core.isEmpty() && !identity.equals(core))
                    throw new java.io.IOException("房间谱面或音频指纹不符，请重新选曲");
                progress.status("正在导入谱面");
                File installed = OriginalChartPackage.install(root, downloaded,
                        expected, verifyContents ? contentHash : "").getCanonicalFile();
                if (verifyContents) OriginalChartPackage.rememberCloud(root, cache, contentHash, identity, installed);
                return installed.getPath();
            } finally {
                downloaded.delete();
            }
        }, directory -> finishDownload(expected, directory, selectAfterTransfer, reused.get()));
    }

    private void finishDownload(String hash, String directory, boolean selectAfterTransfer, boolean reused) {
        if (room == null || !hash.equals(room.optJSONObject("song").optString("id"))) {
            readyAfterPrepare = false;
            setStatus("谱包已保存，房主已切换谱面。");
            return;
        }
        downloadedHash = hash;
        downloadedDirectory = directory;
        preferences.edit().putString("received", hash).putString("receivedDirectory", directory)
                .remove("receivedRefreshPending").apply();
        if (selectAfterTransfer) prepareDownloadedSelection();
        else setStatus(reused ? "已复用本地谱面，未下载谱包" : "已导入，可以准备");
    }

    private void prepareDownloadedSelection() {
        if (room == null || downloadedDirectory == null || downloadedHash == null
                || !downloadedHash.equals(room.optJSONObject("song").optString("id"))) return;
        if (preparing && room.optString("chartId").equals(preparingChart)) return;
        preparing = true;
        preparingChart = room.optString("chartId");
        selectionAttempts = 0;
        selectionGeneration++;
        prepareUntil = SystemClock.elapsedRealtime() + 18000;
        setStatus("正在加载本曲并选择难度…");
        if (dialog != null && dialog.isShowing()) {
            // Allow the stock picker to process the single-chart selection.
            reopenAfterPrepare = true;
            dialog.dismiss();
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
        }
        updateButtons();
        main.removeCallbacks(preparePoll);
        main.post(preparePoll);
    }

    private void checkPreparation() {
        if (closed || room == null || !room.optString("chartId").equals(preparingChart)) {
            cancelPreparation();
            return;
        }
        if (readySelection() != null) {
            boolean send = readyAfterPrepare && lobby();
            boolean reopen = reopenAfterPrepare && lobby();
            cancelPreparation();
            setStatus("已选中房间谱面和难度");
            if (send) sendReady(true);
            if (reopen) show();
            if (randomRoom() || "loading".equals(room.optString("phase"))) schedulePoll(0);
            return;
        }
        if (selectionAttempts >= 5 || SystemClock.elapsedRealtime() >= prepareUntil) {
            boolean reopen = reopenAfterPrepare && lobby();
            cancelPreparation();
            setStatus(randomRoom() ? "自动加载超时。请进入原版选曲页，再到房间点「重试加载」。"
                    : "自动选谱超时。可回到原版选曲页刷新，再回房间点「准备」。");
            if (reopen) show();
            return;
        }
        if (resumed && !selectionPending && selectionAttempts < 5) {
            File root = activity.getExternalFilesDir(null);
            if (root != null) {
                try {
                    String levels = new File(root, "levels").getCanonicalPath() + File.separator;
                    if (downloadedDirectory.startsWith(levels)) {
                        String relative = downloadedDirectory.substring(levels.length()).replace(File.separatorChar, '/');
                        int generation = selectionGeneration;
                        int slot = playSlot(room.optJSONObject("song"));
                        selectionPending = OriginalSelection.selectChart(relative, slot, ok -> {
                            if (generation != selectionGeneration || !preparing) return;
                            selectionPending = false;
                            selectionAttempts++;
                            if (ok) {
                                main.removeCallbacks(preparePoll);
                                main.post(preparePoll);
                            }
                        });
                    }
                } catch (java.io.IOException inaccessible) {
                    Log.w("AdxSelection", "Unable to resolve the original level directory", inaccessible);
                }
            }
        }
        main.postDelayed(preparePoll, 550);
    }

    private void cancelPreparation() {
        main.removeCallbacks(preparePoll);
        selectionGeneration++;
        preparing = readyAfterPrepare = selectionPending = reopenAfterPrepare = false;
        preparingChart = null;
        updateButtons();
    }

    private void copyCode() {
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("房间码", code));
        setStatus("已复制房间码 " + code);
    }

    private void leave() {
        RoomClient target = client;
        if (target == null) return;
        String route = path("leave");
        String auth = token;
        clearRoom("已离开房间");
        worker.execute(() -> {
            try { callRoom(target, route, auth, new JSONObject()); }
            catch (Exception ignored) { }
        });
    }

    private void clearRoom(String reason) {
        cancelOperation();
        if (client != null) client.close();
        client = null;
        room = null;
        personalSlot = 0;
        code = token = key = downloadedHash = downloadedDirectory = null;
        publishedSelection = publishedHash = coverHash = null;
        prefetchedChart = null;
        cover = null;
        countdown.reset();
        scoreboard.reset();
        chat.reset();
        if (roomMenu != null) roomMenu.dismiss();
        updateChatNotice();
        OriginalSelection.blockRoundRestart(false);
        cancelPreparation();
        startedRound = loadedRound = awaitingResult = 0;
        shownDrawRound = drawDownloadAttempt = drawPrepareAttempt = drawUploadAttempt = shownDrawError = 0;
        preferences.edit().remove("room").remove("token").remove("roomAccount").remove("received").remove("receivedDirectory")
                .remove("receivedRefreshPending").remove("randomSources").apply();
        main.removeCallbacks(poll);
        setStatus(reason);
        render();
        nextUiCheckAt = 0;
        if (resumed) checkRoomUi(false);
    }

    private void refresh() {
        if (client == null || closed) return;
        boolean transferring = transfer != null;
        if ((busy && !transferring) || polling) { schedulePoll(300); return; }
        JSONObject score = transferring ? null : sampleScore();
        String upload = path("score");
        RoomClient target = client;
        String route = path("");
        String loaded = path("loaded");
        String auth = token;
        int round = room.optInt("round");
        JSONObject readiness = transferring ? null : loadingAcknowledgment();
        polling = true;
        worker.execute(() -> {
            try {
                JSONObject next;
                boolean sentScore = false;
                try {
                    next = readiness != null ? callRoom(target, loaded, auth, readiness)
                            : score == null ? callRoom(target, route, auth, null) : callRoom(target, upload, auth, score);
                    sentScore = readiness == null && score != null;
                } catch (RoomClient.HttpError error) {
                    if ((score == null && readiness == null) || error.status != 409) throw error;
                    next = callRoom(target, route, auth, null);
                }
                JSONObject snapshot = next;
                boolean acknowledgedScore = sentScore;
                main.post(() -> {
                    polling = false;
                    if (!closed && client == target) {
                        update(snapshot);
                        JSONObject local = localPlayer();
                        if (readiness != null && round == snapshot.optInt("round") && local != null
                                && local.optBoolean("loaded")) loadedRound = round;
                        if (acknowledgedScore && "playing".equals(score.optString("status"))
                                && score.optInt("round") == snapshot.optInt("round")) {
                            lastScore = score.optJSONObject("gameScore").toString();
                        }
                    }
                    schedulePoll(pollInterval());
                });
            } catch (Exception error) {
                main.post(() -> {
                    polling = false;
                    if (!closed && client == target && expired(error)) clearRoom("房间已失效，请重新创建或加入");
                    else {
                        if (!closed && client == target && target.isCloud()) {
                            if (room != null && "loading".equals(room.optString("phase"))) {
                                setStatus("网络波动，正在重连并确认本轮开局…");
                            }
                            // Resend the latest progress if the socket reconnects before completion.
                            lastScore = null;
                        }
                        schedulePoll(pollInterval());
                    }
                });
            }
        });
    }

    private long pollInterval() {
        if (room != null && "loading".equals(room.optString("phase")) && resumed
                && ready() && inRound() && loadedRound != room.optInt("round") && !preparing && !busy) return 120;
        return room != null && ("drawing".equals(room.optString("phase")) ||
                "loading".equals(room.optString("phase")) || "scheduled".equals(room.optString("phase"))
                || "playing".equals(room.optString("phase"))) ? 650 : POLL_INTERVAL;
    }

    private JSONObject loadingAcknowledgment() {
        if ((!client.isCloud() && !randomRoom()) || !resumed || !ready() || !inRound() || loadedRound == room.optInt("round")
                || !"loading".equals(room.optString("phase"))) return null;
        if (!checkMods()) return null;
        if (readySelection() == null) {
            if (!randomRoom()) prepareDownloadedSelection();
            return null;
        }
        try {
            return new JSONObject().put("round", room.optInt("round")).put("chartId", room.optString("chartId"))
                    .put("leadInMs", client.isCloud()
                            ? countdown.reserve(room.optInt("round"), preferences.getInt("cloudIntroMs", 4050)) : 0);
        } catch (org.json.JSONException error) {
            return null;
        }
    }

    private void schedulePoll(long delay) {
        main.removeCallbacks(poll);
        if (!closed && client != null) main.postDelayed(poll, delay);
    }

    private void update(JSONObject next) {
        countdown.observeClock(next);
        if (room != null && next.optLong("snapshot") < room.optLong("snapshot")) return;
        if (next.optJSONObject("song") == null) {
            try { next.put("song", new JSONObject().put("options", new JSONObject())); }
            catch (org.json.JSONException error) { return; }
        }
        boolean wasLobby = lobby();
        if (room == null || !room.optString("chartId").equals(next.optString("chartId"))) {
            if (room != null) cancelPreparation();
            personalSlot = 0;
        }
        room = next;
        code = next.optString("code");
        boolean notified = chat.observe(next, resumed);
        String phase = next.optString("phase");
        JSONObject archived = roomControls() ? room.optJSONObject("lastResult") : null;
        int resultRound = archived == null ? 0 : archived.optInt("round");
        StringBuilder updated = new StringBuilder(next.optString("chartId")).append('|')
                .append(next.optString("host")).append('|').append(phase).append('|').append(next.optInt("round"))
                .append('|').append(next.optString("hostPolicy")).append('|').append(resultRound);
        if (randomRoom()) updated.append('|').append(next.optJSONArray("nominations"));
        JSONArray members = next.optJSONArray("players");
        for (int i = 0; i < members.length(); i++) {
            JSONObject player = members.optJSONObject(i);
            updated.append('|').append(player.optString("id")).append(player.optBoolean("ready"))
                    .append(player.optBoolean("connected")).append(player.optBoolean("returned"))
                    .append(player.optBoolean("loaded"))
                    .append(player.optBoolean("inRound"))
                    .append(player.optBoolean("finished")).append(player.optBoolean("abandoned"))
                    .append(player.optBoolean("departed"));
        }
        if (!updated.toString().equals(key)) {
            key = updated.toString();
            render();
        }
        if (notified) updateChatNotice();
        String drawError = next.optString("roundError");
        if (randomRoom() && lobby() && !next.isNull("roundError") && !drawError.isEmpty()
                && shownDrawError != next.optInt("round")) {
            shownDrawError = next.optInt("round");
            setStatus(drawError);
            if (resumed && dialog == null) Toast.makeText(activity, drawError, Toast.LENGTH_LONG).show();
        }
        JSONObject local = localPlayer();
        if (local != null) postedTerminal = local.optBoolean("finished") || local.optBoolean("abandoned");
        boolean localFinished = local != null && local.optBoolean("finished");
        if (localFinished && terminalAt == 0) terminalAt = SystemClock.elapsedRealtime();
        boolean live = resumed && inRound() && "playing".equals(phase) && startedAt > 0
                && startedRound == next.optInt("round") && !postedTerminal;
        if ("lobby".equals(phase)) {
            OriginalSelection.blockRoundRestart(false);
            if (!roomControls() && (!wasLobby || startedRound != 0)) scoreboard.reset();
            startedRound = 0;
        } else {
            boolean showResults = resumed && startedRound > 0 && startedRound == next.optInt("round")
                    && (local == null || !local.optBoolean("returned"))
                    && ((localFinished && SystemClock.elapsedRealtime() - terminalAt >= 1700)
                    || ("results".equals(phase) && (startedAt == 0 || !observedGameplay || terminalAt != 0 && !localFinished)));
            if (showResults && scoreboard.displayedRound() != next.optInt("round") && scoreboard.show(next)) {
                awaitingResult = 0;
            }
        }
        scoreboard.update(next, archived, live);
        if (resumed && resultRound != 0 && resultRound == awaitingResult
                && (terminalAt == 0 || SystemClock.elapsedRealtime() - terminalAt >= 1700)
                && scoreboard.show(archived)) {
            awaitingResult = 0;
        }
        countdown.update(next, ready() && inRound());
        driveRandomRound();
        if ("loading".equals(phase) && inRound() && loadedRound != next.optInt("round")
                && !busy && !polling) schedulePoll(0);
        loadCover();
        if (!randomRoom() && client.isCloud() && resumed && lobby() && !host() && !busy && !preparing && dialog != null
                && !next.optString("chartId").isEmpty() && !next.optString("chartId").equals(prefetchedChart)
                && !next.optJSONObject("song").optString("id").equals(downloadedHash)) {
            prefetchedChart = next.optString("chartId");
            download(false);
        }
    }

    private JSONObject sampleScore() {
        if (room == null || startedRound != room.optInt("round") || !inRound() || postedTerminal
                || !"playing".equals(room.optString("phase"))) return null;
        long now = SystemClock.elapsedRealtime();
        OriginalTelemetry sample = resumed && startedAt > 0 ? OriginalTelemetry.read() : null;
        String state = "playing";
        JSONObject score = null;
        if ((activeGeneration != 0 && sample != null && sample.generation != activeGeneration)
                || (!resumed && backgroundSince != 0 && now - backgroundSince >= 15_000)) {
            state = "abandoned";
            if (terminalAt == 0) terminalAt = now;
        } else if (sample != null && sample.generation != telemetryBaseline) {
            activeGeneration = sample.generation;
            learnIntro(sample, now);
            observedGameplay = true;
            lastGameplayAt = now;
            try { score = client.isCloud() ? sample.cloudScore() : sample.score(); }
            catch (org.json.JSONException invalidSample) { return null; }
            if (sample.finished) {
                state = "finished";
                if (terminalAt == 0) terminalAt = now;
            }
        } else if (startedAt == 0 || (resumed && now - (observedGameplay ? lastGameplayAt : startedAt)
                > (observedGameplay ? 4000 : 25_000))) {
            state = "abandoned";
            if (terminalAt == 0) terminalAt = now;
        }
        if ("playing".equals(state) && (score == null || score.toString().equals(lastScore))) return null;
        try {
            return new JSONObject().put("round", startedRound).put("sequence", ++scoreSequence)
                    .put("status", state).put("gameScore", score == null ? JSONObject.NULL : score);
        } catch (org.json.JSONException error) {
            return null;
        }
    }

    private boolean host() {
        return room != null && room.optString("you").equals(room.optString("host"));
    }

    private boolean ready() {
        JSONObject player = localPlayer();
        return player != null && player.optBoolean("ready");
    }

    private JSONObject localPlayer() {
        if (room == null) return null;
        JSONArray members = room.optJSONArray("players");
        for (int i = 0; i < members.length(); i++) {
            JSONObject player = members.optJSONObject(i);
            if (room.optString("you").equals(player.optString("id"))) return player;
        }
        return null;
    }

    private String path(String action) {
        return "/api/room/" + code + (action.isEmpty() ? "" : "/" + action);
    }

    private JSONObject callRoom(RoomClient target, String path, String auth, JSONObject body) throws Exception {
        String[] parts = path.substring("/api/room/".length()).split("/", 2);
        return target.action(parts[0], parts.length == 1 ? "" : parts[1], auth, body, pushed ->
                main.post(() -> {
                    if (!closed && client == target) update(pushed);
                }));
    }

    private <T> void submit(String pending, Callable<T> operation, Callback<T> success) {
        startOperation(pending, operation, success, false);
    }

    private <T> void submitTransfer(String pending, Callable<T> operation, Callback<T> success) {
        startOperation(pending, operation, success, true);
    }

    private <T> void startOperation(String pending, Callable<T> operation, Callback<T> success, boolean transferable) {
        startOperation(pending, operation, success, transferable, () -> {});
    }

    private <T> void startOperation(String pending, Callable<T> operation, Callback<T> success,
                                    boolean transferable, Runnable failed) {
        if (busy || closed) return;
        int id = ++operationId;
        busy = true;
        setStatus(pending);
        Future<?> task = (transferable ? transferWorker : worker).submit(() -> {
            try {
                T result = operation.call();
                main.post(() -> {
                    if (closed || id != operationId) return;
                    busy = false;
                    if (transferable) {
                        transfer = null;
                        receiving = null;
                    }
                    success.accept(result);
                    if (transferable) render();
                    updateButtons();
                    schedulePoll(pollInterval());
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (closed || id != operationId) return;
                    busy = false;
                    if (transferable) {
                        transfer = null;
                        publishing = readyQueued = readyAfterPrepare = false;
                        publication = null;
                        receiving = null;
                        render();
                    }
                    if (expired(error)) clearRoom("房间已失效，请重新创建或加入");
                    else setStatus(error instanceof java.net.SocketTimeoutException ? "等待服务器超时，可以重试"
                            : error instanceof SSLException ? "无法验证服务器证书，请核对地址和指纹"
                            : error.getMessage() != null ? error.getMessage() : "房间服务暂时不可用");
                    failed.run();
                    updateButtons();
                    schedulePoll(pollInterval());
                });
            }
        });
        if (transferable) {
            transfer = task;
            render();
        } else updateButtons();
    }

    private void cancelOperation() {
        operationId++;
        if (transfer != null) transfer.cancel(true);
        transfer = null;
        publication = null;
        receiving = null;
        busy = publishing = readyQueued = false;
    }

    private void cancelTransfer() {
        cancelOperation();
        cancelPreparation();
        setStatus("已取消传输");
        render();
        schedulePoll(0);
    }

    private static boolean expired(Exception error) {
        if (!(error instanceof RoomClient.HttpError)) return false;
        int status = ((RoomClient.HttpError) error).status;
        String message = error.getMessage();
        return status == 401 || (status == 404 && ("Room no longer exists.".equals(message)
                || "房间会话已过期".equals(message) || "房间已关闭或会话已过期".equals(message)
                || "找不到这个房间".equals(message)));
    }

    private void updateButtons() {
        for (Button button : actions) {
            Object tag = button.getTag();
            button.setEnabled("cancel".equals(tag) || "queue".equals(tag) || "view".equals(tag)
                    || (!busy && !preparing && !Boolean.FALSE.equals(tag)));
        }
    }

    private void setStatus(String text) {
        message = text;
        if (status != null) {
            status.setText(text);
            status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private Button button(String text, Runnable click) {
        return button(text, click, false);
    }

    private Button button(String text, Runnable click, boolean primary) {
        Button view = new Button(activity);
        view.setText(text);
        RoomStyle.button(view, primary, room != null ? roomUi : RoomUi.BUILTIN);
        view.setEnabled(!busy && !preparing);
        view.setOnClickListener(ignored -> click.run());
        actions.add(view);
        return view;
    }

    private void row(Button first, Button second) {
        LinearLayout row = new LinearLayout(activity);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -2, 1);
        left.rightMargin = dp(8);
        row.addView(first, left);
        row.addView(second, new LinearLayout.LayoutParams(0, -2, 1));
        RoomStyle.add(body, row, 8);
    }

    private void roomRow(LinearLayout parent, Button... buttons) {
        LinearLayout row = new LinearLayout(activity);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams item = new LinearLayout.LayoutParams(0, -2, 1);
            item.leftMargin = i == 0 ? 0 : dp(7);
            buttons[i].setTextSize(13);
            buttons[i].setPadding(dp(7), dp(7), dp(7), dp(7));
            row.addView(buttons[i], item);
        }
        RoomStyle.add(parent, row, 8);
    }

    private EditText field(String hint, String initial) {
        RoomStyle.add(body, RoomStyle.text(activity, hint, 12, RoomStyle.MUTED, true), 8);
        EditText field = new EditText(activity);
        field.setTextColor(RoomStyle.TEXT);
        field.setHintTextColor(RoomStyle.MUTED);
        field.setTextSize(14);
        field.setHint(hint);
        field.setText(initial);
        field.setSingleLine(true);
        field.setMinHeight(dp(42));
        field.setPadding(dp(12), dp(5), dp(12), dp(5));
        field.setBackground(RoomStyle.card(activity, RoomStyle.CARD, RoomStyle.BORDER, 10));
        field.setOnFocusChangeListener((view, focused) -> view.setBackground(RoomStyle.card(activity,
                RoomStyle.CARD, focused ? RoomStyle.ACCENT : RoomStyle.BORDER, 10)));
        RoomStyle.add(body, field, 3);
        return field;
    }

    private TextView label(String text, float size, int color) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, dp(7), 0, dp(6));
        return view;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private interface Callback<T> { void accept(T value); }

    private static final class Publication implements RoomClient.PublishProgress {
        volatile Snapshot snapshot = new Snapshot(RoomClient.PublishStage.PACKING, 0, 0,
                SystemClock.elapsedRealtime());

        @Override public void report(RoomClient.PublishStage stage, int sent, int total) {
            Snapshot previous = snapshot;
            long now = SystemClock.elapsedRealtime();
            if (stage != previous.stage || sent == total || now - previous.updated >= 100) {
                snapshot = new Snapshot(stage, sent, total, now);
            }
        }

        private static final class Snapshot {
            final RoomClient.PublishStage stage;
            final int sent;
            final int total;
            final long updated;

            Snapshot(RoomClient.PublishStage stage, int sent, int total, long updated) {
                this.stage = stage;
                this.sent = sent;
                this.total = total;
                this.updated = updated;
            }
        }
    }

    private static final class Connection {
        final RoomClient client;
        final String token;
        final JSONObject room;
        Connection(RoomClient client, String token, JSONObject room) {
            this.client = client;
            this.token = token;
            this.room = room;
        }
    }
}
