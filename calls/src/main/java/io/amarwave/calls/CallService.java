package io.amarwave.calls;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Keeps the app and the microphone running while there is a call, and shows the
 * notification that Android wants for this.
 */
public class CallService extends Service {
  static final String CALL = "call";
  static final String TEXTS = "texts";
  private static final String HANG_UP = "io.amarwave.HANG_UP";
  private static final String CHANNEL = "amarwave-call";
  private static final int ID = 0x4157;

  /** The call that runs, with id, user and key, or null. */
  static volatile JSONObject call;

  private PowerManager.WakeLock awake;

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && HANG_UP.equals(intent.getAction())) {
      Phone.hangUp();
      return START_NOT_STICKY;
    }
    if (intent == null || !show(intent.getBundleExtra(TEXTS))) {
      stopSelf(startId);
      return START_NOT_STICKY;
    }
    try {
      call = new JSONObject(intent.getStringExtra(CALL));
    } catch (JSONException | NullPointerException e) {
      call = null;
    }
    if (awake == null) {
      awake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "amarwave:call");
      awake.acquire(24 * 60 * 60 * 1000L);
    }
    return START_NOT_STICKY; // a call does not come back when Android ended the app
  }

  @Override
  public void onDestroy() {
    call = null;
    if (awake != null && awake.isHeld()) awake.release();
    super.onDestroy();
  }

  private boolean show(Bundle texts) {
    try {
      Notification notification = build(texts == null ? new Bundle() : texts);
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
      } else {
        startForeground(ID, notification);
      }
      return true;
    } catch (RuntimeException e) { // a permission is missing in AndroidManifest.xml
      Log.w("AmarWave", "The call will be silent in the background: " + e.getMessage());
      return false;
    }
  }

  private Notification build(Bundle texts) {
    String title = texts.getString("title", "Call");
    Notification.Builder builder;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      NotificationChannel channel = new NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW);
      getSystemService(NotificationManager.class).createNotificationChannel(channel);
      builder = new Notification.Builder(this, CHANNEL);
    } else {
      builder = new Notification.Builder(this);
    }
    String icon = texts.getString("icon");
    PendingIntent hangUp = PendingIntent.getService(
        this, 0, new Intent(this, CallService.class).setAction(HANG_UP), PendingIntent.FLAG_IMMUTABLE);
    builder
        .setSmallIcon(image(this, icon))
        .setContentTitle(title)
        .setContentText(texts.getString("text", "Tap to go back to the call"))
        .setOngoing(true)
        .setUsesChronometer(true)
        .setCategory(Notification.CATEGORY_CALL)
        .addAction(new Notification.Action.Builder(null, texts.getString("hangUp", "Hang up"), hangUp).build());
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
    }
    Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
    if (open != null) {
      builder.setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
    }
    return builder.build();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  /** The user swiped the app away. */
  @Override
  public void onTaskRemoved(Intent intent) {
    Phone.hangUp();
    Phone.leave(getApplicationContext()); // the app may be gone before it can say so
    super.onTaskRemoved(intent);
  }

  /** The image of this name, else the icon of the app. Without an image Android stops the app. */
  static int image(Context context, String name) {
    int image = name == null ? 0 : context.getResources().getIdentifier(name, "drawable", context.getPackageName());
    if (image == 0) image = context.getApplicationInfo().icon;
    return image == 0 ? android.R.drawable.stat_sys_phone_call : image;
  }
}
