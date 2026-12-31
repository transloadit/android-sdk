package com.transloadit.android.sdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.annotation.SuppressLint;
import android.content.Context;

import androidx.test.core.app.ApplicationProvider;
import androidx.work.ListenableWorker;
import androidx.work.testing.TestWorkerBuilder;

import com.transloadit.sdk.response.AssemblyResponse;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Interrupts a job and runs it again with the real API. Needs the same variables as {@link SignatureProviderE2ETest}. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@SuppressLint("RestrictedApi")
public class WorkerContinuationE2ETest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void jobWithoutCompletionEndsAfterItsUpload() throws Exception {
        AndroidAssemblyWorkConfig config = configure(false);
        ExecutorService executor = Executors.newCachedThreadPool();
        try {
            ListenableWorker.Result result = worker(ApplicationProvider.getApplicationContext(), executor,
                    UUID.randomUUID(), config, 0).startWork().get(3, TimeUnit.MINUTES);

            assertTrue(result.toString(), result instanceof ListenableWorker.Result.Success);
            AssemblyResponse status = new AndroidTransloadit(config.getAuthKey(), config.getAuthSecret())
                    .getAssembly(result.getOutputData().getString(AndroidAssemblyUploadWorker.OUTPUT_ASSEMBLY_ID));
            assertFalse(status.isUploading());
            assertEquals(1, status.json().getJSONArray("uploads").length());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void nextRunContinuesItsAssembly() throws Exception {
        AndroidAssemblyWorkConfig config = configure(true);
        Context context = ApplicationProvider.getApplicationContext();
        UUID workId = UUID.randomUUID();
        String assemblyId = UUID.randomUUID().toString().replace("-", "");
        WorkAssemblyStore store = new WorkAssemblyStore(context, workId, config.getFingerprint());
        // As if the process had ended before the API received the first request.
        store.put(assemblyId, false);
        ExecutorService executor = Executors.newCachedThreadPool();
        try {
            AndroidAssemblyUploadWorker stopped = worker(context, executor, workId, config, 1);
            Future<ListenableWorker.Result> first = stopped.startWork();
            long end = System.currentTimeMillis() + 60_000;
            while (!store.get().isAccepted && !first.isDone() && System.currentTimeMillis() < end) {
                Thread.sleep(5);
            }
            stopped.stop(1);
            assertEquals(ListenableWorker.Result.retry(), first.get(1, TimeUnit.MINUTES));

            ListenableWorker.Result result = worker(context, executor, workId, config, 2).startWork()
                    .get(3, TimeUnit.MINUTES);

            assertTrue(result.toString(), result instanceof ListenableWorker.Result.Success);
            assertEquals(assemblyId,
                    result.getOutputData().getString(AndroidAssemblyUploadWorker.OUTPUT_ASSEMBLY_ID));
        } finally {
            executor.shutdownNow();
        }
    }

    private AndroidAssemblyWorkConfig configure(boolean waitForCompletion) throws Exception {
        String flag = System.getenv("ANDROID_SDK_E2E");
        String key = System.getenv("TRANSLOADIT_KEY");
        String secret = System.getenv("TRANSLOADIT_SECRET");
        Assume.assumeTrue("E2E tests disabled", "1".equals(flag) || "true".equalsIgnoreCase(flag));
        Assume.assumeTrue("Credentials missing", key != null && !key.isEmpty() && secret != null && !secret.isEmpty());

        File image = new File(folder.getRoot(), "chameleon.jpg");
        try (InputStream in = getClass().getResourceAsStream("/chameleon.jpg")) {
            Files.copy(in, image.toPath());
        }
        return AndroidAssemblyWorkConfig.newBuilder(key, secret)
                .paramsJson("{\"steps\":{\"resize\":{\"use\":\":original\",\"robot\":\"/image/resize\",\"width\":32,"
                        + "\"height\":32,\"result\":true}}}")
                .addFile(image, "image").completionTimeoutMillis(TimeUnit.MINUTES.toMillis(2))
                .waitForCompletion(waitForCompletion).build();
    }

    private static AndroidAssemblyUploadWorker worker(Context context, ExecutorService executor, UUID workId,
                                                      AndroidAssemblyWorkConfig config, int attempt) {
        return TestWorkerBuilder.from(context, AndroidAssemblyUploadWorker.class, executor).setId(workId)
                .setRunAttemptCount(attempt).setInputData(config.toInputData()).build();
    }
}
