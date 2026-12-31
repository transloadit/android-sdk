package com.transloadit.android.sdk;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.work.Data;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.transloadit.sdk.SignatureProvider;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;

import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.BufferedReader;
import java.io.BufferedOutputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.cert.CertificateException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

import io.tus.java.client.ProtocolException;

/**
 * WorkManager worker that executes a Transloadit assembly in the background.
 */
public class AndroidAssemblyUploadWorker extends Worker {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String MISSING_CREDENTIALS = " of this upload is not available, because it is not stored on the "
            + "device and the app was restarted. Call AndroidAssemblyUploadWorker.setCredentials() in "
            + "Application.onCreate().";
    private static final long STOP_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long STATUS_INTERVAL_MILLIS = 1000;
    /** The events tell about changes, so this only helps if one gets lost. */
    private static final long STATUS_INTERVAL_WITH_EVENTS_MILLIS = 10_000;
    private static final long MAX_STATUS_INTERVAL_MILLIS = 30_000;
    private static final String NO_STATUS = "The API answered without the status of an Assembly.";
    private static final String UNKNOWN_STATUS = "The status of the Assembly of this upload is not available.";
    private static final int MIN_RUNS = 10;
    private static final long MAX_UNCONFIRMED_MILLIS = TimeUnit.DAYS.toMillis(1);
    private static final int MAX_REPLACEMENTS = 5;
    /**
     * Refusals that another run can change. The API could not use the ID, for example because an earlier request has
     * arrived in the meantime, or it has a problem at the moment. The Java SDK only passes on the code or the status.
     */
    private static final Pattern TEMPORARY_REFUSAL = Pattern.compile("DO_NOT_REUSE_ASSEMBLY_IDS"
            + "|ASSEMBLY_COULD_NOT_BE_CREATED|RATE_LIMIT_REACHED|GET_ACCOUNT_DB_ERROR|SERVER_500"
            + "|HTTP status (429|5\\d\\d)");
    private static final Map<UUID, Run> RUNS = new HashMap<>();
    private static volatile AndroidAssemblyWorkCredentials registeredCredentials;
    private AndroidAssemblyWorkConfig config;
    private WorkAssemblyStore store;
    private AndroidTransloadit statusClient;
    private volatile AndroidAssembly activeAssembly;
    /** Whether the API has confirmed the Assembly in this run. */
    private boolean isConfirmed;
    /** The first error of a file upload. Errors of the connection for events only end {@link #hasEvents}. */
    private volatile Exception uploadError;
    private volatile boolean hasEvents;
    /** The status that came with the last event, until it is used. */
    private volatile AssemblyResponse finishedStatus;
    /** Gets a permit when it is worth to look at the status, the errors or a stop at once. */
    private final Semaphore changes = new Semaphore(0);

    /** Output key exposing the created assembly id. */
    public static final String OUTPUT_ASSEMBLY_ID = "assembly_id";
    /** Output key exposing the HTTP URL of the assembly. */
    public static final String OUTPUT_ASSEMBLY_URL = "assembly_url";
    /** Output key exposing the HTTPS URL of the assembly. */
    public static final String OUTPUT_SSL_URL = "assembly_ssl_url";

    /**
     * Creates a new worker instance.
     *
     * @param appContext application context used for dependency resolution
     * @param workerParams WorkManager parameters for this execution
     */
    public AndroidAssemblyUploadWorker(@NonNull Context appContext, @NonNull WorkerParameters workerParams) {
        super(appContext, workerParams);
    }

    /**
     * Registers where workers get the Auth Secret or the headers for your signature server from. These values are not
     * stored on the device. Call this in {@code Application#onCreate()}, so that uploads can go on after the process
     * of the app was ended: Android then starts the app again, and calls that method before any worker.
     *
     * <p>Version 0.4.0 and earlier stored these values with each job. They stay on the device until WorkManager deletes
     * the finished job.</p>
     *
     * @param credentials source of the values, or {@code null} to remove the current one
     */
    public static void setCredentials(@Nullable AndroidAssemblyWorkCredentials credentials) {
        registeredCredentials = credentials;
    }

