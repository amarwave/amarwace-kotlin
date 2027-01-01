package io.amarwave.calls;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Gets the push messages of Firebase. It needs no Firebase package: Google sends each
 * message to every receiver of the app that asks for it, so others get theirs as before.
 */
public class CallPush extends BroadcastReceiver {
  static final String DECLINE = "io.amarwave.DECLINE";

  @Override
  public void onReceive(Context context, Intent intent) {
    if (DECLINE.equals(intent.getAction())) {
      PendingResult wait = goAsync();
      Ringing.decline(context, wait::finish);
      return;
    }
    String call = intent.getStringExtra("amarwave_call");
    if (call != null) Ringing.push(context, call);
  }
}
