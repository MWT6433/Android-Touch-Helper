package com.zfdang.touchhelper.m0fixture;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Offline synthetic splash fixture; never records screen content outside this test app. */
public final class FixtureActivity extends Activity {
    private static final String TAG = "M0Fixture";
    private static final String SKIP = "\u8df3\u8fc7";
    private static final int TIMEOUT_MS = 8000;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String trial, scenario;
    private LinearLayout root;
    private long shownAt = -1, dismissalMs = -1, createdAt;
    private int intended, wrong;
    private String cause;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        createdAt=SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        trial = getIntent().getStringExtra("trial");
        scenario = getIntent().getStringExtra("scenario");
        if (trial == null || !trial.matches("[A-Za-z0-9_.-]{1,64}") || scenario == null ||
                !scenario.matches("normal|composite|sticky|noad|decoy|transition|fast_transition|crowded")) {
            finish(); return;
        }
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL); root.setGravity(Gravity.CENTER);
        root.setPadding(32, 64, 32, 64);
        setContentView(root);
        if (scenario.equals("noad")) {
            renderHome();
        } else {
            title("M0 SPLASH");
            Button harmless = button("Read details", this::onWrong);
            root.addView(harmless);
            if (scenario.equals("decoy")) {
                root.addView(button("Long information about how to " + SKIP + " this text, not an ad control", this::onWrong));
            } else if (scenario.equals("composite")) {
                LinearLayout target = new LinearLayout(this);
                target.setOrientation(LinearLayout.HORIZONTAL); target.setGravity(Gravity.CENTER);
                target.setPadding(32, 16, 32, 16); target.setClickable(true);
                target.setOnClickListener(v -> onSkip());
                for (String c : new String[]{"\u8df3", "\u8fc7"}) {
                    TextView child = new TextView(this); child.setText(c); child.setTextSize(22);
                    target.addView(child); child.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                }
                root.addView(target, new LinearLayout.LayoutParams(-2, -2));
            } else {
                if(scenario.equals("crowded")) {
                    // Deterministic visible grid of 64 neutral labels, target last.
                    for(int row=0;row<8;row++) {
                        LinearLayout line=new LinearLayout(this);line.setOrientation(LinearLayout.HORIZONTAL);
                        for(int col=0;col<8;col++) {
                            TextView cell=new TextView(this);
                            cell.setText("N"+row+col);
                            cell.setTextSize(12);
                            cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                            line.addView(cell,new LinearLayout.LayoutParams(0,-2,1));
                        }
                        root.addView(line,new LinearLayout.LayoutParams(-1,-2));
                    }
                }
                root.addView(button(SKIP + " 5s", this::onSkip));
            }
        }
        root.getViewTreeObserver().addOnDrawListener(new android.view.ViewTreeObserver.OnDrawListener() {
            @Override public void onDraw() {
                if (shownAt >= 0) return;
                shownAt = SystemClock.elapsedRealtime();
                emit("SHOWN", "");
                handler.post(() -> root.getViewTreeObserver().removeOnDrawListener(this));
                if (scenario.equals("noad")) {
                    handler.postDelayed(() -> dismiss("no_ad"), 4500);
                } else if (scenario.equals("transition") || scenario.equals("fast_transition")) {
                    handler.postDelayed(() -> dismiss("transition"), scenario.equals("fast_transition") ? 50 : 250);
                } else {
                    handler.postDelayed(() -> dismiss("timeout"), TIMEOUT_MS);
                }
            }
        });
    }
    private void title(String text) {
        TextView title = new TextView(this); title.setText(text); title.setTextSize(25); title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(-1, -2));
    }
    private Button button(String text, Runnable action) {
        Button b = new Button(this); b.setText(text); b.setAllCaps(false); b.setOnClickListener(v -> action.run()); return b;
    }
    private void onWrong() { wrong++; emit("WRONG", "wrong=" + wrong); }
    private void onSkip() {
        if (cause != null) { onWrong(); return; }
        intended++;
        emit("CLICK", "intended=" + intended);
        if (!scenario.equals("sticky")) dismiss("skip");
    }
    private void renderHome() {
        root.removeAllViews(); title("M0 HOME");
        root.addView(button("Read details", this::onWrong));
        root.addView(button("Continue", this::onWrong));
    }
    private void dismiss(String reason) {
        if (cause != null) return;
        cause = reason; dismissalMs = shownAt < 0 ? -1 : SystemClock.elapsedRealtime() - shownAt;
        renderHome();
        // Observe the HOME screen for late/wrong taps before reporting the outcome.
        handler.postDelayed(() -> emit("FINAL", "cause=" + cause + " elapsed_ms=" + dismissalMs +
                " intended=" + intended + " wrong=" + wrong + " created_ms="+createdAt+" shown_ms="+shownAt+" final_ms="+SystemClock.elapsedRealtime()), 1600);
    }
    private void emit(String event, String details) {
        Log.i(TAG, "trial=" + trial + " scenario=" + scenario + " event=" + event + " " + details);
    }
    @Override protected void onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy(); }
}
