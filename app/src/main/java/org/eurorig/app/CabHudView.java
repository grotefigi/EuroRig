package org.eurorig.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.eurorig.routing.CabHudState;
import org.eurorig.routing.DrivingTimeTracker;
import java.util.Locale;

/**
 * Compact floating OLED cockpit pill matching EuroRig's night palette and Garmin dēzl / TomTom GO
 * Expert floating-pill ergonomics: EU circular speed-limit sign + tabular current speed, calm
 * EC 561/2006 driving-time countdown, collapsible country/toll/ban cluster, and tactile 3D/2D +
 * Flag controls. Anchored bottom-left so the top-right Samsung S-Pen hotspot stays completely clear
 * and the map canvas remains airy and edge-to-edge.
 */
final class CabHudView extends LinearLayout {
    private final boolean darkMode;
    private final int textPrimary, textMuted, accent, dividerColor, buttonBg, buttonStroke;
    private final int sageHealthy, amberWarn, redAlert;

    private final TextView signValue, speedValue, speedUnit, breakTimer, breakDetail;
    private final TextView countryBadge, tollPill, banWarning;
    private final View extraColumn, extraDivider;
    private final Button cameraToggle, markButton;

    Runnable onToggleCamera, onMarkRestriction;

    CabHudView(Context context) {
        super(context);
        darkMode = context.getSharedPreferences("settings", 0).getBoolean("dark_mode", true);
        int surface = darkMode ? 0xEB1E1914 : 0xF2FFFCF5;
        int stroke = darkMode ? 0xFF3A2F25 : 0xFFD9CEBD;
        textPrimary = darkMode ? 0xFFF6EFE5 : 0xFF2C2118;
        textMuted = darkMode ? 0xFFC0AF9B : 0xFF6B5948;
        accent = darkMode ? 0xFFE89045 : 0xFF9C3708;
        dividerColor = darkMode ? 0xFF3A2F25 : 0xFFE9DECE;
        buttonBg = darkMode ? 0xFF2B231C : 0xFFEDE4D6;
        buttonStroke = darkMode ? 0xFF4A3B2E : 0xFFD5C7B2;
        sageHealthy = darkMode ? 0xFF94BC8E : 0xFF2E6B3E;
        amberWarn = darkMode ? 0xFFE89045 : 0xFFB25900;
        redAlert = 0xFFD9443A;

        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(dp(12), dp(8), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(surface);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), stroke);
        setBackground(bg);
        setElevation(dp(4));

        // 1. EU circular speed-limit sign (white disc, red regulatory ring, tabular numerals)
        signValue = new TextView(context);
        signValue.setText("—");
        signValue.setTextSize(15);
        signValue.setTextColor(0xFF181818);
        signValue.setTypeface(Typeface.DEFAULT_BOLD);
        signValue.setGravity(Gravity.CENTER);
        signValue.setFontFeatureSettings("tnum");
        signValue.setSingleLine(true);
        GradientDrawable signBg = new GradientDrawable();
        signBg.setShape(GradientDrawable.OVAL);
        signBg.setColor(0xFFFFFDFB);
        signBg.setStroke(dp(4), redAlert);
        signValue.setBackground(signBg);
        addView(signValue, new LinearLayout.LayoutParams(dp(44), dp(44)));

        // 2. Current speed beside sign
        LinearLayout speedCol = new LinearLayout(context);
        speedCol.setOrientation(VERTICAL);
        speedCol.setGravity(Gravity.CENTER_HORIZONTAL);
        speedValue = label("—", 20, textPrimary, true);
        speedValue.setFontFeatureSettings("tnum");
        speedUnit = label("km/h", 10, textMuted, false);
        speedCol.addView(speedValue, wrapCenter());
        speedCol.addView(speedUnit, wrapCenter());
        LinearLayout.LayoutParams spParams = new LinearLayout.LayoutParams(-2, -2);
        spParams.leftMargin = dp(8);
        spParams.rightMargin = dp(2);
        addView(speedCol, spParams);

        addDivider();

