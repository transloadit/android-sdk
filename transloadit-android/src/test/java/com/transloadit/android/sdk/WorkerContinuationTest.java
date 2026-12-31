package com.transloadit.android.sdk;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.core.app.ApplicationProvider;
import androidx.work.ListenableWorker;
import androidx.work.WorkerParameters;
import androidx.work.testing.TestWorkerBuilder;

import com.transloadit.sdk.response.AssemblyResponse;

import org.json.JSONException;
import org.json.JSONObject;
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
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.tus.java.client.ProtocolException;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

/** Runs the worker several times for one job, against a local server that behaves like the API. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@SuppressLint("RestrictedApi")
public class WorkerContinuationTest {
    private static final int STORED_BEFORE_DROP = 5;
    private static final String HTML = "<html>Bad gateway</html>";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final byte[] content = "Hello Android".getBytes();
    private UUID workId = UUID.randomUUID();
    /** IDs of all requests to create an Assembly. */
    private final List<String> creations = new CopyOnWriteArrayList<>();
    /** States of the Assemblies which the API has accepted. */
    private final Map<String, String> assemblies = new ConcurrentHashMap<>();
    private final List<String> uploadOffsets = new CopyOnWriteArrayList<>();
    private final List<ByteArrayOutputStream> uploads = new CopyOnWriteArrayList<>();
    /** ID of the Assembly of each upload. */
    private final List<String> owners = new CopyOnWriteArrayList<>();
    private final CountDownLatch creationStarted = new CountDownLatch(1);
    private final CountDownLatch creationMayEnd = new CountDownLatch(1);
    private volatile boolean holdCreation;
    private volatile boolean dropCreation;
    private volatile boolean loseCreationAnswer;
    private volatile boolean dropUploads;
    private volatile boolean arrivesLate;
    private volatile int uploadStatus;
    private volatile String stateOnRefusal;
    private volatile boolean failEvents;
    private volatile int firstDropped;
    private File secondFile;
    private volatile boolean breakStatusAfterCreation;
    private volatile String wrongStatusId;
    private volatile long uploadDelayMillis;
    private volatile String stateAfterUpload = "ASSEMBLY_COMPLETED";
    private volatile boolean waitForCompletion = true;
    private volatile String creationAnswer;
    private volatile int creationStatus = 200;
    /** Of 100 expected bytes. */
    private volatile int bytesReceived;
    private volatile int brokenStatusAnswers;
    private volatile int workingStatusAnswers = Integer.MAX_VALUE;
    private final AtomicInteger statusRequests = new AtomicInteger();
    private String template = "template";
    private boolean resumable = true;
    private long uploadTimeoutMillis = 20_000;
    private volatile boolean hasEnded;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private Class<? extends AndroidAssemblyUploadWorker> workerClass = AndroidAssemblyUploadWorker.class;
    private MockWebServer api;
    private File file;

    @Before
    public void setUp() throws Exception {
        file = folder.newFile("upload.txt");
        Files.write(file.toPath(), content);
        api = new MockWebServer();
        api.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse peek() {
                // Otherwise each upload waits 5 seconds for the answer to "Expect: 100-continue".
                return new MockResponse().setSocketPolicy(SocketPolicy.EXPECT_CONTINUE);
            }

            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                try {
                    return respond(request);
                } catch (JSONException e) {
                    throw new AssertionError(e);
                }
            }
        });
        api.start();
    }

    @After
    public void tearDown() throws Exception {
        hasEnded = true;
        creationMayEnd.countDown();
        executor.shutdownNow();
        api.shutdown();
    }

    @Test
    public void nextRunContinuesUploadOfItsAssembly() throws Exception {
        interruptFirstRun();

        ListenableWorker.Result result = run(1, 20_000);

        assertSuccess(result);
        assertEquals(1, creations.size());
        assertEquals(creations.get(0), result.getOutputData().getString(AndroidAssemblyUploadWorker.OUTPUT_ASSEMBLY_ID));
        assertEquals(1, uploads.size());
        assertArrayEquals(content, uploads.get(0).toByteArray());
        assertEquals(Arrays.asList("0", Integer.toString(STORED_BEFORE_DROP)), uploadOffsets);
    }

    @Test
    public void nextRunReportsAssemblyThatFinishedMeanwhile() throws Exception {
        interruptFirstRun();
        assemblies.put(creations.get(0), "ASSEMBLY_COMPLETED");
        assertTrue(file.delete());

        assertSuccess(run(1, 20_000));
        assertEquals(1, creations.size());
    }

    @Test
    public void nextRunContinuesIfAnswerOfCreationWasLost() throws Exception {
        loseCreationAnswer = true;
        assertRetry(run(0, 5_000));
        loseCreationAnswer = false;

        assertSuccess(run(1, 20_000));
        assertEquals(1, creations.size());
        assertEquals(1, uploads.size());
    }

    @Test
    public void nextRunUsesSameIdIfAssemblyWasNotCreated() throws Exception {
        dropCreation = true;
        assertRetry(run(0, 5_000));
        dropCreation = false;

        assertSuccess(run(1, 20_000));
        assertEquals(2, creations.size());
        assertEquals(creations.get(0), creations.get(1));
        assertEquals(1, assemblies.size());
    }

    @Test
    public void nextRunNeedsNoCredentialsToContinue() throws Exception {
        interruptFirstRun();
        AndroidAssemblyUploadWorker worker = worker(1, 20_000);
        AndroidAssemblyWorkConfig.forgetCredentialsForTesting();

        assertSuccess(worker.startWork().get(30, TimeUnit.SECONDS));
        assertEquals(1, creations.size());
        assertEquals(1, uploads.size());
    }

    @Test
    public void nextRunContinuesIfFirstRequestArrivesLate() throws Exception {
        dropCreation = true;
        assertRetry(run(0, 5_000));
        dropCreation = false;
        arrivesLate = true;

        assertRetry(run(1, 20_000));
        assertSuccess(run(2, 20_000));
        assertEquals(1, assemblies.size());
        assertEquals(1, uploads.size());
    }

    @Test
    public void jobWithoutCompletionWaitsForItsFiles() throws Exception {
        waitForCompletion = false;
        stateAfterUpload = "ASSEMBLY_EXECUTING";
        uploadDelayMillis = 500;

        assertSuccess(run(0, 20_000));

        assertEquals(1, uploads.size());
        assertArrayEquals(content, uploads.get(0).toByteArray());
    }

    @Test
    public void jobWithoutCompletionContinuesInterruptedUpload() throws Exception {
        waitForCompletion = false;
        stateAfterUpload = "ASSEMBLY_EXECUTING";
        interruptFirstRun();

        assertSuccess(run(1, 20_000));

        assertEquals(1, creations.size());
        assertArrayEquals(content, uploads.get(0).toByteArray());
    }

    @Test
    public void nextRunSendsOnlyTheIncompleteFile() throws Exception {
        for (boolean waits : new boolean[] {true, false}) {
            waitForCompletion = waits;
            stateAfterUpload = waits ? "ASSEMBLY_COMPLETED" : "ASSEMBLY_EXECUTING";
            workId = UUID.randomUUID();
            creations.clear();
            uploads.clear();
            owners.clear();
            uploadOffsets.clear();
            secondFile = folder.newFile();
            Files.write(secondFile.toPath(), content);
            firstDropped = 1;
            interruptFirstRun();

            assertSuccess(run(1, 20_000));

            assertEquals(1, creations.size());
            assertEquals(2, uploads.size());
            assertArrayEquals(content, uploads.get(0).toByteArray());
            assertArrayEquals(content, uploads.get(1).toByteArray());
            // Both files once from the start, and the rest of the second one.
            assertEquals(Arrays.asList("0", "0", Integer.toString(STORED_BEFORE_DROP)), uploadOffsets);
        }
    }

    @Test
    public void brokenEventsDoNotInterruptUploads() throws Exception {
        waitForCompletion = false;
        stateAfterUpload = "ASSEMBLY_EXECUTING";
        failEvents = true;
        uploadDelayMillis = 1_500;
        assertSuccess(run(0, 20_000));
        assertArrayEquals(content, uploads.get(0).toByteArray());
    }

    @Test
    public void refusedUploadOfAbortedAssemblyIsFailure() throws Exception {
        interruptFirstRun();
        uploadStatus = 403;
        stateOnRefusal = "REQUEST_ABORTED";
        assertTrue(run(1, 20_000) instanceof ListenableWorker.Result.Failure);
        assertEquals(1, creations.size());
    }

    @Test
    public void jobGivesUpAfterSeveralAssembliesWithoutFiles() throws Exception {
        uploadStatus = 409;
        stateOnRefusal = "REQUEST_ABORTED";
        int attempt = 0;
        ListenableWorker.Result result = run(attempt, 20_000);
        while (attempt < 8 && result.equals(ListenableWorker.Result.retry())) {
            attempt++;
            result = run(attempt, 20_000);
        }
        assertTrue(result.toString(), result instanceof ListenableWorker.Result.Failure);
        assertEquals(6, creations.size());
    }

    @Test
    public void nextRunAfterLongTimeContinuesItsAssembly() throws Exception {
        interruptFirstRun();
        makeEntryOlder(TimeUnit.DAYS.toMillis(40));

        assertSuccess(run(1, 20_000));
        assertEquals(1, creations.size());
    }

    @Test
    public void completionOfAnotherAssemblyIsIgnored() throws Exception {
        String other = "0123456789abcdef0123456789abcdef";
        assemblies.put(other, "ASSEMBLY_COMPLETED");
        wrongStatusId = other;
        uploadTimeoutMillis = 3_000;
        assertRetry(run(0, 20_000));
        wrongStatusId = null;
        assertSuccess(run(1, 20_000));
    }

    @Test
    public void refusedUploadIsFailure() throws Exception {
        uploadStatus = 403;
        assertTrue(run(0, 20_000) instanceof ListenableWorker.Result.Failure);
        assertEquals(1, creations.size());
    }

    @Test
    public void nextRunIsTriedAgainIfIdIsRefusedAndStatusIsUnknown() throws Exception {
        dropCreation = true;
        assertRetry(run(0, 5_000));
        dropCreation = false;
        arrivesLate = true;
        breakStatusAfterCreation = true;

        assertRetry(run(1, 20_000));
        // The status is broken here.
        assertRetry(run(2, 20_000));
        assertSuccess(run(3, 20_000));
        assertEquals(1, assemblies.size());
    }

    @Test
    public void statusOfAnotherAssemblyIsIgnored() throws Exception {
        interruptFirstRun();
        String other = "0123456789abcdef0123456789abcdef";
        assemblies.put(other, "ASSEMBLY_COMPLETED");
        wrongStatusId = other;
        assertRetry(run(1, 5_000));
        wrongStatusId = null;
        assertSuccess(run(2, 20_000));
        assertEquals(1, creations.size());
    }

    @Test
    public void refusedUploadIsNoFailureIfAssemblyHasFinished() throws Exception {
        interruptFirstRun();
        uploadStatus = 403;
        stateOnRefusal = "ASSEMBLY_COMPLETED";
        assertSuccess(run(1, 20_000));
    }

    @Test
    public void expiredUploadIsTriedAgain() throws Exception {
        interruptFirstRun();
        uploadStatus = 410;
        assertRetry(run(1, 20_000));
    }

    @Test
    public void conflictingUploadIsTriedAgain() throws Exception {
        uploadStatus = 409;
        assertRetry(run(0, 20_000));
        uploadStatus = 0;
        assertSuccess(run(1, 20_000));
        assertEquals(1, creations.size());
    }

    @Test
    public void stoppedWorkerSendsNothing() throws Exception {
        AndroidAssemblyUploadWorker worker = worker(0, 5_000);
        worker.stop(1);
        assertRetry(worker.startWork().get(10, TimeUnit.SECONDS));
        assertEquals(0, api.getRequestCount());
    }

    @Test
    public void interruptedPeriodDoesNotReportResultOfEarlierPeriod() throws Exception {
        assertSuccess(run(0, 20_000));
        AndroidAssemblyUploadWorker worker = worker(0, 5_000);
        worker.stop(1);
        assertRetry(worker.startWork().get(10, TimeUnit.SECONDS));

        assertSuccess(run(1, 20_000));
        assertEquals(2, assemblies.size());
    }

    @Test
    public void unrelatedJsonIsFailure() throws Exception {
        creationAnswer = "{\"ok\":\"HELLO\"}";
        assertTrue(run(0, 5_000) instanceof ListenableWorker.Result.Failure);
    }

    @Test
    public void continuedUploadIgnoresCompletionTimeout() throws Exception {
        interruptFirstRun();
        uploadDelayMillis = 1_500;
        assertSuccess(run(1, 500));
    }

    @Test
    public void unknownStatusIsFailureAfterManyRunsAndOneDay() throws Exception {
        interruptFirstRun();
        assemblies.clear();
        assertRetry(run(9, 5_000));
        makeEntryOlder(TimeUnit.HOURS.toMillis(25));
        assertTrue(run(10, 5_000) instanceof ListenableWorker.Result.Failure);
        assertEquals(1, creations.size());
    }

    @Test
    public void nextRunCreatesNothingWhileStatusIsUnknown() throws Exception {
        interruptFirstRun();
        brokenStatusAnswers = 1;

        assertRetry(run(1, 20_000));
        assertSuccess(run(2, 20_000));
        assertEquals(1, creations.size());
    }

    @Test
    public void nextRunStartsAgainIfAssemblyEndedWithoutItsFiles() throws Exception {
        interruptFirstRun();
        assemblies.put(creations.get(0), "REQUEST_ABORTED");

        assertSuccess(run(1, 20_000));
        assertEquals(2, creations.size());
        assertNotEquals(creations.get(0), creations.get(1));
        assertEquals(creations, owners);
    }

    @Test
    public void nextRunReportsFailedAssembly() throws Exception {
        interruptFirstRun();
        assemblies.put(creations.get(0), "ASSEMBLY_CANCELED");

        ListenableWorker.Result result = run(1, 20_000);
        assertTrue(result instanceof ListenableWorker.Result.Failure);
        assertEquals("ASSEMBLY_CANCELED", result.getOutputData().getString("error"));
        assertEquals(1, creations.size());
    }

    @Test
    public void creationAnswerWithoutJsonIsFailure() throws Exception {
        creationAnswer = HTML;
        ListenableWorker.Result result = run(0, 5_000);

        assertTrue(result.toString(), result instanceof ListenableWorker.Result.Failure);
        String error = result.getOutputData().getString("error");
        assertTrue(error, error.contains("API answered"));
        assertEquals(1, creations.size());
    }

    @Test
    public void finishedAssemblyIsNoFailureIfItsStatusCouldNotBeRead() throws Exception {
        brokenStatusAnswers = 1;
        assertSuccess(run(0, 20_000));
        assertEquals(1, creations.size());
    }

    @Test
    public void newPeriodCreatesNewAssembly() throws Exception {
        assertSuccess(run(0, 20_000));
        assertSuccess(run(0, 20_000));
        assertEquals(2, assemblies.size());
    }

    @Test
    public void stoppedRunAndNextRunCreateOneAssembly() throws Exception {
        holdCreation = true;
        AndroidAssemblyUploadWorker stopped = worker(0, 20_000);
        Future<ListenableWorker.Result> first = stopped.startWork();
        assertTrue(creationStarted.await(10, TimeUnit.SECONDS));
        stopped.stop(1);

        // The request of the stopped run is still on its way.
        assertRetry(run(1, 5_000));
        creationMayEnd.countDown();
        assertRetry(first.get(10, TimeUnit.SECONDS));

        ListenableWorker.Result result = run(2, 20_000);
        for (int attempt = 3; result.equals(ListenableWorker.Result.retry()) && attempt < 10; attempt++) {
            Thread.sleep(200);
            result = run(attempt, 20_000);
        }
        assertSuccess(result);
        assertEquals(1, creations.size());
        assertEquals(1, uploads.size());
    }

    @Test
    public void updatedJobDoesNotContinueTheOldAssembly() throws Exception {
        interruptFirstRun();
        template = "another-template";

        ListenableWorker.Result result = run(1, 20_000);

        assertSuccess(result);
        assertEquals(2, creations.size());
        assertEquals(creations.get(1), result.getOutputData().getString(AndroidAssemblyUploadWorker.OUTPUT_ASSEMBLY_ID));
    }

    @Test
    public void updatedCredentialsAndTimeoutsDoNotStartAgain() throws Exception {
        interruptFirstRun();
        // The same values get another ID in the input after that.
        AndroidAssemblyWorkConfig.forgetCredentialsForTesting();
        uploadTimeoutMillis++;

        assertSuccess(run(1, 20_000));
        assertEquals(1, creations.size());
    }

    @Test
    public void brokenEventsDoNotAbortUploads() throws Exception {
        failEvents = true;
        uploadDelayMillis = 1_500;

        assertSuccess(run(0, 20_000));
        assertEquals(Arrays.asList("0"), uploadOffsets);
    }

    @Test
    public void refusedUploadIsFailureAfterBrokenEvents() throws Exception {
        waitForCompletion = false;
        failEvents = true;
        uploadStatus = 403;
        uploadDelayMillis = 500;

        assertTrue(run(0, 20_000) instanceof ListenableWorker.Result.Failure);
    }

    @Test
    public void abortedAssemblyWithAllFilesIsNotReplaced() throws Exception {
        stateAfterUpload = "REQUEST_ABORTED";

        ListenableWorker.Result result = run(0, 20_000);

        assertTrue(result.toString(), result instanceof ListenableWorker.Result.Failure);
        assertEquals("REQUEST_ABORTED", result.getOutputData().getString("error"));
        assertEquals(1, creations.size());
    }

    @Test
    public void firstUploadIgnoresCompletionTimeout() throws Exception {
        uploadDelayMillis = 1_500;
        assertSuccess(run(0, 500));
    }

    @Test
    public void creationTimeoutIsFailureAfterManyRunsAndOneDay() throws Exception {
        dropCreation = true;
        assertRetry(run(0, 5_000));
        makeEntryOlder(TimeUnit.HOURS.toMillis(25));
        holdCreation = true;
        uploadTimeoutMillis = 300;

        ListenableWorker.Result result = run(10, 5_000);
        assertTrue(result.toString(), result instanceof ListenableWorker.Result.Failure);
    }

    @Test
    public void firstErrorAfterLongPauseIsTriedAgain() throws Exception {
        interruptFirstRun();
        // This run fails as well, but the API has confirmed the Assembly before.
        uploadStatus = 409;
        assertRetry(run(9, 5_000));
        makeEntryOlder(TimeUnit.DAYS.toMillis(3));
        assemblies.clear();

        assertRetry(run(10, 5_000));
    }

    @Test
    public void temporaryRefusalOfCreationIsTriedAgainWithSameId() throws Exception {
        String rateLimit = "{\"error\":\"RATE_LIMIT_REACHED\",\"info\":{\"retryIn\":0}}";
        assertTriedAgainWithSameId(true, 429, rateLimit);
        for (boolean isResumable : new boolean[] {true, false}) {
            assertTriedAgainWithSameId(isResumable, 503, HTML);
            assertTriedAgainWithSameId(isResumable, 500, "{\"error\":\"SERVER_500\"}");
        }
        assertTriedAgainWithSameId(false, 502, "{\"error\":\"ANOTHER_ERROR\"}");
    }

    private void assertTriedAgainWithSameId(boolean isResumable, int status, String answer) throws Exception {
        workId = UUID.randomUUID();
        creations.clear();
        resumable = isResumable;
        creationStatus = status;
        creationAnswer = answer;
        String message = status + " " + answer + ", resumable: " + isResumable;

        assertEquals(message, ListenableWorker.Result.retry(), run(0, 5_000));
        assertEquals(message, ListenableWorker.Result.retry(), run(1, 5_000));
        assertTrue(message, creations.size() > 1);
        assertEquals(message, 1, new HashSet<>(creations).size());
    }

    @Test
    public void abortedAssemblyIsOnlyReplacedWithoutAllBytes() throws Exception {
        resumable = false;
        loseCreationAnswer = true;
        for (int received : new int[] {99, 100}) {
            workId = UUID.randomUUID();
            creations.clear();
            bytesReceived = received;
            assertRetry(run(0, 5_000));
            assemblies.put(creations.get(0), "REQUEST_ABORTED");

            ListenableWorker.Result result = run(1, 5_000);

            assertEquals(received == 100, result instanceof ListenableWorker.Result.Failure);
            assertEquals(received == 100 ? 1 : 2, creations.size());
        }
    }

    @Test
    public void uploadErrorWhileContinuingIsTriedAgain() throws Exception {
        interruptFirstRun();
        workerClass = FailingUploadWorker.class;
        assertRetry(run(1, 5_000));
    }

    @Test
    public void creationAnswerWithoutTextAsErrorIsFailure() throws Exception {
        resumable = false;
        creationAnswer = "{\"ok\":\"HELLO\",\"error\":false}";

        ListenableWorker.Result result = run(0, 5_000);

        assertTrue(result.toString(), result instanceof ListenableWorker.Result.Failure);
        String error = result.getOutputData().getString("error");
        assertTrue(error, error.contains("without the status"));
    }

    @Test
    public void refusedIdWithoutResumableUploadsIsTriedAgain() throws Exception {
        resumable = false;
        dropCreation = true;
        assertRetry(run(0, 5_000));
        dropCreation = false;
        arrivesLate = true;

        assertRetry(run(1, 5_000));
        assemblies.put(creations.get(0), "ASSEMBLY_COMPLETED");
        assertSuccess(run(2, 5_000));
    }

    @Test
    public void failedStatusRequestsBecomeLessFrequent() throws Exception {
        // Such a run has no connection for events, which would also ask for the status.
        loseCreationAnswer = true;
        assertRetry(run(0, 5_000));
        assemblies.put(creations.get(0), "ASSEMBLY_EXECUTING");
        statusRequests.set(0);
        workingStatusAnswers = 1;

        assertRetry(run(1, 7_000));
        int requests = statusRequests.get();
        assertTrue("Requests: " + requests, requests >= 3 && requests <= 4);
    }

    private void makeEntryOlder(long millis) throws JSONException {
        SharedPreferences preferences = ApplicationProvider.getApplicationContext()
                .getSharedPreferences(WorkAssemblyStore.PREFERENCE_NAME, Context.MODE_PRIVATE);
        JSONObject entry = new JSONObject(preferences.getString(workId.toString(), null));
        for (String time : new String[] {"time", "failedSince"}) {
            if (entry.optLong(time) > 0) {
                entry.put(time, entry.getLong(time) - millis);
            }
        }
        preferences.edit().putString(workId.toString(), entry.toString()).commit();
    }

    /** The Java SDK declares this exception for the start of uploads. */
    public static class FailingUploadWorker extends AndroidAssemblyUploadWorker {
        public FailingUploadWorker(Context context, WorkerParameters params) {
            super(context, params);
        }

        @Override
        protected AndroidAssembly createAssembly(AndroidTransloadit transloadit, AndroidAssemblyListener listener) {
            return new AndroidAssembly(transloadit, listener, getApplicationContext()) {
                @Override
                protected void handleTusUpload(AssemblyResponse response) throws ProtocolException {
                    throw new ProtocolException("conflict");
                }
            };
        }
    }

    /** Stops the first run after the server has stored a part of the file. */
    private void interruptFirstRun() throws Exception {
        dropUploads = true;
        AndroidAssemblyUploadWorker worker = worker(0, 5_000);
        Future<ListenableWorker.Result> result = worker.startWork();
        long end = System.currentTimeMillis() + 10_000;
        while (!isInterrupted() && System.currentTimeMillis() < end) {
            Thread.sleep(10);
        }
        worker.stop(1);
        assertRetry(result.get(10, TimeUnit.SECONDS));
        dropUploads = false;
    }

    private boolean isInterrupted() {
        return uploads.size() > firstDropped && uploads.get(firstDropped).size() > 0
                && (firstDropped == 0 || uploads.get(0).size() == content.length);
    }

    private AndroidAssemblyUploadWorker worker(int attempt, long completionTimeoutMillis) {
        AndroidAssemblyWorkConfig.Builder builder = AndroidAssemblyWorkConfig.newBuilder("key", "secret")
                .hostUrl(api.url("/").toString().replaceAll("/$", ""))
                .paramsJson("{\"template_id\":\"" + template + "\"}")
                .addFile(file, "field")
                .resumable(resumable)
                .uploadTimeoutMillis(uploadTimeoutMillis)
                .completionTimeoutMillis(completionTimeoutMillis)
                .waitForCompletion(waitForCompletion);
        if (secondFile != null) {
            builder.addFile(secondFile, "second");
        }
        AndroidAssemblyWorkConfig config = builder.build();
        return TestWorkerBuilder.from(ApplicationProvider.getApplicationContext(), workerClass, executor)
                .setId(workId).setRunAttemptCount(attempt).setInputData(config.toInputData()).build();
    }

    private ListenableWorker.Result run(int attempt, long completionTimeoutMillis) throws Exception {
        return worker(attempt, completionTimeoutMillis).startWork().get(30, TimeUnit.SECONDS);
    }

    private static void assertRetry(ListenableWorker.Result result) {
        assertEquals(ListenableWorker.Result.retry(), result);
    }

    private static void assertSuccess(ListenableWorker.Result result) {
        assertTrue(result.toString(), result instanceof ListenableWorker.Result.Success);
    }

    private MockResponse respond(RecordedRequest request) throws JSONException, InterruptedException {
        String path = request.getRequestUrl().encodedPath();
        String override = request.getHeader("X-HTTP-Method-Override");
        String method = override == null ? request.getMethod() : override;
        if (path.startsWith("/assemblies/")) {
            String id = path.substring("/assemblies/".length());
            return method.equals("POST") ? create(id) : status(wrongStatusId == null ? id : wrongStatusId);
        }
        if (path.startsWith("/updates/")) {
            String id = path.substring("/updates/".length());
            if (failEvents) {
                return new MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("event: assembly_error\ndata: broken\n\n");
            }
            long end = System.currentTimeMillis() + 5_000;
            while (!isFinished(id) && !hasEnded && System.currentTimeMillis() < end) {
                Thread.sleep(20);
            }
            return new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody(isFinished(id) ? "data: assembly_finished\n\n" : ": nothing yet\n\n");
        }
        return upload(request, method, path);
    }

    private MockResponse create(String id) throws JSONException, InterruptedException {
        creations.add(id);
        creationStarted.countDown();
        if (holdCreation) {
            creationMayEnd.await(10, TimeUnit.SECONDS);
        }
        if (dropCreation) {
            return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        if (creationAnswer != null) {
            return new MockResponse().setResponseCode(creationStatus).setBody(creationAnswer);
        }
        if (arrivesLate) {
            // The API gets the first request after the status was asked, but before this one.
            assemblies.put(id, "ASSEMBLY_UPLOADING");
        }
        if (assemblies.putIfAbsent(id, "ASSEMBLY_UPLOADING") != null) {
            brokenStatusAnswers = breakStatusAfterCreation ? 1 : 0;
            String url = api.url("/assemblies/" + id).toString();
            return new MockResponse().setResponseCode(400).setBody(new JSONObject()
                    .put("error", "DO_NOT_REUSE_ASSEMBLY_IDS").put("assembly_id", id).put("assembly_ssl_url", url)
                    .toString());
        }
        if (loseCreationAnswer) {
            return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        return status(id, false);
    }

    private MockResponse status(String id) throws JSONException {
        return status(id, true);
    }

    private MockResponse status(String id, boolean mayBreak) throws JSONException {
        if (mayBreak) {
            statusRequests.incrementAndGet();
        }
        if (mayBreak && (brokenStatusAnswers > 0 || statusRequests.get() > workingStatusAnswers)) {
            brokenStatusAnswers--;
            return new MockResponse().setResponseCode(502).setBody(HTML);
        }
        if (!assemblies.containsKey(id)) {
            return new MockResponse().setResponseCode(404).setBody("{\"error\":\"ASSEMBLY_NOT_FOUND\"}");
        }
        String url = api.url("/assemblies/" + id).toString();
        return new MockResponse().setBody(new JSONObject().put("ok", assemblies.get(id)).put("assembly_id", id)
                .put("assembly_url", url).put("assembly_ssl_url", url).put("tus_url", api.url("/files").toString())
                .put("update_stream_url", api.url("/updates/" + id).toString())
                .put("bytes_expected", 100).put("bytes_received", bytesReceived)
                .put("expected_tus_uploads", expectedFiles())
                .put("finished_tus_uploads", finishedFiles(id)).toString());
    }

    private int expectedFiles() {
        return secondFile == null ? 1 : 2;
    }

    private int finishedFiles(String id) {
        synchronized (uploads) {
            int finished = 0;
            for (int i = 0; i < uploads.size(); i++) {
                if (owners.get(i).equals(id) && uploads.get(i).size() == content.length) {
                    finished++;
                }
            }
            return finished;
        }
    }

    private boolean isFinished(String id) {
        return !"ASSEMBLY_UPLOADING".equals(assemblies.get(id));
    }

    private MockResponse upload(RecordedRequest request, String method, String path)
            throws InterruptedException {
        MockResponse response = new MockResponse().setHeader("Tus-Resumable", "1.0.0");
        if (uploadStatus != 0) {
            Thread.sleep(uploadDelayMillis);
            if (stateOnRefusal != null) {
                assemblies.put(creations.get(creations.size() - 1), stateOnRefusal);
            }
            return response.setResponseCode(uploadStatus);
        }
        if (method.equals("POST")) {
            // Several files are uploaded at the same time.
            synchronized (uploads) {
                for (String entry : request.getHeader("Upload-Metadata").split(",")) {
                    String[] pair = entry.trim().split(" ");
                    if (pair[0].equals("assembly_url")) {
                        String url = new String(Base64.getDecoder().decode(pair[1]));
                        owners.add(url.substring(url.lastIndexOf('/') + 1));
                    }
                }
                uploads.add(new ByteArrayOutputStream());
                return response.setResponseCode(201).setHeader("Location", api.url("/files/" + (uploads.size() - 1)));
            }
        }
        int index = Integer.parseInt(path.substring("/files/".length()));
        ByteArrayOutputStream data = uploads.get(index);
        if (dropUploads && index >= firstDropped && data.size() > 0) {
            return response.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        if (method.equals("HEAD")) {
            return response.setHeader("Upload-Offset", data.size());
        }
        uploadOffsets.add(request.getHeader("Upload-Offset"));
        byte[] body = request.getBody().readByteArray();
        if (dropUploads && index >= firstDropped) {
            data.write(body, 0, STORED_BEFORE_DROP);
            return response.setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        }
        if (uploadDelayMillis > 0) {
            Thread.sleep(uploadDelayMillis);
        }
        synchronized (uploads) {
            data.write(body, 0, body.length);
            if (finishedFiles(owners.get(index)) == expectedFiles()) {
                assemblies.put(owners.get(index), stateAfterUpload);
            }
        }
        return response.setResponseCode(204).setHeader("Upload-Offset", data.size());
    }
}
