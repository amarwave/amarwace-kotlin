package io.amarwave.calls;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.WindowManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * A call that rings while the app is closed or the phone is locked. All of this works
 * without the app itself, which needs some seconds to start.
 */
final class Ringing {
  static final String ANSWER = "io.amarwave.ANSWER";
  private static final String CHANNEL = "amarwave-ring";
  private static final int ID = 0x4158;
  private static final long[] VIBRATE = {0, 1000, 1500};
  /** So long the app may take to connect before it goes back behind the lock screen. */
  private static final long CONNECT = 60_000;

  private static final Handler main = new Handler(Looper.getMainLooper());
  private static boolean overLock;
  /** The app has the answered call and tells when it is over. */
  static volatile boolean taken;
  private static final Runnable giveUp = () -> {
    if (!taken) overLock(false);
  };

  private Ringing() {}

  static SharedPreferences store(Context context) {
    return context.getSharedPreferences("amarwave-calls", Context.MODE_PRIVATE);
  }

  // ─── Messages of AmarWave ──────────────────────────────────────────────────

  static synchronized void push(Context context, String text) {
    try {
      JSONObject call = new JSONObject(text);
      String id = call.getString("id");
      int version = call.optInt("version");
      SharedPreferences store = store(context);
      if (call.optBoolean("over")) {
        store.edit().putString("over", id).putInt("overVersion", version).apply();
        if (stop(context, id) == null && ringing(context) == null) silence(context); // in any case
        return;
      }
      if (!store.contains("api")) return; // this app does not want it
      // The message that stops the ringing can be faster.
      if (id.equals(store.getString("over", null)) && version <= store.getInt("overVersion", 0)) return;
      if (CallApp.inFront()) return; // the app is connected and rings by itself
      JSONObject last = ringing(context);
      // An old screen that is still open would not wake the phone again.
      if (last == null || !id.equals(last.optString("id"))) RingActivity.close();
      store.edit().putString("ring", text).apply();
      ring(context, call);
      main.postDelayed(() -> { // when the message to stop never arrives
        JSONObject now = ringing(context);
        if (now == null || id.equals(now.optString("id"))) silence(context);
      }, call.optInt("seconds", 45) * 1000L);
    } catch (JSONException | RuntimeException e) {
      Log.w("AmarWave", "The call does not ring: " + e);
    }
  }

  /** The call that rings now, or null. */
  static synchronized JSONObject ringing(Context context) {
    String text = store(context).getString("ring", null);
    try {
      return text == null ? null : new JSONObject(text);
    } catch (JSONException e) {
      return null;
    }
  }

  /** Stops the ringing of this call. Returns the call if it was ringing. */
  static synchronized JSONObject stop(Context context, String id) {
    JSONObject call = ringing(context);
    if (call == null || !call.optString("id").equals(id)) return null;
    store(context).edit().remove("ring").apply();
    silence(context);
    return call;
  }

  private static void silence(Context context) {
    context.getSystemService(NotificationManager.class).cancel(ID);
    RingActivity.close();
  }

  // ─── What the user sees ────────────────────────────────────────────────────

  /** A text of the app, or the English one. */
  static String text(Context context, String name, String english) {
    return store(context).getString("text." + name, english);
  }

  static String caller(Context context, JSONObject call) {
    String user = call.optString("by");
    try {
      return new JSONObject(store(context).getString("names", "{}")).optString(user, user);
    } catch (JSONException e) {
      return user;
    }
  }

  static String kind(Context context, JSONObject call) {
    return call.optBoolean("video") ? text(context, "video", "Video call") : text(context, "audio", "Audio call");
  }