        // 3. EC 561/2006 break countdown
        LinearLayout breakCol = new LinearLayout(context);
        breakCol.setOrientation(VERTICAL);
        breakCol.setGravity(Gravity.START);
        breakTimer = label("4h 30m", 15, sageHealthy, true);
        breakTimer.setFontFeatureSettings("tnum");
        breakDetail = label("EC 561", 10, textMuted, false);
        breakCol.addView(breakTimer, wrapStart());
        breakCol.addView(breakDetail, wrapStart());
        addView(breakCol, new LinearLayout.LayoutParams(-2, -2));

        // 4. Optional Country / Toll / Ban cluster (collapsed completely when idle)
        extraDivider = addDivider();
        LinearLayout extraCol = new LinearLayout(context);
        extraCol.setOrientation(VERTICAL);
        extraCol.setGravity(Gravity.START);
        LinearLayout badgesRow = new LinearLayout(context);
        badgesRow.setOrientation(HORIZONTAL);
        badgesRow.setGravity(Gravity.CENTER_VERTICAL);
        countryBadge = chip("", darkMode ? 0xFF2B3A2C : 0xFFE2EDE0, sageHealthy, 11);
        countryBadge.setVisibility(GONE);
        tollPill = chip("", buttonBg, textPrimary, 11);
        tollPill.setVisibility(GONE);
        LinearLayout.LayoutParams tollLp = new LinearLayout.LayoutParams(-2, -2);
        tollLp.leftMargin = dp(4);
        badgesRow.addView(countryBadge, new LinearLayout.LayoutParams(-2, -2));
        badgesRow.addView(tollPill, tollLp);
        banWarning = label("", 11, redAlert, true);
        banWarning.setMaxLines(1);
        banWarning.setEllipsize(TextUtils.TruncateAt.END);
        banWarning.setVisibility(GONE);
        extraCol.addView(badgesRow, new LinearLayout.LayoutParams(-2, -2));
        extraCol.addView(banWarning, wrapStart());
        extraColumn = extraCol;
        addView(extraColumn, new LinearLayout.LayoutParams(-2, -2));
        extraDivider.setVisibility(GONE);
        extraColumn.setVisibility(GONE);

        addDivider();

