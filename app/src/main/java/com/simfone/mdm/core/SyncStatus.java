/*
 * SimFone MDM
 * Licensed under the Apache License, Version 2.0.
 */

package com.simfone.mdm.core;

import android.content.Context;
import android.content.SharedPreferences;

/** Last config-sync result, shown on the setup screen's Status page. */
public class SyncStatus {
    private static final String PREFS = "simfone_sync_status";

    /** @param error null for success, otherwise a short description */
    public static void record(Context context, String error) {
        SharedPreferences.Editor e = prefs(context).edit()
                .putLong("time", System.currentTimeMillis());
        if (error == null) {
            e.remove("error");
        } else {
            e.putString("error", error.length() > 400 ? error.substring(0, 400) : error);
        }
        e.apply();
    }

    public static String lastError(Context context) {
        return prefs(context).getString("error", null);
    }

    public static long lastAttempt(Context context) {
        return prefs(context).getLong("time", 0);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
