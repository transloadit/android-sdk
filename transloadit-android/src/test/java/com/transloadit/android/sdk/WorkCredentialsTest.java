package com.transloadit.android.sdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;
import androidx.work.Data;
import androidx.work.ListenableWorker;
import androidx.work.testing.TestListenableWorkerBuilder;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/** Checks where the worker gets its credentials from, and that they are not part of the input stored by WorkManager. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class WorkCredentialsTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final List<String> tokens = new CopyOnWriteArrayList<>();
    private MockWebServer server;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if ("/sign".equals(request.getPath())) {
                    tokens.add(String.valueOf(request.getHeader("X-Token")));
                    return new MockResponse().setBody("{\"signature\":\"sha384:test\"}");
                }
                String url = server.url("/assemblies/0123456789abcdef0123456789abcdef").toString();
                return new MockResponse().setBody("{\"ok\":\"ASSEMBLY_COMPLETED\","
                        + "\"assembly_id\":\"0123456789abcdef0123456789abcdef\",\"assembly_ssl_url\":\"" + url + "\"}");
            }
        });
        server.start();
    }

    @After
    public void tearDown() throws Exception {
        AndroidAssemblyUploadWorker.setCredentials(null);
        server.shutdown();
    }

    @Test
    public void inputDataContainsNoAuthSecret() {
        assertStoresNothing(withSecret().toInputData(), "test-secret");
    }

    @Test
    public void inputDataContainsNoHeaders() {
        Data input = withHeaders().toInputData();
        assertStoresNothing(input, "first-token");
        assertStoresNothing(input, "X-Token");
    }

    @Test
    public void appsWithoutRegisteredCredentialsWorkUntilTheProcessEnds() throws Exception {
        assertTrue(run(withHeaders().toInputData()) instanceof ListenableWorker.Result.Success);
        assertEquals(Collections.singletonList("first-token"), tokens);
        assertTrue(run(withSecret().toInputData()) instanceof ListenableWorker.Result.Success);
    }

    @Test
    public void workerUsesRegisteredCredentialsAfterRestart() throws Exception {
        Data headersInput = withHeaders().toInputData();
        Data secretInput = withSecret().toInputData();
        AndroidAssemblyWorkConfig.forgetCredentialsForTesting();
        register("fresh-token", "test-secret");

        assertTrue(run(headersInput) instanceof ListenableWorker.Result.Success);
        assertEquals(Collections.singletonList("fresh-token"), tokens);
        assertTrue(run(secretInput) instanceof ListenableWorker.Result.Success);
    }

    @Test
    public void registeredCredentialsWinBeforeRestart() throws Exception {
        register("fresh-token", null);
        run(withHeaders().toInputData());
        assertEquals(Collections.singletonList("fresh-token"), tokens);
    }

    @Test
    public void workerFailsWithoutRequestIfCredentialsAreGone() throws Exception {
        Data headersInput = withHeaders().toInputData();
        Data secretInput = withSecret().toInputData();
        AndroidAssemblyWorkConfig.forgetCredentialsForTesting();

        for (Data input : new Data[] {headersInput, secretInput}) {
            ListenableWorker.Result result = run(input);
            assertTrue(result instanceof ListenableWorker.Result.Failure);
            assertTrue(result.getOutputData().getString("error").contains("setCredentials()"));
        }
        assertEquals(0, server.getRequestCount());
    }

    @Test
    public void workerStillRunsJobsOfEarlierVersions() throws Exception {
        JSONObject json = withHeaders().toJson();
        json.remove("credentials");
        json.getJSONObject("signatureProvider").put("headers", new JSONObject().put("X-Token", "stored-token"));
        AndroidAssemblyWorkConfig.forgetCredentialsForTesting();

        Data input = new Data.Builder().putString(AndroidAssemblyWorkConfig.CONFIG_JSON_KEY, json.toString()).build();
        assertTrue(run(input) instanceof ListenableWorker.Result.Success);
        assertEquals(Collections.singletonList("stored-token"), tokens);
    }

    @Test
    public void restoredConfigurationKnowsWhatIsMissing() {
        JSONObject json = withSecret().toJson();
        AndroidAssemblyWorkConfig.forgetCredentialsForTesting();
        AndroidAssemblyWorkConfig restored = AndroidAssemblyWorkConfig.fromJson(json);
        assertNull(restored.getAuthSecret());
        assertTrue(restored.needsAuthSecret());
        assertFalse(restored.needsSignatureProviderHeaders());
    }

    @Test
    public void errorOfAppIsNotStoredAndHeadersAreReadOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AndroidAssemblyUploadWorker.setCredentials(new AndroidAssemblyWorkCredentials() {
            @Override
            public Map<String, String> getSignatureProviderHeaders(String signatureProviderUrl) {
                if (calls.incrementAndGet() > 1) {
                    throw new IllegalStateException("private-token");
                }
                return Collections.singletonMap("X-Token", "fresh-token");
            }
        });
        assertTrue(run(withHeaders().toInputData()) instanceof ListenableWorker.Result.Success);
        assertEquals(1, calls.get());

        ListenableWorker.Result result = run(withHeaders().toInputData());
        assertTrue(result instanceof ListenableWorker.Result.Failure);
        assertFalse(result.toString(), result.toString().contains("private-token"));
    }

    @Test
    public void unreachableSignatureServerIsTriedAgain() throws Exception {
        MockWebServer signer = new MockWebServer();
        signer.start();
        String url = signer.url("/sign").toString();
        signer.shutdown();
        AndroidAssemblyWorkConfig config = configure(AndroidAssemblyWorkConfig.newBuilder("key")
                .signatureProvider(url));

        assertEquals(ListenableWorker.Result.retry(), run(config.toInputData()));
        assertEquals(0, server.getRequestCount());
    }

    @Test
    public void wrongAddressOfSignatureServerIsFailure() throws Exception {
        for (String url : new String[] {"no address", "htp://example.com/sign", "file:///sign", "http:///sign"}) {
            ListenableWorker.Result result = run(configure(AndroidAssemblyWorkConfig.newBuilder("key")
                    .signatureProvider(url)).toInputData());

            assertTrue(url + ": " + result, result instanceof ListenableWorker.Result.Failure);
            String error = result.getOutputData().getString("error");
            assertTrue(error, error.contains("address of your signature server"));
        }
        assertEquals(0, server.getRequestCount());
    }

    @Test
    public void redirectOfSignatureServerIsNotFollowed() throws Exception {
        for (int status : new int[] {301, 302, 303, 307, 308}) {
            try (MockWebServer signer = new MockWebServer()) {
                signer.start();
                for (String method : new String[] {"GET", "POST"}) {
                    signer.enqueue(new MockResponse().setResponseCode(status)
                            .setHeader("Location", server.url("/sign")).setBody("Moved to " + server.url("/sign")));
                    AndroidAssemblyWorkConfig config = configure(AndroidAssemblyWorkConfig.newBuilder("key")
                            .signatureProvider(signer.url("/start").toString()).signatureProviderMethod(method)
                            .addSignatureProviderHeader("X-Token", "first-token"));

                    ListenableWorker.Result result = run(config.toInputData());

                    assertEquals(Collections.emptyList(), tokens);
                    assertTrue(result instanceof ListenableWorker.Result.Failure);
                    String error = result.getOutputData().getString("error");
                    assertTrue(error, error.contains("redirect (HTTP status " + status + ")"));
                    assertFalse(error, error.contains("localhost") || error.contains("/sign"));
                }
            }
        }
        assertEquals(0, server.getRequestCount());
    }

    private void register(String token, String secret) {
        AndroidAssemblyUploadWorker.setCredentials(new AndroidAssemblyWorkCredentials() {
            @Override
            public Map<String, String> getSignatureProviderHeaders(String signatureProviderUrl) {
                return Collections.singletonMap("X-Token", token);
            }

            @Override
            public String getAuthSecret(String authKey) {
                return secret;
            }
        });
    }

    private AndroidAssemblyWorkConfig withSecret() {
        return configure(AndroidAssemblyWorkConfig.newBuilder("key", "test-secret"));
    }

    private AndroidAssemblyWorkConfig withHeaders() {
        return configure(AndroidAssemblyWorkConfig.newBuilder("key").signatureProvider(server.url("/sign").toString())
                .addSignatureProviderHeader("X-Token", "first-token"));
    }

    private AndroidAssemblyWorkConfig configure(AndroidAssemblyWorkConfig.Builder builder) {
        return builder.hostUrl(server.url("/").toString().replaceAll("/$", ""))
                .paramsJson("{\"template_id\":\"template\"}").build();
    }

    private ListenableWorker.Result run(Data input) throws Exception {
        return TestListenableWorkerBuilder.from(context, AndroidAssemblyUploadWorker.class).setInputData(input).build()
                .startWork().get(10, TimeUnit.SECONDS);
    }

    private static void assertStoresNothing(Data input, String value) {
        // WorkManager writes exactly these bytes to its database.
        assertFalse(new String(input.toByteArray(), StandardCharsets.ISO_8859_1).contains(value));
    }
}
