package io.amarwave.calls;

import android.app.Activity;
import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import java.lang.ref.WeakReference;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Knows whether the user sees the app. Android creates a provider before everything else
 * of an app, so this needs no line of code in the app. It provides nothing.
 */
public class CallApp extends ContentProvider implements Application.ActivityLifecycleCallbacks {
  /** The newest screen of the app, which is not ours. */
  private static WeakReference<Activity> newest = new WeakReference<>(null);
  private static volatile boolean inFront;
  /** How many screens of the app are on the display. */
  private static int shown;

  /** Hears when the user opens or leaves the app, on the main thread. */
  interface Watcher {
    void seen(boolean app);
  }

  static final Set<Watcher> watchers = new CopyOnWriteArraySet<>();

  /** Our own screens are not the app. */
  private static boolean ours(Activity activity) {
    return activity instanceof RingActivity || activity instanceof AskActivity;
  }

  /** A screen of the app, or null. */
  static Activity activity() {
    return newest.get();
  }

  /** Does the user see the app now? Then it is connected. */
  static boolean inFront() {
    return inFront;
  }

  @Override
  public boolean onCreate() {
    Context app = getContext() == null ? null : getContext().getApplicationContext();
    if (app instanceof Application) ((Application) app).registerActivityLifecycleCallbacks(this);
    return true;
  }

  @Override
  public void onActivityCreated(Activity activity, Bundle state) {
    if (ours(activity)) return;
    newest = new WeakReference<>(activity);
    Ringing.created(activity);
  }

  @Override
  public void onActivityResumed(Activity activity) {
    if (ours(activity)) return;
    newest = new WeakReference<>(activity);
    inFront = true;
    for (Watcher watcher : watchers) watcher.seen(true);
  }

  @Override
  public void onActivityPaused(Activity activity) {
    if (activity == newest.get()) inFront = false;
  }

  @Override
  public void onActivityDestroyed(Activity activity) {
    if (activity == newest.get()) newest.clear();
  }

  @Override
  public void onActivityStarted(Activity activity) {
    if (!ours(activity)) shown++;
  }

  @Override
  public void onActivityStopped(Activity activity) {
    if (ours(activity) || --shown > 0 || activity.isChangingConfigurations()) return;
    for (Watcher watcher : watchers) watcher.seen(false);
  }

  @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

  @Override public Cursor query(Uri uri, String[] a, String b, String[] c, String d) { return null; }
  @Override public String getType(Uri uri) { return null; }
  @Override public Uri insert(Uri uri, ContentValues values) { return null; }
  @Override public int delete(Uri uri, String a, String[] b) { return 0; }
  @Override public int update(Uri uri, ContentValues values, String a, String[] b) { return 0; }
}
