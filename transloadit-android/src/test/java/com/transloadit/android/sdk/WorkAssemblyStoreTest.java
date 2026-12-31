package com.transloadit.android.sdk;

import static org.junit.Assert.assertNotNull;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class WorkAssemblyStoreTest {
    private final Context context = ApplicationProvider.getApplicationContext();

    @Test
    public void cleanupDoesNotRemoveRenewedEntry() throws Exception {
        UUID oldId = UUID.randomUUID();
        WorkAssemblyStore old = new WorkAssemblyStore(context, oldId, "input");
        old.put("old", true);
        SharedPreferences preferences =
                context.getSharedPreferences(WorkAssemblyStore.PREFERENCE_NAME, Context.MODE_PRIVATE);
        JSONObject entry = new JSONObject(preferences.getString(oldId.toString(), null));
        entry.put("time", System.currentTimeMillis() - TimeUnit.DAYS.toMillis(31));
        preferences.edit().putString(oldId.toString(), entry.toString()).commit();

        Thread renewal = new Thread(() -> old.put("old", true));
        // Another job renews its entry right after this one has read all entries for its cleanup.
        SharedPreferences slow = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {SharedPreferences.class}, (proxy, method, args) -> {
                    Object result = method.invoke(preferences, args);
                    if (method.getName().equals("getAll")) {
                        renewal.start();
                        renewal.join(500);
                    }
                    return result;
                });
        new WorkAssemblyStore(new ContextWrapper(context) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return slow;
            }
        }, UUID.randomUUID(), "input").put("new", true);
        renewal.join();

        assertNotNull(old.get());
    }
}
