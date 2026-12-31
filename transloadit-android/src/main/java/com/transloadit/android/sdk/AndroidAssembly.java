package com.transloadit.android.sdk;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.transloadit.sdk.Assembly;
import com.transloadit.sdk.AssemblyListener;
import com.transloadit.sdk.exceptions.LocalOperationException;
import com.transloadit.sdk.exceptions.RequestException;
import com.transloadit.sdk.response.AssemblyResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import io.tus.android.client.TusPreferencesURLStore;
import io.tus.java.client.ProtocolException;
import io.tus.java.client.TusURLStore;

/**
 * Android-friendly Assembly wrapper that runs uploads asynchronously and reports progress via
 * {@link AndroidAssemblyListener}. Callbacks are dispatched on the main thread by default and can be
 * rerouted to a custom executor via {@link #setListenerCallbackExecutor(Executor)}.
 */
public class AndroidAssembly extends Assembly implements Closeable {
    /**
     * SharedPreferences key where resumable upload URLs are cached.
     * NOTE: renamed from "tansloadit_" in 0.x; existing persisted uploads will not resume automatically.
     */
    public static final String DEFAULT_PREFERENCE_NAME = "transloadit_android_sdk_urls"; // NOTE: renamed from "tansloadit_" in 0.x; existing persisted uploads will not resume automatically.

    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);
    private static final ThreadFactory THREAD_FACTORY = runnable -> {
        Thread thread = new Thread(runnable, "android-assembly-" + THREAD_COUNTER.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    };
    private static final ExecutorService SHARED_EXECUTOR = Executors.newCachedThreadPool(THREAD_FACTORY);

    private final Context context;
    private final AndroidAssemblyListener listener;
    private final ExecutorService executor;
    private final Executor mainThreadExecutor;
    private volatile Executor listenerExecutor;
    private final Object abortLock = new Object();
    // The saveAsync() whose uploads have not been handed over to the Java SDK yet, or null.
    private PendingSave pendingSave;
    // The thread whose abort is not reported by the Java SDK, or null.
    private volatile Thread mutedThread;

    /**
     * Creates a new Android-aware assembly wrapper.
     *
     * @param transloadit underlying SDK instance used for network calls
     * @param listener callback receiver for upload lifecycle events
     * @param context Android context used for persistence and main-thread dispatching
     */
    public AndroidAssembly(AndroidTransloadit transloadit, AndroidAssemblyListener listener, Context context) {
        super(transloadit);
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.executor = SHARED_EXECUTOR;
        this.mainThreadExecutor = new MainThreadExecutor();
        this.listenerExecutor = this.mainThreadExecutor;
        setPreferenceName(DEFAULT_PREFERENCE_NAME);
    }

    /**
     * Applies a shared preferences backed Tus URL store for resumable uploads.
     *
     * @param name preferences file name that stores resumable upload URLs
     */
    public void setPreferenceName(String name) {
        SharedPreferences pref = context.getSharedPreferences(name, Context.MODE_PRIVATE);
        TusURLStore store = new TusPreferencesURLStore(pref);
        setTusURLStore(store);
    }

    /**
     * Runs the assembly asynchronously, returning the initial save response.
     *
     * @return {@link Future} that resolves with the initial {@link AssemblyResponse}
     */
    public Future<AssemblyResponse> saveAsync() {
        return saveAsync(true);
    }

    /**
     * Runs the assembly asynchronously with optional resumable uploads.
     *
     * @param isResumable whether resumable uploads should be enabled
     * @return {@link Future} that resolves with the initial {@link AssemblyResponse}
     */
    public Future<AssemblyResponse> saveAsync(boolean isResumable) {
        setAssemblyListener(createListenerAdapter());
        PendingSave save = new PendingSave();
        synchronized (abortLock) {
            pendingSave = save;
        }
        Callable<AssemblyResponse> task = () -> {
            try {
                return saveUnlessAborted(save, isResumable);
            } catch (LocalOperationException | RequestException e) {
                dispatchListener(l -> l.onUploadFailed(e));
                throw e;
            } catch (Exception e) {
                dispatchListener(l -> l.onUploadFailed(e));
                throw e;
            }
        };
        return executor.submit(task);
    }

    private AssemblyResponse saveUnlessAborted(PendingSave save, boolean isResumable)
            throws LocalOperationException, RequestException {
        try {
            synchronized (abortLock) {
                if (save.isAborted) {
                    throw new LocalOperationException("Uploads aborted");
                }
                save.hasStarted = true;
            }
            return super.save(isResumable);
        } finally {
            synchronized (abortLock) {
                // A callback may already have called saveAsync() again.
                if (pendingSave == save) {
                    pendingSave = null;
                }
            }
        }
    }

    /**
     * Aborts all uploads. This also works right after {@link #saveAsync()}, before its thread has started. In that case
     * no Assembly is created: the {@link Future} fails, and {@link AndroidAssemblyListener#onUploadFailed(Exception)}
     * is called. Otherwise {@link AndroidAssemblyListener#onAssemblyStatusUpdateFailed(Exception)} is called. An
     * Assembly which was already created is not cancelled.
     * With {@code saveAsync(false)}, the files are sent while creating the Assembly, and cannot be aborted any more once
     * this has begun.
     */
    @Override
    public void abortUploads() {
        synchronized (abortLock) {
            if (pendingSave != null) {
                pendingSave.isAborted = true;
                if (!pendingSave.hasStarted) {
                    // Reported once by onUploadFailed, and not also for the uploads of an earlier save.
                    mutedThread = Thread.currentThread();
                }
            }
        }
        try {
            super.abortUploads();
        } finally {
            if (mutedThread == Thread.currentThread()) {
                mutedThread = null;
            }
        }
    }

    /**
     * Hands the uploads over to the Java SDK, unless they were aborted before it knew about them.
     *
     * @param response the created Assembly
     * @throws IOException       if a file cannot be read
     * @throws ProtocolException if an upload fails
     */
    @Override
    protected void handleTusUpload(AssemblyResponse response) throws IOException, ProtocolException {
        boolean isAborted;
        synchronized (abortLock) {
            isAborted = pendingSave != null && pendingSave.hasStarted && pendingSave.isAborted;
            pendingSave = null;
        }
        if (isAborted) {
            super.abortUploads();
        }
        super.handleTusUpload(response);
    }

    /**
     * Creates the Assembly with this ID. The API refuses an ID which it has already used.
     */
    void useAssemblyId(String id) {
        assemblyId = id;
    }

    /**
     * Uploads the files which an existing Assembly still waits for. Uploads that were interrupted go on where the
     * server stopped, if they use the same preferences. This does not wait for the uploads or the Assembly. Errors of
     * the uploads go to {@link AndroidAssemblyListener#onAssemblyStatusUpdateFailed(Exception)}.
     *
     * @param status current status of the Assembly
     * @throws IOException if a file cannot be read
     * @throws ProtocolException if an upload cannot be started
     */
    void continueUploads(AssemblyResponse status) throws IOException, ProtocolException {
        setAssemblyListener(createListenerAdapter());
        handleTusUpload(status);
    }

    /**
     * Overrides the executor used for dispatching listener callbacks.
     *
     * @param executor executor that should receive listener callbacks
     */
    public void setListenerCallbackExecutor(Executor executor) {
        this.listenerExecutor = Objects.requireNonNull(executor, "listener executor cannot be null");
    }

    /**
     * Routes listener callbacks to Android's main thread.
     */
    public void useMainThreadCallbacks() {
        this.listenerExecutor = this.mainThreadExecutor;
    }

    /**
     * Routes listener callbacks directly on the worker thread.
     */
    public void useDirectCallbacks() {
        this.listenerExecutor = Runnable::run;
    }

    /**
     * Attempts to pause uploads and reports status via the listener.
     *
     * @return {@code true} if the pause operation succeeded
     */
    public boolean pauseUploadsSafely() {
        try {
            super.pauseUploads();
            return true;
        } catch (LocalOperationException e) {
            dispatchListener(l -> l.onAssemblyStatusUpdateFailed(e));
            return false;
        }
    }

    /**
     * Attempts to resume uploads and reports status via the listener. This returns before the uploads really
     * continue. Later errors go to {@link AndroidAssemblyListener#onAssemblyStatusUpdateFailed(Exception)}.
     *
     * @return {@code true} if resuming has started
     */
    public boolean resumeUploadsSafely() {
        try {
            super.resumeUploads();
            return true;
        } catch (LocalOperationException | RequestException e) {
            dispatchListener(l -> l.onAssemblyStatusUpdateFailed(e));
            return false;
        }
    }

    @androidx.annotation.VisibleForTesting
    Executor getListenerExecutorForTesting() {
        return listenerExecutor;
    }

    @androidx.annotation.VisibleForTesting
    AssemblyListener createListenerAdapterForTesting() {
        return createListenerAdapter();
    }

    private AssemblyListener createListenerAdapter() {
        return new AssemblyListener() {
            @Override
            public void onAssemblyFinished(AssemblyResponse response) {
                dispatchListener(l -> l.onAssemblyFinished(response));
            }

            @Override
            public void onError(Exception error) {
                if (mutedThread == Thread.currentThread()) {
                    return;
                }
                dispatchListener(l -> l.onAssemblyStatusUpdateFailed(error));
            }

            @Override
            public void onMetadataExtracted() {
                // no-op
            }

            @Override
            public void onAssemblyUploadFinished() {
                dispatchListener(AndroidAssemblyListener::onUploadFinished);
            }

            @Override
            public void onFileUploadFinished(JSONObject uploadInformation) {
                // no-op
            }

            @Override
            public void onFileUploadPaused(String name) {
                // no-op
            }

            @Override
            public void onFileUploadResumed(String name) {
                // no-op
            }

            @Override
            public void onFileUploadProgress(long uploadedBytes, long totalBytes) {
                dispatchListener(l -> l.onUploadProgress(uploadedBytes, totalBytes));
            }

            @Override
            public void onAssemblyProgress(org.json.JSONObject progressPerOriginalFile) {
                dispatchListener(l -> l.onAssemblyProgress(progressPerOriginalFile));
            }

            @Override
            public void onAssemblyResultFinished(JSONArray result) {
                dispatchListener(l -> l.onAssemblyResultFinished(result));
            }
        };
    }

    private void dispatchListener(ListenerAction action) {
        Executor executor = listenerExecutor;
        executor.execute(() -> action.invoke(listener));
    }

    @Override
    public void close() throws IOException {
        // no per-instance resources to close; executor is shared.
    }

    private static class PendingSave {
        private boolean hasStarted = false;
        private boolean isAborted = false;
    }

    private static class MainThreadExecutor implements Executor {
        private final Handler handler = new Handler(Looper.getMainLooper());

        @Override
        public void execute(Runnable command) {
            if (Looper.myLooper() == handler.getLooper()) {
                command.run();
            } else {
                handler.post(command);
            }
        }
    }

    @FunctionalInterface
    interface ListenerAction {
        void invoke(AndroidAssemblyListener listener);
    }
}
