package com.transloadit.android.sdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.core.app.ApplicationProvider;
import androidx.work.ListenableWorker;
import androidx.work.testing.TestListenableWorkerBuilder;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/** Without resumable uploads, the API redirects to the redirect_url of a Template unless it is asked not to. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TemplateRedirectTest {
    @Test
    public void workerStartsAssemblyFromTemplateWithRedirectUrl() throws Exception {
        try (MockWebServer api = new MockWebServer(); MockWebServer page = new MockWebServer()) {
            page.enqueue(new MockResponse().setBody("<html>Thank you</html>"));
            page.start();
            api.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (!"false".equals(request.getRequestUrl().queryParameter("redirect"))) {
                        return new MockResponse().setResponseCode(302).setHeader("Location", page.url("/thanks"));
                    }
                    String path = request.getRequestUrl().encodedPath();
                    return new MockResponse().setBody("{\"ok\":\"ASSEMBLY_COMPLETED\",\"assembly_id\":\""
                            + path.substring("/assemblies/".length()) + "\",\"assembly_ssl_url\":\"" + api.url(path)
                            + "\"}");
                }
            });
            api.start();
            AndroidAssemblyWorkConfig config = AndroidAssemblyWorkConfig.newBuilder("key", "secret")
                    .hostUrl(api.url("/").toString().replaceAll("/$", ""))
                    .paramsJson("{\"template_id\":\"template\"}").resumable(false).build();

            ListenableWorker.Result result = TestListenableWorkerBuilder
                    .from(ApplicationProvider.getApplicationContext(), AndroidAssemblyUploadWorker.class)
                    .setInputData(config.toInputData()).build().startWork().get(10, TimeUnit.SECONDS);

            assertTrue(result.toString(), result instanceof ListenableWorker.Result.Success);
            assertEquals(1, api.getRequestCount());
            assertEquals(0, page.getRequestCount());
        }
    }
}
