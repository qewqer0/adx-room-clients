package io.chartroom.adxpatch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class ChartPicker {
    private static final int SURFACE = 0xff192438;
    private static final int FRAME = 0xff35465e;
    private static final int SELECTED = 0xff74f0d0;
    private static final int LABEL = 0xffeef5ff;

    private ChartPicker() {}

    static void show(Activity activity, String title, String action, List<Chart> charts,
                     ChartArtworkLoader.Source artwork, List<AuxiliaryAction> actions, Consumer<List<String>> confirmed) {
        new Picker(activity, title, action, charts, artwork, actions, confirmed, null).show();
    }

    static void choose(Activity activity, String title, List<Chart> charts,
                       ChartArtworkLoader.Source artwork, List<AuxiliaryAction> actions,
                       BiConsumer<Chart, Runnable> chosen) {
        new Picker(activity, title, null, charts, artwork, actions, null, chosen).show();
    }

    static void browse(Activity activity, String title, List<Chart> charts,
                       ChartArtworkLoader.Source artwork, List<AuxiliaryAction> actions) {
        new Picker(activity, title, null, charts, artwork, actions, null, null).show();
    }

    private static final class Picker {
        final Activity activity;
        final String title;
        final String action;
        final List<Chart> charts;
        final ChartArtworkLoader artwork;
        final List<AuxiliaryAction> actions;
        final Consumer<List<String>> confirmed;
        final BiConsumer<Chart, Runnable> chosen;
        final Set<String> selected = new LinkedHashSet<>();
        final Set<String> selectedLevels = new LinkedHashSet<>();
        final List<String> allLevels;
        final List<Chart> matching = new ArrayList<>();
        final List<Card> cards = new ArrayList<>();
        final int width, columns, rows, coverHeight, pageSize;
        LinearLayout grid;
        EditText search;
        TextView count;
        Button levels, selectAll, previous, next, pageNumber;
        ScrollView viewport;
        AlertDialog dialog;
        final Runnable filterTyped = this::filter;
        int page;

        Picker(Activity activity, String title, String action, List<Chart> charts, ChartArtworkLoader.Source source,
               List<AuxiliaryAction> actions, Consumer<List<String>> confirmed, BiConsumer<Chart, Runnable> chosen) {
            this.activity = activity;
            this.title = title;
            this.action = action;
            this.charts = charts;
            artwork = new ChartArtworkLoader(source);
            this.actions = actions;
            this.confirmed = confirmed;
            this.chosen = chosen;
            Set<String> values = new LinkedHashSet<>();
            for (Chart chart : charts) for (Level level : chart.levels) values.add(level.value);
            allLevels = new ArrayList<>(values);
            allLevels.sort(ChartPicker::compareLevels);
            android.util.DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            width = Math.min(metrics.widthPixels * 9 / 10, dp(activity, 1000));
            columns = Math.max(2, Math.min(7, (width - dp(activity, 40)) / dp(activity, 126)));
            int heightDp = Math.round(metrics.heightPixels / metrics.density);
            // Estimate the number of covers only. Actual height is negotiated by the dialog.
            rows = heightDp >= 680 ? 2 : 1;
            coverHeight = dp(activity, heightDp < 415 ? 60 : heightDp < 510 ? 80 : 107);
            pageSize = columns * rows;
        }

        void show() {
            LinearLayout body = new LinearLayout(activity);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setFocusableInTouchMode(true);
            body.setContentDescription(title);
            LinearLayout content = new LinearLayout(activity);
            content.setOrientation(LinearLayout.VERTICAL);
            int padding = dp(activity, 16);
            content.setPadding(padding, 0, padding, dp(activity, 6));
            search = new EditText(activity);
            search.setSingleLine();
            search.setTextSize(14);
            search.setTextColor(LABEL);
            search.setHintTextColor(RoomStyle.MUTED);
            search.setHint("搜索曲名、作者或文件夹");
            search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            search.setOnEditorActionListener((view, actionId, key) -> {
                android.view.inputmethod.InputMethodManager keyboard = activity.getSystemService(
                        android.view.inputmethod.InputMethodManager.class);
                if (keyboard != null) keyboard.hideSoftInputFromWindow(search.getWindowToken(), 0);
                search.clearFocus();
                return true;
            });
            levels = button("等级不限", () -> chooseLevels(activity, allLevels, selectedLevels, this::filter));
            LinearLayout navigation = new LinearLayout(activity);
            navigation.setOrientation(LinearLayout.VERTICAL);
            navigation.setPadding(padding, dp(activity, 5), padding, dp(activity, 4));
            previous = button("上一页", () -> go(page - 1));
            pageNumber = button("", this::jump);
            next = button("下一页", () -> go(page + 1));
            Button back = button("返回", () -> dialog.dismiss());
            if (width >= dp(activity, 520)) {
                TextView heading = RoomStyle.text(activity, title, 15, LABEL, true);
                heading.setMaxLines(2);
                heading.setEllipsize(TextUtils.TruncateAt.END);
                addRow(navigation, heading, previous, pageNumber, next, back);
            } else {
                addRow(navigation, previous, pageNumber, next, back);
            }
            // The pager is a fixed sibling, never a child of the scrolling results.
            // Keep the filter row reachable even when the confirmation bar or keyboard
            // leaves less than one full card of height in a landscape or split window.
            body.addView(navigation, new LinearLayout.LayoutParams(-1, -2));
            viewport = new ScrollView(activity);
            viewport.setScrollBarStyle(View.SCROLLBARS_OUTSIDE_OVERLAY);
            viewport.setVerticalScrollBarEnabled(true);
            viewport.addView(content, new ScrollView.LayoutParams(-1, -2));
            body.addView(viewport, new LinearLayout.LayoutParams(-1, -2, 1));
            if (actions.isEmpty()) addRow(content, search, levels);
            else addRow(content, search, levels, button("谱包管理", this::showActions));
            count = label(activity, 13);
            count.setTextColor(0xffb9c8da);
            count.setPadding(0, dp(activity, 4), 0, dp(activity, 5));
            count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            if (confirmed != null) {
                selectAll = button("全选筛选结果", this::toggleAll);
                addRow(content, count, selectAll);
            } else content.addView(count);
            grid = new LinearLayout(activity);
            grid.setOrientation(LinearLayout.VERTICAL);
            content.addView(grid, new LinearLayout.LayoutParams(-1, -2));

            AlertDialog.Builder builder = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                    .setView(body);
            if (confirmed != null) builder.setPositiveButton(action, null).setNeutralButton("清空选择", null);
            dialog = builder.create();
            dialog.setOnShowListener(event -> {
                RoomStyle.window(dialog, 1000);
                dialog.getWindow().setLayout(width, -2);
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
                body.requestFocus();
                if (confirmed != null) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                        if (selected.isEmpty()) return;
                        List<String> batch = new ArrayList<>(selected);
                        dialog.dismiss();
                        confirmed.accept(batch);
                    });
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                        selected.clear();
                        syncCards();
                        update();
                    });
                }
                filter();
            });
            dialog.setOnDismissListener(event -> {
                search.removeCallbacks(filterTyped);
                artwork.close();
            });
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                    if (dialog.isShowing()) {
                        search.removeCallbacks(filterTyped);
                        search.postDelayed(filterTyped, 120);
                    }
                }
                @Override public void afterTextChanged(Editable text) {}
            });
            dialog.show();
        }

        private Button button(String title, Runnable clicked) {
            Button button = new Button(activity);
            RoomStyle.button(button, false);
            button.setText(title);
            button.setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4));
            button.setMinHeight(dp(activity, 44));
            button.setMinimumHeight(dp(activity, 44));
            button.setSingleLine();
            button.setEllipsize(TextUtils.TruncateAt.END);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                button.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            }
            button.setOnClickListener(view -> clicked.run());
            return button;
        }

        private void addRow(LinearLayout content, View... controls) {
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            for (int i = 0; i < controls.length; i++) {
                View control = controls[i];
                LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2,
                        control instanceof Button ? 1 : 2);
                if (i > 0) cell.leftMargin = dp(activity, 7);
                row.addView(control, cell);
            }
            RoomStyle.add(content, row, 5);
        }

        private void filter() {
            String[] terms = fold(search.getText().toString()).trim().split("\\s+");
            matching.clear();
            for (Chart chart : charts) if (chart.matches(terms, selectedLevels)) matching.add(chart);
            go(0);
        }

        private int pages() { return Math.max(1, (matching.size() + pageSize - 1) / pageSize); }

        private void go(int target) {
            page = Math.min(Math.max(0, target), pages() - 1);
            viewport.scrollTo(0, 0);
            artwork.clearPage();
            grid.removeAllViews();
            cards.clear();
            int first = page * pageSize;
            for (int row = 0; row < rows; row++) {
                LinearLayout line = new LinearLayout(activity);
                line.setGravity(Gravity.TOP);
                for (int column = 0; column < columns; column++) {
                    int position = first + row * columns + column;
                    View view = new View(activity);
                    if (position < matching.size()) {
                        Chart chart = matching.get(position);
                        Card card = new Card(activity, coverHeight);
                        card.setMinimumHeight(coverHeight + dp(activity, 65));
                        card.bind(chart, selected.contains(chart.path), selectedLevels, artwork, confirmed != null);
                        if (chosen != null || confirmed != null) card.setOnClickListener(ignored -> {
                            if (chosen != null) {
                                chosen.accept(chart, dialog::dismiss);
                            } else {
                                if (!selected.add(chart.path)) selected.remove(chart.path);
                                card.setPicked(selected.contains(chart.path));
                                update();
                            }
                        });
                        cards.add(card);
                        view = card;
                    }
                    LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2, 1);
                    if (column != 0) cell.leftMargin = dp(activity, 7);
                    line.addView(view, cell);
                }
                RoomStyle.add(grid, line, row == 0 ? 0 : 7);
            }
            update();
        }

        private void syncCards() {
            int first = page * pageSize;
            for (int i = 0; i < cards.size(); i++) cards.get(i).setPicked(selected.contains(matching.get(first + i).path));
        }

        private void toggleAll() {
            boolean all = matching.stream().allMatch(chart -> selected.contains(chart.path));
            for (Chart chart : matching) {
                if (all) selected.remove(chart.path);
                else selected.add(chart.path);
            }
            syncCards();
            update();
        }

        private void update() {
            int selectedVisible = 0;
            for (Chart chart : matching) if (selected.contains(chart.path)) selectedVisible++;
            int hidden = selected.size() - selectedVisible;
            String result = matching.isEmpty() ? "没有匹配的谱面" : "匹配 " + matching.size() + " / " + charts.size() + " 张";
            if (confirmed != null) {
                result += " · 已选 " + selected.size() + (hidden > 0 ? "（" + hidden + " 张在筛选外）" : "");
                selectAll.setText(!matching.isEmpty() && selectedVisible == matching.size()
                        ? "取消全选结果" : "全选筛选结果");
                selectAll.setEnabled(!matching.isEmpty());
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(selected.isEmpty() ? action : action + " " + selected.size() + " 张");
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!selected.isEmpty());
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(!selected.isEmpty());
            }
            count.setText(result);
            levels.setText(selectedLevels.isEmpty() ? "等级不限" : "已筛选 " + selectedLevels.size() + " 个等级");
            levels.setEnabled(!allLevels.isEmpty());
            previous.setEnabled(page > 0);
            next.setEnabled(page + 1 < pages());
            pageNumber.setText((page + 1) + " / " + pages());
            pageNumber.setContentDescription("第 " + (page + 1) + " 页，共 " + pages() + " 页，点击跳转");
            pageNumber.setEnabled(pages() > 1);
        }

        private void jump() {
            EditText input = new EditText(activity);
            input.setSingleLine();
            input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            input.setTextColor(LABEL);
            input.setHintTextColor(RoomStyle.MUTED);
            input.setHint("1 – " + pages());
            AlertDialog jump = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("跳到指定页").setView(input)
                    .setPositiveButton("跳转", (ignored, which) -> {
                        try { go(Integer.parseInt(input.getText().toString()) - 1); }
                        catch (NumberFormatException invalid) { }
                    }).setNegativeButton("取消", null).show();
            RoomStyle.window(jump, 340);
        }

        private void showActions() {
            String[] titles = actions.stream().map(action -> action.label).toArray(String[]::new);
            AlertDialog menu = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("谱包管理").setItems(titles, (ignored, index) -> actions.get(index).run.accept(dialog::dismiss))
                    .setNegativeButton("返回", null).show();
            RoomStyle.window(menu, 420);
        }
    }

    static final class AuxiliaryAction {
        final String label;
        final Consumer<Runnable> run;
        AuxiliaryAction(String label, Runnable run) { this(label, ignored -> run.run()); }
        AuxiliaryAction(String label, Consumer<Runnable> run) { this.label = label; this.run = run; }
    }

    private static void chooseLevels(Activity activity, List<String> levels, Set<String> selected,
            Runnable applyFilters) {
        Set<String> pending = new LinkedHashSet<>(selected);
        boolean[] checked = new boolean[levels.size()];
        for (int i = 0; i < levels.size(); i++) checked[i] = pending.contains(levels.get(i));
        AlertDialog filter = new AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("筛选等级（可多选）")
                .setMultiChoiceItems(levels.toArray(new String[0]), checked, (dialog, index, enabled) -> {
                    if (enabled) pending.add(levels.get(index));
                    else pending.remove(levels.get(index));
                })
                .setPositiveButton("应用", (dialog, which) -> {
                    selected.clear();
                    selected.addAll(pending);
                    applyFilters.run();
                })
                .setNeutralButton("不限等级", (dialog, which) -> {
                    selected.clear();
                    applyFilters.run();
                })
                .setNegativeButton("取消", null)
                .show();
        RoomStyle.window(filter, 440);
    }

    private static final class Card extends LinearLayout {
        private final ImageView image;
        private final TextView picked;
        private final TextView title;
        private final GridLayout levels;
        private final GradientDrawable outline;

        Card(Context context, int height) {
            super(context);
            setOrientation(VERTICAL);
            int padding = dp(context, 7);
            setPadding(padding, padding, padding, padding);
            outline = surface(context, SURFACE, 10);
            setBackground(outline);
            FrameLayout artwork = new FrameLayout(context);
            image = new ImageView(context);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setBackground(surface(context, 0xff10192a, 7));
            image.setClipToOutline(true);
            artwork.addView(image, new FrameLayout.LayoutParams(-1, height));
            picked = label(context, 14);
            picked.setGravity(Gravity.CENTER);
            picked.setTypeface(Typeface.DEFAULT_BOLD);
            FrameLayout.LayoutParams check = new FrameLayout.LayoutParams(dp(context, 27), dp(context, 27),
                    Gravity.TOP | Gravity.END);
            check.setMargins(0, dp(context, 5), dp(context, 5), 0);
            artwork.addView(picked, check);
            addView(artwork);
            levels = new GridLayout(context);
            levels.setColumnCount(4);
            LinearLayout.LayoutParams grades = new LinearLayout.LayoutParams(-1, -2);
            grades.topMargin = dp(context, 5);
            addView(levels, grades);
            title = label(context, 14);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setSingleLine();
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setPadding(0, dp(context, 5), 0, 0);
            addView(title, new LinearLayout.LayoutParams(-1, -2));
        }

        void bind(Chart chart, boolean checked, Set<String> filter, ChartArtworkLoader artwork, boolean multiple) {
            title.setText(chart.title);
            levels.removeAllViews();
            for (int i = 0; i < chart.levels.size(); i++) {
                Level level = chart.levels.get(i);
                TextView text = label(getContext(), 11);
                text.setText(level.value);
                text.setSingleLine();
                text.setGravity(Gravity.CENTER);
                text.setTypeface(Typeface.DEFAULT_BOLD);
                text.setTextColor(level.color());
                text.setBackground(RoomStyle.card(getContext(), 0xff10192a,
                        filter.contains(level.value) ? level.color() : 0, 4));
                GridLayout.LayoutParams cell = new GridLayout.LayoutParams(GridLayout.spec(i / 4),
                        GridLayout.spec(i % 4, 1, 1f));
                cell.width = 0;
                cell.height = Math.max(dp(getContext(), 21), text.getLineHeight() + dp(getContext(), 4));
                cell.setMargins(dp(getContext(), 1), dp(getContext(), 1), dp(getContext(), 1), 0);
                levels.addView(text, cell);
            }
            setContentDescription(chart.title + "，" + chart.folder + (chart.levels.isEmpty() ? "" : "，难度 "
                    + TextUtils.join("、", chart.levels)));
            setPicked(checked);
            picked.setVisibility(multiple ? View.VISIBLE : View.GONE);
            artwork.bind(image, chart.cover);
        }

        void setPicked(boolean checked) {
            setSelected(checked);
            outline.setStroke(dp(getContext(), checked ? 2 : 1), checked ? SELECTED : FRAME);
            picked.setText(checked ? "✓" : "＋");
            picked.setTextColor(checked ? 0xff102d27 : LABEL);
            picked.setBackground(surface(getContext(), checked ? SELECTED : 0xd930415a, 14));
        }
    }

    private static TextView label(Context context, int size) {
        TextView text = new TextView(context);
        text.setTextSize(size);
        text.setTextColor(LABEL);
        return text;
    }

    private static GradientDrawable surface(Context context, int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radius));
        return drawable;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static String fold(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static int compareLevels(String left, String right) {
        BigDecimal first = sortLevel(left);
        BigDecimal second = sortLevel(right);
        if (first == null || second == null) {
            if (first != null || second != null) return first != null ? -1 : 1;
        } else {
            int order = first.compareTo(second);
            if (order != 0) return order;
        }
        return left.compareTo(right);
    }

    private static BigDecimal sortLevel(String value) {
        if (!value.matches("[0-9]+(?:\\.[0-9]+)?\\+?")) return null;
        return value.endsWith("+") ? new BigDecimal(value.substring(0, value.length() - 1))
                .add(new BigDecimal("0.99")) : new BigDecimal(value);
    }

    static final class Chart {
        final String path;
        final String folder;
        final String title;
        final String cover;
        final List<Level> levels;
        final String searchText;

        Chart(String path, String title, String cover, List<Level> levels) {
            this(path, path, title, cover != null && OfficialFiles.validName(cover) ? "levels/" + path + "/" + cover : null, levels);
        }

        Chart(String path, String description, String title, String cover, List<Level> levels) {
            this.path = path;
            folder = description.replaceAll("\\p{Cntrl}+", " ").trim();
            String display = title == null ? "" : title.replaceAll("\\p{Cntrl}+", " ").trim();
            this.title = display.isEmpty() ? folder : display;
            this.cover = cover;
            this.levels = new ArrayList<>(levels);
            Collections.sort(this.levels, Comparator.comparingInt(level -> level.id));
            searchText = fold(this.title + " " + folder);
        }

        boolean matches(String[] terms, Set<String> selectedLevels) {
            for (String term : terms) if (!searchText.contains(term)) return false;
            return selectedLevels.isEmpty() || levels.stream().anyMatch(level -> selectedLevels.contains(level.value));
        }
    }

    static final class Level {
        final int id;
        final String value;

        Level(int id, String value) {
            this.id = id;
            String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).trim();
            this.value = normalized.matches("[0-9]+(?:\\.[0-9]+)?")
                    ? new BigDecimal(normalized).stripTrailingZeros().toPlainString() : normalized;
        }

        int color() {
            switch (id) {
                case 1: return 0xff81d6fa;
                case 2: return 0xff8de57c;
                case 3: return 0xffffd674;
                case 4: return 0xffff8380;
                case 5: return 0xffc9a9ff;
                case 6: return 0xfff1d6ff;
                case 7: return 0xffff8bce;
                default: return Color.WHITE;
            }
        }

        @Override public String toString() { return value; }
    }
}
