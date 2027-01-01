package io.amarwave.test.calltest

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Rings as a push of Firebase does. adb may not send that itself on a real phone. */
class Knock : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.sendBroadcast(
            Intent("com.google.android.c2dm.intent.RECEIVE").setClassName(context, "io.amarwave.calls.CallPush").putExtras(intent),
        )
    }
}
