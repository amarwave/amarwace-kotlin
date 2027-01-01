package io.amarwave.calls;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** What the app uses of CallService and Ringing. */
final class Phone {
  /** Hears `answered` and `hangUp`, on the main thread. */
  interface Listener {
    void tell(String event);
  }

  private static final Handler main = new Handler(Looper.getMainLooper());
  private static volatile Listener listener;
  /** The ID of the call that the user answered, until the app takes it. */
  private static volatile String answered;

  private Phone() {}

  static void listen(Listener to) {
    listener = to;
  }

  /** Only the one who listens may stop it: another part of the app may have taken over. */
  static void unlisten(Listener from) {
    if (listener == from) listener = null;
  }

  // ─── While there is a call ─────────────────────────────────────────────────

  /** `call` has id, user and key. Throws when Android does not allow it now. */
  static void start(Context context, String call, Map<String, String> texts) {
    Bundle bundle = new Bundle();
    for (Map.Entry<String, String> text : texts.entrySet()) bundle.putString(text.getKey(), text.getValue());
    // Not startForegroundService(): it crashes the app when the call ends too soon.
    if (context.startService(new Intent(context, CallService.class)
        .putExtra(CallService.CALL, call).putExtra(CallService.TEXTS, bundle)) == null) {
      throw new IllegalStateException("CallService is missing in AndroidManifest.xml");
    }
  }

  static void stop(Context context) {
    context.stopService(new Intent(context, CallService.class));
  }

  /** The app is closed and cannot say any more that the user left the call. */
  static void leave(Context context) {
    JSONObject call = CallService.call;
    if (call != null) Ringing.send(context, call, "leave", () -> stop(context));
  }

  // ─── Ringing while the app is closed ───────────────────────────────────────

  /** The address of AmarWave and the texts of the app, or null: do not ring. */
  static void setRinging(Context context, String api, Map<String, String> texts) {
    SharedPreferences.Editor store = Ringing.store(context).edit();
    if (api == null) {
      store.remove("api").apply();
      return;
    }
    store.putString("api", api);
    for (String name : new String[] {"audio", "video", "answer", "decline", "channel", "icon"}) {
      store.putString("text." + name, texts == null ? null : texts.get(name)); // null removes it
    }
    store.apply();
  }

  static void setNames(Context context, Map<String, String> names) {
    Ringing.store(context).edit().putString("names", new JSONObject(names).toString()).apply();
  }

  /** The call that the user answered before the app was there, once, or null. */
  static String takeAnswered(Context context) {
    String id = answered;
    answered = null;
    JSONObject call = id == null ? null : Ringing.stop(context, id);
    if (call != null) Ringing.taken = true;
    else if (id != null) Ringing.overLock(false); // too late: nothing to show
    return call == null ? null : call.toString();
  }

  /** The app shows this call itself. */
  static void stopRinging(Context context, String id) {
    if (!id.equals(answered)) Ringing.stop(context, id); // or else takeAnswered() comes
  }

  /** The call is over: the phone is locked again. */
  static void over() {
    Ringing.overLock(false);
  }

  static boolean canFillLockScreen(Context context) {
    // Both names here are new in Android 14. By name, so that it compiles with an older Android SDK.
    try {
      return (Boolean) NotificationManager.class.getMethod("canUseFullScreenIntent")
          .invoke(context.getSystemService(NotificationManager.class));
    } catch (ReflectiveOperationException e) { // older Android: always allowed
      return true;
    }
  }

  static void openLockScreenSettings(Context context) {
    if (Build.VERSION.SDK_INT < 34) return;
    context.startActivity(new Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT",
        Uri.parse("package:" + context.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  // ─── What the phone has and allows ─────────────────────────────────────────

  static boolean hasHeadset(Context context) {
    for (int type : outputs(context)) {
      switch (type) {
        case AudioDeviceInfo.TYPE_WIRED_HEADSET:
        case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
        case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
        case 22: // TYPE_USB_HEADSET
        case 23: // TYPE_HEARING_AID
        case 26: // TYPE_BLE_HEADSET
          return true;
        default:
      }
    }
    return false;
  }

  /** A tablet has no small speaker at the ear. */
  static boolean hasEarpiece(Context context) {
    return outputs(context).contains(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
  }

  private static List<Integer> outputs(Context context) {
    List<Integer> types = new ArrayList<>();
    for (AudioDeviceInfo device : context.getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
      types.add(device.getType());
    }
    return types;
  }

  /** What the user was not asked yet, or refused. */
  static String[] missing(Context context, boolean video) {
    List<String> wanted = new ArrayList<>();
    wanted.add(Manifest.permission.RECORD_AUDIO);
    if (video) wanted.add(Manifest.permission.CAMERA);
    if (Build.VERSION.SDK_INT >= 31) wanted.add("android.permission.BLUETOOTH_CONNECT");
    if (Build.VERSION.SDK_INT >= 33) wanted.add("android.permission.POST_NOTIFICATIONS");
    List<String> missing = new ArrayList<>();
    for (String one : wanted) if (!has(context, one)) missing.add(one);
    return missing.toArray(new String[0]);
  }

  /** Enough for a call. The others only make it better. */
  static boolean allowed(Context context, boolean video) {
    return has(context, Manifest.permission.RECORD_AUDIO) && (!video || has(context, Manifest.permission.CAMERA));
  }

  private static boolean has(Context context, String permission) {
    return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  // ─── Inside ────────────────────────────────────────────────────────────────

  static void answered(String id) {
    answered = id;
    tell("answered");
  }

  /** The user pressed the button of the notification, or closed the app. */
  static void hangUp() {
    tell("hangUp");
  }

  private static void tell(String event) {
    main.post(() -> {
      Listener to = listener;
      if (to != null) to.tell(event);
    });
  }
}
