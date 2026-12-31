package com.transloadit.android.sdk;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Remembers which Assembly belongs to a job of WorkManager, so that the job continues it when it runs again.
 */
final class WorkAssemblyStore {
    static final String PREFERENCE_NAME = "transloadit_android_sdk_work";
    private static final long MAX_AGE_MILLIS = TimeUnit.DAYS.toMillis(30);

    /** The stores of all jobs use the same preferences. */
    private static final Object LOCK = new Object();

    private final SharedPreferences preferences;
    private final String key;
    private final String input;

    /**
     * @param input identifies the input of the job, because an updated job keeps its ID
     */
    WorkAssemblyStore(Context context, UUID workId, String input) {
        this.key = workId.toString();
        this.input = input;
        preferences = context.getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE);
    }

    /**
     * Returns the Assembly of the job, or null if there is none for its current input.
     */
    Entry get() {
        // Even if it is old: without it, a job that waited for long would create a second Assembly.
        Entry entry = parse(preferences.getString(key, null));
        return entry != null && entry.input.equals(input) ? entry : null;
    }

    /**
     * Stores the Assembly of a job before this method returns, because the process can end at any time.
     *
     * @param isAccepted whether the API has confirmed that the Assembly exists
     * @return whether it was stored
     */
    boolean put(String assemblyId, boolean isAccepted) {
        synchronized (LOCK) {
            Entry earlier = get();
            boolean isSame = earlier != null && earlier.assemblyId.equals(assemblyId);
            int replacements = earlier == null ? 0 : earlier.replacements;
            // An ID that was never confirmed can be another one than the API uses, which is no replacement.
            if (earlier != null && !isSame && (earlier.isAccepted || !isAccepted)) {
                replacements++;
            }
            long failedSince = isSame && !isAccepted ? earlier.failedSince : 0;
            return write(new Entry(assemblyId, input, isAccepted, System.currentTimeMillis(), failedSince,
                    replacements));
        }
    }

    /**
     * Remembers the first failed run since the last confirmation of the API.
     *
     * @return the time of that run
     */
    long markFailed() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            Entry entry = get();
            if (entry == null || entry.failedSince > 0) {
                return entry == null ? now : entry.failedSince;
            }
            write(new Entry(entry.assemblyId, input, entry.isAccepted, now, now, entry.replacements));
            return now;
        }
    }

    void remove() {
        synchronized (LOCK) {
            preferences.edit().remove(key).commit();
        }
    }

    private boolean write(Entry entry) {
        SharedPreferences.Editor editor = preferences.edit();
        // Entries are kept when a job ends, because Android can end the process before WorkManager knows the result.
        // Each confirmation renews them, so a waiting job only loses its entry if it has not run for that long.
        for (Map.Entry<String, ?> stored : preferences.getAll().entrySet()) {
            Entry other = parse(stored.getValue());
            if (other == null || isTooOld(other)) {
                editor.remove(stored.getKey());
            }
        }
        try {
            editor.putString(key, new JSONObject().put("id", entry.assemblyId).put("input", entry.input)
                    .put("accepted", entry.isAccepted).put("time", entry.time).put("failedSince", entry.failedSince)
                    .put("replacements", entry.replacements).toString());
        } catch (JSONException e) {
            throw new IllegalStateException("Failed to serialize the Assembly of a job", e);
        }
        return editor.commit();
    }

    private static boolean isTooOld(Entry entry) {
        return System.currentTimeMillis() - entry.time > MAX_AGE_MILLIS;
    }

    private static Entry parse(Object stored) {
        if (!(stored instanceof String)) {
            return null;
        }
        try {
            JSONObject json = new JSONObject((String) stored);
            return new Entry(json.getString("id"), json.getString("input"), json.getBoolean("accepted"),
                    json.getLong("time"), json.getLong("failedSince"), json.optInt("replacements"));
        } catch (JSONException e) {
            return null;
        }
    }

    static final class Entry {
        final String assemblyId;
        final String input;
        final boolean isAccepted;
        final long time;
        /** Time of the first failed run since the last confirmation of the API, or 0. */
        final long failedSince;
        /** How many Assemblies of this job ended without their files before this one. */
        final int replacements;

        Entry(String assemblyId, String input, boolean isAccepted, long time, long failedSince, int replacements) {
            this.assemblyId = assemblyId;
            this.input = input;
            this.isAccepted = isAccepted;
            this.time = time;
            this.failedSince = failedSince;
            this.replacements = replacements;
        }
    }
}
