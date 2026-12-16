package org.eurorig.app;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.eurorig.routing.CabHudState;
import org.eurorig.routing.DrivingTimeTracker;

/**
 * Glanceable cab HUD strip for active guidance or anytime preview: current speed against the
 * legal HGV limit (red on overspeed), country badge plus toll-system pill, the EC 561/2006
 * continuous-driving countdown with break urgency colours, active country ban warnings, the live
 * active-truck profile chip, and one-tap controls for the 3D/2D camera and marking a local
 * restriction. Cells are weighted so the strip spans the full landscape width with no dead gap.
 */
final class CabHudView extends LinearLayout {
    private final TextView speedValue, limitValue, countryBadge, tollPill, breakTimer, breakDetail, banWarning, truckChip;
    /** Collapsed together with its trailing divider when both country badges are idle. */
    private android.view.View countryColumn,countryDivider;
    private final Button cameraToggle, markButton;
    Runnable onToggleCamera, onMarkRestriction;

    CabHudView(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(dp(10), dp(8), dp(10), dp(8));
        setBackgroundColor(0xE8101418); // translucent dark cab pill, readable over the map day and night

        speedValue = value("", 24, 0xffffffff);
        limitValue = pill("", 0xff37474f, 0xffffd54f, 18);
        countryBadge = pill("[ ]", 0xff2e7d32, 0xffffffff, 14);
        countryBadge.setVisibility(GONE);
        tollPill = pill("", 0xff455a64, 0xffeceff1, 13);
        tollPill.setVisibility(GONE);
        tollPill.setMaxLines(1);
        breakTimer = value("", 16, 0xff8bc34a);
        breakDetail = value("", 12, 0xffb8c0c8);
        banWarning = value("", 14, 0xffff5252);
        banWarning.setMaxLines(1);
        banWarning.setVisibility(GONE);
        truckChip = value("", 14, 0xff90a4ae);

        addWeightedCell(1.3f, speedValue, limitValue);
        addDivider();
        countryColumn=weightedCell(0.7f,countryBadge,tollPill);
        addView(countryColumn,countryColumn.getLayoutParams());
        countryDivider=addDivider();
        addWeightedCell(1.1f, breakTimer, breakDetail);
        addDivider();
        addWeightedCell(0.9f, truckChip);
        LinearLayout.LayoutParams banParams = new LinearLayout.LayoutParams(0, -2, 1.2f);
        banParams.leftMargin = dp(8);
        banParams.rightMargin = dp(8);
        banWarning.setGravity(Gravity.CENTER_VERTICAL);
        addView(banWarning, banParams);

        cameraToggle = actionButton("3D", () -> { if (onToggleCamera != null) onToggleCamera.run(); });
        addView(cameraToggle, buttonParams());
        markButton = actionButton("Mark restriction", () -> { if (onMarkRestriction != null) onMarkRestriction.run(); });
        addView(markButton, buttonParams());
    }