  private static void ring(Context context, JSONObject call) {
    NotificationManager manager = context.getSystemService(NotificationManager.class);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      NotificationChannel channel = new NotificationChannel(
          CHANNEL, text(context, "channel", "Incoming calls"), NotificationManager.IMPORTANCE_HIGH);
      channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), sound());
      channel.enableVibration(true);
      channel.setVibrationPattern(VIBRATE);
      channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
      manager.createNotificationChannel(channel);
    }
    try {
      manager.notify(ID, build(context, call, Build.VERSION.SDK_INT >= Build.VERSION_CODES.S));
    } catch (IllegalArgumentException e) { // USE_FULL_SCREEN_INTENT is missing in AndroidManifest.xml
      Log.w("AmarWave", "The call does not fill the lock screen: " + e.getMessage());
      manager.notify(ID, build(context, call, false));
    }
  }

  private static AudioAttributes sound() {
    return new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
  }

  private static Notification build(Context context, JSONObject call, boolean callStyle) {
    int once = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    PendingIntent screen = PendingIntent.getActivity(context, 1,
        new Intent(context, RingActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), once);
    // Not a receiver, Android 12 does not let it open the app. And not the app itself: it
    // loses the intent when it was closed but is still in the list of recent apps.
    PendingIntent answer = PendingIntent.getActivity(context, 2,
        new Intent(context, RingActivity.class).setAction(ANSWER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), once);
    PendingIntent decline = PendingIntent.getBroadcast(context, 3,
        new Intent(context, CallPush.class).setAction(CallPush.DECLINE), once);

    String caller = caller(context, call);
    Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        ? new Notification.Builder(context, CHANNEL)
        : new Notification.Builder(context).setPriority(Notification.PRIORITY_MAX)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), sound()).setVibrate(VIBRATE);
    String icon = store(context).getString("text.icon", null);
    int image = icon == null ? 0 : context.getResources().getIdentifier(icon, "drawable", context.getPackageName());
    builder
        .setSmallIcon(image != 0 ? image : context.getApplicationInfo().icon)
        .setContentTitle(caller)
        .setContentText(kind(context, call))
        .setCategory(Notification.CATEGORY_CALL)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setOngoing(true)
        .setContentIntent(screen)
        .setFullScreenIntent(screen, true);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      builder.setTimeoutAfter(call.optInt("seconds", 45) * 1000L); // also when this process is gone
    }
    if (callStyle && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      builder.setStyle(Notification.CallStyle.forIncomingCall(
          new Person.Builder().setName(caller).setImportant(true).build(), decline, answer));
    } else {
      builder.addAction(new Notification.Action.Builder(null, text(context, "decline", "Decline"), decline).build());
      builder.addAction(new Notification.Action.Builder(null, text(context, "answer", "Answer"), answer).build());
    }
    Notification notification = builder.build();
    notification.flags |= Notification.FLAG_INSISTENT; // rings until it is gone
    return notification;
  }

  // ─── What the user does ────────────────────────────────────────────────────

  /** The app opens, over the lock screen, and answers. */
  static void answer(Activity from, JSONObject call) {
    Intent app = from.getPackageManager().getLaunchIntentForPackage(from.getPackageName());
    if (app == null) return;
    overLock(true);
    Phone.answered(call.optString("id"));
    from.startActivity(app);
    silence(from); // at once, although the app may still have to start
  }

  /** Declines without opening the app. */
  static void decline(Context context, Runnable done) {
    JSONObject call = ringing(context);
    if (call == null) {
      done.run();
      return;
    }
    stop(context, call.optString("id"));
    send(context, call, "reject", done);
  }

  /** Tells AmarWave what the user does, without the app. */
  static void send(Context context, JSONObject call, String what, Runnable done) {
    String api = call.optString("api", store(context).getString("api", ""));
    new Thread(() -> {
      try {
        HttpURLConnection http = (HttpURLConnection)
            new URL(api + "/api/v1/calls/" + call.getString("id") + "/" + what).openConnection();
        http.setConnectTimeout(4000);
        http.setReadTimeout(4000);
        http.setRequestMethod("POST");
        http.setRequestProperty("Content-Type", "application/json");
        http.setDoOutput(true);
        JSONObject me = new JSONObject().put("user_id", call.getString("user")).put("key", call.getString("key"));
        try (OutputStream out = http.getOutputStream()) {
          out.write(me.toString().getBytes(StandardCharsets.UTF_8));
        }
        http.getResponseCode();
        http.disconnect();
      } catch (Exception e) { // AmarWave notices it by itself, some seconds later
        Log.w("AmarWave", "Could not " + what + " the call: " + e);
      } finally {
        done.run();
      }
    }).start();
  }

  // ─── The app over the lock screen ──────────────────────────────────────────

  /** Shows the app without unlocking the phone. Only for the time of a call. */
  static void overLock(boolean on) {
    if (Looper.myLooper() != main.getLooper()) {
      main.post(() -> overLock(on));
      return;
    }
    main.removeCallbacks(giveUp);
    taken = false;
    if (on) main.postDelayed(giveUp, CONNECT);
    if (on == overLock) return;
    overLock = on;
    Activity activity = CallApp.activity();
    if (activity != null) show(activity, on);
  }

  /** The app was closed: its screen comes only after the user answered. */
  static void created(Activity activity) {
    if (overLock) show(activity, true);
  }

  private static void show(Activity activity, boolean on) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      activity.setShowWhenLocked(on);
      activity.setTurnScreenOn(on);
      return;
    }
    int flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;
    if (on) activity.getWindow().addFlags(flags);
    else activity.getWindow().clearFlags(flags);
  }
}
