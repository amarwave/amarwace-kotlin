package io.amarwave.calls;

import android.app.Activity;
import android.os.Bundle;

/** Nobody sees it. It asks the user for permissions, so that the app needs no code for that. */
public class AskActivity extends Activity {
  static final String WANTED = "wanted";
  /** Runs when the user has answered. */
  static Runnable done;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    if (state == null) requestPermissions(getIntent().getStringArrayExtra(WANTED), 1);
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
    finish();
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    Runnable then = done;
    if (!isFinishing() || then == null) return;
    done = null;
    then.run();
  }
}
