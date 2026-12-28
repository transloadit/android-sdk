package com.transloadit.android.sdk;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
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

    private final byte[] content = "Hello Android".getBytes();
    private final List<String> uploads = new CopyOnWriteArrayList<>();
    private final Map<Integer, byte[]> received = new ConcurrentHashMap<>();
    private final List<String> clientHeaders = new CopyOnWriteArrayList<>();
    private final AtomicBoolean dropNextUpload = new AtomicBoolean();
    private final AtomicReference<Exception> error = new AtomicReference<>();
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
        assertTrue(!uploads.get(0).equals(uploads.get(1)));
    }

    @Test
    public void uploadContinuesAfterBrokenConnection() throws Exception {
        dropNextUpload.set(true);
        upload(1);

        assertTrue(clientHeaders.stream().anyMatch(header -> header.startsWith("HEAD ")));
        assertEquals(1, uploads.size());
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

        long end = System.currentTimeMillis() + 20000;
        while (received.size() < expectedFiles && error.get() == null && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertNull(error.get());
        assertEquals(expectedFiles, received.size());
        assertArrayEquals(content, received.get(expectedFiles - 1));
        for (String header : clientHeaders) {
            assertTrue(header, header.contains(" " + transloadit.loadVersionInfo()));
        }
    }

    private MockResponse respond(RecordedRequest request) {
        String path = request.getPath();
        if (path.startsWith("/assemblies")) {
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
            return response.setResponseCode(201).setHeader("Location", api.url("/files/" + (uploads.size() - 1)));
        }
        if (method.equals("HEAD")) {
            return response.setHeader("Upload-Offset", 0);
        }
        if (dropNextUpload.getAndSet(false)) {
            return response.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        byte[] body = request.getBody().readByteArray();
        assertTrue(Arrays.equals(content, body));
        received.put(Integer.parseInt(path.substring("/files/".length())), body);
        return response.setResponseCode(204).setHeader("Upload-Offset", body.length);
    }
}
