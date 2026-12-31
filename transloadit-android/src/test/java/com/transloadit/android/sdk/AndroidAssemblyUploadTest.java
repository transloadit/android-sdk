package com.transloadit.android.sdk;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.core.app.ApplicationProvider;

import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.response.AssemblyResponse;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

/** Uploads files to a local server, with the store for upload addresses that apps use by default. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class AndroidAssemblyUploadTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static final int STORED_BEFORE_DROP = 5;

    private final byte[] content = "Hello Android".getBytes();
    private final List<String> uploads = new CopyOnWriteArrayList<>();
    private final Map<Integer, ByteArrayOutputStream> received = new ConcurrentHashMap<>();
    private final List<String> uploadOffsets = new CopyOnWriteArrayList<>();
    private final List<String> clientHeaders = new CopyOnWriteArrayList<>();
    private final AtomicBoolean dropNextUpload = new AtomicBoolean();
    private final AtomicReference<Exception> error = new AtomicReference<>();
    private final AtomicReference<Runnable> whileCreating = new AtomicReference<>(() -> { });
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private MockWebServer api;
    private File file;

    @Before
    public void setUp() throws Exception {
        file = folder.newFile("upload.txt");
        Files.write(file.toPath(), content);
        api = new MockWebServer();
        api.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return respond(request);
            }
        });
        api.start();
    }

    @After
    public void tearDown() throws Exception {
        api.shutdown();
    }

    @Test
    public void eachAssemblyGetsItsFile() throws Exception {
        upload(1);
        upload(2);

        assertEquals(2, uploads.size());
        assertNotEquals(uploads.get(0), uploads.get(1));
    }

    @Test
    public void uploadContinuesAfterBrokenConnection() throws Exception {
        dropNextUpload.set(true);
        upload(1);

        assertEquals(1, uploads.size());
        assertEquals(Arrays.asList("0", Integer.toString(STORED_BEFORE_DROP)), uploadOffsets);
    }

    @Test
    public void abortBeforeThreadStartsCreatesNoAssembly() throws Exception {
        abortBeforeThreadStarts(newAssembly());
        assertEquals(0, api.getRequestCount());
    }

    @Test
    public void abortBeforeThreadStartsIsReportedOnceAfterEarlierUpload() throws Exception {
        AndroidAssembly assembly = newAssembly();
        assembly.saveAsync().get(10, TimeUnit.SECONDS);
        awaitUpload();

        abortBeforeThreadStarts(assembly);
        assertEquals(1, uploads.size());
    }

    private void abortBeforeThreadStarts(AndroidAssembly assembly) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> start.await(10, TimeUnit.SECONDS));
            Field field = AndroidAssembly.class.getDeclaredField("executor");
            field.setAccessible(true);
            field.set(assembly, executor);

            Future<AssemblyResponse> future = assembly.saveAsync();
            assembly.abortUploads();
            start.countDown();

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> future.get(10, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof LocalOperationException);
            assertEquals(Arrays.asList("upload: Uploads aborted"), errors);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void abortOfCancelledSaveDoesNotAffectNextSave() throws Exception {
        AndroidAssembly assembly = newAssembly();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> start.await(10, TimeUnit.SECONDS));
            Field field = AndroidAssembly.class.getDeclaredField("executor");
            field.setAccessible(true);
            field.set(assembly, executor);
            Future<AssemblyResponse> future = assembly.saveAsync();
            assembly.abortUploads();
            assertTrue(future.cancel(false));
        } finally {
            executor.shutdownNow();
        }

        assembly.save(true);
        awaitUpload();
        assertTrue(errors.toString(), errors.isEmpty());
    }

    @Test
    public void abortWhileAssemblyIsCreatedStartsNoUpload() throws Exception {
        AndroidAssembly assembly = newAssembly();
        whileCreating.set(assembly::abortUploads);
        assembly.saveAsync().get(10, TimeUnit.SECONDS);

        assertEquals(Arrays.asList("status: Uploads aborted"), errors);
        assertTrue(uploads.isEmpty());
        assertFalse(sawUpdates());

        whileCreating.set(() -> { });
        assembly.saveAsync().get(10, TimeUnit.SECONDS);
        awaitUpload();
        assertEquals(1, errors.size());
    }

    private AndroidAssembly newAssembly() {
        AndroidTransloadit transloadit = new AndroidTransloadit("key", "secret",
                api.url("/").toString().replaceAll("/$", ""));
        AndroidAssembly assembly = transloadit.newAssembly(new AndroidAssemblyListener() {
            @Override
            public void onUploadFailed(Exception exception) {
                errors.add("upload: " + exception.getMessage());
            }

            @Override
            public void onAssemblyStatusUpdateFailed(Exception exception) {
                errors.add("status: " + exception.getMessage());
            }
        }, ApplicationProvider.getApplicationContext());
        assembly.useDirectCallbacks();
        assembly.addFile(file, "field");
        return assembly;
    }

    private void awaitUpload() throws Exception {
        long end = System.currentTimeMillis() + 20000;
        while (!isComplete(0) && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertArrayEquals(content, received.get(0).toByteArray());
    }

    private void upload(int expectedFiles) throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        AndroidTransloadit transloadit = new AndroidTransloadit("key", "secret",
                api.url("/").toString().replaceAll("/$", ""));
        AndroidAssembly assembly = transloadit.newAssembly(new AndroidAssemblyListener() {
            @Override
            public void onUploadFailed(Exception exception) {
                error.set(exception);
            }

            @Override
            public void onAssemblyStatusUpdateFailed(Exception exception) {
                error.set(exception);
            }
        }, context);
        assembly.useDirectCallbacks();
        assembly.addFile(file, "field");
        assembly.saveAsync().get(10, TimeUnit.SECONDS);

        // The store forgets the address once the client has finished the upload.
        SharedPreferences addresses = context.getSharedPreferences(AndroidAssembly.DEFAULT_PREFERENCE_NAME,
                Context.MODE_PRIVATE);
        long end = System.currentTimeMillis() + 20000;
        while ((!isComplete(expectedFiles - 1) || !addresses.getAll().isEmpty() || !sawUpdates()) && error.get() == null
                && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertNull(error.get());
        assertEquals(expectedFiles, received.size());
        assertArrayEquals(content, received.get(expectedFiles - 1).toByteArray());
        assertTrue("The upload has not finished", addresses.getAll().isEmpty());
        assertTrue("No request for live updates", sawUpdates());
        for (String header : clientHeaders) {
            assertTrue(header, header.contains(" " + transloadit.loadVersionInfo()));
        }
    }

    private boolean isComplete(int index) {
        ByteArrayOutputStream data = received.get(index);
        return data != null && data.size() >= content.length;
    }

    private boolean sawUpdates() {
        return clientHeaders.stream().anyMatch(header -> header.startsWith("updates "));
    }

    private MockResponse respond(RecordedRequest request) {
        String path = request.getRequestUrl().encodedPath();
        if (path.startsWith("/assemblies")) {
            whileCreating.get().run();
            String url = api.url(path).toString();
            return new MockResponse().setBody("{\"ok\":\"ASSEMBLY_UPLOADING\",\"assembly_url\":\"" + url
                    + "\",\"assembly_ssl_url\":\"" + url + "\",\"tus_url\":\"" + api.url("/files")
                    + "\",\"update_stream_url\":\"" + api.url("/updates") + "\"}");
        }
        if (path.equals("/updates")) {
            clientHeaders.add("updates " + request.getHeader("Transloadit-Client"));
            return new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: assembly_finished\n\n");
        }
        String override = request.getHeader("X-HTTP-Method-Override");
        String method = override == null ? request.getMethod() : override;
        clientHeaders.add(method + " " + request.getHeader("Transloadit-Client"));
        MockResponse response = new MockResponse().setHeader("Tus-Resumable", "1.0.0");
        if (method.equals("POST")) {
            uploads.add(request.getHeader("Upload-Metadata"));
            received.put(uploads.size() - 1, new ByteArrayOutputStream());
            return response.setResponseCode(201).setHeader("Location", api.url("/files/" + (uploads.size() - 1)));
        }
        ByteArrayOutputStream data = received.get(Integer.parseInt(path.substring("/files/".length())));
        if (method.equals("HEAD")) {
            return response.setHeader("Upload-Offset", data.size());
        }
        uploadOffsets.add(request.getHeader("Upload-Offset"));
        byte[] body = request.getBody().readByteArray();
        if (dropNextUpload.getAndSet(false)) {
            data.write(body, 0, STORED_BEFORE_DROP);
            return response.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        data.write(body, 0, body.length);
        return response.setResponseCode(204).setHeader("Upload-Offset", data.size());
    }
}