    /** One weighted cell so every metric shares the full width evenly, content centred inside. */
    private LinearLayout weightedCell(float weight, TextView... children) {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(VERTICAL);
        column.setGravity(Gravity.CENTER);
        for (TextView child : children) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
            params.gravity = Gravity.CENTER;
            column.addView(child, params);
        }
        LinearLayout.LayoutParams cellParams = new LinearLayout.LayoutParams(0, -2, weight);
        cellParams.leftMargin = dp(6);
        cellParams.rightMargin = dp(6);
        column.setLayoutParams(cellParams);
        return column;
    }

    /** Attaches the weighted params at add time so the HUD bar spans the full landscape width. */
    private void addWeightedCell(float weight, TextView... children) {
        LinearLayout column = weightedCell(weight, children);
        android.view.ViewGroup.LayoutParams params = column.getLayoutParams();
        addView(column, params != null ? params : new LinearLayout.LayoutParams(0, -2, weight));
    }

    private TextView value(String text, float size, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END); // zero clipping on narrow weighted cells
        return view;
    }

    private TextView pill(String text, int background, int color, float size) {
        TextView view = value(text, size, color);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(background);
        shape.setCornerRadius(dp(12));
        view.setBackground(shape);
        view.setPadding(dp(8), dp(4), dp(8), dp(4));
        return view;
    }

    private Button actionButton(String label, Runnable action) {
        Button button = new Button(getContext());
        button.setText(label);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(0xffffffff);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(0xff37474f);
        shape.setCornerRadius(dp(12));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape, null));
        button.setMinHeight(dp(48));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(104), dp(48));
        params.leftMargin = dp(8);
        return params;
    }

    private android.view.View addDivider() {
        android.view.View line = new android.view.View(getContext());
        line.setBackgroundColor(0xff37474f);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(1), dp(40));
        params.leftMargin = dp(6);
        params.rightMargin = dp(6);
        addView(line, params);
        return line;
    }

    /** Zero empty gap in the top HUD bar while idle: collapse the country cell and its divider together. */
    private void updateCountrySlotVisibility() {
        boolean idle = countryBadge.getVisibility() == GONE && tollPill.getVisibility() == GONE;
        countryColumn.setVisibility(idle ? GONE : VISIBLE);
        countryDivider.setVisibility(idle ? GONE : VISIBLE);
    }

    /** Refresh every HUD element from the latest routing snapshot and EC 561 state. */
    void update(CabHudState.Snapshot snapshot, DrivingTimeTracker.Urgency urgency, long remainingContinuousSec, boolean is3D) {
        truckChip.setText(CabHudState.truckSummary(Store.truck));
        if (snapshot == null) {
            speedValue.setText("—");
            speedValue.setTextColor(0xffffffff);
            limitValue.setText("no legal limit known");
            countryBadge.setVisibility(GONE);
            tollPill.setVisibility(GONE);
            banWarning.setVisibility(GONE);
            updateBreakTimer(urgency, remainingContinuousSec);
            cameraToggle.setText(is3D ? "2D" : "3D");
            updateCountrySlotVisibility();
            return;
        }
        speedValue.setText(snapshot.currentSpeedKmh + " km/h");
        speedValue.setTextColor(snapshot.overspeedWarning ? 0xffff5252 : 0xffffffff);
        limitValue.setText(snapshot.legalTruckSpeedKmh > 0 ? "limit " + snapshot.legalTruckSpeedKmh + " km/h" : "no legal limit known");
        if (snapshot.countryCode == null || snapshot.countryCode.isEmpty()) countryBadge.setVisibility(GONE);
        else {
            countryBadge.setText("[" + snapshot.countryCode + "]");
            countryBadge.setVisibility(VISIBLE);
        }
        if (snapshot.tollSystem == null || snapshot.tollSystem.isEmpty()) tollPill.setVisibility(GONE);
        else {
            tollPill.setText(snapshot.tollSystem);
            tollPill.setVisibility(VISIBLE);
        }
        if (snapshot.activeBanWarning == null || snapshot.activeBanWarning.isEmpty()) banWarning.setVisibility(GONE);
        else {
            banWarning.setText(snapshot.activeBanWarning);
            banWarning.setVisibility(VISIBLE);
        }
        updateBreakTimer(urgency, remainingContinuousSec);
        cameraToggle.setText(is3D ? "2D" : "3D");
        updateCountrySlotVisibility();
    }

    private void updateBreakTimer(DrivingTimeTracker.Urgency urgency, long remainingContinuousSec) {
        String countdown = formatDuration(remainingContinuousSec);
        switch (urgency) {
            case BREAK_NOW:
                breakTimer.setText("BREAK NOW");
                breakTimer.setTextColor(0xffff5252);
                breakDetail.setText("EC 561 mandatory break overdue");
                breakDetail.setTextColor(0xffff5252);
                breakTimer.setVisibility(VISIBLE);
                breakDetail.setVisibility(VISIBLE);
                return;
            case BREAK_SOON:
                breakTimer.setText("Break in " + countdown);
                breakTimer.setTextColor(0xffff7043);
                breakDetail.setText("EC 561: stop within 15 minutes");
                breakDetail.setTextColor(0xffff7043);
                breakTimer.setVisibility(VISIBLE);
                breakDetail.setVisibility(VISIBLE);
                return;
            case PLAN_BREAK:
                breakTimer.setText("Break in " + countdown);
                breakTimer.setTextColor(0xffffc107);
                breakDetail.setText("EC 561: plan a 45-minute break");
                breakDetail.setTextColor(0xffffc107);
                breakTimer.setVisibility(VISIBLE);
                breakDetail.setVisibility(VISIBLE);
                return;
            default:
                breakTimer.setText("Break in " + countdown);
                breakTimer.setTextColor(0xff8bc34a);
                breakDetail.setText("EC 561 continuous driving");
                breakDetail.setTextColor(0xffb8c0c8);
                breakTimer.setVisibility(VISIBLE);
                breakDetail.setVisibility(VISIBLE);
        }
    }

    private static String formatDuration(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        return hours > 0 ? hours + "h " + String.format(java.util.Locale.ROOT, "%02dm", minutes) : minutes + "m";
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}