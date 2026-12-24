package com.transloadit.android.sdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class AssemblyUrlTest {
    private static final String PATH = "/assemblies/0123456789abcdef0123456789abcdef";

    private final MockWebServer api = new MockWebServer();
    private final MockWebServer other = new MockWebServer();
    private String host;

    @Before
    public void startServers() throws Exception {
        api.start();
        other.start();
        host = origin(api);
    }

    @After
    public void stopServers() throws Exception {
        api.close();
        other.close();
    }

    @Test
    public void requestsAssembliesAtTheConfiguredHost() throws Exception {
        assertRequest(host, host + PATH, PATH);
        assertRequest(host, PATH, PATH);
        assertRequest(host + "/", PATH, PATH);
        assertRequest(host + "/base", host + "/base" + PATH, "/base" + PATH);
        assertRequest(host + "/base", host + PATH, PATH);
        assertRequest(host + "/base", PATH, "/base" + PATH);
    }

    @Test
    public void usesHttpsForTheTransloaditApi() throws Exception {
        AndroidTransloadit transloadit = client(host);
        for (String origin : new String[]{"api2.transloadit.com", "api2-ap-southeast-1.transloadit.com"}) {
            assertEquals("https://" + origin + PATH, transloadit.resolveAssemblyUrl("https://" + origin + PATH));
            assertEquals("https://" + origin + PATH, transloadit.resolveAssemblyUrl("http://" + origin + PATH));
        }
        assertEquals("https://api2-freja.transloadit.com" + PATH,
                transloadit.resolveAssemblyUrl("https://api2.freja.transloadit.com" + PATH));
    }

    @Test
    public void refusesOtherUrlsBeforeSendingARequest() {
        String otherHost = origin(other);
        String authority = otherHost.substring("http://".length());
        String[] urls = {
                null, "", "/", PATH.substring(1), "/assemblies/", "/assemblies/..", PATH + "/../../templates",
                PATH + "?a=b", PATH + "#a", "/templates/0123456789abcdef0123456789abcdef",
                otherHost + PATH, "//" + authority + PATH, "@" + authority + PATH, host + "@" + authority + PATH,
                host + "/other" + PATH, host + "/.." + PATH, host + PATH + "?a=b", host + PATH + "\n",
                "https://api2.transloadit.com.example.com" + PATH, "https://api2.transloadit.com:8080" + PATH,
                "https://user@api2.transloadit.com" + PATH, "https://example.com/api2.transloadit.com" + PATH,
        };
        AndroidTransloadit transloadit = client(host);
        for (String url : urls) {
            assertThrows("GET " + url, LocalOperationException.class, () -> transloadit.getAssemblyByUrl(url));
        }
        assertEquals(0, api.getRequestCount());
        assertEquals(0, other.getRequestCount());
    }

    @Test
    public void followsRedirectsOnTheSameHostOnly() throws Exception {
        AndroidTransloadit transloadit = client(host);
        api.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/moved"));
        api.enqueue(completed());
        assertTrue(transloadit.getAssemblyByUrl(host + PATH).isCompleted());
        assertEquals(2, api.getRequestCount());

        api.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", origin(other) + PATH));
        assertThrows(RequestException.class, () -> transloadit.getAssemblyByUrl(host + PATH));
        assertEquals(3, api.getRequestCount());
        assertEquals(0, other.getRequestCount());
    }

    private void assertRequest(String hostUrl, String url, String path) throws Exception {
        api.enqueue(completed());
        assertTrue(client(hostUrl).getAssemblyByUrl(url).isCompleted());
        RecordedRequest request = api.takeRequest(1, TimeUnit.SECONDS);
        assertEquals("GET " + path + " HTTP/1.1", request.getRequestLine());
        assertNull(request.getHeader("Authorization"));
        assertEquals(0, request.getBodySize());
    }

    private static AndroidTransloadit client(String hostUrl) {
        return new AndroidTransloadit("key", "secret", hostUrl);
    }

    private static MockResponse completed() {
        return new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("{\"ok\":\"ASSEMBLY_COMPLETED\"}");
    }

    private static String origin(MockWebServer server) {
        return "http://" + server.getHostName() + ":" + server.getPort();
    }
}