    /**
     * Executes the assembly upload synchronously on a worker thread. If the job was interrupted before, it continues its
     * Assembly. It only creates another one if the first was not created, has ended without its files, or if the job was
     * updated with other files or params.
     *
     * @return WorkManager {@link Result} describing the outcome
     */
    @NonNull
    @Override
    public Result doWork() {
        Run run = new Run();
        synchronized (RUNS) {
            for (Iterator<Run> runs = RUNS.values().iterator(); runs.hasNext();) {
                if (!runs.next().isBusy()) {
                    runs.remove();
                }
            }
            Run earlier = RUNS.get(getId());
            if (earlier != null && earlier.isBusy()) {
                // WorkManager does not wait for a worker that it has stopped. Two of them must not upload at once.
                return Result.retry();
            }
            RUNS.put(getId(), run);
        }
        Result result = Result.retry();
        try {
            result = upload(run);
            // The result of a stopped worker is not used, but its errors may only come from the stop.
            return isStopped() && !isSuccess(result) ? Result.retry() : result;
        } catch (LocalOperationException e) {
            return handleError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.retry();
        } finally {
            AndroidAssembly assembly = activeAssembly;
            activeAssembly = null;
            if (assembly != null && !isSuccess(result)) {
                // The next run continues the uploads, and after a failure nothing needs them.
                assembly.abortUploads();
            }
            synchronized (RUNS) {
                run.hasEnded = true;
                if (!run.isBusy()) {
                    RUNS.remove(getId());
                }
            }
        }
    }

    /** Ends running uploads at once, also while this worker waits for an answer of the API. */
    @Override
    public void onStopped() {
        super.onStopped();
        changes.release();
        AndroidAssembly assembly = activeAssembly;
        if (assembly != null) {
            // This is the main thread, which must not use the network.
            new Thread(assembly::abortUploads, "android-assembly-stop").start();
        }
    }

    private static boolean isSuccess(Result result) {
        return result.getClass().equals(Result.success().getClass());
    }

    private Result upload(Run run) throws LocalOperationException, InterruptedException {
        try {
            config = AndroidAssemblyWorkConfig.fromInputData(getInputData());
        } catch (IllegalArgumentException e) {
            return failure(e.getMessage());
        }
        store = new WorkAssemblyStore(getApplicationContext(), getId(), config.getFingerprint());
        if (getRunAttemptCount() == 0) {
            // A periodic job has the same ID each time, but starts with the first attempt again. If the process ends
            // before this line, the next attempt reports the earlier result: WorkManager does not tell the period.
            store.remove();
        }
        if (isStopped()) {
            return Result.retry();
        }
        // Asking for the status and uploading files need no signature, so this works without the credentials.
        statusClient = new AndroidTransloadit(config.getAuthKey(), (SignatureProvider) paramsJson -> {
            throw new RequestException("This request must not be signed.");
        }, config.getHostUrl());

        WorkAssemblyStore.Entry earlier = store.get();
        String reusedId = null;
        if (earlier != null) {
            AssemblyResponse status = getStatus(earlier.assemblyId);
            if (status == null || (isNotFound(status) && earlier.isAccepted)) {
                // The API also answers "not found" if it cannot look up the Assembly at the moment.
                return retry(UNKNOWN_STATUS);
            }
            if (isNotFound(status)) {
                // Even if the first request arrives late, the API does not accept the same ID twice.
                reusedId = earlier.assemblyId;
            } else if (!hasEndedWithoutFiles(status)) {
                store.put(earlier.assemblyId, true);
                return continueAssembly(status);
            } else if (earlier.replacements >= MAX_REPLACEMENTS) {
                return failure("The Assemblies of this upload ended before they had all files. The last one is "
                        + earlier.assemblyId + ".");
            }
        }

        AndroidTransloadit signingClient;
        try {
            signingClient = createSigningClient(config);
        } catch (MissingCredentialsException e) {
            return failure(e.getMessage());
        } catch (Exception e) {
            // The message comes from the app and may contain the credentials.
            return failure("Your AndroidAssemblyWorkCredentials failed with " + e.getClass().getName() + ".");
        }
        return createAndWait(run, openAssembly(signingClient), reusedId);
    }

