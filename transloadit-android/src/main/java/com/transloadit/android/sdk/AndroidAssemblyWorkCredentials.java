package com.transloadit.android.sdk;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Map;

/**
 * Gives {@link AndroidAssemblyUploadWorker} the values that are not stored on the device. Register it with
 * {@link AndroidAssemblyUploadWorker#setCredentials(AndroidAssemblyWorkCredentials)}.
 *
 * <p>The methods are called on background threads each time a worker creates an Assembly, so they can return a fresh token.
 * If they return {@code null}, the values of the {@link AndroidAssemblyWorkConfig} are used. These are lost when the
 * process of the app ends.</p>
 */
public interface AndroidAssemblyWorkCredentials {
    /**
     * Returns the headers for requests to your signature server.
     *
     * @param signatureProviderUrl URL of the signature server
     * @return all headers for the request, or {@code null}
     * @throws Exception if the headers are not available, which fails the upload
     */
    @Nullable
    default Map<String, String> getSignatureProviderHeaders(@NonNull String signatureProviderUrl) throws Exception {
        return null;
    }

    /**
     * Returns the Auth Secret for uploads which were configured with one. Don't put your Auth Secret in an app.
     *
     * @param authKey Transloadit Auth Key of the upload
     * @return the Auth Secret, or {@code null}
     * @throws Exception if the Auth Secret is not available, which fails the upload
     */
    @Nullable
    default String getAuthSecret(@NonNull String authKey) throws Exception {
        return null;
    }
}
