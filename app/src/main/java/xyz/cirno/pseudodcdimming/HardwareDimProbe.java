package xyz.cirno.pseudodcdimming;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

final class HardwareDimProbe {
    private static final int[] NEAR_BLACK = {0, 1, 2, 3, 4, 6, 8, 12, 16, 24, 32, 48};
    private static final int[] OPACITY_PERCENT = {0, 10, 30, 60};

    private HardwareDimProbe() {}

    static View pattern(Context context) {
        var pattern = new LinearLayout(context);
        pattern.setOrientation(LinearLayout.VERTICAL);
        pattern.setForceDarkAllowed(false);
        pattern.addView(swatch(context, Color.WHITE), new LinearLayout.LayoutParams(-1, 0, 2f));

        var steps = new LinearLayout(context);
        steps.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        for (int shade : NEAR_BLACK) {
            steps.addView(swatch(context, Color.rgb(shade, shade, shade)),
                    new LinearLayout.LayoutParams(0, -1, 1f));
        }
        pattern.addView(steps, new LinearLayout.LayoutParams(-1, 0, 1f));

        var ramp = new View(context);
        ramp.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.BLACK, Color.rgb(48, 48, 48)}));
        pattern.addView(ramp, new LinearLayout.LayoutParams(-1, 0, 1f));
        pattern.addView(swatch(context, Color.BLACK), new LinearLayout.LayoutParams(-1, dp(context, 96)));
        return pattern;
    }

    static Dialog controls(Context context, int initialDbv, Runnable finish) {
        var dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(ignored -> finish.run());

        var layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6));
        var label = new TextView(context);
        label.setText(context.getString(R.string.hardware_dim_probe_controls, initialDbv));
        label.setGravity(Gravity.CENTER);
        layout.addView(label);

        var options = new RadioGroup(context);
        options.setOrientation(RadioGroup.HORIZONTAL);
        for (int percent : OPACITY_PERCENT) {
            var option = new RadioButton(context);
            option.setId(View.generateViewId());
            option.setText(context.getString(R.string.hardware_dim_probe_percent, percent));
            option.setTag(percent);
            options.addView(option);
            if (percent == 0) options.check(option.getId());
        }
        layout.addView(options);
        dialog.setContentView(layout);

        var window = dialog.getWindow();
        window.setDecorFitsSystemWindows(false);
        window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        window.setWindowAnimations(0);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        window.setDimAmount(0f);
        options.setOnCheckedChangeListener((group, id) -> {
            var selected = group.findViewById(id);
            if (selected != null) window.setDimAmount((int) selected.getTag() / 100f);
        });
        return dialog;
    }

    private static View swatch(Context context, int color) {
        var view = new View(context);
        view.setBackgroundColor(color);
        return view;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
