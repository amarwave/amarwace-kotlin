package io.amarwave.calls;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.lang.ref.WeakReference;

/** Who is calling, with two buttons. Android opens it over the lock screen. */
public class RingActivity extends Activity {
  private static WeakReference<RingActivity> open = new WeakReference<>(null);

  static void close() {
    RingActivity activity = open.get();
    if (activity != null) activity.runOnUiThread(activity::finish);
  }

  @Override
  protected void onCreate(Bundle state) {
    requestWindowFeature(Window.FEATURE_NO_TITLE);
    super.onCreate(state);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      setShowWhenLocked(true);
      setTurnScreenOn(true);
    } else {
      getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
    }
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    open = new WeakReference<>(this);
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
  }

  @Override
  protected void onResume() {
    super.onResume();
    JSONObject call = Ringing.ringing(this);
    if (call == null) finish(); // over, a moment before this opened
    else if (Ringing.ANSWER.equals(getIntent().getAction())) Ringing.answer(this, call); // in the notification
    else draw(call);
  }

  private void draw(JSONObject call) {
    LinearLayout page = new LinearLayout(this);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setGravity(Gravity.CENTER_HORIZONTAL);
    page.setBackgroundColor(0xFF0F172A);
    page.setPadding(dp(24), dp(96), dp(24), dp(72));

    String name = Ringing.caller(this, call);
    TextView letter = write(name.isEmpty() ? "?" : name.substring(0, name.offsetByCodePoints(0, 1)).toUpperCase(), 40);
    letter.setBackground(round(0xFF334155));
    page.addView(letter, new LinearLayout.LayoutParams(dp(104), dp(104)));
    TextView who = write(name, 30);
    who.setTypeface(Typeface.DEFAULT_BOLD);
    who.setPadding(0, dp(20), 0, dp(6));
    page.addView(who);
    TextView kind = write(Ringing.kind(this, call), 17);
    kind.setTextColor(0xFFCBD5E1);
    page.addView(kind);
    page.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1)); // the buttons are at the bottom

    LinearLayout buttons = new LinearLayout(this);
    buttons.addView(button(Ringing.text(this, "decline", "Decline"), 0xFFDC2626, () -> Ringing.decline(getApplicationContext(), () -> { })));
    buttons.addView(button(Ringing.text(this, "answer", "Answer"), 0xFF15803D, () -> Ringing.answer(this, call)));
    page.addView(buttons, new LinearLayout.LayoutParams(-1, -2));
    setContentView(page);
  }

  private View button(String text, int color, Runnable press) {
    TextView view = write(text, 18);
    view.setTypeface(Typeface.DEFAULT_BOLD);
    view.setBackground(round(color));
    view.setClickable(true);
    view.setFocusable(true);
    view.setOnClickListener((v) -> {
      v.setEnabled(false);
      press.run();
    });
    LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(0, dp(64), 1);
    place.setMargins(dp(8), 0, dp(8), 0);
    view.setLayoutParams(place);
    return view;
  }

  private TextView write(String text, int size) {
    TextView view = new TextView(this);
    view.setText(text);
    view.setTextSize(size);
    view.setTextColor(Color.WHITE);
    view.setGravity(Gravity.CENTER);
    return view;
  }

  private GradientDrawable round(int color) {
    GradientDrawable shape = new GradientDrawable();
    shape.setColor(color);
    shape.setCornerRadius(dp(52));
    return shape;
  }

  private int dp(int n) {
    return Math.round(n * getResources().getDisplayMetrics().density);
  }
}