        // 5. Tactile action buttons (3D/2D camera mode + Flag restriction)
        cameraToggle = pillButton("3D", dp(52), "Toggle 2D or 3D camera", () -> {
            if (onToggleCamera != null) onToggleCamera.run();
        });
        addView(cameraToggle, buttonParams(0));
        markButton = pillButton("Flag", dp(60), "Mark restriction", () -> {
            if (onMarkRestriction != null) onMarkRestriction.run();
        });
        addView(markButton, buttonParams(dp(6)));
    }

    private TextView label(String text, float sizeSp, int color, boolean bold) {
        TextView view = new TextView(getContext());
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        view.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    private TextView chip(String text, int bgColor, int fgColor, float sizeSp) {
        TextView view = label(text, sizeSp, fgColor, true);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(bgColor);
        shape.setCornerRadius(dp(8));
        view.setBackground(shape);
        view.setPadding(dp(6), dp(2), dp(6), dp(2));
        return view;
    }

    private Button pillButton(String label, int minW, String desc, Runnable action) {
        Button button = new Button(getContext());
        button.setText(label);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(textPrimary);
        button.setContentDescription(desc);
        button.setMinimumWidth(minW);
        button.setMinWidth(minW);
        button.setMinimumHeight(dp(48));
        button.setMinHeight(dp(48));
        button.setPadding(dp(10), 0, dp(10), 0);
        styleButton(button, false);
        button.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            action.run();
        });
        return button;
    }

    private void styleButton(Button button, boolean active) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(active ? (darkMode ? 0xFF3A281A : 0xFFF3E0CE) : buttonBg);
        shape.setCornerRadius(dp(14));
        shape.setStroke(dp(1), active ? accent : buttonStroke);
        int ripple = darkMode ? 0x33FFFFFF : 0x22000000;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), shape, null));
        button.setTextColor(active ? accent : textPrimary);
    }

    private LinearLayout.LayoutParams buttonParams(int leftMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, dp(48));
        params.leftMargin = leftMargin;
        return params;
    }

    private View addDivider() {
        View line = new View(getContext());
        line.setBackgroundColor(dividerColor);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(1), dp(34));
        params.leftMargin = dp(10);
        params.rightMargin = dp(10);
        addView(line, params);
        return line;
    }

    private static LinearLayout.LayoutParams wrapCenter() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        return lp;
    }

    private static LinearLayout.LayoutParams wrapStart() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.gravity = Gravity.START;
        return lp;
    }

    /** Refresh HUD values from the live routing snapshot and EC 561/2006 driving-time tracker. */
    void update(CabHudState.Snapshot snapshot, DrivingTimeTracker.Urgency urgency, long remainingContinuousSec, boolean is3D) {
        cameraToggle.setText(is3D ? "3D" : "2D");
        styleButton(cameraToggle, is3D);

        updateBreakTimer(urgency, remainingContinuousSec);

        if (snapshot == null) {
            signValue.setText("—");
            speedValue.setText("—");
            speedValue.setTextColor(textPrimary);
            countryBadge.setVisibility(GONE);
            tollPill.setVisibility(GONE);
            banWarning.setVisibility(GONE);
            extraColumn.setVisibility(GONE);
            extraDivider.setVisibility(GONE);
            return;
        }

        signValue.setText(snapshot.legalTruckSpeedKmh > 0 ? String.valueOf(snapshot.legalTruckSpeedKmh) : "—");
        speedValue.setText(snapshot.currentSpeedKmh > 0 ? String.valueOf(snapshot.currentSpeedKmh) : "—");
        speedValue.setTextColor(snapshot.overspeedWarning ? redAlert : textPrimary);

        boolean hasCountry = snapshot.countryCode != null && !snapshot.countryCode.isEmpty();
        boolean hasToll = snapshot.tollSystem != null && !snapshot.tollSystem.isEmpty();
        boolean hasBan = snapshot.activeBanWarning != null && !snapshot.activeBanWarning.isEmpty();

        if (hasCountry) {
            countryBadge.setText(snapshot.countryCode);
            countryBadge.setVisibility(VISIBLE);
        } else {
            countryBadge.setVisibility(GONE);
        }
        if (hasToll) {
            tollPill.setText(snapshot.tollSystem);
            tollPill.setVisibility(VISIBLE);
        } else {
            tollPill.setVisibility(GONE);
        }
        if (hasBan) {
            banWarning.setText(snapshot.activeBanWarning);
            banWarning.setVisibility(VISIBLE);
        } else {
            banWarning.setVisibility(GONE);
        }

        boolean showExtra = hasCountry || hasToll || hasBan;
        extraColumn.setVisibility(showExtra ? VISIBLE : GONE);
        extraDivider.setVisibility(showExtra ? VISIBLE : GONE);
    }

    private void updateBreakTimer(DrivingTimeTracker.Urgency urgency, long remainingContinuousSec) {
        String countdown = formatDuration(Math.max(0L, remainingContinuousSec));
        switch (urgency) {
            case BREAK_NOW:
                breakTimer.setText("BREAK NOW");
                breakTimer.setTextColor(redAlert);
                breakDetail.setText("Overdue");
                breakDetail.setTextColor(redAlert);
                break;
            case BREAK_SOON:
                breakTimer.setText(countdown);
                breakTimer.setTextColor(redAlert);
                breakDetail.setText("Stop <15m");
                breakDetail.setTextColor(redAlert);
                break;
            case PLAN_BREAK:
                breakTimer.setText(countdown);
                breakTimer.setTextColor(amberWarn);
                breakDetail.setText("Plan 45m");
                breakDetail.setTextColor(amberWarn);
                break;
            default:
                breakTimer.setText(countdown);
                breakTimer.setTextColor(sageHealthy);
                breakDetail.setText("EC 561");
                breakDetail.setTextColor(textMuted);
                break;
        }
    }

    private static String formatDuration(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        return hours > 0 ? hours + "h " + String.format(Locale.ROOT, "%02dm", minutes) : minutes + "m";
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