    private AndroidAssembly openAssembly(AndroidTransloadit transloadit) {
        AndroidAssembly assembly = createAssembly(transloadit, new AndroidAssemblyListener() {
            @Override
            public void onUploadFinished() {
                changes.release();
            }

            @Override
            public void onAssemblyStatusUpdateFailed(Exception exception) {
                // The Java SDK passes on the errors of uploads as they are. The connection for events has other types.
                if (exception instanceof IOException || exception instanceof ProtocolException
                        || exception instanceof InterruptedException) {
                    uploadError = exception;
                } else {
                    hasEvents = false;
                }
                changes.release();
            }

            @Override
            public void onAssemblyFinished(AssemblyResponse response) {
                finishedStatus = response;
                hasEvents = false;
                changes.release();
            }
        });
        assembly.useDirectCallbacks();
        if (config.getPreferenceName() != null) {
            assembly.setPreferenceName(config.getPreferenceName());
        }
        activeAssembly = assembly;
        return assembly;
    }

    private Result createAndWait(Run run, AndroidAssembly assembly, @Nullable String reusedId)
            throws LocalOperationException, InterruptedException {
        if (reusedId != null) {
            assembly.useAssemblyId(reusedId);
        }
        Result missingFile = addFiles(assembly);
        if (missingFile != null) {
            return missingFile;
        }
        try {
            AndroidAssemblyWorkConfig.applyParamsToAssembly(assembly, config.getParams());
        } catch (Exception e) {
            return failure(e.getMessage());
        }

        String assemblyId = assembly.getClientSideGeneratedAssemblyID();
        if (assemblyId != null && !assemblyId.isEmpty() && !store.put(assemblyId, false)) {
            // Without the ID, the next run would create a second Assembly.
            return retry("The ID of the Assembly could not be stored on the device.");
        }
        if (isStopped()) {
            return Result.retry();
        }
        hasEvents = true;
        Future<AssemblyResponse> future = assembly.saveAsync(config.isResumable());
        run.save = future;
        AssemblyResponse status;
        try {
            status = await(future, config.getUploadTimeoutMillis());
        } catch (ExecutionException e) {
            // If the API has created the Assembly nevertheless, the next run finds out.
            return handleError(e.getCause() instanceof Exception ? (Exception) e.getCause() : e);
        }
        if (status == null) {
            return retry("The API did not confirm the Assembly in time.");
        }
        Object error = status.json().opt("error");
        if (!isAssembly(status.json()) || isTemporaryRefusal(String.valueOf(error))) {
            String message = isText(error) ? (String) error : NO_STATUS;
            boolean isTemporary = status.status() == 429 || status.status() >= 500;
            return isTemporary ? retry(message) : handleError(new RequestException(message));
        }
        store.put(status.getId(), true);
        return awaitEnd(status);
    }

    /**
     * Uploads the files that an Assembly of an earlier run still waits for, and waits for its end.
     */
    private Result continueAssembly(AssemblyResponse status) throws LocalOperationException, InterruptedException {
        // Without resumable uploads, the files were part of the first request. The Assembly ends if that was interrupted.
        if (status.isUploading() && config.isResumable() && !config.getFiles().isEmpty()
                && !hasAllFiles(status.json()) && isText(status.json().opt("tus_url"))) {
            AndroidAssembly assembly = openAssembly(statusClient);
            Result missingFile = addFiles(assembly);
            if (missingFile != null) {
                return missingFile;
            }
            if (isStopped()) {
                return Result.retry();
            }
            try {
                assembly.continueUploads(status);
            } catch (IOException | ProtocolException e) {
                uploadError = e;
                changes.release();
            }
        }
        return awaitEnd(status);
    }

