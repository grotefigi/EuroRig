package org.eurorig.app;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.eurorig.routing.CabHudState;
import org.eurorig.routing.DrivingTimeTracker;

/**
 * Glanceable cab HUD strip for active guidance or anytime preview: current speed against the
 * legal HGV limit (red on overspeed), country badge plus toll-system pill, the EC 561/2006
 * continuous-driving countdown with break urgency colours, active country ban warnings, and
 * one-tap controls for the 3D/2D camera and marking a local restriction.
 */
final class CabHudView extends LinearLayout {
    private final TextView speedValue, limitValue, countryBadge, tollPill, breakTimer, breakDetail, banWarning;
    private final Button cameraToggle, markButton;
    Runnable onToggleCamera, onMarkRestriction;

    CabHudView(Context context) {
        super(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(dp(12), dp(6), dp(12), dp(6));
        setBackgroundColor(0xff101418); // high-contrast dark strip, readable day and night

        addView(cell(vertical(), speedValue = value("", 17, 0xffffffff), limitValue = value("", 11, 0xffb8c0c8)), cellParams());
        addDivider();
        countryBadge = pill("[]", 0xff2e7d32, 0xffffffff);
        countryBadge.setVisibility(GONE);
        addView(countryBadge, pillParams());
        tollPill = pill("", 0xff37474f, 0xffeceff1);
        tollPill.setVisibility(GONE);
        tollPill.setMaxLines(1);
        addView(tollPill, pillParams());
        addDivider();
        LinearLayout timerCell = vertical();
        breakTimer = value("", 15, 0xff8bc34a);
        breakDetail = value("", 10, 0xffb8c0c8);
        timerCell.addView(breakTimer);
        timerCell.addView(breakDetail);
        addView(timerCell, cellParams());
        banWarning = value("", 12, 0xffff5252);
        banWarning.setMaxLines(1);
        banWarning.setGravity(Gravity.CENTER_VERTICAL);
        banWarning.setVisibility(GONE);
        LinearLayout.LayoutParams banParams = new LinearLayout.LayoutParams(0, -2, 1f);
        banParams.leftMargin = dp(8);
        banParams.rightMargin = dp(8);
        addView(banWarning, banParams);

        cameraToggle = actionButton("3D", () -> { if (onToggleCamera != null) onToggleCamera.run(); });
        addView(cameraToggle, buttonParams());
        markButton = actionButton("Mark restriction", () -> { if (onMarkRestriction != null) onMarkRestriction.run(); });
        addView(markButton, buttonParams());
    }

    private LinearLayout cell(LinearLayout content, TextView... children) {
        for (TextView child : children) content.addView(child);
        return content;
    }

    private LinearLayout vertical() {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(VERTICAL);
        column.setGravity(Gravity.CENTER);
        return column;
    }

    private TextView value(String text, float size, int color) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setSingleLine(true);
        return view;
    }

    private TextView pill(String text, int background, int color) {
        TextView view = value(text, 12, color);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(background);
        shape.setCornerRadius(dp(10));
        view.setBackground(shape);
        view.setPadding(dp(8), dp(3), dp(8), dp(3));
        return view;
    }

    private Button actionButton(String label, Runnable action) {
        Button button = new Button(getContext());
        button.setText(label);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setTextColor(0xffffffff);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(0xff455a64);
        shape.setCornerRadius(dp(10));
        button.setBackground(shape);
        button.setMinHeight(dp(40));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private LinearLayout.LayoutParams cellParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.leftMargin = dp(6);
        params.rightMargin = dp(6);
        return params;
    }

    private LinearLayout.LayoutParams pillParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.leftMargin = dp(4);
        return params;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(96), dp(40));
        params.leftMargin = dp(6);
        return params;
    }

    private void addDivider() {
        android.view.View line = new android.view.View(getContext());
        line.setBackgroundColor(0xff37474f);
        addView(line, new LinearLayout.LayoutParams(dp(1), dp(28)));
    }

    /** Refresh every HUD element from the latest routing snapshot and EC 561 state. */
    void update(CabHudState.Snapshot snapshot, DrivingTimeTracker.Urgency urgency, long remainingContinuousSec, boolean is3D) {
        if (snapshot == null) {
            speedValue.setText("—");
            speedValue.setTextColor(0xffffffff);
            limitValue.setText("no legal limit known");
            countryBadge.setVisibility(GONE);
            tollPill.setVisibility(GONE);
            banWarning.setVisibility(GONE);
            updateBreakTimer(urgency, remainingContinuousSec);
            cameraToggle.setText(is3D ? "2D" : "3D");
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