    /**
     * Waits for the end of an Assembly, or only until it has all files if the job does not wait for completion. Only
     * its status counts: it can go on although an upload or the connection for its events broke.
     */
    private Result awaitEnd(AssemblyResponse status) throws LocalOperationException, InterruptedException {
        isConfirmed = true;
        boolean wasUploading = status.isUploading();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wasUploading
                ? config.getUploadTimeoutMillis() : config.getCompletionTimeoutMillis());
        int failedRequests = 0;
        while (status.isUploading() || (config.shouldWaitForCompletion() && !status.isFinished())) {
            if (wasUploading && !status.isUploading()) {
                wasUploading = false;
                deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.getCompletionTimeoutMillis());
            }
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) {
                return retry("The Assembly did not finish in time.");
            }
            long interval = hasEvents ? STATUS_INTERVAL_WITH_EVENTS_MILLIS : STATUS_INTERVAL_MILLIS;
            interval = Math.min(interval << Math.min(failedRequests, 5), MAX_STATUS_INTERVAL_MILLIS);
            changes.tryAcquire(Math.min(interval, left), TimeUnit.MILLISECONDS);
            changes.drainPermits();
            if (isStopped()) {
                return Result.retry();
            }
            Exception error = uploadError;
            AssemblyResponse next = getStatus(status.getId());
            boolean isKnown = next != null && !isNotFound(next);
            failedRequests = isKnown ? 0 : failedRequests + 1;
            status = isKnown ? next : status;
            if (error != null && !isKnown) {
                return retry(UNKNOWN_STATUS);
            }
            if (error != null && status.isUploading()) {
                return handleError(error);
            }
        }
        if (hasEndedWithoutFiles(status)) {
            // Another Assembly would get the same refusal.
            return uploadError != null ? handleError(uploadError) : retry("The Assembly ended without its files.");
        }
        return toResult(status);
    }

    /** Returns a failure if a file does not exist, or null. */
    private Result addFiles(AndroidAssembly assembly) {
        for (AndroidAssemblyWorkConfig.FileSpec spec : config.getFiles()) {
            File file = new File(spec.getPath());
            if (!file.exists()) {
                return failure("File not found: " + spec.getPath());
            }
            assembly.addFile(file, spec.getField());
        }
        return null;
    }

    /** Returns the result, or null after the timeout or when WorkManager stops this worker. */
    private <T> T await(Future<T> future, long timeoutMillis) throws ExecutionException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!isStopped()) {
            long left = deadline - System.nanoTime();
            try {
                return future.get(Math.min(left, STOP_CHECK_NANOS), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                if (left <= STOP_CHECK_NANOS) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Returns the status of an Assembly or the error that it was not found, or null if the API gives no useful answer
     * at the moment.
     */
    private AssemblyResponse getStatus(String assemblyId) throws LocalOperationException {
        try {
            AssemblyResponse status = finishedStatus;
            finishedStatus = null;
            if (status == null) {
                status = statusClient.getAssemblyByUrl("/assemblies/" + assemblyId);
            }
            boolean isRequested = isAssembly(status.json()) && assemblyId.equals(status.getId());
            return isNotFound(status) || isRequested ? status : null;
        } catch (RequestException e) {
            return null;
        }
    }

    /**
     * Decides about each error, no matter where it comes from: the job fails if another run cannot help.
     */
    private Result handleError(Exception error) {
        boolean isWrapped = error instanceof RequestException || error instanceof LocalOperationException;
        Throwable cause = isWrapped && error.getCause() != null ? error.getCause() : error;
        boolean isFinal;
        if (cause instanceof ProtocolException) {
            isFinal = isRefusedUpload((ProtocolException) cause);
        } else if (cause instanceof IOException) {
            // A file cannot be read, or this device or the Java SDK has refused the connection.
            isFinal = cause instanceof FileNotFoundException || isCertificateError(cause)
                    || String.valueOf(cause.getMessage()).startsWith("Refused to follow a redirect");
        } else {
            isFinal = isWrapped && !isTemporaryRefusal(String.valueOf(error.getMessage()));
        }
        // The Java SDK only says that there is no signature.
        String message = cause instanceof SignatureConfigException ? cause.getMessage() : error.getMessage();
        return isFinal ? failure(message) : retry(message);
    }

    /**
     * Tries again, but fails after many runs if the API has not confirmed the Assembly for a long time since the first
     * failed run. A confirmed one needs no other limit, because it expires if its files do not arrive.
     */
    private Result retry(String error) {
        if (isConfirmed || isStopped()) {
            return Result.retry();
        }
        long failedMillis = System.currentTimeMillis() - store.markFailed();
        boolean isGivenUp = getRunAttemptCount() >= MIN_RUNS && failedMillis > MAX_UNCONFIRMED_MILLIS;
        return isGivenUp ? failure(error) : Result.retry();
    }

    private static boolean isTemporaryRefusal(String error) {
        return TEMPORARY_REFUSAL.matcher(error).find();
    }

    /** Whether the server refuses an upload for a reason that the next run cannot change. */
    private static boolean isRefusedUpload(ProtocolException error) {
        if (error.getCausingConnection() == null) {
            return false;
        }
        try {
            int status = error.getCausingConnection().getResponseCode();
            // Tried again: the upload is gone, a timeout, another request for the same upload, or a rate limit.
            return status >= 400 && status < 500 && status != 404 && status != 408 && status != 409 && status != 410
                    && status != 423 && status != 429;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isNotFound(AssemblyResponse status) {
        return "ASSEMBLY_NOT_FOUND".equals(status.json().optString("error"));
    }

    /** Other errors of the API, such as a rate limit, are not about the Assembly itself. */
    private static boolean isAssembly(JSONObject json) {
        return isText(json.opt("assembly_id")) && isText(json.opt("assembly_ssl_url"));
    }

    private static boolean isText(Object value) {
        return value instanceof String && !((String) value).isEmpty();
    }

    /** Such an Assembly does not run any more and has no results, so the job can start again with another one. */
    private boolean hasEndedWithoutFiles(AssemblyResponse status) {
        JSONObject json = status.json();
        boolean isExpired = "ASSEMBLY_EXPIRED".equals(json.optString("error"))
                && json.optInt("expected_tus_uploads") > 0;
        return (status.isAborted() || isExpired) && !config.getFiles().isEmpty() && !hasAllFiles(json);
    }

    private boolean hasAllFiles(JSONObject json) {
        if (!config.isResumable()) {
            return json.optLong("bytes_expected") > 0
                    && json.optLong("bytes_received") >= json.optLong("bytes_expected");
        }
        return json.optInt("expected_tus_uploads") > 0
                && json.optInt("finished_tus_uploads") >= json.optInt("expected_tus_uploads");
    }

    private static Result toResult(AssemblyResponse response) {
        JSONObject json = response.json();
        if (response.isFinished() && !response.isCompleted()) {
            return Result.failure(new Data.Builder()
                    .putString("error", json.optString("error", json.optString("ok", "Assembly did not complete")))
                    .putString(OUTPUT_ASSEMBLY_ID, json.optString("assembly_id", null))
                    .putString(OUTPUT_ASSEMBLY_URL, json.optString("assembly_url", null))
                    .putString(OUTPUT_SSL_URL, json.optString("assembly_ssl_url", null))
                    .build());
        }
        return Result.success(new Data.Builder()
                .putString(OUTPUT_ASSEMBLY_ID, response.getId())
                .putString(OUTPUT_ASSEMBLY_URL, json.optString("assembly_url"))
                .putString(OUTPUT_SSL_URL, response.getSslUrl())
                .build());
    }

    private static Result failure(String error) {
        return Result.failure(new Data.Builder().putString("error", error).build());
    }

    private static AndroidTransloadit createSigningClient(AndroidAssemblyWorkConfig config) throws Exception {
        if (config.needsAuthSecret()) {
            return new AndroidTransloadit(config.getAuthKey(), findAuthSecret(config), config.getHostUrl());
        }
        SignatureProvider provider = buildSignatureProvider(config.getSignatureProviderUrl(),
                config.getSignatureProviderMethod(), findSignatureProviderHeaders(config));
        return new AndroidTransloadit(config.getAuthKey(), provider, config.getHostUrl());
    }

    private static String findAuthSecret(AndroidAssemblyWorkConfig config) throws Exception {
        AndroidAssemblyWorkCredentials credentials = registeredCredentials;
        String authSecret = credentials == null ? null : credentials.getAuthSecret(config.getAuthKey());
        if (authSecret == null || authSecret.isEmpty()) {
            authSecret = config.getAuthSecret();
        }
        if (authSecret == null || authSecret.isEmpty()) {
            throw new MissingCredentialsException("The Auth Secret" + MISSING_CREDENTIALS);
        }
        return authSecret;
    }

    private static Map<String, String> findSignatureProviderHeaders(AndroidAssemblyWorkConfig config) throws Exception {
        AndroidAssemblyWorkCredentials credentials = registeredCredentials;
        Map<String, String> headers = credentials == null ? null
                : credentials.getSignatureProviderHeaders(config.getSignatureProviderUrl());
        if (headers != null) {
            return headers;
        }
        if (config.needsSignatureProviderHeaders() && config.getSignatureProviderHeaders().isEmpty()) {
            throw new MissingCredentialsException("The value of the signature provider headers" + MISSING_CREDENTIALS);
        }
        return config.getSignatureProviderHeaders();
    }

    private static boolean isCertificateError(Throwable error) {
        return error instanceof SSLPeerUnverifiedException
                || (error instanceof SSLHandshakeException && error.getCause() instanceof CertificateException);
    }

    /**
     * Builds a signature provider that proxies calls to a remote HTTP endpoint.
     *
     * @param url URL of the signature provider
     * @param method HTTP method to use (defaults to POST)
     * @param requestHeaders headers to include in requests
     * @return {@link SignatureProvider} that fetches signatures over HTTP
     */
    private static SignatureProvider buildSignatureProvider(String url, String method,
                                                            Map<String, String> requestHeaders) {
        final String httpMethod = method == null ? "POST" : method.toUpperCase();
        return paramsJson -> {
            HttpURLConnection connection = openConnection(url, httpMethod);
            // Another address must get neither the headers nor the params.
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(15_000);
            connection.setDoInput(true);
            for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
            if ("POST".equals(httpMethod) || "PUT".equals(httpMethod)) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = new BufferedOutputStream(connection.getOutputStream())) {
                    os.write(paramsJson.getBytes(UTF8));
                }
            }

            int code = connection.getResponseCode();
            if (code >= 300 && code < 400) {
                connection.disconnect();
                throw new SignatureConfigException("Your signature server answered with a redirect (HTTP status " + code
                        + "), which is not followed. Configure its final address.");
            }
            InputStream stream = code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream();
            String response = "";
            try {
                if (stream != null) {
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, UTF8))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = reader.readLine()) != null) {
                            sb.append(line);
                        }
                        response = sb.toString();
                    }
                } else if (code < 200 || code >= 300) {
                    throw new RequestException("Signature provider returned status " + code + " with empty body");
                } else {
                    throw new RequestException("Signature provider response missing body");
                }
            } finally {
                connection.disconnect();
            }

            if (code < 200 || code >= 300) {
                throw new RequestException("Signature provider returned status " + code + ": " + response);
            }

            JSONObject json = new JSONObject(response);
            String signature = json.optString("signature", null);
            if (signature == null || signature.isEmpty()) {
                throw new RequestException("Signature provider response missing signature field");
            }
            return signature;
        };
    }

    /** Does not use the network yet, so an error here comes from the configuration. */
    private static HttpURLConnection openConnection(String address, String method) throws SignatureConfigException {
        try {
            URL url = new URL(address);
            if (!url.getHost().isEmpty()) {
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod(method);
                return connection;
            }
        } catch (IOException | RuntimeException e) {
            // Reported below.
        }
        throw new SignatureConfigException("The address of your signature server or its HTTP method is not valid.");
    }

    private static final class MissingCredentialsException extends Exception {
        MissingCredentialsException(String message) {
            super(message);
        }
    }

    /** One run of a job in this process. */
    private static final class Run {
        private boolean hasEnded;
        private volatile Future<?> save;

        /** The request that creates the Assembly cannot be interrupted, so it can take longer than the worker. */
        boolean isBusy() {
            return !hasEnded || (save != null && !save.isDone());
        }
    }

    /** Only a change of the configuration helps. */
    private static final class SignatureConfigException extends RequestException {
        SignatureConfigException(String message) {
            super(message);
        }
    }

    /**
     * Factory for creating assemblies; overridden in tests.
     */
    protected AndroidAssembly createAssembly(AndroidTransloadit transloadit, AndroidAssemblyListener listener) {
        return transloadit.newAssembly(listener, getApplicationContext());
    }
}
